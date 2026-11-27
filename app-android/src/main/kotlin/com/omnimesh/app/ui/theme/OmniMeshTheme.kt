package com.omnimesh.app.ui.theme

import android.app.Activity
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

private val NormalLightColorScheme =
    lightColorScheme(
        primary = Color(0xFF155E75),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFCFFAFE),
        onPrimaryContainer = Color(0xFF083344),
        secondary = Color(0xFF475569),
        onSecondary = Color(0xFFFFFFFF),
        background = Color(0xFFF8FAFC),
        onBackground = Color(0xFF0F172A),
        surface = Color(0xFFFFFFFF),
        onSurface = Color(0xFF0F172A),
        surfaceVariant = Color(0xFFE2E8F0),
        onSurfaceVariant = Color(0xFF334155),
        error = Color(0xFFB91C1C),
        onError = Color(0xFFFFFFFF),
    )

private val NormalDarkColorScheme =
    darkColorScheme(
        primary = Color(0xFF67E8F9),
        onPrimary = Color(0xFF083344),
        primaryContainer = Color(0xFF164E63),
        onPrimaryContainer = Color(0xFFCFFAFE),
        secondary = Color(0xFFCBD5E1),
        onSecondary = Color(0xFF1E293B),
        background = Color(0xFF0B1120),
        onBackground = Color(0xFFF1F5F9),
        surface = Color(0xFF111827),
        onSurface = Color(0xFFF1F5F9),
        surfaceVariant = Color(0xFF1E293B),
        onSurfaceVariant = Color(0xFFCBD5E1),
        error = Color(0xFFF87171),
        onError = Color(0xFF450A0A),
    )

/**
 * High-contrast Material 3 red alert schemes reserved for Internet Mode (Section 7.3b).
 */
private val InternetAlertLightColorScheme =
    lightColorScheme(
        primary = Color(0xFFB91C1C),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFFEE2E2),
        onPrimaryContainer = Color(0xFF450A0A),
        secondary = Color(0xFF991B1B),
        onSecondary = Color(0xFFFFFFFF),
        background = Color(0xFFFEF2F2),
        onBackground = Color(0xFF450A0A),
        surface = Color(0xFFFFF5F5),
        onSurface = Color(0xFF450A0A),
        surfaceVariant = Color(0xFFFECACA),
        onSurfaceVariant = Color(0xFF7F1D1D),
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
        background = Color(0xFF2B0707),
        onBackground = Color(0xFFFEF2F2),
        surface = Color(0xFF3B0A0A),
        onSurface = Color(0xFFFEF2F2),
        surfaceVariant = Color(0xFF5C1111),
        onSurfaceVariant = Color(0xFFFECACA),
        error = Color(0xFFFECACA),
        onError = Color(0xFF450A0A),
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
