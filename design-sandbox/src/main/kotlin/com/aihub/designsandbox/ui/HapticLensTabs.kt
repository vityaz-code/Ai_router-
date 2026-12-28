package com.aihub.designsandbox.ui

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

data class LensItem<T>(val value: T, val label: String, val icon: Int? = null, val enabled: Boolean = true)

/**
 * Один выбор из нескольких. По дорожке ездит линза: её можно вести пальцем, а под ней текст
 * меняет цвет ровно по краю. Взятая или едущая линза прозрачна и увеличивает, на месте - сплошная капсула. Если строка не помещается, она прокручивается, а линза переезжает по нажатию.
 */
@Composable
fun <T> HapticLensTabs(
    items: List<LensItem<T>>,
    selected: T?,
    modifier: Modifier = Modifier,
    fill: Boolean = false, // пункты делят ширину поровну, прокрутки нет
    plain: Boolean = false, // своей дорожки нет: пункты уже лежат на стекле
    onSelect: (T) -> Unit,
) {
    if (items.isEmpty()) return
    val effects = LocalEffects.current
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()
    val scheme = MaterialTheme.colorScheme
    val index = items.indexOfFirst { it.value == selected }
    val select by rememberUpdatedState(onSelect)

    val places = remember { mutableStateMapOf<Int, Rect>() }
    val position = remember { Animatable(index.toFloat()) }
    val held = remember { Animatable(0f) }
    LaunchedEffect(index, effects) {
        when {
            index < 0 -> return@LaunchedEffect
            position.value < 0 || !effects.motion -> position.snapTo(index.toFloat()) // линзы ещё не было
            else -> position.animateTo(index.toFloat(), effects.settle())
        }
    }
    LaunchedEffect(index, places[index]) { // выбранное не остаётся за краем строки
        val place = places[index] ?: return@LaunchedEffect
        if (fill) return@LaunchedEffect
        val target = (place.center.x - scroll.viewportSize / 2).roundToInt().coerceIn(0, scroll.maxValue)
        if (effects.motion) scroll.animateScrollTo(target) else scroll.scrollTo(target)
    }

    fun lens(): Rect? = if (index < 0) null else lensAt(position.value, items.size, places::get)
    val draggable = index >= 0 && items.all { it.enabled } && (fill || scroll.maxValue == 0)
    val drag = if (!draggable) Modifier else Modifier.pointerInput(items) {
        var held = false
        var passed = 0
        fun release() {
            if (!held) return
            held = false
            val target = position.value.roundToInt().coerceIn(items.indices)
            scope.launch { if (effects.motion) position.animateTo(target.toFloat(), effects.settle()) else position.snapTo(target.toFloat()) }
            select(items[target].value)
        }
        detectHorizontalDragGestures(
            onDragStart = { start ->
                held = lens()?.let { start.x in it.left..it.right } == true // ведут саму линзу
                passed = position.value.roundToInt()
            },
            onDragEnd = ::release,
            onDragCancel = ::release,
        ) { change, dx ->
            if (!held) return@detectHorizontalDragGestures
            change.consume()
            val step = lens()?.width?.coerceAtLeast(1f) ?: return@detectHorizontalDragGestures
            val next = (position.value + dx / step).coerceIn(-0.12f, items.lastIndex + 0.12f)
            scope.launch { position.snapTo(next) }
            val near = next.roundToInt().coerceIn(items.indices)
            if (near != passed) haptics.tick()
            passed = near
        }
    }

    val refracted = if (effects.refraction && Build.VERSION.SDK_INT >= 33) rememberGraphicsLayer() else null
    val shader = remember(refracted) { if (refracted != null && Build.VERSION.SDK_INT >= 33) LensShader() else null }
    val row = Modifier.selectableGroup().grip(held) { at -> lens()?.contains(at) == true }.then(drag).drawWithContent {
        drawContent()
        val rect = lens() ?: return@drawWithContent
        // На скорости линза вытягивается вдоль движения и чуть худеет.
        val stretch = if (effects.motion) (abs(position.velocity) * 0.012f).coerceAtMost(0.16f) else 0f
        val moving = (abs(position.velocity) * 0.12f).coerceAtMost(1f)
        val clear = if (effects.merge) maxOf(held.value, moving).coerceIn(0f, 1f) else 0f
        drawLens(rect.inflate(rect.width * stretch / 2, -rect.height * stretch / 4), scheme, effects.depth, clear, effects.rim, refracted, shader)
    }
    Box(if (plain) modifier.clip(MaterialTheme.shapes.extraLarge) else modifier.glass(CircleShape)) {
        Row(
            if (fill) row.fillMaxWidth() else Modifier.horizontalScroll(scroll).then(row),
            Arrangement.Start, Alignment.CenterVertically,
        ) {
            items.forEachIndexed { i, item ->
                LensTab(item, i == index, fill, { places[i] = it }) {
                    haptics.select()
                    onSelect(item.value)
                }
            }
        }
    }
}

