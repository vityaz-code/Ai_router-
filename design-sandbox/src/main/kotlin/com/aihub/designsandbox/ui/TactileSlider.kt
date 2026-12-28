package com.aihub.designsandbox.ui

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
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/** Шкала с делениями 0..count-1. Под пальцем линия прогибается, а стеклянный бегунок светлеет и увеличивает её. */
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
    val clear = remember { Animatable(0f) }
    val place = remember { Animatable(current.toFloat() / last) } // где нарисован бегунок
    LaunchedEffect(current, last, held, effects) { // отпущенный бегунок доезжает до деления
        val target = current.toFloat() / last
        if (!held) { if (effects.motion) place.animateTo(target, effects.settle()) else place.snapTo(target) }
    }
    val margin = with(LocalDensity.current) { MARGIN.toPx() }

    fun choose(step: Int) {
        val next = step.coerceIn(0, last)
        if (next == current) return
        haptics.tick()
        change(next)
    }
    fun press(down: Boolean) {
        if (effects.motion) scope.launch { bend.animateTo(if (down) 1f else 0f, spring(dampingRatio = 0.45f, stiffness = 500f)) }
    }
    fun line() = (width - margin * 2).coerceAtLeast(1f)
    fun at(x: Float) = ((x - margin) / line()).coerceIn(0f, 1f)
    fun lead(to: Float) {
        finger = to
        scope.launch { place.snapTo(to) }
    }

    val drag = rememberDraggableState { dx ->
        lead((finger + dx / line()).coerceIn(0f, 1f))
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
            .grip(clear)
            .pointerInput(count) { detectTapGestures { choose((at(it.x) * last).roundToInt()) } }
            .draggable(
                drag, Orientation.Horizontal,
                onDragStarted = { held = true; lead(at(it.x)); press(true) },
                onDragStopped = { held = false; press(false) },
            )
            .drawBehind {
                val inset = margin
                val line = line()
                val x = inset + line * place.value.coerceIn(0f, 1f)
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
                fun ruler() {
                    val stroke = Stroke(3.dp.toPx(), cap = StrokeCap.Round)
                    drawPath(curve(inset, inset + line), scheme.outline, style = stroke)
                    if (x > inset) drawPath(curve(inset, x), scheme.primary, style = stroke)
                    if (count <= 40) for (i in 0..last) {
                        val mark = inset + line * i / last
                        drawLine(if (mark <= x) scheme.primary else scheme.outline, Offset(mark, y(mark) - 7.dp.toPx()), Offset(mark, y(mark) - 3.dp.toPx()), 1.5.dp.toPx())
                    }
                }
                ruler()
                val lifted = if (effects.merge) clear.value.coerceIn(0f, 1f) else 0f
                val half = Offset((13f + 5f * lifted).dp.toPx(), (10f + 4f * lifted).dp.toPx())
                val middle = Offset(x, y(x))
                val thumb = Rect(middle - half, middle + half)
                val shape = capsule(thumb)
                if (effects.depth) {
                    dropBody(shape, thumb, lifted, pill(thumb.top, thumb.bottom), scheme.surfaceContainerHigh, scheme.primary)
                    // Сквозь прозрачный бегунок видна та же шкала, вдвое крупнее.
                    if (lifted > 0f) clipPath(shape) { scale(2f, middle) { drawIntoCanvas { canvas ->
                        canvas.saveLayer(thumb, Paint().apply { alpha = lifted })
                        ruler()
                        canvas.restore()
                    } } }
                    dropRim(shape, thumb, lifted, scheme.primary, effects.rim)
                } else dropPlain(shape, scheme.primaryContainer, scheme.primary)
            },
    )
}

/** Поля шкалы: у края взятый бегунок помещается целиком. */
private val MARGIN = 20.dp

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
