package dev.aihub.mobile.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Ход колпачка вниз, поля вокруг него внутри углубления и скругление. */
private val TRAVEL = 4.dp
private val GAP = 3.dp
private val CORNER = 16.dp

/** Опускание и растекание вместе. Дольше ждать нельзя: действие начинается, когда слои слились. */
private const val MERGE_MILLIS = 140

/** Доля времени, после которой стекло касается дна и капля начинает растекаться. */
private const val CONTACT = 0.3f

internal const val CAP_ALPHA = 0.62f

/**
 * Общая второстепенная кнопка: прозрачный колпачок клавиши над тёмным углублением. Под пальцем колпачок
 * опускается, и от точки касания растекается цвет, как капля между двумя стёклами: по краям он бежит
 * впереди, в середине отстаёт. Без эффектов слой один, цвет меняется сразу.
 */
@Composable
fun LayeredButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, description: String? = null, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val haptics = rememberHaptics()
    val scheme = MaterialTheme.colorScheme
    val layered = LocalEffects.current.merge && enabled
    val scope = rememberCoroutineScope()
    val merge = remember { Animatable(0f) }
    var clicking by remember { mutableStateOf(false) }
    var ticked by remember { mutableStateOf(false) }
    var touch by remember { mutableStateOf(Offset.Unspecified) } // откуда растекается капля

    LaunchedEffect(source, layered) {
        if (!layered) merge.snapTo(0f)
        source.interactions.collect {
            when (it) {
                is PressInteraction.Press -> {
                    if (!clicking) { haptics.select(); ticked = true }
                    if (layered && !clicking) {
                        touch = it.pressPosition
                        launch { merge.animateTo(1f, tween(MERGE_MILLIS, easing = LinearEasing)) }
                    }
                }
                is PressInteraction.Release, is PressInteraction.Cancel -> {
                    ticked = false
                    if (layered && !clicking) launch { merge.animateTo(0f, SPRING_BACK) }
                }
            }
        }
    }

    fun click() {
        if (clicking) return
        if (!ticked) haptics.select() // клавиатура, TalkBack или очень короткое касание
        if (!layered) return onClick()
        clicking = true
        if (!ticked) touch = Offset.Unspecified
        scope.launch {
            try {
                merge.animateTo(1f, tween(MERGE_MILLIS, easing = LinearEasing)) // короткое касание тоже показывает слияние
                onClick()
            } finally {
                clicking = false
            }
            merge.animateTo(0f, SPRING_BACK)
        }
    }

    val pressed by source.collectIsPressedAsState()
    val shape = RoundedCornerShape(CORNER)
    val look = if (layered) Modifier.keycap({ merge.value }, { touch }) else Modifier.clip(shape)
        .background(if (pressed) scheme.primaryContainer else scheme.surfaceContainerHigh)
        .border(1.dp, if (pressed) scheme.primaryContainer else if (enabled) scheme.outline else scheme.outlineVariant, shape)
    Box(
        modifier.heightIn(min = 52.dp).then(look)
            .then(if (focused) Modifier.border(2.dp, scheme.primary, shape) else Modifier)
            .clickable(source, indication = null, enabled = enabled, role = Role.Button, onClick = ::click)
            .semantics { description?.let { contentDescription = it } },
        Alignment.Center,
    ) {
        Text(
            text,
            Modifier.padding(horizontal = 22.dp, vertical = 8.dp).graphicsLayer {
                if (layered) translationY = TRAVEL.toPx() * (sink(merge.value) - 1f) / 2 // подпись нанесена на колпачок
            },
            color = if (enabled) scheme.onSurface else scheme.onSurface.copy(alpha = 0.38f),
            style = MaterialTheme.typography.labelLarge, maxLines = 1,
        )
    }
}

private val SPRING_BACK = Effects(motion = true).settle()

/** Опускание колпачка: быстро и с торможением у дна. */
private fun sink(merge: Float) = FastOutSlowInEasing.transform((merge / (CONTACT * 1.5f)).coerceIn(0f, 1f))

private fun spread(merge: Float) = ((merge - CONTACT) / (1f - CONTACT)).coerceIn(0f, 1f)

