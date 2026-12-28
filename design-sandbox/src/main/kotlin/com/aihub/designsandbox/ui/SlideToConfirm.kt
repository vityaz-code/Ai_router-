package com.aihub.designsandbox.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/** Доля пути, после которой отпускание означает согласие. */
const val CONFIRM_AT = 0.9f

/**
 * Необратимое действие: бегунок надо довести до конца и отпустить. Случайное касание ничего не делает.
 * Взятый бегунок - прозрачное стекло, в конце пути он сливается с пройденной дорожкой в сплошную капсулу.
 * Для TalkBack, Switch Access и клавиатуры это обычная кнопка: жест там недоступен.
 */
@Composable
fun SlideToConfirm(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onConfirm: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val taken = with(LocalDensity.current) { (THUMB + 8.dp).roundToPx() } // бегунок и поля
    val effects = LocalEffects.current
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    val progress = remember { Animatable(0f) }
    val clear = remember { Animatable(0f) }
    val fuse = remember { Animatable(0f) }
    val done by remember { derivedStateOf { progress.value >= CONFIRM_AT } }
    LaunchedEffect(done, effects) {
        val target = if (done) 1f else 0f
        if (effects.merge) fuse.animateTo(target, tween(effects.mergeMillis)) else fuse.snapTo(target)
    }
    var travel by remember { mutableIntStateOf(1) }

    fun confirm() {
        haptics.confirm()
        onConfirm()
    }
    fun back() = scope.launch { if (effects.motion) progress.animateTo(0f, effects.settle()) else progress.snapTo(0f) }

    val drag = rememberDraggableState { dx ->
        val next = (progress.value + dx / travel).coerceIn(0f, 1f)
        if (next >= CONFIRM_AT != progress.value >= CONFIRM_AT) haptics.threshold()
        scope.launch { progress.snapTo(next) }
    }
    val fill = if (enabled) scheme.error else scheme.outline
    val onFill = if (enabled) scheme.onError else scheme.surface
    Box(
        modifier.fillMaxWidth().onSizeChanged { travel = maxOf(1, it.width - taken) }.glass(CircleShape, scheme.surfaceContainerHigh)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                if (enabled) onClick { confirm(); true } else disabled()
            }
            .onKeyEvent {
                val pressed = enabled && it.type == KeyEventType.KeyUp && (it.key == Key.Enter || it.key == Key.DirectionCenter)
                if (pressed) confirm()
                pressed
            }
            .focusable(enabled)
            .drawBehind { // пройденный путь
                val inset = 4.dp.toPx()
                val width = progress.value.coerceAtLeast(0f) * travel + THUMB.toPx()
                drawRoundRect(fill, Offset(inset, inset), Size(width, size.height - inset * 2), CornerRadius(size.height / 2 - inset), alpha = 0.22f + 0.78f * fuse.value)
            }
            .heightIn(min = 56.dp),
        Alignment.CenterStart,
    ) {
        Text(
            text,
            Modifier.fillMaxWidth().padding(start = THUMB + 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp)
                .graphicsLayer { alpha = (1f - progress.value.coerceIn(0f, 1f) * 0.6f) * (1f - fuse.value) },
            color = if (enabled) scheme.onSurface else scheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center,
        )
        Box(
            Modifier.padding(4.dp).offset { IntOffset((progress.value * travel).roundToInt(), 0) }
                .testTag("thumb").systemGestureExclusion()
                .then(if (enabled) Modifier.grip(clear) else Modifier)
                .draggable(
                    drag, Orientation.Horizontal, enabled,
                    onDragStopped = {
                        if (progress.value >= CONFIRM_AT) confirm()
                        back()
                    },
                )
                .size(THUMB, 48.dp)
                .drawBehind {
                    val glass = if (effects.merge) clear.value.coerceIn(0f, 1f) * (1f - fuse.value) else 0f
                    val area = Rect(Offset.Zero, size).inflate((2f * glass).dp.toPx())
                    val shape = capsule(area)
                    if (effects.depth) {
                        dropBody(shape, area, glass, SolidColor(fill), scheme.surfaceContainerHigh, fill)
                        dropRim(shape, area, glass, fill, effects.rim * (1f - fuse.value))
                    } else dropPlain(shape, fill, fill)
                    // Шеврон превращается в галочку, когда путь пройден. На прозрачном стекле он цветной.
                    val unit = 6.dp.toPx()
                    val mark = Path().apply {
                        if (done) {
                            moveTo(center.x - unit * 1.2f, center.y); lineTo(center.x - unit * 0.3f, center.y + unit)
                            lineTo(center.x + unit * 1.3f, center.y - unit)
                        } else for (x in listOf(-unit, unit * 0.3f)) {
                            moveTo(center.x + x, center.y - unit); lineTo(center.x + x + unit, center.y); lineTo(center.x + x, center.y + unit)
                        }
                    }
                    drawPath(mark, lerp(onFill, fill, glass), style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                },
        )
    }
}

private val THUMB = 56.dp
