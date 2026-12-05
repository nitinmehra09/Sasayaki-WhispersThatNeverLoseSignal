package com.omnimesh.app.ui.theme

import android.app.Activity
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

/** The website and app use the same soft blue and white palette in light mode. */
private val NormalLightColorScheme =
    lightColorScheme(
        primary = Color(0xFF315778),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFD6E6F2),
        onPrimaryContainer = Color(0xFF142B42),
        secondary = Color(0xFF4E657A),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFE4EDF5),
        onSecondaryContainer = Color(0xFF21384D),
        tertiary = Color(0xFF476783),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFD6E6F2),
        onTertiaryContainer = Color(0xFF142B42),
        background = Color(0xFFF2F7FB),
        onBackground = Color(0xFF182C3E),
        surface = Color(0xFFFFFFFF),
        onSurface = Color(0xFF182C3E),
        surfaceVariant = Color(0xFFE4EDF5),
        onSurfaceVariant = Color(0xFF445A70),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFF2F7FB),
        surfaceContainer = Color(0xFFEAF2F9),
        surfaceContainerHigh = Color(0xFFE4EDF5),
        surfaceContainerHighest = Color(0xFFD6E6F2),
        outline = Color(0xFF697F92),
        outlineVariant = Color(0xFFCFDFEC),
        inverseSurface = Color(0xFF23384B),
        inverseOnSurface = Color(0xFFF2F7FB),
        inversePrimary = Color(0xFF8DB4D6),
        error = Color(0xFFB91C1C),
        onError = Color(0xFFFFFFFF),
    )

private val NormalDarkColorScheme =
    darkColorScheme(
        primary = Color(0xFFE6E6E6),
        onPrimary = Color(0xFF0D0D0D),
        primaryContainer = Color(0xFF2B2B2B),
        onPrimaryContainer = Color(0xFFF2F2F2),
        secondary = Color(0xFFB8B8B8),
        onSecondary = Color(0xFF161616),
        secondaryContainer = Color(0xFF252525),
        onSecondaryContainer = Color(0xFFE6E6E6),
        tertiary = Color(0xFFC5C5C5),
        onTertiary = Color(0xFF161616),
        tertiaryContainer = Color(0xFF2B2B2B),
        onTertiaryContainer = Color(0xFFF2F2F2),
        background = Color(0xFF0D0D0D),
        onBackground = Color(0xFFE6E6E6),
        surface = Color(0xFF161616),
        onSurface = Color(0xFFE6E6E6),
        surfaceVariant = Color(0xFF2B2B2B),
        onSurfaceVariant = Color(0xFFB8B8B8),
        surfaceContainerLowest = Color(0xFF0D0D0D),
        surfaceContainerLow = Color(0xFF1C1C1C),
        surfaceContainer = Color(0xFF202020),
        surfaceContainerHigh = Color(0xFF252525),
        surfaceContainerHighest = Color(0xFF2B2B2B),
        outline = Color(0xFF8E8E8E),
        outlineVariant = Color(0xFF3C3C3C),
        inverseSurface = Color(0xFFE6E6E6),
        inverseOnSurface = Color(0xFF161616),
        inversePrimary = Color(0xFF3F3F3F),
        error = Color(0xFFF87171),
        onError = Color(0xFF450A0A),
    )

/**
 * High-contrast Material 3 crimson alert schemes reserved for Internet Mode (Section 7.3b).
 */
private val InternetAlertLightColorScheme =
    lightColorScheme(
        primary = Color(0xFFB91C1C),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFFEE2E2),
        onPrimaryContainer = Color(0xFF450A0A),
        secondary = Color(0xFF991B1B),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFFECACA),
        onSecondaryContainer = Color(0xFF450A0A),
        background = Color(0xFFFEF2F2),
        onBackground = Color(0xFF3F0909),
        surface = Color(0xFFFFF8F8),
        onSurface = Color(0xFF3F0909),
        surfaceVariant = Color(0xFFFECACA),
        onSurfaceVariant = Color(0xFF7F1D1D),
        outline = Color(0xFFFCA5A5),
        outlineVariant = Color(0xFFFECACA),
        error = Color(0xFF7F1D1D),
        onError = Color(0xFFFFFFFF),
    )

