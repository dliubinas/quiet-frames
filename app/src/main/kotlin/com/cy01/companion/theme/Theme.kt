package com.cy01.companion.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider

/**
 * App-wide Material 3 theme.
 *
 * Sol palette with system dark mode. Wallpaper colors are never read.
 */
@Composable
fun Cy01Theme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalGlassesColors provides semanticColors(darkTheme)) {
        MaterialTheme(
            colorScheme = colorScheme(darkTheme),
            typography = GlassesTypography,
            shapes = GlassesShapes,
            content = content,
        )
    }
}
