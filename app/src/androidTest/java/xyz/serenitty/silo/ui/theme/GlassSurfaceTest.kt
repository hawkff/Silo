package xyz.serenitty.silo.ui.theme

import android.animation.ValueAnimator
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.ui.GlassScreen

@RunWith(AndroidJUnit4::class)
class GlassSurfaceTest {
    @get:Rule
    val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val settings = AppearanceSettings.get(instrumentation.targetContext)

    @Test
    fun blurredGlassHidesTheSharpContentBehindIt() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        withAnimatorScale("1") { assertEquals(true, drawGlassBarOverALine()) }
    }

    @Test
    fun glassWithoutBlurUsesTheStrictFill() {
        // Capturing pixels and reading the animator state need Android 8.
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
        withAnimatorScale("0") { assertEquals(false, drawGlassBarOverALine(maxUnderBar = STRICT_FILL_MAX)) }
    }

    @Test
    fun glassWithZeroBlurUsesTheStrictFill() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        // Real glass at 0 dp would leave the sharp line under a tint chosen for blurred content.
        withAnimatorScale("1") { assertEquals(false, drawGlassBarOverALine(blur = 0, maxUnderBar = STRICT_FILL_MAX)) }
    }

    @Test
    fun dialogsAndSheetsHideTheContentBehindThem() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
        // Even where glass could blur, a surface in its own window draws only the opaque container.
        val container = darkColorScheme().surfaceContainer
        withAnimatorScale("1") {
            drawGlassBarOverALine(ownWindow = true, maxUnderBar = maxOf(container.red, container.green, container.blue) + 0.01f)
        }
    }

    @Test
    fun beforeAndroid8GlassUsesThePlainFillAndSaysSo() {
        assumeTrue(Build.VERSION.SDK_INT < Build.VERSION_CODES.O)
        val previous = settings.glassEnabled
        settings.glassEnabled = true
        try {
            var blurred: Boolean? = null
            compose.setContent {
                SiloTheme {
                    blurred = LocalGlassBlurAvailable.current
                    GlassScreen(onBack = {})
                }
            }
            // Without full glass, every GlassSurface draws the plain tinted fill instead of blurring.
            assertEquals(false, blurred)
            val note = hasText("Without blur, bars draw at", substring = true)
            compose.onNode(hasScrollToNodeAction() and !hasAnyAncestor(hasContentDescription("Glass preview")))
                .performScrollToNode(note)
            compose.onNode(note).assertIsDisplayed()
        } finally {
            settings.glassEnabled = previous
        }
    }

    /**
     * Draws a glass bar over a white line on black, next to a second line outside the bar, and checks that only
     * the outside line shows sharp, at most [maxUnderBar] under the bar. Returns whether glass could blur here.
     */
    private fun drawGlassBarOverALine(blur: Int = 20, maxUnderBar: Float = 0.5f, ownWindow: Boolean = false): Boolean? {
        val previous = listOf(settings.glassEnabled, settings.glassTint)
        val previousBlur = settings.glassBlur
        val previousOpacity = settings.glassOpacity
        settings.glassOpacity = 0
        settings.glassEnabled = true
        settings.glassTint = false
        settings.glassBlur = blur
        try {
            var blurred: Boolean? = null
            compose.setContent {
                SiloTheme {
                    val backdrop = rememberGlassBackdrop()
                    blurred = backdrop != null
                    MaterialTheme(colorScheme = darkColorScheme()) {
                        Box(Modifier.size(240.dp, SCENE_HEIGHT).testTag(SCENE)) {
                            Box(Modifier.fillMaxSize().glassSource(backdrop, Color.Black)) {
                                Line(LINE_UNDER_BAR)
                                Line(LINE_OUTSIDE_BAR)
                            }
                            val bar = Modifier.fillMaxWidth().height(BAR_HEIGHT)
                            if (ownWindow) DialogSurface(RoundedCornerShape(0.dp), bar) {}
                            else GlassSurface(backdrop, bar) {}
                        }
                    }
                }
            }
            // Glass samples the source on a later frame than the one that first draws it.
            val deadline = SystemClock.uptimeMillis() + 3_000
            var scene: PixelMap
            var haloReady: Boolean
            do {
                compose.waitForIdle()
                scene = compose.onNodeWithTag(SCENE).captureToImage().toPixelMap()
                haloReady = ownWindow || blurred != true ||
                    brightestOnLine(scene, LINE_UNDER_BAR - 8.dp) > brightestOnLine(scene, 4.dp)
            } while ((!haloReady || brightestOnLine(scene, LINE_UNDER_BAR) >= maxUnderBar) && SystemClock.uptimeMillis() < deadline)
            assertTrue("the line outside the bar is drawn", brightestOnLine(scene, LINE_OUTSIDE_BAR) > 0.9f)
            val underBar = brightestOnLine(scene, LINE_UNDER_BAR)
            assertTrue("the line under the bar shows through at $underBar", underBar < maxUnderBar)
            assertTrue("the blur spreads light beyond the line", haloReady)
            return blurred
        } finally {
            settings.glassEnabled = previous[0]
            settings.glassTint = previous[1]
            settings.glassBlur = previousBlur
            settings.glassOpacity = previousOpacity
        }
    }

    @Composable
    private fun Line(top: Dp) {
        Box(Modifier.padding(top = top).fillMaxWidth().height(LINE_HEIGHT).background(Color.White))
    }

    /** The brightest channel on the line's rows, away from the bar's rim at the sides. */
    private fun brightestOnLine(scene: PixelMap, top: Dp): Float = with(compose.density) {
        val rows = top.roundToPx() until (top + LINE_HEIGHT).roundToPx()
        val columns = scene.width / 4 until scene.width * 3 / 4
        rows.maxOf { y -> columns.maxOf { x -> scene[x, y].let { maxOf(it.red, it.green, it.blue) } } }
    }

    // Real glass needs animations, and the test emulators turn them off.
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

    private companion object {
        const val SCENE = "scene"
        val SCENE_HEIGHT = 160.dp
        val BAR_HEIGHT = 64.dp
        val LINE_HEIGHT = 4.dp
        val LINE_UNDER_BAR = 30.dp
        val LINE_OUTSIDE_BAR = 120.dp

        // A white line can add at most 3% over the dark surface.
        const val STRICT_FILL_MAX = 0.16f
    }
}
