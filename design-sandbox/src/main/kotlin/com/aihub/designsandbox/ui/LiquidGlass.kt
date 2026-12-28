package com.aihub.designsandbox.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Во сколько раз взятая линза увеличивает то, что под ней. */
internal const val MAGNIFY = 0.1f

/** Сколько собственного цвета остаётся у взятой линзы. */
internal const val CLEAR_TINT = 0.26f

/**
 * Пока палец на стекле, clear идёт к 1: стекло растёт и становится прозрачным. Отпущенное, оно оседает
 * в сплошную капсулу. События не забирает, поэтому нажатия, жесты и TalkBack работают как раньше.
 */
@Composable
internal fun Modifier.grip(clear: Animatable<Float, AnimationVector1D>, inside: (Offset) -> Boolean = { true }): Modifier {
    val effects by rememberUpdatedState(LocalEffects.current)
    if (!effects.merge) return this
    val scope = rememberCoroutineScope()
    val within by rememberUpdatedState(inside)
    return pointerInput(clear) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (!within(down.position)) return@awaitEachGesture
            scope.launch { clear.animateTo(1f, effects.settle()) }
            try {
                do { val event = awaitPointerEvent(PointerEventPass.Initial) } while (event.changes.any { it.pressed })
            } finally {
                scope.launch { clear.animateTo(0f, effects.settle()) }
            }
        }
    }
}

internal fun capsule(area: Rect, radius: Float = minOf(area.width, area.height) / 2) =
    Path().apply { addRoundRect(RoundRect(area, CornerRadius(radius))) }

/**
 * Тело капли. clear = 0 - сплошная капсула rest, 1 - прозрачное стекло. Под ним лежит непрозрачная base:
 * содержимое линза рисует заново и увеличенным, исходное просвечивать не должно.
 */
internal fun DrawScope.dropBody(shape: Path, area: Rect, clear: Float, rest: Brush, base: Color, halo: Color) {
    val line = 1.dp.toPx()
    drawPath(shape, halo, alpha = 0.28f, style = Stroke(5 * line)) // мягкий ободок
    if (clear > 0f) drawPath(shape, base)
    drawPath(shape, rest, alpha = 1f - (1f - CLEAR_TINT) * clear)
    if (clear > 0f) { // свет входит слева сверху
        val light = Brush.radialGradient(
            listOf(SHEEN.copy(alpha = 0.22f), SHEEN.copy(alpha = 0f)), Offset(area.left + area.width * 0.25f, area.top), area.height,
        )
        drawPath(shape, light, alpha = clear)
    }
}

/** Кромка капли. У прозрачной видна толщина стекла: вторая линия внутри и свет, выходящий справа снизу. */
internal fun DrawScope.dropRim(shape: Path, area: Rect, clear: Float, edge: Color, shine: Float) {
    val line = 1.dp.toPx()
    if (clear > 0f) {
        val inner = area.deflate(2.5f * line)
        val exit = Brush.linearGradient(
            0f to SHEEN.copy(alpha = 0.10f), 0.55f to SHEEN.copy(alpha = 0.04f), 1f to SHEEN.copy(alpha = 0.5f),
            start = area.topLeft, end = area.bottomRight,
        )
        drawPath(capsule(inner), exit, alpha = (clear * shine).coerceAtMost(1f), style = Stroke(1.5f * line))
    }
    drawPath(shape, ShaderBrush(specular(edge, area, shine)), style = Stroke(line))
}

/** Капля без объёма: заливка и ровная линия. */
internal fun DrawScope.dropPlain(shape: Path, fill: Color, edge: Color) {
    drawPath(shape, fill)
    drawPath(shape, SolidColor(edge), style = Stroke(1.dp.toPx()))
}
