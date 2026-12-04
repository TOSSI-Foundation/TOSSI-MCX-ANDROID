// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** The product name as every screen writes it: TOSSI always in capitals. */
const val PRODUCT_NAME = "TOSSI Core MCX"

/** Talking is always the same green and listening the same blue, whatever the theme. */
object PttColors {
    val Talking = Color(0xFF2E7D32)
    val Waiting = Color(0xFFF9A825)
    val Idle = Color(0xFF1565C0)
}

/** The TOSSI brand colours (the launcher icon's navy and teal). */
object TossiColors {
    val Navy = Color(0xFF0B2545)
    val Teal = Color(0xFF13A89E)
    val Online = Color(0xFF2E7D32)
    val Connecting = Color(0xFFF9A825)
    val Offline = Color(0xFF8A94A6)
}

/** Emergency surfaces: red in both themes, with text that stays readable on them in light and dark. */
object EmergencyColors {
    val Red = Color(0xFFC62828)

    val container: Color
        @Composable @ReadOnlyComposable get() = if (isSystemInDarkTheme()) Color(0xFF5C1414) else Color(0xFFFFEBEE)

    val onContainer: Color
        @Composable @ReadOnlyComposable get() = if (isSystemInDarkTheme()) Color(0xFFFFDAD6) else Color(0xFFB71C1C)

    /** A past (ended) emergency: muted, still readable. */
    val muted: Color
        @Composable @ReadOnlyComposable get() = if (isSystemInDarkTheme()) Color(0xFFD8B4B0) else Color(0xFF5F6368)
}

private val LightScheme = lightColorScheme(
    primary = TossiColors.Navy,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD6E3FF),
    onPrimaryContainer = Color(0xFF001B3D),
    secondary = Color(0xFF006A63),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFC9F0EB),
    onSecondaryContainer = Color(0xFF00201D),
    tertiary = Color(0xFF6A5778),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFF2DAFF),
    onTertiaryContainer = Color(0xFF251431),
    background = Color(0xFFF6F8FB),
    onBackground = Color(0xFF191C20),
    surface = Color(0xFFF6F8FB),
    onSurface = Color(0xFF191C20),
    surfaceVariant = Color(0xFFDFE3EB),
    onSurfaceVariant = Color(0xFF43474E),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF0F3F8),
    surfaceContainer = Color(0xFFEAEEF4),
    surfaceContainerHigh = Color(0xFFE4E8EF),
    surfaceContainerHighest = Color(0xFFDEE3EA),
    outline = Color(0xFF73777F),
    outlineVariant = Color(0xFFC3C7CF),
)

private val DarkScheme = darkColorScheme(
    primary = Color(0xFF5ED8CC),
    onPrimary = Color(0xFF003732),
    primaryContainer = Color(0xFF005049),
    onPrimaryContainer = Color(0xFF7DF5E8),
    secondary = Color(0xFFA9C7FF),
    onSecondary = Color(0xFF003063),
    secondaryContainer = Color(0xFF1C3A5E),
    onSecondaryContainer = Color(0xFFD6E3FF),
    tertiary = Color(0xFFD6BEE4),
    onTertiary = Color(0xFF3B2948),
    tertiaryContainer = Color(0xFF523F5F),
    onTertiaryContainer = Color(0xFFF2DAFF),
    background = Color(0xFF0A1424),
    onBackground = Color(0xFFE1E2E8),
    surface = Color(0xFF0A1424),
    onSurface = Color(0xFFE1E2E8),
    surfaceVariant = Color(0xFF2A3446),
    onSurfaceVariant = Color(0xFFC3C7CF),
    surfaceContainerLowest = Color(0xFF060E1B),
    surfaceContainerLow = Color(0xFF111C2E),
    surfaceContainer = Color(0xFF152134),
    surfaceContainerHigh = Color(0xFF1C283C),
    surfaceContainerHighest = Color(0xFF243146),
    outline = Color(0xFF8D9199),
    outlineVariant = Color(0xFF43474E),
)

private val TossiShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
)

/** The TOSSI look in light and dark: the brand's navy and teal, not the wallpaper's colours. */
@Composable
fun TossiMcxTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkScheme else LightScheme,
        shapes = TossiShapes,
        content = content,
    )
}
