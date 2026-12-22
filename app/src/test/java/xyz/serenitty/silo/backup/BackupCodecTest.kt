package xyz.serenitty.silo.backup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.serenitty.silo.util.LocalStorageManager
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.io.ByteArrayInputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64

class BackupCodecTest {
    private val password = "correct horse".toCharArray()
    private val canonicalJson = Json {
        encodeDefaults = true
        explicitNulls = false
    }
    private val fastKdf = KdfParameters(memoryKiB = 8 * 1024, iterations = 1)
    private val payload = BackupPayload(
        createdAt = 1_796_220_000_000,
        appVersion = "1.0-test",
        settings = mapOf(
            LocalStorageManager.PREF_AUTO_FREEZE_SERVICE to JsonPrimitive(true),
            LocalStorageManager.PREF_AUTO_FREEZE_DELAY to JsonPrimitive(60),
        ),
        workApps = listOf(
            WorkApp("org.example.mail", autoFreeze = true),
            WorkApp("org.example.chat_2", refreezeNotification = true),
        ),
        crossProfile = CrossProfileAllowlists(packages = listOf("org.example.calendar")),
    )

    private fun assertError(error: BackupError, block: () -> Unit) {
        assertEquals(error, assertThrows(BackupException::class.java, block).error)
    }

    private fun edit(bytes: ByteArray, change: (JsonObject) -> JsonObject): ByteArray =
        change(Json.parseToJsonElement(bytes.decodeToString()).jsonObject).toString().encodeToByteArray()

    private fun JsonObject.with(key: String, value: JsonElement) = JsonObject(this + (key to value))

    private fun JsonObject.editObject(key: String, change: (JsonObject) -> JsonObject) =
        with(key, change(getValue(key).jsonObject))

    private fun plainWith(change: (JsonObject) -> JsonObject) =
        edit(BackupCodec.encodePlain(payload)) { it.editObject("payload", change) }

    @Test
    fun aPlainBackupCannotClaimEncryptionParameters() {
        val bytes = edit(BackupCodec.encodePlain(payload)) { file ->
            file.editObject("header") { it.with("nonce", JsonPrimitive("unused")) }
        }
        assertError(BackupError.MALFORMED) { BackupCodec.decode(bytes, null) }
    }

