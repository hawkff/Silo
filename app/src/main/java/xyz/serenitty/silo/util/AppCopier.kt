package xyz.serenitty.silo.util

import android.R.attr
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import com.android.apksig.ApkSigner
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.security.auth.x500.X500Principal

/**
 * Makes separate apps from an installed one: the same code under another package name, signed with a key of this
 * profile's Silo. The key never leaves the phone, so only this Silo can update its copies.
 */
object AppCopier {
    private val COPY = Regex("(.+)\\.silo(\\d+)")
    private val DEX = Regex("classes\\d*\\.dex")
    private const val FLAGS = PackageManager.GET_PROVIDERS or PackageManager.GET_PERMISSIONS or
        PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_UNINSTALLED_PACKAGES
    private const val KEYSTORE = "AndroidKeyStore"
    private const val KEY = "app_copies"

    /** The package a copy was made from, or null for any other app. */
    fun originalOf(packageName: String): String? = COPY.matchEntire(packageName)?.groupValues?.get(1)

    /** A name no app on the phone has, or null after too many copies. Profiles share package names, and the other profile's Silo has another key. */
    fun nextName(packages: PackageManager, original: String): String? =
        (2 until 2 + DexConstants.MAX_COPIES).map { "$original.silo$it" }.firstOrNull {
            try {
                packages.getPackageInfo(it, PackageManager.MATCH_UNINSTALLED_PACKAGES)
                false
            } catch (e: PackageManager.NameNotFoundException) {
                true
            }
        }

    /**
     * Turns each APK of [original], which is installed in this profile, into one of [copy] and hands it to [write]. The
     * file is gone afterwards. False once [write] returns false; throws if the app can't be copied.
     */
    fun copy(context: Context, original: String, copy: String, write: (File) -> Boolean): Boolean {
        val packages = context.packageManager
        val info = packages.getPackageInfo(original, FLAGS)
        val app = info.applicationInfo!!
        val apks = (listOf(app.sourceDir) + app.splitSourceDirs.orEmpty()).map(::File)
        val number = copy.substringAfterLast(".silo")
        val authorities = info.providers.orEmpty().associate { it.name to it.authority.orEmpty() }
        val permissions = info.permissions.orEmpty().mapTo(HashSet()) { it.name }
        val constants = DexConstants(authorities.values.flatMap { it.split(';') }.filter { it.isNotEmpty() }.toSet() + permissions,
            number.toInt())
        for (apk in apks) ZipFile(apk).use { zip ->
            for (entry in zip.entries()) if (DEX.matches(entry.name)) constants.scan(zip.getInputStream(entry).use { it.readBytes() })
        }
        constants.choose(try {
            val current = packages.getPackageInfo(copy, FLAGS)
            current.providers.orEmpty().flatMap { it.authority.orEmpty().split(';') }.toSet() + current.permissions.orEmpty().map { it.name }
        } catch (e: PackageManager.NameNotFoundException) {
            emptySet() // A new copy.
        })
        val names = CopyNames(original, copy, "${packages.getApplicationLabel(app)} $number", authorities, permissions,
            constants.replacements)
        // One of its own, since a canceled copy can still be at work. Android clears the cache if Silo is killed first.
        val dir = File(context.cacheDir, "copy-${UUID.randomUUID()}")
        check(dir.mkdirs())
        try {
            return apks.all { apk ->
                val renamed = File(dir, "renamed.apk")
                val signed = File(dir, "signed.apk")
                rename(apk, renamed, names, constants)
                sign(renamed, signed)
                renamed.delete()
                write(signed)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun rename(source: File, target: File, names: CopyNames, constants: DexConstants) = ZipFile(source).use { zip ->
        ZipOutputStream(target.outputStream().buffered()).use { output ->
            output.setLevel(Deflater.BEST_SPEED)
            for (entry in zip.entries()) {
                fun bytes() = zip.getInputStream(entry).use { it.readBytes() }
                val changed = when {
                    entry.name == "AndroidManifest.xml" -> names.manifest(bytes())
                    entry.name == "resources.arsc" -> names.resources(bytes())
                    DEX.matches(entry.name) && constants.replacements.isNotEmpty() -> bytes().also(constants::rewrite)
                    else -> null
                }
                output.putNextEntry(ZipEntry(entry.name).apply {
                    // Android maps files that are stored uncompressed, so they stay that way.
                    if (entry.method == ZipEntry.STORED) {
                        method = ZipEntry.STORED
                        size = changed?.size?.toLong() ?: entry.size
                        crc = changed?.let { CRC32().apply { update(it) }.value } ?: entry.crc
                    }
                })
                if (changed != null) output.write(changed) else zip.getInputStream(entry).use { it.copyTo(output, 65536) }
            }
        }
    }

    /** Whether this Silo signed [packageName], as [sign] does. */
    @RequiresApi(Build.VERSION_CODES.P)
    internal fun signed(context: Context, packageName: String): Boolean {
        val certificate = KeyStore.getInstance(KEYSTORE).apply { load(null) }.getCertificate(KEY) ?: return false
        return context.packageManager.hasSigningCertificate(packageName, certificate.encoded, PackageManager.CERT_INPUT_RAW_X509)
    }

    internal fun sign(source: File, target: File) {
        val (key, certificate) = signingKey()
        // Signature scheme 2 covers every Android version that Silo runs on.
        ApkSigner.Builder(listOf(ApkSigner.SignerConfig.Builder("silo", key, listOf(certificate)).build()))
            .setInputApk(source).setOutputApk(target).setMinSdkVersion(24)
            .setV1SigningEnabled(false).setV2SigningEnabled(true).setV3SigningEnabled(true)
            .build().sign()
    }

    @Synchronized
    private fun signingKey(): Pair<PrivateKey, X509Certificate> {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        if (!store.containsAlias(KEY)) {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE).apply {
                initialize(KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_SIGN)
                    .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512)
                    .setCertificateSubject(X500Principal("CN=Silo app copy"))
                    .build())
            }.generateKeyPair()
        }
        return store.getKey(KEY, null) as PrivateKey to store.getCertificate(KEY) as X509Certificate
    }
}

