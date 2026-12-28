package dev.aihub.mobile.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/** Шкала с делениями 0..count-1. Под пальцем линия прогибается, каждое деление щёлкает. */
@Composable
fun TactileSlider(value: Int, count: Int, label: String, state: String, modifier: Modifier = Modifier, onChange: (Int) -> Unit) {
    if (count < 2) return
    val scheme = MaterialTheme.colorScheme
    val effects = LocalEffects.current
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    val last = count - 1
    val change by rememberUpdatedState(onChange)
    val current by rememberUpdatedState(value.coerceIn(0, last))
    var width by remember { mutableIntStateOf(1) }
    var held by remember { mutableStateOf(false) }
    var finger by remember { mutableFloatStateOf(0f) } // 0..1, пока шкалу ведут
    val bend = remember { Animatable(0f) }

    fun choose(step: Int) {
        val next = step.coerceIn(0, last)
        if (next == current) return
        haptics.tick()
        change(next)
    }
    fun press(down: Boolean) {
        if (effects.motion) scope.launch { bend.animateTo(if (down) 1f else 0f, spring(dampingRatio = 0.45f, stiffness = 500f)) }
    }
    fun at(x: Float) = (x / width).coerceIn(0f, 1f)

    val drag = rememberDraggableState { dx ->
        finger = (finger + dx / width).coerceIn(0f, 1f)
        choose((finger * last).roundToInt())
    }
    Spacer(
        modifier.fillMaxWidth().height(48.dp).onSizeChanged { width = maxOf(1, it.width) }.systemGestureExclusion()
            .progressSemantics(current.toFloat(), 0f..last.toFloat(), maxOf(0, last - 1))
            .semantics {
                contentDescription = label
                stateDescription = state
                setProgress { target ->
                    val next = target.roundToInt().coerceIn(0, last)
                    if (next == current) false else { choose(next); true }
                }
            }
            .onKeyEvent {
                val step = when (it.key) {
                    Key.DirectionLeft -> -1
                    Key.DirectionRight -> 1
                    else -> return@onKeyEvent false
                }
                if (it.type == KeyEventType.KeyDown) choose(current + step)
                true
            }
            .focusable()
            .pointerInput(count) { detectTapGestures { choose((at(it.x) * last).roundToInt()) } }
            .draggable(
                drag, Orientation.Horizontal,
                onDragStarted = { finger = at(it.x); held = true; press(true) },
                onDragStopped = { held = false; press(false) },
            )
            .drawBehind {
                val inset = 10.dp.toPx()
                val line = size.width - inset * 2
                val x = inset + line * (if (held) finger else current.toFloat() / last)
                val reach = 56.dp.toPx()
                val depth = 9.dp.toPx() * bend.value
                /** Прогиб линии в точке: плавный колокол вокруг бегунка. */
                fun y(at: Float): Float {
                    val away = ((at - x) / reach).coerceIn(-1f, 1f)
                    return center.y + depth * (1f + cos(away * PI.toFloat())) / 2f
                }
                fun curve(from: Float, to: Float) = Path().apply {
                    moveTo(from, y(from))
                    var at = from
                    while (at < to) { at = minOf(at + 4.dp.toPx(), to); lineTo(at, y(at)) }
                }
                val stroke = Stroke(3.dp.toPx(), cap = StrokeCap.Round)
                drawPath(curve(inset, inset + line), scheme.outline, style = stroke)
                if (x > inset) drawPath(curve(inset, x), scheme.primary, style = stroke)
                if (count <= 40) for (i in 0..last) {
                    val mark = inset + line * i / last
                    drawLine(if (mark <= x) scheme.primary else scheme.outline, Offset(mark, y(mark) - 7.dp.toPx()), Offset(mark, y(mark) - 3.dp.toPx()), 1.5.dp.toPx())
                }
                val thumb = Size(12.dp.toPx(), 26.dp.toPx())
                drawRoundRect(scheme.primary, Offset(x - thumb.width / 2, y(x) - thumb.height / 2), thumb, CornerRadius(4.dp.toPx()))
            },
    )
}

/** Та же линия только для чтения: доля от 0 до 1. goal - засечка цели. */
@Composable
fun ScaleBar(share: Float, modifier: Modifier = Modifier, goal: Float? = null) {
    val scheme = MaterialTheme.colorScheme
    val value = share.coerceIn(0f, 1f)
    Spacer(
        modifier.fillMaxWidth().height(10.dp).progressSemantics(value).drawBehind {
            val stroke = 3.dp.toPx()
            val y = center.y
            drawLine(scheme.outlineVariant, Offset(stroke, y), Offset(size.width - stroke, y), stroke, StrokeCap.Round)
            if (value > 0f) drawLine(scheme.primary, Offset(stroke, y), Offset(stroke + (size.width - stroke * 2) * value, y), stroke, StrokeCap.Round)
            goal?.let {
                val x = stroke + (size.width - stroke * 2) * it.coerceIn(0f, 1f)
                drawLine(scheme.onSurface, Offset(x, 0f), Offset(x, size.height), 2.dp.toPx())
            }
        },
    )
}
