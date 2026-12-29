package xyz.serenitty.silo.ui

import android.animation.ValueAnimator
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.ui.theme.AppearanceSettings
import xyz.serenitty.silo.ui.theme.SiloTheme

@RunWith(AndroidJUnit4::class)
class GlassScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val settings = AppearanceSettings.get(instrumentation.targetContext)
    private val previous = listOf(settings.glassOpacity, settings.glassBlur)

    @Before
    @After
    fun turnGlassOff() {
        settings.glassEnabled = false
        settings.glassTint = false
    }

    @After
    fun restoreValues() {
        settings.glassOpacity = previous[0]
        settings.glassBlur = previous[1]
    }

    private val inPreview = hasAnyAncestor(hasContentDescription("Glass preview"))

    // The controls are a lazy list, so a short window composes only those in view.
    private fun scrollTo(matcher: SemanticsMatcher) {
        compose.onNode(hasScrollToNodeAction() and !inPreview).performScrollToNode(matcher)
    }

    private fun click(text: String) {
        scrollTo(hasText(text))
        compose.onNodeWithText(text).performClick()
        compose.waitForIdle()
    }

    @Test
    fun largeTextKeepsBothProfileTargetsTheSameHeight() {
        compose.setContent {
            SiloTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                    Box(Modifier.width(240.dp)) {
                        ProfileBar(null, workTab = false, progress = { 0f }, onSelect = {})
                    }
                }
            }
        }
        val personal = compose.onNodeWithText("Personal").assertIsSelected().fetchSemanticsNode().boundsInRoot
        val work = compose.onNodeWithText("Work").fetchSemanticsNode().boundsInRoot
        assertEquals(personal.height, work.height, 1f)
        assertTrue(personal.height >= with(compose.density) { 48.dp.toPx() } - 1f)
    }

    @Test
    fun optionsAppearWhenGlassIsEnabledAndThePreviewStaysOperable() {
        compose.setContent { SiloTheme { GlassScreen(onBack = {}) } }

        // TalkBack can scroll the sample rows and switch the preview's tabs. Checked first: in a short window the
        // preview scrolls away with the controls.
        compose.onNodeWithContentDescription("Glass preview").assertExists()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollBy) and inPreview).assertExists()
        compose.onNode(hasText("Work") and inPreview).performClick().assertIsSelected()

        compose.onNodeWithText("Opacity").assertDoesNotExist()
        click("Frosted bars; sheets and dialogs stay solid")
        assertTrue(settings.glassEnabled)
        click("Tint the glass with the accent color")
        assertTrue(settings.glassTint)
    }

    @Test
    fun withBlurAtZeroTheNoteGivesTheFallbackOpacityAndBlurStaysAdjustable() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        settings.glassEnabled = true
        settings.glassOpacity = 0
        settings.glassBlur = 0
        withAnimatorScale("1") {
            compose.setContent { SiloTheme { GlassScreen(onBack = {}) } }
            // The stored 0% stays as set.
            val note = "Without blur, bars draw at 97% to keep text readable over sharp content."
            scrollTo(hasText(note))
            compose.onNodeWithText(note).assertExists()
            scrollTo(hasContentDescription("Blur"))
            compose.onNodeWithContentDescription("Blur").assertIsEnabled()
        }
    }

    @Test
    fun withoutBlurSupportTheBlurSliderIsDisabled() {
        // Reading the animator state needs Android 8.
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
        settings.glassEnabled = true
        settings.glassBlur = 20
        withAnimatorScale("0") {
            compose.setContent { SiloTheme { GlassScreen(onBack = {}) } }
            scrollTo(hasContentDescription("Blur"))
            compose.onNodeWithContentDescription("Blur").assertIsNotEnabled()
            scrollTo(hasText("Without blur", substring = true))
            compose.onNodeWithText("Without blur", substring = true).assertExists()
        }
    }

    // Disabled animations turn real blur off, as on any device without it.
    private fun withAnimatorScale(scale: String, block: () -> Unit) {
        val previous = shell("settings get global animator_duration_scale").trim()
        shell("settings put global animator_duration_scale $scale")
        try {
            val deadline = SystemClock.uptimeMillis() + 5_000
            while (ValueAnimator.areAnimatorsEnabled() != (scale != "0")) {
                assertTrue("the animator scale reached this process", SystemClock.uptimeMillis() < deadline)
                SystemClock.sleep(50)
            }
            block()
        } finally {
            if (previous.isEmpty() || previous == "null") {
                shell("settings delete global animator_duration_scale")
            } else {
                shell("settings put global animator_duration_scale $previous")
            }
        }
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use {
            it.readBytes().decodeToString()
        }
}
