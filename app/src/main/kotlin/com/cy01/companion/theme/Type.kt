package com.cy01.companion.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

private fun serif(size: Int, height: Int) = TextStyle(
    fontFamily = FontFamily.Serif, fontSize = size.sp, lineHeight = height.sp,
)

private fun sans(size: Int, height: Int, weight: FontWeight = FontWeight.Normal) = TextStyle(
    fontFamily = FontFamily.SansSerif, fontSize = size.sp, lineHeight = height.sp, fontWeight = weight,
)

internal val GlassesTypography = Typography(
    displayLarge = serif(40, 46), displayMedium = serif(36, 42), displaySmall = serif(32, 38),
    headlineLarge = serif(32, 38), headlineMedium = serif(28, 34), headlineSmall = serif(24, 30),
    titleLarge = sans(20, 26, FontWeight.Medium), titleMedium = sans(18, 24, FontWeight.Medium), titleSmall = sans(16, 22, FontWeight.Medium),
    bodyLarge = sans(16, 24), bodyMedium = sans(14, 20), bodySmall = sans(14, 20),
    labelLarge = sans(14, 20, FontWeight.Medium),
    labelMedium = sans(12, 16, FontWeight.Medium), labelSmall = sans(12, 16, FontWeight.Medium),
)

/** Card titles and controls are sans, distinct from editorial title roles. */
internal val CardTitle = sans(16, 22, FontWeight.Medium)