/** The names to change in [original]'s APKs so that [copy] can be installed next to it. */
internal class CopyNames(
    private val original: String,
    private val copy: String,
    private val label: String,
    /** Provider class names to their authorities, which the manifest may only refer to. */
    private val authorities: Map<String, String>,
    /** The permissions the app declares. Two apps can't declare the same one. */
    private val permissions: Set<String>,
    /** New names for those of both kinds that the code holds as constants. */
    private val constants: Map<String, String>,
) {
    // Names that start with the package name follow it, since apps build them from their package name.
    private fun follow(name: String): String? =
        if (name == original || name.startsWith("$original.")) copy + name.removePrefix(original) else null

    private fun unique(name: String) = follow(name) ?: (name + copy.substring(copy.lastIndexOf('.')))

    private fun permission(name: String) = if (name in permissions) constants[name] ?: unique(name) else null

    // Code can hold the authority as a constant or build it from the package name, so the provider answers to both.
    private fun authority(name: String) = listOfNotNull(unique(name), constants[name]).joinToString(";")

    // Classes keep their names, so names relative to the package have to be spelled out.
    private fun className(name: String) = when {
        name.startsWith(".") -> original + name
        '.' !in name -> "$original.$name"
        else -> name
    }

    fun manifest(bytes: ByteArray): ByteArray {
        val xml = BinaryXml(bytes)
        fun change(element: BinaryXml.Element, id: Int, new: (String) -> String?) {
            val attribute = xml.find(element, id) ?: return
            val value = xml.text(attribute)?.let(new) ?: return
            xml.setText(attribute, value)
        }
        val launchers = xml.elements
            .filter { it.name == "category" && xml.text(xml.find(it, attr.name)) == Intent.CATEGORY_LAUNCHER }
            .mapNotNull { it.parent?.parent }.toSet()
        for (element in xml.elements) {
            for (id in CLASS_ATTRIBUTES) change(element, id, ::className)
            for (id in PERMISSION_ATTRIBUTES) change(element, id, ::permission)
            for (id in FOLLOWING_ATTRIBUTES) change(element, id, ::follow)
            when (element.name) {
                "manifest" -> {
                    xml.find(element, "package")?.let { xml.setText(it, copy) }
                    // Only apps with the same signature can share a user ID.
                    element.attributes.removeAll(listOfNotNull(xml.find(element, attr.sharedUserId), xml.find(element, attr.sharedUserLabel)))
                }
                "permission", "uses-permission", "uses-permission-sdk-23" ->
                    change(element, attr.name, ::permission)
                // Google's push service addresses the app through it.
                "category" -> change(element, attr.name) { if (it == original) copy else null }
                "application", "activity", "activity-alias", "service", "receiver", "provider", "instrumentation" -> {
                    change(element, attr.name, ::className)
                    val name = xml.text(xml.find(element, attr.name))
                    xml.find(element, attr.authorities)?.takeIf { element.name == "provider" && name != null }?.let { attribute ->
                        val old = authorities[name]?.ifEmpty { null } ?: xml.text(attribute) ?: return@let
                        xml.setText(attribute, old.split(';').joinToString(";", transform = ::authority))
                    }
                    if (element.name == "application" || element in launchers) {
                        xml.find(element, attr.label)?.let { xml.setText(it, label) }
                    }
                }
            }
        }
        return xml.toByteArray()
    }

    /** The package name in the resource table, which apps use to look up resources by name. */
    fun resources(bytes: ByteArray): ByteArray {
        val file = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        BinaryXml.forEachChunk(file, file.getShort(2).toInt()) { type, chunk ->
            if (type != TYPE_PACKAGE) return@forEachChunk
            val name = String(CharArray(NAME_CHARS) { chunk.getChar(NAME_AT + it * 2) }).substringBefore('\u0000')
            if (name != original || copy.length >= NAME_CHARS) return@forEachChunk
            for (i in 0 until NAME_CHARS) chunk.putChar(NAME_AT + i * 2, copy.getOrElse(i) { '\u0000' })
        }
        return bytes
    }

    private companion object {
        const val TYPE_PACKAGE = 0x0200
        const val NAME_AT = 12
        const val NAME_CHARS = 128
        val CLASS_ATTRIBUTES = intArrayOf(attr.targetActivity, attr.parentActivityName, attr.backupAgent,
            attr.manageSpaceActivity, attr.appComponentFactory, attr.zygotePreloadName)
        val PERMISSION_ATTRIBUTES = intArrayOf(attr.permission, attr.readPermission, attr.writePermission)
        val FOLLOWING_ATTRIBUTES = intArrayOf(attr.process, attr.taskAffinity, attr.targetPackage)
    }
}