private val InternetAlertDarkColorScheme =
    darkColorScheme(
        primary = Color(0xFFFCA5A5),
        onPrimary = Color(0xFF450A0A),
        primaryContainer = Color(0xFF991B1B),
        onPrimaryContainer = Color(0xFFFEF2F2),
        secondary = Color(0xFFF87171),
        onSecondary = Color(0xFF450A0A),
        secondaryContainer = Color(0xFF5C1111),
        onSecondaryContainer = Color(0xFFFEF2F2),
        background = Color(0xFF230606),
        onBackground = Color(0xFFFEF2F2),
        surface = Color(0xFF320909),
        onSurface = Color(0xFFFEF2F2),
        surfaceVariant = Color(0xFF4C0F0F),
        onSurfaceVariant = Color(0xFFFECACA),
        outline = Color(0xFF7F1D1D),
        outlineVariant = Color(0xFF5C1111),
        error = Color(0xFFFECACA),
        onError = Color(0xFF450A0A),
    )

private val OmniMeshTypography =
    Typography(
        headlineLarge =
            TextStyle(
                fontSize = 32.sp,
                lineHeight = 38.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = (-0.8).sp,
            ),
        headlineMedium = TextStyle(fontSize = 24.sp, lineHeight = 30.sp, fontWeight = FontWeight.SemiBold),
        titleLarge = TextStyle(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold),
        titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
        titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
        bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.Normal),
        bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal),
        bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 17.sp, fontWeight = FontWeight.Normal),
        labelLarge = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium),
        labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
        labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium),
    )

private val OmniMeshShapes =
    Shapes(
        extraSmall = RoundedCornerShape(6.dp),
        small = RoundedCornerShape(10.dp),
        medium = RoundedCornerShape(14.dp),
        large = RoundedCornerShape(20.dp),
        extraLarge = RoundedCornerShape(26.dp),
    )

@Composable
public fun OmniMeshTheme(
    isInternetMode: Boolean = false,
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val targetScheme =
        when {
            isInternetMode && darkTheme -> InternetAlertDarkColorScheme
            isInternetMode -> InternetAlertLightColorScheme
            darkTheme -> NormalDarkColorScheme
            else -> NormalLightColorScheme
        }
    val animatedScheme = animateColorScheme(targetScheme)
    val statusBarColor = if (isInternetMode) Color(0xFFB91C1C) else animatedScheme.surface

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            @Suppress("DEPRECATION")
            window.statusBarColor = statusBarColor.toArgb()
            WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars =
                !isInternetMode &&
                !darkTheme
        }
    }

    MaterialTheme(
        colorScheme = animatedScheme,
        typography = OmniMeshTypography,
        shapes = OmniMeshShapes,
        content = content,
    )
}

@Composable
private fun animateColorScheme(target: ColorScheme): ColorScheme {
    val spec = tween<Color>(durationMillis = 250)
    val primary by animateColorAsState(target.primary, spec, label = "primary")
    val onPrimary by animateColorAsState(target.onPrimary, spec, label = "onPrimary")
    val primaryContainer by animateColorAsState(target.primaryContainer, spec, label = "primaryContainer")
    val onPrimaryContainer by animateColorAsState(target.onPrimaryContainer, spec, label = "onPrimaryContainer")
    val background by animateColorAsState(target.background, spec, label = "background")
    val onBackground by animateColorAsState(target.onBackground, spec, label = "onBackground")
    val surface by animateColorAsState(target.surface, spec, label = "surface")
    val onSurface by animateColorAsState(target.onSurface, spec, label = "onSurface")
    val surfaceVariant by animateColorAsState(target.surfaceVariant, spec, label = "surfaceVariant")
    val onSurfaceVariant by animateColorAsState(target.onSurfaceVariant, spec, label = "onSurfaceVariant")

    return target.copy(
        primary = primary,
        onPrimary = onPrimary,
        primaryContainer = primaryContainer,
        onPrimaryContainer = onPrimaryContainer,
        background = background,
        onBackground = onBackground,
        surface = surface,
        onSurface = onSurface,
        surfaceVariant = surfaceVariant,
        onSurfaceVariant = onSurfaceVariant,
    )
}
