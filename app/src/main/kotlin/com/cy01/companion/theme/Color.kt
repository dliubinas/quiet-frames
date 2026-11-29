package com.cy01.companion.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

/** Sol paper and deep-green seeds. UI code consumes the Material roles or [GlassesTheme.colors]. */
internal data class Palette(
    val paper: Color, val card: Color, val ink: Color, val muted: Color,
    val line: Color, val accent: Color, val tint: Color, val green: Color,
    val greenTint: Color, val danger: Color, val dangerTint: Color,
    val outside: Color, val photo: Color, val scrim: Color,
)

internal val LightPalette = Palette(
    // AA refinement: demo muted/photo and accent/tint were 4.23 and 4.18.
    Color(0xFFF7F5EE), Color(0xFFFFFDF8), Color(0xFF203E35), Color(0xFF5C685F),
    Color(0xFFDEDED2), Color(0xFF975817), Color(0xFFF5E7CD), Color(0xFF275B48),
    Color(0xFFE9EEE3), Color(0xFFA13E32), Color(0xFFF7E7E0),
    Color(0xFFE9E7DF), Color(0xFFE9E6D9), Color(0x4524261F),
)
internal val DarkPalette = Palette(
    Color(0xFF20231E), Color(0xFF292D26), Color(0xFFF0EEE4), Color(0xFFB8BCAD),
    Color(0xFF43483C), Color(0xFFEDBB73), Color(0xFF433524), Color(0xFFBFCEB0),
    Color(0xFF303C2D), Color(0xFFF1A192), Color(0xFF422D27),
    Color(0xFF161913), Color(0xFF34392D), Color(0x800B0E09),
)

internal fun colorScheme(dark: Boolean): ColorScheme {
    val p = if (dark) DarkPalette else LightPalette
    val inverse = if (dark) LightPalette else DarkPalette
    // Fill every role, including fixed and inverse roles, from warm seeds.
    val scheme = if (dark) darkColorScheme() else lightColorScheme()
    return scheme.copy(
        primary = p.green, onPrimary = p.paper,
        primaryContainer = p.greenTint, onPrimaryContainer = p.green,
        inversePrimary = inverse.green,
        secondary = p.green, onSecondary = p.paper,
        secondaryContainer = p.greenTint, onSecondaryContainer = p.green,
        tertiary = p.accent, onTertiary = p.paper,
        tertiaryContainer = p.tint, onTertiaryContainer = p.accent,
        background = p.paper, onBackground = p.ink,
        surface = p.card, onSurface = p.ink,
        surfaceVariant = p.photo, onSurfaceVariant = p.muted,
        surfaceTint = p.green,
        inverseSurface = inverse.paper, inverseOnSurface = inverse.ink,
        error = p.danger, onError = p.paper,
        errorContainer = p.dangerTint, onErrorContainer = p.danger,
        outline = p.muted, outlineVariant = p.line, scrim = p.scrim,
        surfaceBright = p.card, surfaceDim = p.outside,
        surfaceContainerLowest = p.paper, surfaceContainerLow = p.paper,
        surfaceContainer = p.card, surfaceContainerHigh = p.photo,
        surfaceContainerHighest = p.outside,
        primaryFixed = DarkPalette.accent, primaryFixedDim = LightPalette.tint,
        onPrimaryFixed = LightPalette.ink, onPrimaryFixedVariant = LightPalette.ink,
        secondaryFixed = DarkPalette.green, secondaryFixedDim = LightPalette.greenTint,
        onSecondaryFixed = LightPalette.ink, onSecondaryFixedVariant = LightPalette.ink,
        tertiaryFixed = DarkPalette.accent, tertiaryFixedDim = LightPalette.tint,
        onTertiaryFixed = LightPalette.ink, onTertiaryFixedVariant = LightPalette.ink,
    )
}
