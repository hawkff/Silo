package xyz.serenitty.silo.ui

import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.ui.theme.AppearanceSettings
import xyz.serenitty.silo.ui.theme.Palette
import xyz.serenitty.silo.ui.theme.SiloTheme

@RunWith(AndroidJUnit4::class)
class AppearanceScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val settings = AppearanceSettings.get(InstrumentationRegistry.getInstrumentation().targetContext)

    @After
    fun restoreDefaults() {
        settings.palette = Palette.MATERIAL_YOU
    }

    private fun click(text: String) {
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text))
        compose.onNodeWithText(text).performClick()
        compose.waitForIdle()
    }

    @Test
    fun paletteChoiceUpdatesTheSettingAndRowsOpenAppIconAndGlass() {
        var opened = ""
        compose.setContent {
            SiloTheme { AppearanceScreen(onBack = {}, onOpenAppIcon = { opened += "icon " }, onOpenGlass = { opened += "glass" }) }
        }

        compose.onNodeWithText("Silo").assertDoesNotExist()
        click("Dracula")
        assertEquals(Palette.DRACULA, settings.palette)

        click("App icon")
        click("Liquid glass")
        assertEquals("icon glass", opened)
    }
}
