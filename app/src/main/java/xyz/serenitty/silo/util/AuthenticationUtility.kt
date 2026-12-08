package xyz.serenitty.silo.util

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.os.Parcelable
import android.os.PersistableBundle
import android.util.Base64
import xyz.serenitty.silo.BuildConfig
import xyz.serenitty.silo.ui.DummyActivity
import xyz.serenitty.silo.ui.DummyActivity.Companion.EXTRA_FREEZE_LIST
import xyz.serenitty.silo.ui.DummyActivity.Companion.EXTRA_LINKED_PACKAGES
import xyz.serenitty.silo.ui.DummyActivity.Companion.EXTRA_LINKED_PACKAGES_SHOULD_FREEZE
import xyz.serenitty.silo.ui.DummyActivity.Companion.EXTRA_PACKAGE_NAME
import xyz.serenitty.silo.ui.DummyActivity.Companion.EXTRA_SHOULD_FREEZE
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// Cross-profile activity forwarding does not authenticate the originating app. The shared
// key is seeded through managed provisioning, not through the forwarded activity intents.
// Launch, freeze-list, link, service binding and preference commands also bind their payloads.
// Every signed message carries a single-use nonce. A used nonce is saved on disk for the freshness
// window before the message is accepted, so a process restart cannot reopen it.
object AuthenticationUtility {
    const val EXTRA_PROVISIONING_AUTH_KEY = BuildConfig.APPLICATION_ID + ".extra.PROVISIONING_AUTH_KEY"

    private const val HMAC = "HmacSHA256"
    private const val EXTRA_SHORTCUT_CREDENTIAL = BuildConfig.APPLICATION_ID + ".extra.SHORTCUT_CREDENTIAL"
    private val SHORTCUT_DOMAIN = "silo-launcher-shortcut-v1\u0000".toByteArray()
    private const val FRESHNESS_MILLIS = 30_000L
    private const val EXTRA_NONCE = "nonce"
    private val nonceLock = Any()
    private val AUTH_HEX = Regex("[0-9A-F]{64}")
    private const val HEX_DIGITS = "0123456789ABCDEF"
    private const val LINK_CIPHER = "AES/GCM/NoPadding"
    private const val LINK_IV_BYTES = 12
    private val LINK_DOMAIN = "silo-cross-profile-link-v1".toByteArray()

    @JvmStatic
    fun createProvisioningKey(): String? {
        val key = randomHex()
        return if (LocalStorageManager.getInstance().saveProvisioningKey(key)) key else null
    }

    private fun randomHex(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return bytesToHex(bytes)
    }

    // Call only from a permission-protected work-profile provisioning callback.
    @JvmStatic
    fun acceptWorkProfileProvisioningKey(context: Context, intent: Intent): Boolean {
        if (!Utility.isWorkProfileOwner(context)) return false

        val extra = DevicePolicyManager.EXTRA_PROVISIONING_ADMIN_EXTRAS_BUNDLE
        if (!intent.hasExtra(extra)) return hasProvisioningKey()
        @Suppress("DEPRECATION")
        val extras = intent.getParcelableExtra<Parcelable>(extra)
        return extras is PersistableBundle && installProvisioningKey(extras.getString(EXTRA_PROVISIONING_AUTH_KEY))
    }

    @Synchronized
    internal fun installProvisioningKey(key: String?): Boolean {
        if (key == null || !isValidHex(key)) return false
        val storedKey = provisioningKey
        return if (storedKey == null) LocalStorageManager.getInstance().saveProvisioningKey(key) else storedKey == key
    }

    @JvmStatic
    fun hasProvisioningKey(): Boolean = isValidHex(provisioningKey)

    private val provisioningKey: String?
        get() = LocalStorageManager.getInstance().getString(LocalStorageManager.PREF_AUTH_KEY)

    @JvmStatic
    fun clearProvisioningKey() {
        LocalStorageManager.getInstance().remove(LocalStorageManager.PREF_AUTH_KEY)
    }

    @JvmStatic
    fun signIntent(intent: Intent) {
        val key = provisioningKey
        val action = intent.action
        check(key != null && isValidHex(key) && action != null) { "Cannot sign without a provisioning key and action" }

        val timestamp = System.currentTimeMillis()
        val nonce = randomHex()
        val signature = requireNotNull(intentMac(key, intent, timestamp, nonce)) { "Invalid intent payload" }
        intent.putExtra("timestamp", timestamp)
        intent.putExtra(EXTRA_NONCE, nonce)
        intent.putExtra("signature", bytesToHex(signature))
    }

