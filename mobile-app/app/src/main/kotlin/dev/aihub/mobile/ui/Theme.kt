package dev.aihub.mobile.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.dp

val LocalSignals = staticCompositionLocalOf { signals(dark = false) }

private val HubShapes = Shapes(
    small = RoundedCornerShape(8.dp), medium = RoundedCornerShape(12.dp), large = RoundedCornerShape(16.dp),
)

/** Цвета (Color.kt), шрифты (Type.kt), движение (Motion.kt). Акцент меняется сразу, без анимации всего дерева. */
@Composable
fun HubTheme(
    accent: Accent = Accent.CONNECTIONS,
    effects: Effects = rememberEffects(),
    dark: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) = CompositionLocalProvider(LocalEffects provides effects, LocalSignals provides signals(dark)) {
    MaterialTheme(remember(accent, dark) { scheme(accent, dark) }, HubShapes, HubType, content)
}