@Composable
private fun <T> RowScope.LensTab(item: LensItem<T>, selected: Boolean, fill: Boolean, onPlace: (Rect) -> Unit, onClick: () -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val color = if (item.enabled) muted else muted.copy(alpha = 0.45f)
    Column(
        (if (fill) Modifier.weight(1f) else Modifier)
            .onPlaced {
                val at = it.positionInParent()
                onPlace(Rect(at.x, at.y, at.x + it.size.width, at.y + it.size.height))
            }
            // Волны Material нет: касание показывает сама линза. Фокус клавиатуры виден рамкой.
            .then(if (focused) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, CircleShape) else Modifier)
            .selectable(selected, source, null, item.enabled, Role.Tab, onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = if (fill) 4.dp else 16.dp, vertical = 8.dp),
        Arrangement.spacedBy(2.dp, Alignment.CenterVertically), Alignment.CenterHorizontally,
    ) {
        item.icon?.let { Icon(painterResource(it), null, tint = color) }
        val style = if (item.icon == null) MaterialTheme.typography.labelLarge else MaterialTheme.typography.labelMedium
        Text(item.label, color = color, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
    }
}

/** Рамка линзы между пунктами разной ширины. За краями ряда она продолжает движение. */
internal fun lensAt(position: Float, count: Int, place: (Int) -> Rect?): Rect? {
    val from = floor(position).toInt().coerceIn(0, maxOf(0, count - 2))
    val a = place(from) ?: return null
    if (count == 1) return a
    val b = place(from + 1) ?: return null
    val t = position - from
    val over = (t - t.coerceIn(0f, 1f)) * a.width
    val inside = t.coerceIn(0f, 1f)
    fun mix(x: Float, y: Float) = x + (y - x) * inside
    return Rect(mix(a.left, b.left) + over, mix(a.top, b.top), mix(a.right, b.right) + over, mix(a.bottom, b.bottom))
}

private fun Rect.inflate(x: Float, y: Float) = Rect(left - x, top - y, right + x, bottom + y)

/**
 * Содержимое рисуется второй раз, уже внутри линзы: цветом текста на акценте и чуть крупнее, если линза
 * прозрачна. Без шейдера это обычная перекраска по контуру: она стоит один дополнительный проход маленькой области.
 */
private fun ContentDrawScope.drawLens(bounds: Rect, scheme: ColorScheme, depth: Boolean, clear: Float, shine: Float, layer: GraphicsLayer?, shader: Any?) {
    val inset = -(4f - 3f * clear).dp.toPx() // взятая линза занимает почти всю дорожку
    val rect = bounds.inflate(inset, inset)
    val radius = minOf(rect.height / 2, 24.dp.toPx())
    val shape = capsule(rect, radius)
    if (depth) dropBody(shape, rect, clear, pill(rect.top, rect.bottom), scheme.surfaceContainerHigh, scheme.primary)
    else dropPlain(shape, scheme.primaryContainer, scheme.primary)
    val tint = ColorFilter.tint(scheme.onPrimaryContainer)
    val zoom = 1f + MAGNIFY * clear
    clipPath(shape) {
        scale(zoom, rect.center) {
            if (layer != null && shader is LensShader && Build.VERSION.SDK_INT >= 33) {
                layer.record { this@drawLens.drawContent() }
                layer.colorFilter = tint
                val seen = rect.inflate(rect.width * (1 / zoom - 1) / 2, rect.height * (1 / zoom - 1) / 2) // линза до увеличения
                layer.renderEffect = shader.effect(seen, radius / zoom, rim = 16.dp.toPx(), clear)
                drawLayer(layer)
            } else drawIntoCanvas { canvas ->
                canvas.saveLayer(rect, Paint().apply { colorFilter = tint })
                this@drawLens.drawContent()
                canvas.restore()
            }
        }
    }
    if (depth) dropRim(shape, rect, clear, scheme.primary, shine)
}

/**
 * Преломление у кромки: картинка растягивается, входя под стекло. В покое - только по бокам, чтобы выбранный
 * текст оставался ровным, у взятой линзы - по всему контуру.
 */
@RequiresApi(33)
private class LensShader {
    private val shader = RuntimeShader(
        """
        uniform shader content;
        uniform float4 lens;
        uniform float radius;
        uniform float rim;
        uniform float clear;
        half4 main(float2 p) {
            float2 middle = (lens.xy + lens.zw) * 0.5;
            float2 core = max((lens.zw - lens.xy) * 0.5 - radius, 0.0);
            float2 away = p - middle;
            float2 out_ = away - clamp(away, -core, core);
            float reach = length(out_);
            float2 normal = reach > 0.001 ? out_ / reach : float2(0.0);
            float t = clamp(1.0 - (radius - reach) / rim, 0.0, 1.0);
            // По вертикали слабее: у нижнего края подпись, она должна читаться.
            // Сдвиг не больше половины кромки: картинка растягивается, но не накладывается сама на себя.
            float2 shift = normal * t * t * rim * 0.5;
            return content.eval(p - float2(shift.x, shift.y * clear * 0.2));
        }
        """,
    )

    fun effect(rect: Rect, radius: Float, rim: Float, clear: Float) = shader.run {
        setFloatUniform("lens", rect.left, rect.top, rect.right, rect.bottom)
        setFloatUniform("radius", radius)
        setFloatUniform("rim", rim)
        setFloatUniform("clear", clear)
        RenderEffect.createRuntimeShaderEffect(this, "content").asComposeRenderEffect()
    }
}
