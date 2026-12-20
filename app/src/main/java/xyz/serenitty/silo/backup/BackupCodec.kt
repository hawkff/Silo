package xyz.serenitty.silo.backup

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import org.bouncycastle.util.Strings
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.SecureRandom
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64

/** Argon2id cost; stored in the header and bounded on import so a crafted file cannot exhaust the device. */
@Serializable
data class KdfParameters(
    val id: String = ARGON2ID,
    val memoryKiB: Int = 64 * 1024,
    val iterations: Int = 3,
    val parallelism: Int = 1,
) {
    companion object {
        const val ARGON2ID = "argon2id"
        val MEMORY_KIB_RANGE = 8 * 1024..64 * 1024
        val ITERATIONS_RANGE = 1..4
        val PARALLELISM_RANGE = 1..2
    }

    internal fun checkBounds() {
        if (id != ARGON2ID || memoryKiB !in MEMORY_KIB_RANGE || iterations !in ITERATIONS_RANGE ||
            parallelism !in PARALLELISM_RANGE
        ) {
            throw BackupException(BackupError.KDF_PARAMETERS, "KDF parameters out of bounds")
        }
    }
}

/** Authenticated as AES-GCM associated data in encrypted files; `encrypted = false` marks a plain export. */
@Serializable
data class BackupHeader(
    val format: Int = BackupCodec.FORMAT_VERSION,
    val encrypted: Boolean,
    val kdf: KdfParameters? = null,
    val salt: String? = null,
    val nonce: String? = null,
)

/** [payload] is the payload object in plain files and Base64 ciphertext in encrypted ones. */
@Serializable
internal data class BackupEnvelope(val header: BackupHeader, val payload: JsonElement)

object BackupCodec {
    const val FORMAT_VERSION = 1
    const val MAX_FILE_BYTES = 1024 * 1024
    private const val MAX_NESTING = 16
    private const val SALT_BYTES = 16
    private const val NONCE_BYTES = 12
    private const val KEY_BYTES = 32
    private const val TAG_BYTES = 16

    /** Every file this codec writes starts with these bytes. */
    internal val ENVELOPE_PREFIX = "{\"header\":{\"format\":".encodeToByteArray()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
    private val random = SecureRandom()

    /** Fails with [BackupError.TOO_LARGE] when the result could not be imported again. */
    fun encodePlain(payload: BackupPayload): ByteArray = encodeEnvelope(
        BackupHeader(encrypted = false), json.encodeToJsonElement(BackupPayload.serializer(), payload.validated())
    )

    /** The caller owns [password] and should clear it after use. Size limit as in [encodePlain]. */
    fun encodeEncrypted(payload: BackupPayload, password: CharArray, kdf: KdfParameters = KdfParameters()): ByteArray {
        if (password.isEmpty()) throw BackupException(BackupError.PASSWORD_REQUIRED, "Password required")
        kdf.checkBounds()
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val header = BackupHeader(
            encrypted = true, kdf = kdf, salt = Base64.encode(salt), nonce = Base64.encode(nonce)
        )
        val plaintext = json.encodeToString(BackupPayload.serializer(), payload.validated()).encodeToByteArray()
        val ciphertext = try {
            crypt(Cipher.ENCRYPT_MODE, password, header, salt, nonce, plaintext)
        } finally {
            plaintext.fill(0)
        }
        return encodeEnvelope(header, JsonPrimitive(Base64.encode(ciphertext)))
    }

    private fun encodeEnvelope(header: BackupHeader, payload: JsonElement): ByteArray =
        json.encodeToString(BackupEnvelope.serializer(), BackupEnvelope(header, payload)).encodeToByteArray()
            .also { if (it.size > MAX_FILE_BYTES) throw tooLarge() }

    fun read(input: InputStream, password: CharArray?): BackupPreview {
        val bytes = input.readAtMost(MAX_FILE_BYTES + 1)
        return try {
            decode(bytes, password)
        } finally {
            bytes.fill(0)
        }
    }

    /** Parses and validates a backup without applying anything. Fails closed with [BackupException]. */
    fun decode(bytes: ByteArray, password: CharArray?): BackupPreview {
        if (bytes.size > MAX_FILE_BYTES) throw tooLarge()
        val envelope = parse { json.decodeFromString(BackupEnvelope.serializer(), checkedText(bytes)) }
        val header = envelope.header
        if (header.format != FORMAT_VERSION) {
            throw BackupException(BackupError.UNSUPPORTED_VERSION, "Unsupported format version ${header.format}")
        }
        if (!header.encrypted && (header.kdf != null || header.salt != null || header.nonce != null)) throw malformed()
        val payloadJson = if (header.encrypted) decrypt(envelope, password) else envelope.payload
        val payload = parse { json.decodeFromJsonElement(BackupPayload.serializer(), payloadJson) }
        return BackupPreview(header.encrypted, payload.validated())
    }

