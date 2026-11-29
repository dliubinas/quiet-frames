package com.cy01.companion.navigation

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/** Small app-native symbols; labels carry the accessible destination names. */
internal object TabIcons {
    val Ask = ImageVector.Builder("Conversation", 24.dp, 24.dp, 24f, 24f).apply {
        path(fill = SolidColor(Color.Black)) {
            moveTo(3f, 3f); lineTo(21f, 3f); lineTo(21f, 18f); lineTo(8f, 18f)
            lineTo(3f, 22f); close()
            moveTo(5f, 5f); lineTo(5f, 17.8f); lineTo(7.3f, 16f)
            lineTo(19f, 16f); lineTo(19f, 5f); close()
        }
    }.build()
    val Library = ImageVector.Builder("Saved items", 24.dp, 24.dp, 24f, 24f).apply {
        path(fill = SolidColor(Color.Black)) {
            moveTo(4f, 3f); lineTo(8f, 3f); lineTo(8f, 21f); lineTo(4f, 21f); close()
            moveTo(10f, 3f); lineTo(14f, 3f); lineTo(14f, 21f); lineTo(10f, 21f); close()
            moveTo(16f, 4f); lineTo(20f, 3f); lineTo(23f, 20f); lineTo(19f, 21f); close()
        }
    }.build()
    val Glasses = ImageVector.Builder("Glasses", 24.dp, 24.dp, 24f, 24f).apply {
        path(fill = null, stroke = SolidColor(Color.Black), strokeLineWidth = 2f) {
            moveTo(2f, 12f); lineTo(4f, 5f); lineTo(7f, 5f)
            moveTo(22f, 12f); lineTo(20f, 5f); lineTo(17f, 5f)
            moveTo(10f, 13f); quadTo(12f, 11f, 14f, 13f)
            moveTo(2f, 12f); lineTo(10f, 12f); lineTo(10f, 16f)
            quadTo(6f, 21f, 2f, 16f); close()
            moveTo(14f, 12f); lineTo(22f, 12f); lineTo(22f, 16f)
            quadTo(18f, 21f, 14f, 16f); close()
        }
    }.build()
}
