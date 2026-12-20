package xyz.serenitty.silo.ui

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.os.Build
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.isOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.R
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.ui.theme.SiloTheme
import xyz.serenitty.silo.util.WorkSecurity

@RunWith(AndroidJUnit4::class)
class AppPermissionsScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun permissions(grantState: Int, granted: Boolean) = Bundle().apply {
        putStringArray(WorkSecurity.KEY_NAMES, arrayOf(Manifest.permission.CAMERA))
        putStringArray(WorkSecurity.KEY_LABELS, arrayOf("take pictures and videos"))
        putIntArray(WorkSecurity.KEY_GRANT_STATES, intArrayOf(grantState))
        putBooleanArray(WorkSecurity.KEY_GRANTED, booleanArrayOf(granted))
    }

    @Test
    fun aChoiceIsSentAndTheScreenShowsWhatTheWorkProfileReportsBack() {
        val sent = mutableListOf<Triple<String?, String?, Int>>()
        var state = DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT
        val work = object : FakeShelterService() {
            override fun getAppPermissions(packageName: String?): Bundle =
                permissions(state, granted = state != DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED)
            override fun setAppPermissionGrantState(packageName: String?, permission: String?, grantState: Int): Boolean {
                sent += Triple(packageName, permission, grantState)
                state = grantState
                return true
            }
        }
        compose.setContent { SiloTheme { AppPermissionsScreen(work, "org.example.app", "Example", onBack = {}) } }

        waitFor(hasText("Take pictures and videos"))
        compose.onNodeWithText("org.example.app").assertExists()
        compose.onNodeWithText(context.getString(R.string.permission_granted)).assertExists()
        compose.onNodeWithText(context.getString(R.string.permission_grant_default)).assertIsSelected()
        compose.onNodeWithText(context.getString(R.string.permission_grant_deny)).performClick()
        waitFor(hasText(context.getString(R.string.permission_not_granted)))

        assertEquals(listOf(Triple<String?, String?, Int>("org.example.app", Manifest.permission.CAMERA,
            DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED)), sent)
        compose.onNodeWithText(context.getString(R.string.permission_grant_deny)).assertIsSelected()
        compose.onNodeWithText(context.getString(R.string.permission_grant_default)).assertIsNotSelected()
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.P)
    fun meteredDataReflectsOnlyTheConfirmedWorkPolicy() {
        var blocked = false
        val sent = mutableListOf<String?>()
        val work = object : FakeShelterService() {
            override fun getAppPermissions(packageName: String?) =
                permissions(DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT, false).apply {
                    putBoolean(WorkSecurity.KEY_METERED_BLOCKED, blocked)
                }

            override fun setMeteredDataBlocked(packageName: String?, value: Boolean): Boolean {
                sent += packageName
                if (value) blocked = true
                return value
            }
        }
        compose.setContent { SiloTheme { AppPermissionsScreen(work, "org.example.app", "Example", onBack = {}) } }
        val row = hasText(context.getString(R.string.metered_data_block)) and isEnabled()
        waitFor(row and isOff())
        compose.onNode(row).performClick()
        waitFor(row and isOn())
        compose.onNode(row).performClick()
        waitFor(row and isOn())
        assertEquals(listOf("org.example.app", "org.example.app"), sent)
    }

    @Test
    fun rowsClearWhenTheWorkServiceGoesAwayAndLoadAgainFromItsReplacement() {
        val work = object : FakeShelterService() {
            override fun getAppPermissions(packageName: String?): Bundle =
                permissions(DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT, granted = true)
        }
        var service: IShelterService? by mutableStateOf(work)
        compose.setContent { SiloTheme { AppPermissionsScreen(service, "org.example.app", "Example", onBack = {}) } }
        waitFor(hasText("Take pictures and videos"))

        service = null
        waitFor(hasText(context.getString(R.string.work_security_unavailable)))
        compose.onNodeWithText("Take pictures and videos").assertDoesNotExist()

        service = object : FakeShelterService() {
            override fun getAppPermissions(packageName: String?): Bundle = work.getAppPermissions(packageName)
        }
        waitFor(hasText("Take pictures and videos"))
    }

    private fun waitFor(matcher: SemanticsMatcher) = compose.waitUntil(5_000) {
        compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
    }

    @Test
    fun anAppTheWorkProfileDoesNotKnowShowsUnavailable() {
        val work = object : FakeShelterService() {
            override fun getAppPermissions(packageName: String?): Bundle? = null
        }
        compose.setContent { SiloTheme { AppPermissionsScreen(work, "org.example.gone", "Gone", onBack = {}) } }
        waitFor(hasText(context.getString(R.string.work_security_unavailable)))
    }

    @Test
    fun arraysOfDifferentLengthsAreRejected() {
        val bundle = permissions(DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT, true)
        bundle.putBooleanArray(WorkSecurity.KEY_GRANTED, booleanArrayOf())
        assertNull(appPermissions(bundle))
    }
}