    private fun decrypt(envelope: BackupEnvelope, password: CharArray?): JsonElement {
        if (password == null || password.isEmpty()) throw BackupException(BackupError.PASSWORD_REQUIRED, "Password required")
        val header = envelope.header
        val kdf = header.kdf ?: throw malformed()
        kdf.checkBounds()
        // Everything that can be checked without the key is checked before the expensive KDF.
        val salt = decodeBase64(header.salt)
        if (salt.size != SALT_BYTES) throw malformed()
        val nonce = decodeBase64(header.nonce)
        if (nonce.size != NONCE_BYTES) throw malformed()
        val ciphertext = decodeBase64((envelope.payload as? JsonPrimitive)?.takeIf { it.isString }?.content)
        if (ciphertext.size < TAG_BYTES) throw malformed()
        val plaintext = crypt(Cipher.DECRYPT_MODE, password, header, salt, nonce, ciphertext)
        return try {
            parse { json.parseToJsonElement(checkedText(plaintext)) }
        } finally {
            plaintext.fill(0)
        }
    }

    private fun crypt(
        mode: Int, password: CharArray, header: BackupHeader, salt: ByteArray, nonce: ByteArray, input: ByteArray,
    ): ByteArray {
        val key = deriveKey(password, header.kdf!!, salt)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
            cipher.updateAAD(json.encodeToString(BackupHeader.serializer(), header).encodeToByteArray())
            return cipher.doFinal(input)
        } catch (e: BadPaddingException) {
            throw BackupException(BackupError.WRONG_PASSWORD_OR_TAMPERED, "Wrong password or modified backup", e)
        } finally {
            key.fill(0)
        }
    }

    private fun deriveKey(password: CharArray, kdf: KdfParameters, salt: ByteArray): ByteArray {
        val parameters = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withSalt(salt)
            .withMemoryAsKB(kdf.memoryKiB)
            .withIterations(kdf.iterations)
            .withParallelism(kdf.parallelism)
            .build()
        val passwordBytes = Strings.toUTF8ByteArray(password)
        val key = ByteArray(KEY_BYTES)
        try {
            Argon2BytesGenerator().apply { init(parameters) }.generateBytes(passwordBytes, key)
        } finally {
            passwordBytes.fill(0)
        }
        return key
    }

    private fun decodeBase64(value: String?): ByteArray = parse { Base64.decode(value ?: throw malformed()) }

    /** Strict UTF-8 with bounded, balanced nesting, scanned before any recursive parsing. */
    internal fun checkedText(bytes: ByteArray): String {
        val text = parse { bytes.decodeToString(throwOnInvalidSequence = true) }
        val closers = CharArray(MAX_NESTING)
        var depth = 0
        var inString = false
        var escaped = false
        for (c in text) {
            when {
                escaped -> escaped = false
                inString -> if (c == '\\') escaped = true else if (c == '"') inString = false
                c == '"' -> inString = true
                c == '{' || c == '[' -> {
                    if (depth == MAX_NESTING) throw malformed()
                    closers[depth++] = if (c == '{') '}' else ']'
                }
                c == '}' || c == ']' -> if (depth == 0 || closers[--depth] != c) throw malformed()
            }
        }
        if (inString || depth != 0) throw malformed()
        return text
    }

    private inline fun <T> parse(block: () -> T): T = try {
        block()
    } catch (e: IllegalArgumentException) { // includes SerializationException
        throw BackupException(BackupError.MALFORMED, "Malformed backup", e)
    } catch (e: CharacterCodingException) {
        throw BackupException(BackupError.MALFORMED, "Malformed backup", e)
    }

    private fun malformed() = BackupException(BackupError.MALFORMED, "Malformed backup")

    private fun tooLarge() = BackupException(BackupError.TOO_LARGE, "Backup exceeds $MAX_FILE_BYTES bytes")
}

/** Reads at most [maxBytes]; callers detect oversized input by asking for one byte more than they accept. */
internal fun InputStream.readAtMost(maxBytes: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (out.size() < maxBytes) {
        val count = read(buffer, 0, minOf(buffer.size, maxBytes - out.size()))
        if (count < 0) break
        if (count == 0) throw BackupException(BackupError.MALFORMED, "Backup stream made no progress")
        out.write(buffer, 0, count)
    }
    return out.toByteArray()
}