    @Test
    fun aStalledProviderDoesNotLoopForever() {
        val input = object : ByteArrayInputStream(byteArrayOf(1)) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int = 0
        }
        assertError(BackupError.MALFORMED) { input.readAtMost(10) }
    }

    @Test
    fun plainRoundTripIsMarkedPlain() {
        val bytes = BackupCodec.encodePlain(payload)
        val header = Json.parseToJsonElement(bytes.decodeToString()).jsonObject.getValue("header").jsonObject
        assertEquals("false", header.getValue("encrypted").jsonPrimitive.content)
        val preview = BackupCodec.decode(bytes, null)
        assertFalse(preview.encrypted)
        assertEquals(payload, preview.payload)
        assertEquals(1, preview.autoFreezeCount)
        assertEquals(1, preview.refreezeNotificationCount)
    }

    @Test
    fun encryptedRoundTripWithDefaultParameters() {
        val bytes = BackupCodec.encodeEncrypted(payload, password)
        assertFalse(bytes.decodeToString().contains("org.example.mail"))
        val preview = BackupCodec.decode(bytes, password)
        assertTrue(preview.encrypted)
        assertEquals(payload, preview.payload)
    }

    @Test
    fun encryptedFileNeedsPassword() {
        val bytes = BackupCodec.encodeEncrypted(payload, password, fastKdf)
        assertError(BackupError.PASSWORD_REQUIRED) { BackupCodec.decode(bytes, null) }
        assertError(BackupError.PASSWORD_REQUIRED) { BackupCodec.encodeEncrypted(payload, CharArray(0), fastKdf) }
    }

    @Test
    fun wrongPasswordFails() {
        val bytes = BackupCodec.encodeEncrypted(payload, password, fastKdf)
        assertError(BackupError.WRONG_PASSWORD_OR_TAMPERED) { BackupCodec.decode(bytes, "wrong".toCharArray()) }
    }

    @Test
    fun tamperedHeaderFails() {
        val bytes = BackupCodec.encodeEncrypted(payload, password, fastKdf)
        val nonce = edit(bytes) { file ->
            file.editObject("header") { it.with("nonce", JsonPrimitive(Base64.encode(ByteArray(12)))) }
        }
        assertError(BackupError.WRONG_PASSWORD_OR_TAMPERED) { BackupCodec.decode(nonce, password) }
        val cost = edit(bytes) { file ->
            file.editObject("header") { header -> header.editObject("kdf") { it.with("iterations", JsonPrimitive(2)) } }
        }
        assertError(BackupError.WRONG_PASSWORD_OR_TAMPERED) { BackupCodec.decode(cost, password) }
        val plain = edit(bytes) { file -> file.editObject("header") { it.with("encrypted", JsonPrimitive(false)) } }
        assertError(BackupError.MALFORMED) { BackupCodec.decode(plain, password) }
    }

    @Test
    fun tamperedCiphertextFails() {
        val bytes = BackupCodec.encodeEncrypted(payload, password, fastKdf)
        val tampered = edit(bytes) { file ->
            val ciphertext = Base64.decode(file.getValue("payload").jsonPrimitive.content)
            ciphertext[ciphertext.size / 2] = (ciphertext[ciphertext.size / 2].toInt() xor 1).toByte()
            file.with("payload", JsonPrimitive(Base64.encode(ciphertext)))
        }
        assertError(BackupError.WRONG_PASSWORD_OR_TAMPERED) { BackupCodec.decode(tampered, password) }
    }

    /** Encrypts [plaintext] outside the codec, with or without the canonical header as associated data. */
    private fun handMadeFile(plaintext: ByteArray, authenticateHeader: Boolean = true): ByteArray {
        val salt = ByteArray(16) { it.toByte() }
        val nonce = ByteArray(12) { (it + 100).toByte() }
        val header = BackupHeader(
            encrypted = true, kdf = fastKdf, salt = Base64.encode(salt), nonce = Base64.encode(nonce)
        )
        val headerJson = canonicalJson.encodeToString(BackupHeader.serializer(), header)
        val key = ByteArray(32)
        Argon2BytesGenerator().apply {
            init(
                Argon2Parameters.Builder(Argon2Parameters.ARGON2_id).withVersion(Argon2Parameters.ARGON2_VERSION_13)
                    .withSalt(salt).withMemoryAsKB(fastKdf.memoryKiB).withIterations(fastKdf.iterations)
                    .withParallelism(fastKdf.parallelism).build()
            )
        }.generateBytes(password.concatToString().encodeToByteArray(), key)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        if (authenticateHeader) cipher.updateAAD(headerJson.encodeToByteArray())
        val ciphertext = Base64.encode(cipher.doFinal(plaintext))
        return """{"header":$headerJson,"payload":"$ciphertext"}""".encodeToByteArray()
    }

    @Test
    fun headerIsAuthenticatedAsAssociatedData() {
        val plaintext = Json.encodeToString(BackupPayload.serializer(), payload).encodeToByteArray()
        assertEquals(payload, BackupCodec.decode(handMadeFile(plaintext), password).payload)
        assertError(BackupError.WRONG_PASSWORD_OR_TAMPERED) {
            BackupCodec.decode(handMadeFile(plaintext, authenticateHeader = false), password)
        }
    }

    /** A v1 file made once with argon2-cffi and pyca/cryptography; pins the header encoding, field order and keys. */
    @Test
    fun decodesPinnedVersion1File() {
        val header = """{"format":1,"encrypted":true,"kdf":{"id":"argon2id","memoryKiB":65536,"iterations":3,""" +
            """"parallelism":1},"salt":"AAECAwQFBgcICQoLDA0ODw==","nonce":"oKGio6Slpqeoqaqr"}"""
        val ciphertext = "TI7VL60elbHMl7fdhH/NbaKmlby47NlX1eaxygJceG59FArvUmOoQTyB+69ccDtl9T8Yv+ibh6anf1MQx4PA1WhYmDGWYgB/" +
            "UbehiTpVdQnOkfbJDS4HN0csuB7hcnPo2LsilGEho5QxtPqsdTLvysPV4Bj9QRMTRFcq40LqSPVMvDzD0RM9N4uQN1s/AM99tMRRK73F" +
            "+tfjme+FdZf1UB/sBzT5vlCTuBOoIEs0psVHx6HKc01+re6/ivL4KzQheYXeeD88jbN5VK9WDvxKWHAuF1ftI8JjRZNCkH2AeYg1wHMM" +
            "Q9dJemPq8hvVXoG7giK9HwiKm3lwzyRsy1sgFaBoEMuKAQ6kV5OIgsP/ZpeCYxBYo7TxolNw92ieCTOM+qA/r+tfmFt1dUalfDSUd89H" +
            "mqgHmUYmcUzhdNUSIxDuZCkcZ6ikaCMu+eo1VatL6un/P/RuFfIsHLp6C0hGijbanWNzgTPrFaNsyhbfiJW3qbY57A4bJtwfQy/Szjm/" +
            "OyvWqWoGqTWA1RsBEiyjBc/qJpchQP0xesLThwsxL2NzESiV5g=="
        val file = """{"header":$header,"payload":"$ciphertext"}""".encodeToByteArray()
        val expected = BackupPayload(
            createdAt = 1_796_206_272_000,
            appVersion = "1.0-fixture",
            settings = mapOf("auto_freeze_service" to JsonPrimitive(true), "auto_freeze_delay" to JsonPrimitive(60)),
            workApps = listOf(
                WorkApp("org.example.mail", autoFreeze = true),
                WorkApp("org.example.chat", refreezeNotification = true),
            ),
            crossProfile = CrossProfileAllowlists(listOf("org.example.calendar"), listOf("org.example.clock")),
        )
        val preview = BackupCodec.decode(file, "silo fixture password".toCharArray())
        assertTrue(preview.encrypted)
        assertEquals(expected, preview.payload)
    }

    @Test
    fun shortOrBadCiphertextFailsBeforeKdf() {
        // Maximum KDF cost; the checks must fail before Argon2 runs.
        val kdf = KdfParameters(memoryKiB = KdfParameters.MEMORY_KIB_RANGE.last, iterations = KdfParameters.ITERATIONS_RANGE.last)
        val bytes = BackupCodec.encodeEncrypted(payload, password, fastKdf)
        for (ciphertext in listOf(Base64.encode(ByteArray(15)), "not base64!", "")) {
            val tampered = edit(bytes) { file ->
                file.editObject("header") { it.with("kdf", Json.encodeToJsonElement(KdfParameters.serializer(), kdf)) }
                    .with("payload", JsonPrimitive(ciphertext))
            }
            assertError(BackupError.MALFORMED) { BackupCodec.decode(tampered, password) }
        }
    }

    @Test
    fun deepNestingFails() {
        val deep = "[".repeat(17) + "]".repeat(17)
        val bytes = """{"header":{"format":1,"encrypted":false},"payload":{"x":$deep}}""".encodeToByteArray()
        assertTrue(bytes.size < BackupCodec.MAX_FILE_BYTES)
        assertError(BackupError.MALFORMED) { BackupCodec.decode(bytes, null) }
        val huge = "[".repeat(400_000) + "]".repeat(400_000)
        assertError(BackupError.MALFORMED) {
            BackupCodec.decode("""{"header":{"format":1,"encrypted":false},"payload":$huge}""".encodeToByteArray(), null)
        }
        val quoted = """{"header":{"format":1,"encrypted":false},"payload":{"x":"[[[[[[[[[[[[[[[[[[[[\"","schemaVersion":1,"createdAt":1,"appVersion":"v"}}"""
        assertEquals("v", BackupCodec.decode(quoted.encodeToByteArray(), null).payload.appVersion)
    }

    @Test
    fun unbalancedDelimitersFail() {
        for (text in listOf("{]", "[}", "]", "{\"a\":[1}]", "{", "[[]", "{\"a\":\"x}", "{}]")) {
            assertError(BackupError.MALFORMED) { BackupCodec.checkedText(text.encodeToByteArray()) }
        }
        for (text in listOf("{}", "[[{}]]", "{\"a\":\"]}\\\"[\"}", "1")) {
            assertEquals(text, BackupCodec.checkedText(text.encodeToByteArray()))
        }
        assertError(BackupError.MALFORMED) {
            BackupCodec.decode("""{"header":{"format":1,"encrypted":false]],"payload":{}}""".encodeToByteArray(), null)
        }
    }

    @Test
    fun decryptedPlaintextIsScannedForNesting() {
        val valid = Json.encodeToString(BackupPayload.serializer(), payload)
        assertEquals(payload, BackupCodec.decode(handMadeFile(valid.encodeToByteArray()), password).payload)
        val deep = valid.dropLast(1) + ",\"x\":" + "[".repeat(16) + "]".repeat(16) + "}"
        val mismatched = valid.dropLast(1) + ",\"x\":[}"
        for (plaintext in listOf(deep, mismatched)) {
            assertError(BackupError.MALFORMED) { BackupCodec.decode(handMadeFile(plaintext.encodeToByteArray()), password) }
        }
    }

    @Test
    fun oversizedExportFails() {
        val apps = (0 until 40_000).map { WorkApp("org.example.app$it") }
        assertError(BackupError.TOO_LARGE) { BackupCodec.encodePlain(payload.copy(workApps = apps)) }
        assertError(BackupError.TOO_LARGE) { BackupCodec.encodeEncrypted(payload.copy(workApps = apps), password, fastKdf) }
    }

    @Test
    fun encodedFilesStartWithEnvelopePrefix() {
        val prefix = BackupCodec.ENVELOPE_PREFIX
        assertTrue(BackupCodec.encodePlain(payload).copyOf(prefix.size).contentEquals(prefix))
        assertTrue(BackupCodec.encodeEncrypted(payload, password, fastKdf).copyOf(prefix.size).contentEquals(prefix))
    }

    @Test
    fun truncatedFileFails() {
        val encrypted = BackupCodec.encodeEncrypted(payload, password, fastKdf)
        assertError(BackupError.MALFORMED) { BackupCodec.decode(encrypted.copyOf(encrypted.size - 2), password) }
        val plain = BackupCodec.encodePlain(payload)
        assertError(BackupError.MALFORMED) { BackupCodec.decode(plain.copyOf(plain.size / 2), null) }
        assertError(BackupError.MALFORMED) { BackupCodec.decode(ByteArray(0), null) }
    }

    @Test
    fun oversizedFileFails() {
        val oversized = ByteArray(BackupCodec.MAX_FILE_BYTES + 1) { ' '.code.toByte() }
        assertError(BackupError.TOO_LARGE) { BackupCodec.decode(oversized, null) }
    }

    @Test
    fun badPackageNamesFail() {
        val bad = listOf("", "com", "1com.example", "com.1example", "com..example", "com.example.", ".com.example",
            "com.exa-mple", "com.example/../x", "com.exämple", " com.example")
        for (name in bad) {
            assertError(BackupError.INVALID_PACKAGE_NAME) {
                BackupCodec.decode(plainWith { it.with("workApps", Json.parseToJsonElement("""[{"packageName":"$name"}]""")) }, null)
            }
            assertError(BackupError.INVALID_PACKAGE_NAME) {
                BackupCodec.encodePlain(payload.copy(crossProfile = CrossProfileAllowlists(widgetProviders = listOf(name))))
            }
        }
    }

    @Test
    fun unknownVersionsFail() {
        assertError(BackupError.UNSUPPORTED_VERSION) {
            BackupCodec.decode(plainWith { it.with("schemaVersion", JsonPrimitive(2)) }, null)
        }
        val format = edit(BackupCodec.encodePlain(payload)) { file ->
            file.editObject("header") { it.with("format", JsonPrimitive(2)) }
        }
        assertError(BackupError.UNSUPPORTED_VERSION) { BackupCodec.decode(format, null) }
    }

    @Test
    fun unknownKeysAreIgnoredAndUnknownSettingsDropped() {
        val bytes = edit(plainWith { file ->
            file.with("future", JsonPrimitive("x")).editObject("settings") {
                it.with("future_setting", JsonPrimitive(1)).with(LocalStorageManager.PREF_AUTH_KEY, JsonPrimitive("k"))
            }
        }) { it.with("extra", JsonPrimitive(true)) }
        assertEquals(payload, BackupCodec.decode(bytes, null).payload)
    }

    @Test
    fun olderBackupWithLightGlassImportsWithoutIt() {
        val bytes = plainWith { file -> file.editObject("settings") { it.with("glass_light", JsonPrimitive(true)) } }
        assertEquals(payload, BackupCodec.decode(bytes, null).payload)
        val exported = payload.copy(settings = payload.settings + ("glass_light" to JsonPrimitive(true)))
        assertFalse(BackupCodec.encodePlain(exported).decodeToString().contains("glass_light"))
    }

    @Test
    fun invalidSettingValuesFail() {
        for ((key, value) in listOf(
            LocalStorageManager.PREF_AUTO_FREEZE_DELAY to JsonPrimitive(7),
            LocalStorageManager.PREF_AUTO_FREEZE_DELAY to JsonPrimitive("60"),
            LocalStorageManager.PREF_AUTO_FREEZE_SERVICE to JsonPrimitive("true"),
            LocalStorageManager.PREF_AUTO_FREEZE_SERVICE to JsonPrimitive(1),
            WorkSetting.VPN to JsonPrimitive("not a package"),
            WorkSetting.VPN to JsonPrimitive(true),
            WorkSetting.CALENDAR to JsonPrimitive("org.example.calendar,no"),
            WorkSetting.PERMISSION_AUTO_DENY to JsonPrimitive("true"),
        )) {
            assertError(BackupError.INVALID_SETTING) {
                BackupCodec.decode(plainWith { file -> file.editObject("settings") { it.with(key, value) } }, null)
            }
        }
    }

    @Test
    fun kdfParametersAreBounded() {
        for (kdf in listOf(
            fastKdf.copy(memoryKiB = KdfParameters.MEMORY_KIB_RANGE.last + 1),
            fastKdf.copy(memoryKiB = KdfParameters.MEMORY_KIB_RANGE.first - 1),
            fastKdf.copy(iterations = 0),
            fastKdf.copy(iterations = KdfParameters.ITERATIONS_RANGE.last + 1),
            fastKdf.copy(parallelism = KdfParameters.PARALLELISM_RANGE.last + 1),
            fastKdf.copy(id = "argon2i"),
        )) {
            assertError(BackupError.KDF_PARAMETERS) { BackupCodec.encodeEncrypted(payload, password, kdf) }
        }
        val bytes = edit(BackupCodec.encodeEncrypted(payload, password, fastKdf)) { file ->
            file.editObject("header") { header -> header.editObject("kdf") { it.with("memoryKiB", JsonPrimitive(4 * 1024 * 1024)) } }
        }
        assertError(BackupError.KDF_PARAMETERS) { BackupCodec.decode(bytes, password) }
    }
}
