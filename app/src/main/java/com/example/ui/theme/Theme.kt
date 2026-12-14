package com.example.ui.theme

import android.app.Activity
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

private val GravityDarkColorScheme = darkColorScheme(
    primary = ElectricCyan,
    onPrimary = OnElectricCyan,
    primaryContainer = ElectricCyanContainer,
    onPrimaryContainer = ElectricCyan,
    secondary = TerminalEmerald,
    onSecondary = OnTerminalEmerald,
    secondaryContainer = TerminalEmeraldContainer,
    onSecondaryContainer = TerminalEmerald,
    tertiary = UbuntuAmber,
    onTertiary = OnUbuntuAmber,
    tertiaryContainer = UbuntuAmberContainer,
    onTertiaryContainer = UbuntuAmber,
    background = ObsidianCanvas,
    onBackground = TextPrimaryDark,
    surface = ObsidianSurface,
    onSurface = TextPrimaryDark,
    surfaceVariant = ObsidianSurfaceVariant,
    onSurfaceVariant = TextSecondaryDark,
    surfaceContainerLow = ObsidianSurface,
    surfaceContainer = ObsidianSurfaceVariant,
    surfaceContainerHigh = ObsidianSurfaceHigh,
    outline = ObsidianOutline,
    outlineVariant = ObsidianOutlineSubtle,
    error = TerminalCrimson,
    onError = OnTerminalCrimson,
    errorContainer = TerminalCrimsonContainer,
    onErrorContainer = TerminalCrimson
)

private val GravityLightColorScheme = lightColorScheme(
    primary = ElectricCyanDark,
    onPrimary = SlateSurfaceLight,
    primaryContainer = SlateSurfaceVariantLight,
    onPrimaryContainer = TextPrimaryLight,
    secondary = TerminalEmerald,
    onSecondary = OnTerminalEmerald,
    secondaryContainer = SlateSurfaceVariantLight,
    onSecondaryContainer = TextPrimaryLight,
    tertiary = UbuntuAmber,
    onTertiary = OnUbuntuAmber,
    background = SlateCanvasLight,
    onBackground = TextPrimaryLight,
    surface = SlateSurfaceLight,
    onSurface = TextPrimaryLight,
    surfaceVariant = SlateSurfaceVariantLight,
    onSurfaceVariant = TextSecondaryLight,
    outline = SlateOutlineLight,
    error = TerminalCrimson,
    onError = SlateSurfaceLight
)

val GravityShapes = Shapes(
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun GravityLinkTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) GravityDarkColorScheme else GravityLightColorScheme
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window
            if (window != null) {
                WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !darkTheme
                WindowCompat.getInsetsController(window, view).isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        shapes = GravityShapes,
        content = content
    )
}