/** merge: 0 - колпачок поднят, 1 - слои слились в сплошную кнопку. Кисти создаются один раз на размер. */
private fun Modifier.keycap(merge: () -> Float, touch: () -> Offset) = drawWithCache {
    val line = 1.dp.toPx()
    val gap = GAP.toPx()
    val travel = TRAVEL.toPx()
    val corner = CORNER.toPx()
    val hole = Rect(Offset.Zero, size)
    val cap = Rect(gap, gap / 2, size.width - gap, size.height - gap / 2 - travel)
    val outline = Path().apply { addRoundRect(RoundRect(hole, CornerRadius(corner))) }
    val drop = Path()

    // Углубление: тень от верхнего края, слабый отсвет у нижнего.
    val shade = Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.55f), Color.Transparent), 0f, size.height * 0.45f)
    val lip = Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.5f), GlassEdge.copy(alpha = 0.75f)), 0f, size.height)
    val pool = Brush.radialGradient(listOf(Slate.copy(alpha = 0.38f), Color.Transparent), Offset(size.width / 2, size.height), size.width * 0.45f)
    // Колпачок: свет сверху, мягкий блик слева, кромка.
    val light = Brush.verticalGradient(listOf(SHEEN.copy(alpha = 0.2f), SHEEN.copy(alpha = 0.02f)), cap.top, cap.bottom)
    val glint = Brush.radialGradient(listOf(Color.White.copy(alpha = 0.10f), Color.Transparent), Offset(cap.left + cap.width * 0.22f, cap.top), cap.height * 0.8f)
    val edge = ShaderBrush(specular(GlassEdge, cap))

    onDrawBehind {
        val now = merge().coerceIn(0f, 1f)
        val wet = spread(now)
        val down = travel * sink(now)
        val dry = 1f - wet
        fun plate(brush: Brush, area: Rect, radius: Float, alpha: Float = 1f) = drawRoundRect(brush, area.topLeft, area.size, CornerRadius(radius), alpha = alpha)
        fun ring(brush: Brush, area: Rect, radius: Float, alpha: Float = 1f) {
            val inner = area.deflate(line / 2)
            drawRoundRect(brush, inner.topLeft, inner.size, CornerRadius(radius - line / 2), alpha = alpha, style = Stroke(line))
        }

        drawPath(outline, Cavity)
        plate(shade, hole, corner)
        plate(pool, hole, corner)
        ring(lip, hole, corner)

        translate(top = down) {
            val round = corner - gap / 2
            plate(SolidColor(Color.Black), cap.translate(0f, travel * 0.5f), round, 0.28f * (1f - sink(now))) // тень колпачка на дне
            plate(SolidColor(Raised), cap, round, CAP_ALPHA)
            plate(light, cap, round)
            plate(glint, cap, round)
            ring(edge, cap, round)
            ring(SolidColor(GlassEdge), cap.deflate(gap), round - gap, 0.28f) // край лунки на верхней грани
        }

        if (wet > 0f) clipPath(outline) {
            val center = touch().let { if (it.isSpecified) it.x.coerceIn(0f, size.width) else size.width / 2 }
            meniscus(drop, center, size, wet)
            drawPath(drop, Slate)
            if (wet < 1f) drawPath(drop, GlassEdge, alpha = dry, style = Stroke(line * 1.5f)) // светлая кромка капли
        }
    }
}

/**
 * Капля между стёклами. По верхнему и нижнему краю жидкость тянет вперёд, середина отстаёт, поэтому
 * обе боковые границы вогнуты. При wet = 1 капля закрывает всю кнопку.
 */
internal fun meniscus(path: Path, center: Float, size: Size, wet: Float) {
    val lag = size.height * 0.55f
    val reach = (maxOf(center, size.width - center) + lag) * wet
    val waist = (reach - lag * minOf(1f, wet * 2f)).coerceAtLeast(0f)
    val pull = 2 * waist - reach // вершина квадратичной кривой проходит ровно через waist
    path.rewind()
    path.moveTo(center - reach, 0f)
    path.lineTo(center + reach, 0f)
    path.quadraticTo(center + pull, size.height / 2, center + reach, size.height)
    path.lineTo(center - reach, size.height)
    path.quadraticTo(center - pull, size.height / 2, center - reach, 0f)
    path.close()
}
