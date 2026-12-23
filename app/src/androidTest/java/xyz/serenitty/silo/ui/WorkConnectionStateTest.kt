package xyz.serenitty.silo.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.os.UserManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.os.BundleCompat
import androidx.test.runner.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.ShelterApplication
import xyz.serenitty.silo.services.IAppInstallCallback
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.services.IStartActivityProxy
import xyz.serenitty.silo.services.KillerService
import xyz.serenitty.silo.ui.WorkConnectionState.RetainedWorkConnection
import xyz.serenitty.silo.util.LocalStorageManager
import xyz.serenitty.silo.util.UriForwardProxy
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class WorkConnectionStateTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val storage = LocalStorageManager.getInstance()

    @After
    fun tearDown() {
        val activity = compose.activity
        activity.stopService(Intent(activity, KillerService::class.java))
        compose.runOnUiThread { (activity.application as ShelterApplication).unbindShelterService() }
        storage.remove(LocalStorageManager.PREF_WORK_PROFILE_SERIAL)
    }

    private fun <T> onMain(block: () -> T): T {
        var result: T? = null
        compose.runOnUiThread { result = block() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    // Binds the real personal service, which then tries the retained work candidate.
    private fun connect(candidate: IShelterService): WorkConnectionState = onMain {
        WorkConnectionState(compose.activity, null, RetainedWorkConnection(candidate, false), {}, {})
            .also { it.bind() }
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (!onMain(condition)) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out" }
            Thread.sleep(50)
        }
    }

    @Test
    fun aCandidateThatNeverConfirmsIsDroppedWithoutShutdownAndRetryDoesNotReuseIt() {
        val proxies = AtomicInteger()
        val stops = AtomicInteger()
        val withholding = object : FakeShelterService() {
            override fun setStartActivityProxy(proxy: IStartActivityProxy?) {
                proxies.incrementAndGet()
            }

            override fun stopShelterService(kill: Boolean) {
                stops.incrementAndGet()
            }
        }
        val state = connect(withholding)
        waitFor { proxies.get() == 1 && !state.isWorkServiceConnecting }
        onMain {
            assertNull(state.workService)
            assertNull(state.retain().candidate)
            state.retryWorkService()
        }
        Thread.sleep(500)
        assertEquals(1, proxies.get())
        assertEquals(0, stops.get())
    }

    @Test
    fun aCandidateThatConfirmsFromThePairedProfileLaterIsAdopted() {
        // Pair with this profile, so this process's UID is the paired Silo.
        val users = compose.activity.getSystemService(UserManager::class.java)
        storage.setLong(LocalStorageManager.PREF_WORK_PROFILE_SERIAL, users.getSerialNumberForUser(Process.myUserHandle()))
        val confirming = object : FakeShelterService() {
            override fun setStartActivityProxy(proxy: IStartActivityProxy?) {
                // Answers later, as a one-way call lets the service do.
                thread {
                    Thread.sleep(500)
                    proxy!!.confirmEndpoint()
                }
            }
        }
        val state = connect(confirming)
        waitFor { state.workService === confirming }
    }

    // Pairs with this profile, so this process's UID can confirm, and records what the candidate receives.
    private inner class HeldCandidate : FakeShelterService() {
        val proxy = AtomicReference<IStartActivityProxy?>()
        val stops = AtomicInteger()

        override fun setStartActivityProxy(proxy: IStartActivityProxy?) {
            this.proxy.set(proxy)
        }

        override fun stopShelterService(kill: Boolean) {
            stops.incrementAndGet()
        }
    }

    private fun pairWithThisProfile() {
        val users = compose.activity.getSystemService(UserManager::class.java)
        storage.setLong(LocalStorageManager.PREF_WORK_PROFILE_SERIAL, users.getSerialNumberForUser(Process.myUserHandle()))
    }

    // Adopts a candidate that confirms at once from this profile.
    private fun adopted(): Pair<WorkConnectionState, IShelterService> {
        pairWithThisProfile()
        val confirming = object : FakeShelterService() {
            override fun setStartActivityProxy(proxy: IStartActivityProxy?) {
                proxy!!.confirmEndpoint()
            }
        }
        val state = connect(confirming)
        waitFor { state.workService === confirming }
        return state to confirming
    }

    @Test
    fun aWorkServiceThatDiesInFrontIsLookedForAgainAtOnce() {
        val (state, service) = adopted()
        onMain {
            state.onPostResume()
            state.onWorkServiceDied(service)
            assertNull(state.workService)
            assertTrue(state.isWorkServiceConnecting)
            state.onPause()
        }
    }

    @Test
    fun aWorkServiceThatDiesInTheBackgroundIsLookedForOnResumeAndAcrossRecreation() {
        val (state, service) = adopted()
        onMain {
            state.onWorkServiceDied(service)
            assertNull(state.workService)
            assertFalse(state.isWorkServiceConnecting)
            // A recreated activity starts the discovery that this one still owes.
            assertTrue(RetainedWorkConnection.shouldStartOnLaunch(state.retain(), false))
            state.onPostResume()
            assertTrue(state.isWorkServiceConnecting)
            state.onPause()
        }
    }

    @Test
    fun aWorkServiceThatDiesBeforeItIsWatchedIsTreatedAsDead() {
        pairWithThisProfile()
        val confirmed = AtomicInteger()
        val dying = object : FakeShelterService() {
            override fun setStartActivityProxy(proxy: IStartActivityProxy?) {
                proxy!!.confirmEndpoint()
                confirmed.incrementAndGet()
            }

            // Dies between the liveness check and linkToDeath.
            override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) = throw DeadObjectException()
        }
        val state = connect(dying)
        waitFor { confirmed.get() == 1 && !state.isWorkServiceConnecting }
        onMain {
            assertNull(state.workService)
            // Discovery is owed, as for any other death.
            assertTrue(RetainedWorkConnection.shouldStartOnLaunch(state.retain(), false))
        }
    }

    @Test
    fun anApkCallThatFailsWithTheServiceIsReportedAndNotSentAgain() {
        pairWithThisProfile()
        val calls = AtomicInteger()
        val sent = AtomicReference<UriForwardProxy>()
        val dying = object : FakeShelterService() {
            override fun setStartActivityProxy(proxy: IStartActivityProxy?) {
                proxy!!.confirmEndpoint()
            }

            // The work process may have started the installer before it died.
            override fun installApk(uri: UriForwardProxy?, callback: IAppInstallCallback?, blockNetwork: Boolean) {
                calls.incrementAndGet()
                sent.set(uri)
                throw DeadObjectException()
            }
        }
        val state = connect(dying)
        waitFor { state.workService === dying }
        val apk = File(compose.activity.cacheDir, "dying.apk").apply { writeText("PK") }
        onMain {
            state.onPostResume()
            state.installApk(Uri.fromFile(apk))
            val saved = Bundle().also(state::onSaveInstanceState)
            assertNull(BundleCompat.getParcelable(saved, "pending_apk", Uri::class.java))
        }
        waitFor { state.workService == null }
        onMain { state.onPause() }
        assertEquals(1, calls.get())
        // The descriptor the failed call did not take is closed.
        assertNull(sent.get().take())
    }

    @Test
    fun closingDuringConfirmationAdoptsNothingAndShutsNothingDown() {
        pairWithThisProfile()
        val candidate = HeldCandidate()
        val state = connect(candidate)
        waitFor { candidate.proxy.get() != null }
        onMain { state.onDestroy(false) }
        candidate.proxy.get()!!.confirmEndpoint()
        Thread.sleep(500)
        onMain {
            assertNull(state.workService)
            assertNull(state.retain().candidate)
        }
        assertEquals(0, candidate.stops.get())
    }

    @Test
    fun aConfirmationAfterTheTimeoutAdoptsNothing() {
        pairWithThisProfile()
        val candidate = HeldCandidate()
        val state = connect(candidate)
        waitFor { candidate.proxy.get() != null && !state.isWorkServiceConnecting }
        candidate.proxy.get()!!.confirmEndpoint()
        Thread.sleep(500)
        onMain {
            assertNull(state.workService)
            assertNull(state.retain().candidate)
        }
        assertEquals(0, candidate.stops.get())
    }
}