    @JvmStatic
    fun checkIntent(intent: Intent): Boolean {
        val key = provisioningKey
        if (key == null || !isValidHex(key) || intent.action == null) return false

        val now = System.currentTimeMillis()
        val timestamp = intent.getLongExtra("timestamp", 0)
        if (!isFresh(timestamp, now)) return false

        val signature = intent.getStringExtra("signature")
        val nonce = intent.getStringExtra(EXTRA_NONCE)
        if (signature == null || !isValidHex(signature) || nonce == null || !isValidHex(nonce)) return false
        val expected = intentMac(key, intent, timestamp, nonce)
        // Consume the nonce only for an authentic message, so forgeries cannot burn real ones.
        return expected != null && MessageDigest.isEqual(expected, hexToBytes(signature))
                && consumeNonce(nonce, timestamp)
    }

    internal fun isFresh(timestamp: Long, now: Long): Boolean =
        timestamp > 0 && timestamp <= now && now - timestamp < FRESHNESS_MILLIS

    private fun consumeNonce(nonce: String, timestamp: Long): Boolean = synchronized(nonceLock) {
        // Read the clock under the lock, so a message cannot expire between this check and the save.
        val now = System.currentTimeMillis()
        isFresh(timestamp, now)
            && LocalStorageManager.getInstance().saveUsedNonce(nonce, timestamp, now, FRESHNESS_MILLIS)
    }

    @JvmStatic
    fun issueShortcutCredential(intent: Intent): Boolean {
        val key = provisioningKey
        if (key == null || !isValidHex(key) || !isShortcutCommand(intent)) return false
        intent.putExtra(EXTRA_SHORTCUT_CREDENTIAL, bytesToHex(shortcutMac(key, intent)))
        return true
    }

    @JvmStatic
    fun checkShortcutCredential(intent: Intent): Boolean {
        val key = provisioningKey
        val credential = intent.getStringExtra(EXTRA_SHORTCUT_CREDENTIAL)
        return key != null && isValidHex(key) && credential != null && isValidHex(credential)
                && isShortcutCommand(intent)
                && MessageDigest.isEqual(shortcutMac(key, intent), hexToBytes(credential))
    }

    private fun isShortcutCommand(intent: Intent): Boolean {
        if (DummyActivity.PUBLIC_FREEZE_ALL == intent.action) return true
        if (DummyActivity.PUBLIC_UNFREEZE_AND_LAUNCH != intent.action) return false
        return !intent.getStringExtra(EXTRA_PACKAGE_NAME).isNullOrEmpty()
    }

    private fun shortcutMac(key: String, intent: Intent): ByteArray {
        val mac = newMac(key)
        mac.update(SHORTCUT_DOMAIN)
        updateString(mac, intent.action)
        if (DummyActivity.PUBLIC_UNFREEZE_AND_LAUNCH == intent.action) {
            updateString(mac, intent.getStringExtra(EXTRA_PACKAGE_NAME))
            updateString(mac, intent.getStringExtra(EXTRA_LINKED_PACKAGES))
        }
        // Freeze-all has no caller-provided list; the parent reads the current private list.
        return mac.doFinal()
    }

