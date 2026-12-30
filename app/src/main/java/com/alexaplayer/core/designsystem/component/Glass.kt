package com.alexaplayer.core.designsystem.component

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.alexaplayer.core.designsystem.theme.AlexaRadius
import com.alexaplayer.core.designsystem.theme.AlexaTheme

@Composable
fun Modifier.liquidGlass(
    shape: Shape = RoundedCornerShape(AlexaRadius.lg),
    alpha: Float = 0.72f,
    borderAlpha: Float = 0.35f,
    blurRadius: Dp = 0.dp,
): Modifier {
    val ext = AlexaTheme.extended
    val base = if (ext.isDark) Color.White else Color.White
    val darkBase = if (ext.isDark) Color(0xFF121624) else Color(0xFFF7F9FF)
    val gradient = Brush.linearGradient(
        colors = listOf(
            base.copy(alpha = if (ext.isDark) 0.14f else 0.55f),
            darkBase.copy(alpha = alpha),
            MaterialTheme.colorScheme.primary.copy(alpha = if (ext.isDark) 0.10f else 0.08f),
        ),
    )
    val border = Brush.linearGradient(
        listOf(
            Color.White.copy(alpha = borderAlpha),
            MaterialTheme.colorScheme.primary.copy(alpha = 0.25f),
            Color.White.copy(alpha = 0.08f),
        ),
    )
    return this
        .clip(shape)
        .then(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && blurRadius.value > 0f) {
                Modifier.graphicsLayer { /* keep safe; real blur handled by container where possible */ }
            } else Modifier
        )
        .background(gradient)
        .border(1.dp, border, shape)
}
