package dev.aihub.mobile.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.unit.dp

private val HubShapes = Shapes(
    small = RoundedCornerShape(8.dp), medium = RoundedCornerShape(12.dp), large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(28.dp), // нижняя панель: повторяет капсулу линзы
)

/** Цвета (Color.kt), шрифты (Type.kt), движение (Motion.kt). Тема всегда тёмная, системная настройка её не меняет. */
@Composable
fun HubTheme(effects: Effects = rememberEffects(), content: @Composable () -> Unit) =
    CompositionLocalProvider(LocalEffects provides effects) { MaterialTheme(HubColors, HubShapes, HubType, content) }
