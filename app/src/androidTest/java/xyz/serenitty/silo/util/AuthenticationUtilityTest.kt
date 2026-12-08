@file:Suppress("DEPRECATION")

package xyz.serenitty.silo.util

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.os.PersistableBundle
import androidx.test.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.ui.DummyActivity
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class AuthenticationUtilityTest {
    private val testContext = object : ContextWrapper(InstrumentationRegistry.getTargetContext()) {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            super.getSharedPreferences("enrollment_test_$name", Context.MODE_PRIVATE)
    }

    @Before
    fun setUp() {
        // Instrumentation runs as the target UID. Keep its keys separate from the app's real preferences.
        LocalStorageManager.initialize(testContext)
        testContext.getSharedPreferences("used_nonces", Context.MODE_PRIVATE).edit().clear().commit()
        AuthenticationUtility.clearProvisioningKey()
    }

    @After
    fun tearDown() {
        AuthenticationUtility.clearProvisioningKey()
        LocalStorageManager.initialize(InstrumentationRegistry.getTargetContext())
    }

    @Test
    fun checkIntentDoesNotImportAnInboundKey() {
        val key = AuthenticationUtility.createProvisioningKey()
        assertNotNull(key)
        val intent = Intent("test.ACTION")
        AuthenticationUtility.signIntent(intent)
        AuthenticationUtility.clearProvisioningKey()

        val adminExtras = PersistableBundle()
        adminExtras.putString(AuthenticationUtility.EXTRA_PROVISIONING_AUTH_KEY, key)
        intent.putExtra(DevicePolicyManager.EXTRA_PROVISIONING_ADMIN_EXTRAS_BUNDLE, adminExtras)
        intent.putExtra("auth_key", key)
        assertFalse(AuthenticationUtility.checkIntent(intent))
        assertFalse(AuthenticationUtility.hasProvisioningKey())
    }

    @Test(expected = IllegalStateException::class)
    fun signIntentDoesNotCreateAKey() {
        AuthenticationUtility.signIntent(Intent("test.ACTION"))
    }

    @Test
    fun installProvisioningKeyValidatesAndDoesNotReplaceExistingKey() {
        val key = AuthenticationUtility.createProvisioningKey()
        assertNotNull(key)
        key!!
        val peerIntent = Intent("test.ACTION")
        AuthenticationUtility.signIntent(peerIntent)
        AuthenticationUtility.clearProvisioningKey()

        assertFalse(AuthenticationUtility.installProvisioningKey(null))
        assertFalse(AuthenticationUtility.installProvisioningKey(key.substring(1)))
        assertFalse(AuthenticationUtility.installProvisioningKey("G" + key.substring(1)))
        assertFalse(AuthenticationUtility.hasProvisioningKey())
        assertTrue(AuthenticationUtility.installProvisioningKey(key))
        assertTrue(AuthenticationUtility.installProvisioningKey(key))
        val different = if (key[0] == 'A') 'B' else 'A'
        assertFalse(AuthenticationUtility.installProvisioningKey(different + key.substring(1)))
        assertTrue(AuthenticationUtility.checkIntent(peerIntent))
    }

    @Test
    fun signIntentBindsTheActionWithoutSendingTheKey() {
        assertNotNull(AuthenticationUtility.createProvisioningKey())
        val intent = Intent("test.ACTION")
        AuthenticationUtility.signIntent(intent)
        assertFalse(intent.hasExtra("auth_key"))
        assertFalse(intent.hasExtra(DevicePolicyManager.EXTRA_PROVISIONING_ADMIN_EXTRAS_BUNDLE))
        assertFalse(AuthenticationUtility.checkIntent(Intent(intent).setAction("test.OTHER_ACTION")))
        assertTrue(AuthenticationUtility.checkIntent(intent))
    }

    @Test
    fun checkIntentAcceptsEachSignedMessageOnce() {
        assertNotNull(AuthenticationUtility.createProvisioningKey())
        val intent = Intent("test.ACTION")
        AuthenticationUtility.signIntent(intent)
        val nonce = intent.getStringExtra("nonce")
        assertNotNull(nonce)
        assertFalse(AuthenticationUtility.checkIntent(Intent(intent).apply { removeExtra("nonce") }))
        val otherNonce = (if (nonce!![0] == 'A') 'B' else 'A') + nonce.substring(1)
        assertFalse(AuthenticationUtility.checkIntent(Intent(intent).putExtra("nonce", otherNonce)))

        assertTrue(AuthenticationUtility.checkIntent(Intent(intent)))
        assertFalse(AuthenticationUtility.checkIntent(intent))

        // Signing again issues a new nonce, so the same command can be sent twice on purpose.
        AuthenticationUtility.signIntent(intent)
        assertTrue(AuthenticationUtility.checkIntent(intent))
    }

    @Test
    fun concurrentChecksAcceptASignedMessageOnce() {
        assertNotNull(AuthenticationUtility.createProvisioningKey())
        val intent = Intent("test.ACTION")
        AuthenticationUtility.signIntent(intent)
        val start = CountDownLatch(1)
        val accepted = AtomicInteger()
        val checks = List(8) {
            val copy = Intent(intent)
            thread {
                start.await()
                if (AuthenticationUtility.checkIntent(copy)) accepted.incrementAndGet()
            }
        }
        start.countDown()
        checks.forEach { it.join(10_000) }
        assertEquals(1, accepted.get())
    }

    @Test
    fun aUsedNonceIsOnDiskBeforeTheMessageIsAcceptedAndSurvivesARestart() {
        assertNotNull(AuthenticationUtility.createProvisioningKey())
        val intent = Intent("test.ACTION")
        AuthenticationUtility.signIntent(intent)
        assertTrue(AuthenticationUtility.checkIntent(Intent(intent)))

        val saved = File(testContext.dataDir, "shared_prefs/enrollment_test_used_nonces.xml")
        assertTrue(saved.readText().contains(intent.getStringExtra("nonce")!!))
        // A new process starts with new storage objects that read the saved nonces.
        LocalStorageManager.initialize(testContext)
        assertFalse(AuthenticationUtility.checkIntent(intent))
    }

    @Test
    fun aClockSetBackAfterEvictionCannotReopenAnEvictedMessage() {
        val window = 30_000L
        val sent = 1_000_000L
        assertTrue(LocalStorageManager.getInstance().saveUsedNonce("replayed", sent, sent, window))
        // A later message evicts it.
        assertTrue(LocalStorageManager.getInstance().saveUsedNonce("later", sent + window, sent + window, window))

        // After a restart, the clock is set back so that the evicted message looks fresh again.
        LocalStorageManager.initialize(testContext)
        val storage = LocalStorageManager.getInstance()
        assertFalse(storage.saveUsedNonce("replayed", sent, sent + 1, window))
        assertFalse(storage.saveUsedNonce("older", sent - 1, sent + 1, window))
        assertTrue(storage.saveUsedNonce("newer", sent + 2, sent + 2, window))
    }

    @Test
    fun nonceStoreDropsOnlyExpiredEntriesAndKeepsFutureDatedOnes() {
        val storage = LocalStorageManager.getInstance()
        val now = 1_000_000L
        val window = 30_000L
        assertTrue(storage.saveUsedNonce("future", now + 60_000, now, window))
        assertTrue(storage.saveUsedNonce("expired", now - window, now, window))
        assertTrue(storage.saveUsedNonce("fresh", now - 1, now, window))
        // Each save drops the expired entries first.
        assertFalse(storage.saveUsedNonce("future", now, now, window))
        assertFalse(storage.saveUsedNonce("fresh", now, now, window))
        assertTrue(storage.saveUsedNonce("expired", now, now, window))
    }

    @Test
    fun workBindResultAuthenticatesTheProfileSerialAndRequestKey() {
        assertNotNull(AuthenticationUtility.createProvisioningKey())
        val request = Intent(DummyActivity.START_SERVICE)
            .putExtra(DummyActivity.EXTRA_WORK_BIND_KEY, "work_bind:request")
            .putExtra(DummyActivity.EXTRA_PARENT_PROFILE_SERIAL, 0L)
        AuthenticationUtility.signIntent(request)
        assertFalse(AuthenticationUtility.checkIntent(Intent(request)
            .putExtra(DummyActivity.EXTRA_WORK_BIND_KEY, "work_bind:other")))
        assertFalse(AuthenticationUtility.checkIntent(Intent(request)
            .putExtra(DummyActivity.EXTRA_PARENT_PROFILE_SERIAL, 11L)))
        assertTrue(AuthenticationUtility.checkIntent(request))

        val result = Intent(DummyActivity.START_SERVICE_RESULT)
            .putExtra(DummyActivity.EXTRA_WORK_BIND_KEY, "work_bind:request")
            .putExtra(DummyActivity.EXTRA_WORK_PROFILE_SERIAL, 10L)
        AuthenticationUtility.signIntent(result)
        assertFalse(AuthenticationUtility.checkIntent(Intent(result)
            .putExtra(DummyActivity.EXTRA_WORK_PROFILE_SERIAL, 11L)))
        assertFalse(AuthenticationUtility.checkIntent(Intent(result)
            .putExtra(DummyActivity.EXTRA_WORK_BIND_KEY, "work_bind:other")))
        assertTrue(AuthenticationUtility.checkIntent(result))
    }

    @Test
    fun shortcutCredentialBindsTheOperationAndSelectedPackages() {
        assertNotNull(AuthenticationUtility.createProvisioningKey())
        val shortcut = Intent(DummyActivity.PUBLIC_UNFREEZE_AND_LAUNCH)
            .putExtra(DummyActivity.EXTRA_PACKAGE_NAME, "example.primary")
            .putExtra(DummyActivity.EXTRA_LINKED_PACKAGES, "example.linked,example.second")
        assertFalse(AuthenticationUtility.checkShortcutCredential(shortcut))
        assertTrue(AuthenticationUtility.issueShortcutCredential(shortcut))
        assertTrue(AuthenticationUtility.checkShortcutCredential(Intent(shortcut)))
        assertFalse(AuthenticationUtility.checkShortcutCredential(Intent(shortcut)
            .setAction(DummyActivity.PUBLIC_FREEZE_ALL)))
        assertFalse(AuthenticationUtility.checkShortcutCredential(Intent(shortcut)
            .putExtra(DummyActivity.EXTRA_PACKAGE_NAME, "example.other")))
        assertFalse(AuthenticationUtility.checkShortcutCredential(Intent(shortcut)
            .putExtra(DummyActivity.EXTRA_LINKED_PACKAGES, "example.linked")))
        AuthenticationUtility.clearProvisioningKey()
        assertFalse(AuthenticationUtility.checkShortcutCredential(shortcut))
    }

    @Test
    fun freezeAllShortcutAndNotificationRelayUseSeparateCredentials() {
        assertNotNull(AuthenticationUtility.createProvisioningKey())
        val shortcut = Intent(DummyActivity.PUBLIC_FREEZE_ALL)
        assertTrue(AuthenticationUtility.issueShortcutCredential(shortcut))
        assertTrue(AuthenticationUtility.checkShortcutCredential(shortcut))
        assertFalse(AuthenticationUtility.checkIntent(shortcut))

        val relay = Intent(DummyActivity.PUBLIC_FREEZE_ALL)
        AuthenticationUtility.signIntent(relay)
        assertTrue(AuthenticationUtility.checkIntent(relay))
        assertFalse(AuthenticationUtility.checkShortcutCredential(relay))
    }

    @Test
    fun forwardedPolicyCommandsBindTheirArguments() {
        assertNotNull(AuthenticationUtility.createProvisioningKey())
        val launch = Intent(DummyActivity.UNFREEZE_AND_LAUNCH)
            .putExtra(DummyActivity.EXTRA_PACKAGE_NAME, "example.primary")
            .putExtra(DummyActivity.EXTRA_LINKED_PACKAGES, arrayOf("example.linked"))
            .putExtra(DummyActivity.EXTRA_SHOULD_FREEZE, true)
            .putExtra(DummyActivity.EXTRA_LINKED_PACKAGES_SHOULD_FREEZE, booleanArrayOf(true))
        AuthenticationUtility.signIntent(launch)
        assertFalse(AuthenticationUtility.checkIntent(Intent(launch)
            .putExtra(DummyActivity.EXTRA_SHOULD_FREEZE, false)))
        assertFalse(AuthenticationUtility.checkIntent(Intent(launch)
            .putExtra(DummyActivity.EXTRA_LINKED_PACKAGES_SHOULD_FREEZE, booleanArrayOf(false))))
        assertFalse(AuthenticationUtility.checkIntent(Intent(launch)
            .putExtra(DummyActivity.EXTRA_LINKED_PACKAGES, arrayOf("example.other"))))
        assertTrue(AuthenticationUtility.checkIntent(launch))

        val freeze = Intent(DummyActivity.FREEZE_ALL_IN_LIST)
            .putExtra(DummyActivity.EXTRA_FREEZE_LIST, arrayOf("example.primary", "example.linked"))
        AuthenticationUtility.signIntent(freeze)
        assertFalse(AuthenticationUtility.checkIntent(Intent(freeze)
            .putExtra(DummyActivity.EXTRA_FREEZE_LIST, arrayOf("example.primary"))))
        assertTrue(AuthenticationUtility.checkIntent(freeze))

        val link = Intent(DummyActivity.OPEN_LINK_IN_WORK)
            .putExtra(DummyActivity.EXTRA_SEALED_LINK, AuthenticationUtility.sealLink("https://example.com/a"))
        AuthenticationUtility.signIntent(link)
        assertFalse(AuthenticationUtility.checkIntent(Intent(link)
            .putExtra(DummyActivity.EXTRA_SEALED_LINK, AuthenticationUtility.sealLink("https://example.org/a"))))
        assertTrue(AuthenticationUtility.checkIntent(link))
    }

    @Test
    fun aSealedLinkOpensOnlyWithThePairsKeyAndHidesTheAddress() {
        assertNotNull(AuthenticationUtility.createProvisioningKey())
        val url = "https://example.com/callback?token=s3cret"
        val sealed = AuthenticationUtility.sealLink(url)
        assertFalse(sealed.contains("s3cret"))
        assertNotEquals(sealed, AuthenticationUtility.sealLink(url))
        assertEquals(url, AuthenticationUtility.openLink(sealed))

        // One changed byte, garbage, or another pair's key: nothing opens.
        val bytes = android.util.Base64.decode(sealed, android.util.Base64.NO_WRAP)
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 1).toByte()
        assertNull(AuthenticationUtility.openLink(android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)))
        assertNull(AuthenticationUtility.openLink("not base64 !"))
        assertNull(AuthenticationUtility.openLink(""))
        AuthenticationUtility.clearProvisioningKey()
        assertNull(AuthenticationUtility.openLink(sealed))
        assertNotNull(AuthenticationUtility.createProvisioningKey())
        assertNull(AuthenticationUtility.openLink(sealed))
    }

    @Test
    fun pickerRequestBindsItsActionKeyAndBoolean() {
        assertNotNull(AuthenticationUtility.createProvisioningKey())
        val request = Intent(SettingsManager.SET_CROSS_PROFILE_PICKING)
            .putExtra(SettingsManager.EXTRA_PREFERENCE_NAME, LocalStorageManager.PREF_CROSS_PROFILE_PICKING)
            .putExtra(SettingsManager.EXTRA_PREFERENCE_BOOLEAN, true)
        assertFalse(AuthenticationUtility.checkIntent(request))
        AuthenticationUtility.signIntent(request)
        assertFalse(AuthenticationUtility.checkIntent(Intent(request)
            .putExtra(SettingsManager.EXTRA_PREFERENCE_BOOLEAN, false)))
        assertFalse(AuthenticationUtility.checkIntent(Intent(request)
            .putExtra(SettingsManager.EXTRA_PREFERENCE_BOOLEAN, "true")))
        assertFalse(AuthenticationUtility.checkIntent(Intent(request)
            .putExtra(SettingsManager.EXTRA_PREFERENCE_NAME, LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER)))
        assertFalse(AuthenticationUtility.checkIntent(Intent(request)
            .setAction(DummyActivity.SYNCHRONIZE_PREFERENCE)))
        assertTrue(AuthenticationUtility.checkIntent(request))
        request.putExtra(SettingsManager.EXTRA_PREFERENCE_BOOLEAN, false)
        AuthenticationUtility.signIntent(request)
        assertTrue(AuthenticationUtility.checkIntent(request))
    }

    @Test
    fun synchronizedPreferencesAllowOnlyExistingKeysAndValues() {
        assertNotNull(AuthenticationUtility.createProvisioningKey())
        val bool = Intent(DummyActivity.SYNCHRONIZE_PREFERENCE)
            .putExtra(SettingsManager.EXTRA_PREFERENCE_BOOLEAN, true)
            .putExtra(SettingsManager.EXTRA_PREFERENCE_REVISION, 1L)
        for (key in arrayOf(LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER,
            LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING, LocalStorageManager.PREF_DONT_FREEZE_FOREGROUND)) {
            bool.putExtra(SettingsManager.EXTRA_PREFERENCE_NAME, key)
            AuthenticationUtility.signIntent(bool)
            assertTrue(AuthenticationUtility.checkIntent(bool))
        }
        AuthenticationUtility.signIntent(bool)
        assertFalse(AuthenticationUtility.checkIntent(Intent(bool)
            .putExtra(SettingsManager.EXTRA_PREFERENCE_NAME, LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING)))
        assertFalse(AuthenticationUtility.checkIntent(Intent(bool)
            .putExtra(SettingsManager.EXTRA_PREFERENCE_BOOLEAN, false)))
        for (key in arrayOf(LocalStorageManager.PREF_AUTH_KEY,
            LocalStorageManager.PREF_HAS_SETUP, LocalStorageManager.PREF_CROSS_PROFILE_PICKING)) {
            assertNull(SettingsManager.getPreferenceRequestValue(Intent(bool)
                .putExtra(SettingsManager.EXTRA_PREFERENCE_NAME, key)))
        }
        val delay = Intent(DummyActivity.SYNCHRONIZE_PREFERENCE)
            .putExtra(SettingsManager.EXTRA_PREFERENCE_NAME, LocalStorageManager.PREF_AUTO_FREEZE_DELAY)
            .putExtra(SettingsManager.EXTRA_PREFERENCE_REVISION, 1L)
        assertNull(SettingsManager.getPreferenceRequestValue(delay))
        for (seconds in intArrayOf(0, 60, 120, 300)) {
            delay.putExtra(SettingsManager.EXTRA_PREFERENCE_INT, seconds)
            AuthenticationUtility.signIntent(delay)
            assertTrue(AuthenticationUtility.checkIntent(delay))
        }
        AuthenticationUtility.signIntent(delay)
        assertFalse(AuthenticationUtility.checkIntent(Intent(delay)
            .putExtra(SettingsManager.EXTRA_PREFERENCE_INT, 60)))
        assertNull(SettingsManager.getPreferenceRequestValue(Intent(delay)
            .putExtra(SettingsManager.EXTRA_PREFERENCE_INT, Int.MIN_VALUE)))
        assertNull(SettingsManager.getPreferenceRequestValue(Intent(delay)
            .putExtra(SettingsManager.EXTRA_PREFERENCE_BOOLEAN, false)))
    }

    @Test
    fun isFreshRejectsMissingExpiredAndFutureTimestamps() {
        val now = 100_000L
        assertTrue(AuthenticationUtility.isFresh(now, now))
        assertTrue(AuthenticationUtility.isFresh(now - 29_999, now))
        assertFalse(AuthenticationUtility.isFresh(now - 30_000, now))
        assertFalse(AuthenticationUtility.isFresh(0, now))
        assertFalse(AuthenticationUtility.isFresh(Long.MIN_VALUE, now))
        assertFalse(AuthenticationUtility.isFresh(now + 1, now))
        assertFalse(AuthenticationUtility.isFresh(Long.MAX_VALUE, now))
    }
}
