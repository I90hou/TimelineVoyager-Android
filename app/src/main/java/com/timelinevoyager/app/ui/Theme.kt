// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

data class TvPalette(
    val bg: Color,
    val surface: Color,
    val surface2: Color,
    val surface3: Color,
    val surface4: Color,
    val accent: Color,
    val accentDim: Color,
    val onAccent: Color,
    val accent2: Color,
    val text: Color,
    val text2: Color,
    val text3: Color,
    val warn: Color,
    val danger: Color,
    val success: Color,
    val outline: Color
)

val DarkTvPalette = TvPalette(
    bg = Color(0xFF000000),
    surface = Color(0xFF141518),
    surface2 = Color(0xFF1B1C20),
    surface3 = Color(0xFF25272C),
    surface4 = Color(0xFF30333A),
    accent = Color(0xFFA8C7FA),
    accentDim = Color(0xFF25344D),
    onAccent = Color(0xFF062E6F),
    accent2 = Color(0xFF7CD4FD),
    text = Color(0xFFF5F6F8),
    text2 = Color(0xFFA9ADB4),
    text3 = Color(0xFF6E7279),
    warn = Color(0xFFFFB020),
    danger = Color(0xFFFF6B6B),
    success = Color(0xFF8BE28B),
    outline = Color(0xFF2E3036)
)

val LightTvPalette = TvPalette(
    bg = Color(0xFFF7F4F0),
    surface = Color(0xFFFFFFFF),
    surface2 = Color(0xFFF1EEE9),
    surface3 = Color(0xFFE4DFD8),
    surface4 = Color(0xFFD2CCC4),
    accent = Color(0xFF2F5F93),
    accentDim = Color(0xFFDCE7F5),
    onAccent = Color(0xFFFFFFFF),
    accent2 = Color(0xFF2B7E9E),
    text = Color(0xFF1B1D21),
    text2 = Color(0xFF5C626B),
    text3 = Color(0xFF8A8F97),
    warn = Color(0xFFA96200),
    danger = Color(0xFFC53B3B),
    success = Color(0xFF2D7A36),
    outline = Color(0xFFD9D2C9)
)

private val LocalTvPalette = staticCompositionLocalOf { DarkTvPalette }

object TvColors {
    val bg: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.bg
    val surface: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.surface
    val surface2: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.surface2
    val surface3: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.surface3
    val surface4: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.surface4
    val accent: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.accent
    val accentDim: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.accentDim
    val onAccent: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.onAccent
    val accent2: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.accent2
    val text: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.text
    val text2: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.text2
    val text3: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.text3
    val warn: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.warn
    val danger: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.danger
    val success: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.success
    val outline: Color @Composable @ReadOnlyComposable get() = LocalTvPalette.current.outline
}

private fun tvColorScheme(palette: TvPalette, dark: Boolean) =
    if (dark) {
        darkColorScheme(
            primary = palette.accent,
            onPrimary = palette.onAccent,
            primaryContainer = palette.accentDim,
            onPrimaryContainer = palette.accent,
            secondary = palette.accent2,
            onSecondary = palette.onAccent,
            background = palette.bg,
            onBackground = palette.text,
            surface = palette.surface,
            onSurface = palette.text,
            surfaceVariant = palette.surface2,
            onSurfaceVariant = palette.text2,
            outline = palette.outline,
            error = palette.danger,
            onError = Color(0xFF2B0000)
        )
    } else {
        lightColorScheme(
            primary = palette.accent,
            onPrimary = palette.onAccent,
            primaryContainer = palette.accentDim,
            onPrimaryContainer = palette.accent,
            secondary = palette.accent2,
            onSecondary = palette.onAccent,
            background = palette.bg,
            onBackground = palette.text,
            surface = palette.surface,
            onSurface = palette.text,
            surfaceVariant = palette.surface2,
            onSurfaceVariant = palette.text2,
            outline = palette.outline,
            error = palette.danger,
            onError = Color.White
        )
    }

private val tvTypography = Typography(
    headlineSmall = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
    titleLarge = TextStyle(fontSize = 19.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 22.sp),
    bodyMedium = TextStyle(fontSize = 13.5.sp, lineHeight = 19.sp),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 17.sp),
    labelLarge = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium),
    labelMedium = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium)
)

@Composable
fun TvTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val palette = if (darkTheme) DarkTvPalette else LightTvPalette
    CompositionLocalProvider(LocalTvPalette provides palette) {
        MaterialTheme(
            colorScheme = tvColorScheme(palette, darkTheme),
            typography = tvTypography,
            content = content
        )
    }
}
