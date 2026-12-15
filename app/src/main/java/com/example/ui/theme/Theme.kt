package com.example.ui.theme

import android.app.Activity
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

private val VodGrabColorScheme = darkColorScheme(
    primary = ElectricCyan,
    onPrimary = Color(0xFF041A21),
    primaryContainer = Color(0xFF0D3340),
    onPrimaryContainer = Color(0xFFA5F3FC),
    secondary = StreamViolet,
    onSecondary = Color(0xFF1A072E),
    secondaryContainer = Color(0xFF2B1745),
    onSecondaryContainer = Color(0xFFE9D5FF),
    tertiary = ReclaimedEmerald,
    onTertiary = Color(0xFF042117),
    background = ObsidianBg,
    onBackground = TextPrimary,
    surface = ObsidianSurface,
    onSurface = TextPrimary,
    surfaceVariant = ObsidianSurfaceVariant,
    onSurfaceVariant = TextSecondary,
    outline = ObsidianBorder,
    outlineVariant = Color(0xFF1E293B),
    error = CoralError,
    onError = Color.White
)

private val VodGrabShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun VodGrabTheme(content: @Composable () -> Unit) {
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window
            if (window != null) {
                WindowCompat.getInsetsController(window, view).apply {
                    isAppearanceLightStatusBars = false
                    isAppearanceLightNavigationBars = false
                }
            }
        }
    }

    MaterialTheme(
        colorScheme = VodGrabColorScheme,
        typography = VodGrabTypography,
        shapes = VodGrabShapes,
        content = content
    )
}
