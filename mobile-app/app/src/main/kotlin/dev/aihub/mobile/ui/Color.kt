package dev.aihub.mobile.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import dev.aihub.core.Department

/** Акцент на одном фоне: main - кнопки и линза, on - текст на них, soft и onSoft - мягкая заливка. */
class Tone(val main: Color, val on: Color, val soft: Color, val onSoft: Color)

/** Один акцент на раздел. Поменять цвет раздела можно только здесь, контраст проверит ThemeTest. */
enum class Accent(val light: Tone, val dark: Tone) {
    CODING(
        Tone(Color(0xFF0B6175), Color.White, Color(0xFFC3DDE4), Color(0xFF06333E)),
        Tone(Color(0xFF6BC9DE), Color(0xFF06242C), Color(0xFF17414C), Color(0xFFD3EEF5)),
    ),
    STUDY(
        Tone(Color(0xFF1D4FC4), Color.White, Color(0xFFCBD8F5), Color(0xFF0D2A6B)),
        Tone(Color(0xFF8FB2FF), Color(0xFF0B1D47), Color(0xFF213A73), Color(0xFFDDE7FF)),
    ),
    DAILY(
        Tone(Color(0xFF864600), Color.White, Color(0xFFEAD8C0), Color(0xFF4A2600)),
        Tone(Color(0xFFF3B04D), Color(0xFF2E1C00), Color(0xFF4F3710), Color(0xFFFBE6C4)),
    ),
    /** Служебный раздел: без цвета, самый высокий контраст. */
    CONNECTIONS(
        Tone(Color(0xFF2A3137), Color.White, Color(0xFFCFD6DB), Color(0xFF14181B)),
        Tone(Color(0xFFD3DADF), Color(0xFF14181B), Color(0xFF38414A), Color(0xFFE8ECEE)),
    );

    companion object {
        fun of(department: Department) = when (department) {
            Department.CODING -> CODING
            Department.STUDY -> STUDY
            Department.DAILY -> DAILY
        }
    }
}

/** Холодный светлый камень. */
private val Stone = lightColorScheme(
    background = Color(0xFFE6EAED), onBackground = Color(0xFF14181B),
    surface = Color(0xFFE6EAED), onSurface = Color(0xFF14181B),
    onSurfaceVariant = Color(0xFF465057), surfaceVariant = Color(0xFFD8DEE2),
    surfaceContainerLowest = Color(0xFFF5F7F8), surfaceContainerLow = Color(0xFFF5F7F8),
    surfaceContainer = Color(0xFFF5F7F8), surfaceContainerHigh = Color(0xFFD8DEE2),
    surfaceContainerHighest = Color(0xFFD8DEE2),
    outline = Color(0xFF6B7780), outlineVariant = Color(0xFFBFC8CE),
    error = Color(0xFFB0232A), onError = Color.White,
    errorContainer = Color(0xFFF2D3D3), onErrorContainer = Color(0xFF6A1015),
)

/** Графит. */
private val Graphite = darkColorScheme(
    background = Color(0xFF14171A), onBackground = Color(0xFFE8ECEE),
    surface = Color(0xFF14171A), onSurface = Color(0xFFE8ECEE),
    onSurfaceVariant = Color(0xFFA9B3BA), surfaceVariant = Color(0xFF2A3035),
    surfaceContainerLowest = Color(0xFF1E2327), surfaceContainerLow = Color(0xFF1E2327),
    surfaceContainer = Color(0xFF1E2327), surfaceContainerHigh = Color(0xFF2A3035),
    surfaceContainerHighest = Color(0xFF2A3035),
    outline = Color(0xFF7D8992), outlineVariant = Color(0xFF353D43),
    error = Color(0xFFFF9C97), onError = Color(0xFF47090C),
    errorContainer = Color(0xFF5B2023), onErrorContainer = Color(0xFFFFDAD7),
)

fun scheme(accent: Accent, dark: Boolean): ColorScheme {
    val tone = if (dark) accent.dark else accent.light
    return (if (dark) Graphite else Stone).copy(
        primary = tone.main, onPrimary = tone.on, primaryContainer = tone.soft, onPrimaryContainer = tone.onSoft,
        secondary = tone.main, onSecondary = tone.on, secondaryContainer = tone.soft, onSecondaryContainer = tone.onSoft,
    )
}

/** Цвета результатов проверки. Отказ - это scheme.error. */
class Signals(val good: Color, val warn: Color)

fun signals(dark: Boolean) =
    if (dark) Signals(Color(0xFF7BD389), Color(0xFFF0C267)) else Signals(Color(0xFF1C642C), Color(0xFF6E4700))

/** Контраст по WCAG 2: от 1 до 21. */
fun contrast(a: Color, b: Color): Float {
    val (low, high) = listOf(a.luminance(), b.luminance()).sorted()
    return (high + 0.05f) / (low + 0.05f)
}
