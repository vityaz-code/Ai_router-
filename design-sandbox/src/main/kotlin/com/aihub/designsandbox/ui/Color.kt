package com.aihub.designsandbox.ui

import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

private val Base = Color(0xFF0E1621)
internal val Raised = Color(0xFF17212B)
private val High = Color(0xFF1F2B37)
private val Hairline = Color(0xFF2B3A4A)
private val Text = Color(0xFFF5F7FA)
private val Quiet = Color(0xFF8E9BAE)
internal val Steel = Color(0xFF5288C1)
internal val Slate = Color(0xFF4A6B8A)

/**
 * Одна тема: глубокий синий без неона. Steel - ссылки, шкалы и кромки, Slate - заливка кнопок и линзы:
 * светлый текст читается только на ней. Контраст проверяет ThemeTest.
 */
val HubColors = darkColorScheme(
    primary = Steel, onPrimary = Base, primaryContainer = Slate, onPrimaryContainer = Text, inversePrimary = Slate,
    secondary = Steel, onSecondary = Base, secondaryContainer = Slate, onSecondaryContainer = Text,
    tertiary = Steel, onTertiary = Base, tertiaryContainer = Slate, onTertiaryContainer = Text,
    background = Base, onBackground = Text, surface = Base, onSurface = Text, surfaceTint = Steel,
    surfaceVariant = High, onSurfaceVariant = Quiet, inverseSurface = Text, inverseOnSurface = Base,
    surfaceDim = Base, surfaceBright = High, surfaceContainerLowest = Base, surfaceContainerLow = Raised,
    surfaceContainer = Raised, surfaceContainerHigh = High, surfaceContainerHighest = High,
    outline = Color(0xFF6B7C8F), outlineVariant = Hairline,
    error = Color(0xFFEF8A85), onError = Color(0xFF3A0B0D),
    errorContainer = Color(0xFF4A2329), onErrorContainer = Color(0xFFFFDAD7),
)

/** Steel, разбавленный светом: мелкий текст ссылок на стекле самим Steel не дотягивает до 4,5:1. */
val LinkText = Color(0xFF719DCC)

/** Кнопка и линза: сверху чуть светлее, снизу темнее. Середина - Slate. */
internal val PillTop = Color(0xFF527497)
internal val PillBottom = Color(0xFF3F5D7A)

/** Кнопка-клавиша: углубление под колпачком и кромка колпачка. */
internal val Cavity = Color(0xFF0A111A)
internal val GlassEdge = Color(0xFF4F6B88)

/** Самые светлые точки фона. Дальше они растворяются в Base. */
internal val WashTop = Color(0xFF1D3045)
internal val WashSide = Color(0xFF17293C)

/** Свет фона с силой strength: 0 - ровный фон, 1 - как в приложении. */
internal fun wash(color: Color, strength: Float): Color {
    fun mix(from: Float, to: Float) = (from + (to - from) * strength).coerceIn(0f, 1f)
    return Color(mix(Base.red, color.red), mix(Base.green, color.green), mix(Base.blue, color.blue))
}

/** Цвета результатов проверки. Отказ - это scheme.error. */
object Signals {
    val good = Color(0xFF7FBF8E)
    val warn = Color(0xFFD9B36A)
}

/** Контраст по WCAG 2: от 1 до 21. */
fun contrast(a: Color, b: Color): Float {
    val (low, high) = listOf(a.luminance(), b.luminance()).sorted()
    return (high + 0.05f) / (low + 0.05f)
}