    private fun intentMac(key: String, intent: Intent, timestamp: Long, nonce: String): ByteArray? {
        val mac = newMac(key)
        mac.update(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(timestamp).array())
        updateString(mac, nonce)
        val action = intent.action!!
        mac.update(action.toByteArray())
        when (action) {
            DummyActivity.UNFREEZE_AND_LAUNCH -> {
                updateString(mac, intent.getStringExtra(EXTRA_PACKAGE_NAME))
                mac.update(intent.getBooleanExtra(EXTRA_SHOULD_FREEZE, false).toByte())
                updateStrings(mac, intent.getStringArrayExtra(EXTRA_LINKED_PACKAGES))
                val freeze = intent.getBooleanArrayExtra(EXTRA_LINKED_PACKAGES_SHOULD_FREEZE)
                updateInt(mac, freeze?.size ?: -1)
                freeze?.forEach { mac.update(it.toByte()) }
            }
            DummyActivity.FREEZE_ALL_IN_LIST -> updateStrings(mac, intent.getStringArrayExtra(EXTRA_FREEZE_LIST))
            DummyActivity.OPEN_LINK_IN_WORK, DummyActivity.OPEN_LINK_IN_PERSONAL ->
                updateString(mac, intent.getStringExtra(DummyActivity.EXTRA_SEALED_LINK))
            DummyActivity.START_SERVICE, DummyActivity.START_SERVICE_RESULT -> {
                val bindKey = intent.getStringExtra(DummyActivity.EXTRA_WORK_BIND_KEY)
                if (bindKey.isNullOrEmpty()) return null
                updateString(mac, bindKey)
                // The request names the parent profile; the reply names the work profile.
                val serial = intent.getLongExtra(if (DummyActivity.START_SERVICE == action) {
                    DummyActivity.EXTRA_PARENT_PROFILE_SERIAL
                } else {
                    DummyActivity.EXTRA_WORK_PROFILE_SERIAL
                }, -1)
                if (serial < 0) return null
                mac.update(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(serial).array())
            }
            DummyActivity.SYNCHRONIZE_PREFERENCE, SettingsManager.SET_CROSS_PROFILE_PICKING -> {
                val value = SettingsManager.getPreferenceRequestValue(intent) ?: return null
                updateString(mac, intent.getStringExtra(SettingsManager.EXTRA_PREFERENCE_NAME))
                if (value is Boolean) mac.update(value.toByte()) else updateInt(mac, value as Int)
                if (DummyActivity.SYNCHRONIZE_PREFERENCE == action) {
                    val revision = intent.getLongExtra(SettingsManager.EXTRA_PREFERENCE_REVISION, 0)
                    if (revision <= 0) return null
                    mac.update(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(revision).array())
                }
            }
        }
        return mac.doFinal()
    }

    /**
     * Encrypts a web address for the other profile's Silo. Android's forwarder can hand a cross-profile request to
     * another app that declares the same action; that app gets only this opaque value.
     */
    @JvmStatic
    fun sealLink(url: String): String {
        val key = provisioningKey
        check(key != null && isValidHex(key)) { "Cannot seal without a provisioning key" }
        val iv = ByteArray(LINK_IV_BYTES).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance(LINK_CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, linkKey(key), GCMParameterSpec(128, iv))
        return Base64.encodeToString(iv + cipher.doFinal(url.toByteArray()), Base64.NO_WRAP)
    }

    /** The address [sealLink] sealed with this profile pair's key, or null. */
    @JvmStatic
    fun openLink(sealed: String?): String? {
        val key = provisioningKey
        if (sealed == null || key == null || !isValidHex(key)) return null
        return try {
            val bytes = Base64.decode(sealed, Base64.NO_WRAP)
            if (bytes.size <= LINK_IV_BYTES) return null
            val cipher = Cipher.getInstance(LINK_CIPHER)
            cipher.init(Cipher.DECRYPT_MODE, linkKey(key), GCMParameterSpec(128, bytes, 0, LINK_IV_BYTES))
            String(cipher.doFinal(bytes, LINK_IV_BYTES, bytes.size - LINK_IV_BYTES))
        } catch (e: GeneralSecurityException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    // A key of its own for links, derived from the shared key.
    private fun linkKey(key: String) = SecretKeySpec(newMac(key).doFinal(LINK_DOMAIN), "AES")

    private fun Boolean.toByte(): Byte = if (this) 1 else 0

    private fun updateStrings(mac: Mac, values: Array<out String?>?) {
        updateInt(mac, values?.size ?: -1)
        values?.forEach { updateString(mac, it) }
    }

    private fun updateString(mac: Mac, value: String?) {
        val bytes = value?.toByteArray()
        updateInt(mac, bytes?.size ?: -1)
        if (bytes != null) mac.update(bytes)
    }

    private fun updateInt(mac: Mac, value: Int) {
        mac.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(value).array())
    }

    private fun newMac(key: String): Mac = try {
        Mac.getInstance(HMAC).apply { init(SecretKeySpec(hexToBytes(key), HMAC)) }
    } catch (e: GeneralSecurityException) {
        throw IllegalStateException("Cannot compute intent MAC", e)
    }

    private fun isValidHex(value: String?): Boolean = value != null && AUTH_HEX.matches(value)

    private fun bytesToHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            append(HEX_DIGITS[value ushr 4])
            append(HEX_DIGITS[value and 0x0F])
        }
    }

    private fun hexToBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { i ->
        ((Character.digit(hex[i * 2], 16) shl 4) or Character.digit(hex[i * 2 + 1], 16)).toByte()
    }
}
