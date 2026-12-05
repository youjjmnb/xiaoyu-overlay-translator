package com.gameocr.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// shadcn/UI Slate palette —— 冷调深蓝灰，深色 surface 偏深蓝（不是纯中性灰）。
val Slate50 = Color(0xFFF8FAFC)
val Slate100 = Color(0xFFF1F5F9)
val Slate200 = Color(0xFFE2E8F0)
val Slate300 = Color(0xFFCBD5E1)
val Slate400 = Color(0xFF94A3B8)
val Slate500 = Color(0xFF64748B)
val Slate600 = Color(0xFF475569)
val Slate700 = Color(0xFF334155)
val Slate800 = Color(0xFF1E293B)
val Slate900 = Color(0xFF0F172A)
val Slate950 = Color(0xFF020617)

/**
 * Slate 冷蓝灰主题。覆盖所有 Material3 surface 体系，避免默认 surfaceTint=primary
 * 导致 Card / Surface 染上紫调。
 */
// 小鱼 fast10：暖纸液化玻璃配色（仅替换色值，结构与变量名保持上游原样）
internal val SlateLight = lightColorScheme(
    primary = Color(0xFFD97757),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFF6E3D7),
    onPrimaryContainer = Color(0xFF141413),

    secondary = Color(0xFFD97706),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFF3EAD9),
    onSecondaryContainer = Color(0xFF141413),

    tertiary = Color(0xFF8A7F70),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFF0EBE0),
    onTertiaryContainer = Color(0xFF141413),

    background = Color(0xFFF5F2EA),
    onBackground = Color(0xFF141413),
    surface = Color(0xEBFFFFFF),
    onSurface = Color(0xFF141413),
    surfaceVariant = Color(0xFFEFEBE0),
    onSurfaceVariant = Color(0xFF6B655A),

    // 完整 surface tones —— 消除紫调
    surfaceTint = Color(0xFFD97757),
    surfaceBright = Color(0xFFFFFDF8),
    surfaceDim = Color(0xFFE7E2D4),
    surfaceContainer = Color(0xFFF1EDE2),
    surfaceContainerLowest = Color(0xEBFFFFFF),
    surfaceContainerLow = Color(0xFFF7F4EC),
    surfaceContainerHigh = Color(0xFFEAE4D6),
    surfaceContainerHighest = Color(0xFFE0D9C8),

    inverseSurface = Color(0xFF141413),
    inverseOnSurface = Color(0xFFF5F2EA),
    inversePrimary = Color(0xFFE8A58F),

    outline = Color(0xFFD8D2C2),
    outlineVariant = Color(0xFFE7E2D2),
    scrim = Color(0x66000000),

    error = Color(0xFFDC2626),
    onError = Color.White,
    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = Color(0xFF7F1D1D),
)

internal val SlateDark = darkColorScheme(
    primary = Color(0xFFE08A6C),
    onPrimary = Color(0xFF191613),
    primaryContainer = Color(0xFF4A3428),
    onPrimaryContainer = Color(0xFFF5EDE4),

    secondary = Color(0xFFE5A33D),
    onSecondary = Color(0xFF191613),
    secondaryContainer = Color(0xFF40382C),
    onSecondaryContainer = Color(0xFFF0E8DA),

    tertiary = Color(0xFFB8AB98),
    onTertiary = Color(0xFF191613),
    tertiaryContainer = Color(0xFF37312A),
    onTertiaryContainer = Color(0xFFEDE6D8),

    background = Color(0xFF191613),
    onBackground = Color(0xFFF0EBE2),
    surface = Color(0xFF221E19),
    onSurface = Color(0xFFF0EBE2),
    surfaceVariant = Color(0xFF2C2721),
    onSurfaceVariant = Color(0xFFB0A696),

    surfaceTint = Color(0xFFE08A6C),
    surfaceBright = Color(0xFF2E2924),
    surfaceDim = Color(0xFF14110E),
    surfaceContainer = Color(0xFF242019),
    surfaceContainerLowest = Color(0xFF14110E),
    surfaceContainerLow = Color(0xFF201C17),
    surfaceContainerHigh = Color(0xFF2C2721),
    surfaceContainerHighest = Color(0xFF38322A),

    inverseSurface = Color(0xFFF0EBE2),
    inverseOnSurface = Color(0xFF141413),
    inversePrimary = Color(0xFF8A4B36),

    outline = Color(0xFF4A4438),
    outlineVariant = Color(0xFF37332B),
    scrim = Color(0x99000000),

    error = Color(0xFFEF4444),
    onError = Slate950,
    errorContainer = Color(0xFF7F1D1D),
    onErrorContainer = Color(0xFFFECACA),
)

/** 主题模式：值与 [com.gameocr.app.data.ThemeModePrefs] 中的常量对应。 */
object ThemeMode {
    const val FOLLOW_SYSTEM = 0
    const val LIGHT = 1
    const val DARK = 2
}

@Composable
fun GameOcrTheme(
    themeMode: Int = ThemeMode.FOLLOW_SYSTEM,
    content: @Composable () -> Unit
) {
    val darkTheme = when (themeMode) {
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
        else -> isSystemInDarkTheme()
    }
    MaterialTheme(
        colorScheme = if (darkTheme) SlateDark else SlateLight,
        content = content
    )
}
