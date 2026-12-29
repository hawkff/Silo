package xyz.serenitty.silo.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PaletteTest {
    private val wallpaperColors = listOf(0xFFE53935, 0xFF1E88E5, 0xFF43A047, 0xFFFDD835, 0xFF8E24AA).map { Color(it) }

    private fun fixedSchemes(): Map<String, ColorScheme> = buildMap {
        for (palette in Palette.entries) {
            for (dark in listOf(false, true)) {
                val seeds = palette.seeds(dark)
                val scheme = seeds.toColorScheme()
                put("$palette dark=$dark", scheme)
                if (dark) put("$palette pure black", scheme.pureBlack())
                for (source in wallpaperColors) {
                    put("$palette dark=$dark blended with $source", seeds.harmonizedWith(source).toColorScheme())
                }
            }
        }
    }

    private fun assertContrast(name: String, foreground: Color, background: Color, minimum: Float = 4.5f) {
        val ratio = contrast(foreground, background)
        assertTrue("$name: $foreground on $background is $ratio", ratio >= minimum)
    }

    @Test
    fun everyFixedSchemeMeetsWcagAaForText() {
        for ((name, c) in fixedSchemes()) {
            val surfaces = listOf(c.background, c.surface, c.surfaceDim, c.surfaceBright, c.surfaceContainerLowest,
                c.surfaceContainerLow, c.surfaceContainer, c.surfaceContainerHigh, c.surfaceContainerHighest, c.surfaceVariant)
            for (surface in surfaces) {
                assertContrast("$name onSurface", c.onSurface, surface)
                assertContrast("$name onSurfaceVariant", c.onSurfaceVariant, surface)
                assertContrast("$name primary", c.primary, surface)
                assertContrast("$name secondary", c.secondary, surface)
                assertContrast("$name tertiary", c.tertiary, surface)
                assertContrast("$name error", c.error, surface)
            }
            assertContrast("$name onBackground", c.onBackground, c.background)
            assertContrast("$name onPrimary", c.onPrimary, c.primary)
            assertContrast("$name onSecondary", c.onSecondary, c.secondary)
            assertContrast("$name onTertiary", c.onTertiary, c.tertiary)
            assertContrast("$name onError", c.onError, c.error)
            assertContrast("$name onPrimaryContainer", c.onPrimaryContainer, c.primaryContainer)
            assertContrast("$name onSecondaryContainer", c.onSecondaryContainer, c.secondaryContainer)
            assertContrast("$name onTertiaryContainer", c.onTertiaryContainer, c.tertiaryContainer)
            assertContrast("$name onErrorContainer", c.onErrorContainer, c.errorContainer)
            assertContrast("$name onPrimaryFixedVariant", c.onPrimaryFixedVariant, c.primaryFixedDim)
            assertContrast("$name onSecondaryFixedVariant", c.onSecondaryFixedVariant, c.secondaryFixedDim)
            assertContrast("$name onTertiaryFixedVariant", c.onTertiaryFixedVariant, c.tertiaryFixedDim)
            assertContrast("$name inverseOnSurface", c.inverseOnSurface, c.inverseSurface)
            assertContrast("$name inversePrimary", c.inversePrimary, c.inverseSurface)
            assertContrast("$name outline", c.outline, c.surface, minimum = 3f)
        }
    }

    private fun assertGlassReadable(kind: String, alphas: List<Float>, backdrops: List<Color>) {
        for ((name, c) in fixedSchemes()) {
            val texts = listOf(c.onSurface, c.onSurfaceVariant)
            for (alpha in alphas) {
                for (tint in listOf(c.primary, Color.White, Color.Black, c.surface)) {
                    val fill = readableFill(tint, c.surface, texts, alpha)
                    for (behind in backdrops) {
                        val composite = fill.copy(alpha = alpha).compositeOver(behind)
                        assertContrast("$name $kind $alpha $tint over $behind onSurface", c.onSurface, composite)
                        assertContrast("$name $kind $alpha $tint over $behind onSurfaceVariant", c.onSurfaceVariant, composite)
                    }
                }
            }
        }
    }

    @Test
    fun barTextMeetsAaEvenWhenBlurCoversSolidBlackOrWhite() {
        for ((name, c) in fixedSchemes()) {
            val texts = listOf(c.onSurface)
            for (tint in listOf(c.primary, Color.White, Color.Black, c.surface)) {
                val floor = glassTextFloor(c, tinted = tint == c.primary)
                for (alpha in listOf(floor / 100f, 1f)) {
                    val fill = readableFill(tint, c.surface, texts, alpha)
                    if (tint == c.primary) assertNotEquals("$name visible accent", c.surface, fill)
                    for (behind in listOf(Color.Black, Color.White)) {
                        assertContrast("$name floor $floor% at $alpha $tint over $behind onSurface", c.onSurface,
                            fill.copy(alpha = alpha).compositeOver(behind))
                    }
                }
            }
        }
    }

    @Test
    fun fallbackGlassTextStaysReadableOverBlackAndWhite() =
        assertGlassReadable("fallback", listOf(FALLBACK_MIN_ALPHA, 1f), listOf(Color.Black, Color.White))

    @Test
    fun profileLabelsStayReadableAsTheIndicatorSlidesUnderThem() {
        val dark = Palette.MATERIAL_YOU.seeds(dark = true).toColorScheme().copy(
            onSurface = Color.White, primaryContainer = Color(0xFFA8A0C2), secondaryContainer = Color(0xFFA7A4B8),
        )
        val light = Palette.MATERIAL_YOU.seeds(dark = false).toColorScheme().copy(
            onSurface = Color.Black, primaryContainer = Color(0xFF464056), secondaryContainer = Color(0xFF565060),
        )
        val schemes = fixedSchemes() + mapOf("high contrast dark" to dark, "high contrast light" to light)
        for ((name, c) in schemes) {
            for (stop in c.profileIndicatorColors()) assertContrast("$name indicator", c.onSurface, stop)
        }
    }

    @Test
    fun glassBlursWithHardwareRenderEffectsUnlessPowerOrMotionIsReduced() {
        assertTrue(glassBlurAvailable(33, hardwareAccelerated = true, powerSave = false, animations = true))
        assertTrue(glassBlurAvailable(31, hardwareAccelerated = true, powerSave = false, animations = true))
        assertFalse(glassBlurAvailable(30, hardwareAccelerated = true, powerSave = false, animations = true))
        assertFalse(glassBlurAvailable(37, hardwareAccelerated = false, powerSave = false, animations = true))
        assertFalse(glassBlurAvailable(37, hardwareAccelerated = true, powerSave = true, animations = true))
        assertFalse(glassBlurAvailable(37, hardwareAccelerated = true, powerSave = false, animations = false))
    }

    @Test
    fun pureBlackBlackensBackgroundsButNotContainers() {
        for (palette in Palette.entries) {
            val scheme = palette.seeds(dark = true).toColorScheme().pureBlack()
            assertEquals(Color.Black, scheme.background)
            assertEquals(Color.Black, scheme.surface)
            for (container in listOf(scheme.surfaceContainerLow, scheme.surfaceContainer, scheme.surfaceContainerHigh,
                    scheme.surfaceContainerHighest)) {
                assertNotEquals("$palette", Color.Black, container)
            }
        }
    }

    @Test
    fun harmonizationRotatesHueTowardTheSourceByAtMostFifteenDegrees() {
        val red = Color(0xFFFF0000)
        assertEquals(345f, red.harmonizedWith(Color(0xFF0000FF)).hsl()[0], 0.5f)
        assertEquals(10f, red.harmonizedWith(Color(0xFFFF5500)).hsl()[0], 0.5f)
        assertEquals(red, red.harmonizedWith(Color.Gray))
    }
}
