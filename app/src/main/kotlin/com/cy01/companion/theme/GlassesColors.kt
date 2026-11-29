package com.cy01.companion.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/** Capture stays red, upload amber, local green; no operation state is inferred. */
@Immutable
data class GlassesColors(
    val capture: Color, val captureContainer: Color,
    val upload: Color, val uploadContainer: Color,
    val local: Color, val localContainer: Color,
    val photo: Color, val outside: Color,
    val actionContainer: Color, val onAction: Color,
)

internal fun semanticColors(dark: Boolean): GlassesColors {
    val p = if (dark) DarkPalette else LightPalette
    return GlassesColors(
        p.danger, p.dangerTint, p.accent, p.tint, p.green, p.greenTint,
        p.photo, p.outside, p.green, p.paper,
    )
}

internal val LocalGlassesColors = staticCompositionLocalOf { semanticColors(false) }

object GlassesTheme {
    val colors: GlassesColors
        @Composable get() = LocalGlassesColors.current
}
