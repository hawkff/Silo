package xyz.serenitty.silo.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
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
import xyz.serenitty.silo.ui.theme.SiloTheme

@RunWith(AndroidJUnit4::class)
class AppIconScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private val savedAliases = saveLauncherAliases(context)

    @Before
    fun selectDefaultIcon() {
        assumeTrue(LauncherIcon.isPersonalUser(context))
        LauncherIcon.select(context, LauncherIcon.DEFAULT)
    }

    @After
    fun restoreAliases() = restoreLauncherAliases(context, savedAliases)

    @Test
    fun choosingAVariantSelectsItAndSwitchesOnlyAfterConfirmation() {
        compose.setContent { SiloTheme { AppIconScreen(onBack = {}) } }

        // Each visible label is merged into its radio button, with no description to repeat it.
        for (label in listOf("Dark", "Light")) {
            compose.onNodeWithText(label).assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            compose.onAllNodesWithContentDescription(label).assertCountEquals(0)
        }
        compose.onNodeWithText("Dark").assertIsSelected()
        compose.onNodeWithText("Change icon").assertIsNotEnabled()

        compose.onNodeWithText("Light").performClick()
        compose.onNodeWithText("Light").assertIsSelected()
        compose.onNodeWithText("Dark").assertIsNotSelected()
        assertEquals(LauncherIcon.DARK, LauncherIcon.current(context))

        compose.onNodeWithText("Change icon").performClick()
        compose.onNode(hasText("Change icon") and hasAnyAncestor(isDialog())).performClick()
        compose.waitForIdle()
        assertEquals(LauncherIcon.LIGHT, LauncherIcon.current(context))
    }

    @Test
    fun darkIsListedFirst() {
        // A right-to-left locale mirrors the row; the check is about order in a left-to-right one.
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                SiloTheme { AppIconScreen(onBack = {}) }
            }
        }

        val dark = compose.onNodeWithText("Dark").getUnclippedBoundsInRoot()
        val light = compose.onNodeWithText("Light").getUnclippedBoundsInRoot()
        assertTrue("Dark at ${dark.left} is left of Light at ${light.left}", dark.left < light.left)
    }

    @Test
    fun onANarrowScreenAtDoubleFontScaleEveryLabelShowsAndChangeIconIsReachable() {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                Box(Modifier.size(320.dp, 480.dp)) { SiloTheme { AppIconScreen(onBack = {}) } }
            }
        }

        for (label in listOf("Dark", "Light")) compose.onNodeWithText(label).assertIsDisplayed()
        compose.onNodeWithText("Light").performClick()
        compose.onNodeWithText("Change icon").performScrollTo().assertIsDisplayed().performClick()
        compose.onNode(hasText("Change icon") and hasAnyAncestor(isDialog())).assertIsDisplayed()
    }
}
