package com.universalpos.pos

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density

object BmColors {
    val BgDeep = Color(0xFF0B0A09)
    val BgBase = Color(0xFF0E0D0C)
    val BgElevated = Color(0xFF151412)
    val BgCard = Color(0xFF1A1816)
    val BgCardSelected = Color(0xFF27221B)

    val Gold = Color(0xFFE4C590)
    val GoldBright = Color(0xFFF2D9AA)
    val GoldDim = Color(0xFFB89B6A)
    val GoldSoft = Color(0x1FE4C590)
    val GoldBorder = Color(0x40E4C590)
    val GoldBorderStrong = Color(0x99E4C590)

    val TextPrimary = Color(0xFFF6F1E7)
    val TextSecondary = Color(0xFFB9B2A6)
    val TextMuted = Color(0xFF847D72)
    val TextDark = Color(0xFF0E0D0C)

    val Veg = Color(0xFF2EB85C)
    val Egg = Color(0xFFE6A23C)
    val NonVeg = Color(0xFFE05252)
    val Ok = Color(0xFF34C38F)
    val Warn = Color(0xFFF1B44C)
    val Danger = Color(0xFFE05252)
    val Info = Color(0xFF50A5F1)
}

private val BmDarkScheme = darkColorScheme(
    primary = BmColors.Gold,
    onPrimary = BmColors.TextDark,
    secondary = BmColors.GoldDim,
    onSecondary = BmColors.TextDark,
    background = BmColors.BgBase,
    onBackground = BmColors.TextPrimary,
    surface = BmColors.BgCard,
    onSurface = BmColors.TextPrimary,
    surfaceVariant = BmColors.BgElevated,
    onSurfaceVariant = BmColors.TextSecondary,
    outline = BmColors.GoldBorder,
    error = BmColors.Danger,
    onError = Color.White
)

/**
 * Adaptive variable text scaling that prevents runaway system accessibility font sizes
 * (e.g. Motorola / OnePlus huge fonts) from swelling buttons into circles or breaking layouts.
 * - userScale <= 0f => "Auto" mode based on screenWidthDp
 * - userScale > 0f  => user's chosen scale clamped safely to [0.75f, 1.10f]
 */
@Composable
fun UniversalPosTheme(userScale: Float = 0f, content: @Composable () -> Unit) {
    val baseDensity = LocalDensity.current
    val widthDp = LocalConfiguration.current.screenWidthDp
    val autoScale = when {
        widthDp < 360 -> 0.86f
        widthDp < 405 -> 0.92f
        widthDp < 445 -> 0.96f
        else -> 1.0f
    }
    val effectiveScale = (if (userScale <= 0f) autoScale else userScale).coerceIn(0.75f, 1.10f)
    val clampedDensity = Density(
        density = baseDensity.density,
        fontScale = effectiveScale
    )
    CompositionLocalProvider(LocalDensity provides clampedDensity) {
        MaterialTheme(
            colorScheme = BmDarkScheme,
            content = content
        )
    }
}
