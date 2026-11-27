package com.omnimesh.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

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
    )

@Composable
public fun OmniMeshTheme(
    isInternetMode: Boolean = false,
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val colorScheme =
        when {
            isInternetMode && darkTheme -> InternetAlertDarkColorScheme
            isInternetMode -> InternetAlertLightColorScheme
            darkTheme -> NormalDarkColorScheme
            else -> NormalLightColorScheme
        }

    MaterialTheme(
        colorScheme = colorScheme,
        content = content,
    )
}
