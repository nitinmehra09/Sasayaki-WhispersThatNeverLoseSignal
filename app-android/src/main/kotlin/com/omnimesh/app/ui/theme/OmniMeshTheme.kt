package com.omnimesh.app.ui.theme

import android.app.Activity
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

/**
 * Refined industrial-precision color tokens (zero violet/lavender):
 * warm alabaster light canvas, deep obsidian dark canvas, crisp hairlines,
 * and emerald-teal primary accent.
 */
private val NormalLightColorScheme =
    lightColorScheme(
        primary = Color(0xFF0B6B64),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFDCF2EE),
        onPrimaryContainer = Color(0xFF063A36),
        secondary = Color(0xFF4B5563),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFECEEE9),
        onSecondaryContainer = Color(0xFF1F242B),
        background = Color(0xFFF6F7F4),
        onBackground = Color(0xFF111316),
        surface = Color(0xFFFFFFFF),
        onSurface = Color(0xFF111316),
        surfaceVariant = Color(0xFFEDEFE9),
        onSurfaceVariant = Color(0xFF525A65),
        outline = Color(0xFFD0D4CD),
        outlineVariant = Color(0xFFE3E6DF),
        error = Color(0xFFB91C1C),
        onError = Color(0xFFFFFFFF),
    )

private val NormalDarkColorScheme =
    darkColorScheme(
        primary = Color(0xFF2DD4BF),
        onPrimary = Color(0xFF042F2E),
        primaryContainer = Color(0xFF0F3D39),
        onPrimaryContainer = Color(0xFFCCFBF1),
        secondary = Color(0xFF9CA3AF),
        onSecondary = Color(0xFF111418),
        secondaryContainer = Color(0xFF1A2028),
        onSecondaryContainer = Color(0xFFE5E7EB),
        background = Color(0xFF0A0D10),
        onBackground = Color(0xFFF2F4F7),
        surface = Color(0xFF12161C),
        onSurface = Color(0xFFF2F4F7),
        surfaceVariant = Color(0xFF1B212A),
        onSurfaceVariant = Color(0xFF9AA4B2),
        outline = Color(0xFF2C3440),
        outlineVariant = Color(0xFF1F2630),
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
