package com.cy01.companion.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

class ThemeContrastTest {
    @Test fun lightTextPairsMeetAA() = checkTextPairs(false)
    @Test fun darkTextPairsMeetAA() = checkTextPairs(true)

    @Test fun focusAndSemanticIndicatorsMeetUIContrast() {
        for (dark in listOf(false, true)) {
            val c = colorScheme(dark)
            val s = semanticColors(dark)
            for ((name, foreground, background) in listOf(
                Triple("outline/card", c.outline, c.surface),
                Triple("outline/paper", c.outline, c.background),
                Triple("capture", s.capture, s.captureContainer),
                Triple("upload", s.upload, s.uploadContainer),
                Triple("local", s.local, s.localContainer),
            )) assertContrast("dark=$dark $name", foreground, background, 3.0)
        }
    }

    @Test fun labelsStayLegibleAndEditorialTitlesUseSystemSerif() {
        assertEquals(FontFamily.Serif, GlassesTypography.displayLarge.fontFamily)
        assertEquals(FontFamily.Serif, GlassesTypography.headlineMedium.fontFamily)
        assertEquals(FontFamily.SansSerif, GlassesTypography.titleSmall.fontFamily)
        assertEquals(FontFamily.SansSerif, GlassesTypography.bodyLarge.fontFamily)
        for (style in listOf(GlassesTypography.labelLarge, GlassesTypography.labelMedium,
            GlassesTypography.labelSmall)) {
            assertEquals(FontFamily.SansSerif, style.fontFamily)
            assertTrue(style.fontSize.value >= 12)
        }
    }

    private fun checkTextPairs(dark: Boolean) {
        val c = colorScheme(dark)
        val s = semanticColors(dark)
        val pairs = materialPairs(c) + listOf(
            Triple("capture", s.capture, s.captureContainer),
            Triple("upload", s.upload, s.uploadContainer),
            Triple("local", s.local, s.localContainer),
            Triple("action", s.onAction, s.actionContainer),
            Triple("photo", c.onSurface, s.photo),
            Triple("owner bubble", c.onSurface, c.primaryContainer),
        )
        pairs.forEach { (name, foreground, background) ->
            assertContrast("dark=$dark $name", foreground, background, 4.5)
        }
    }

    private fun materialPairs(c: ColorScheme): List<Triple<String, Color, Color>> = listOf(
        Triple("primary", c.onPrimary, c.primary),
        Triple("primaryContainer", c.onPrimaryContainer, c.primaryContainer),
        Triple("secondary", c.onSecondary, c.secondary),
        Triple("secondaryContainer", c.onSecondaryContainer, c.secondaryContainer),
        Triple("tertiary", c.onTertiary, c.tertiary),
        Triple("tertiaryContainer", c.onTertiaryContainer, c.tertiaryContainer),
        Triple("background", c.onBackground, c.background),
        Triple("surface", c.onSurface, c.surface),
        Triple("surfaceVariant", c.onSurfaceVariant, c.surfaceVariant),
        Triple("muted/card", c.onSurfaceVariant, c.surface),
        Triple("inverseSurface", c.inverseOnSurface, c.inverseSurface),
        Triple("inversePrimary", c.inversePrimary, c.inverseSurface),
        Triple("error", c.onError, c.error),
        Triple("errorContainer", c.onErrorContainer, c.errorContainer),
    ) + listOf(
        c.surfaceBright, c.surfaceDim, c.surfaceContainerLowest, c.surfaceContainerLow,
        c.surfaceContainer, c.surfaceContainerHigh, c.surfaceContainerHighest,
    ).mapIndexed { index, bg -> Triple("surface level $index", c.onSurface, bg) } + listOf(
        Triple("primaryFixed", c.onPrimaryFixed, c.primaryFixed),
        Triple("primaryFixedDim", c.onPrimaryFixed, c.primaryFixedDim),
        Triple("primaryFixedVariant", c.onPrimaryFixedVariant, c.primaryFixed),
        Triple("primaryFixedDimVariant", c.onPrimaryFixedVariant, c.primaryFixedDim),
        Triple("secondaryFixed", c.onSecondaryFixed, c.secondaryFixed),
        Triple("secondaryFixedDim", c.onSecondaryFixed, c.secondaryFixedDim),
        Triple("secondaryFixedVariant", c.onSecondaryFixedVariant, c.secondaryFixed),
        Triple("secondaryFixedDimVariant", c.onSecondaryFixedVariant, c.secondaryFixedDim),
        Triple("tertiaryFixed", c.onTertiaryFixed, c.tertiaryFixed),
        Triple("tertiaryFixedDim", c.onTertiaryFixed, c.tertiaryFixedDim),
        Triple("tertiaryFixedVariant", c.onTertiaryFixedVariant, c.tertiaryFixed),
        Triple("tertiaryFixedDimVariant", c.onTertiaryFixedVariant, c.tertiaryFixedDim),
    )

    private fun assertContrast(name: String, fg: Color, bg: Color, minimum: Double) {
        val ratio = contrast(fg, bg)
        assertTrue("$name: $ratio < $minimum", ratio >= minimum)
    }

    private fun contrast(fg: Color, bg: Color): Double {
        fun luminance(c: Color): Double {
            fun linear(value: Float): Double {
                val v = value.toDouble()
                return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
            }
            return 0.2126 * linear(c.red) + 0.7152 * linear(c.green) + 0.0722 * linear(c.blue)
        }
        val a = luminance(fg)
        val b = luminance(bg)
        return (max(a, b) + 0.05) / (min(a, b) + 0.05)
    }
}
