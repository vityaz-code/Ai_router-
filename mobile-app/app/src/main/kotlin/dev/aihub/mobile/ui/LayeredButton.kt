package dev.aihub.mobile.ui

import androidx.compose.animation.core.Animatable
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
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Насколько стекло приподнято над кнопкой: вправо и вниз видна нижняя пластина. */
private val SLIP_X = 2.dp
private val SLIP_Y = 5.dp

/** Стекло ложится на кнопку. Дольше ждать нельзя: действие начинается после касания пластин. */
private const val MERGE_MILLIS = 90

internal const val OVERLAY_ALPHA = 0.7f

/**
 * Второстепенная кнопка из двух слоёв: утопленная пластина и стекло над ней. Под пальцем стекло опускается
 * на пластину, и они становятся одной сплошной кнопкой. Без объёма слой один, цвет меняется сразу.
 */
@Composable
fun LayeredButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, description: String? = null, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val haptics = rememberHaptics()
    val scheme = MaterialTheme.colorScheme
    val layered = LocalEffects.current.depth && enabled
    val scope = rememberCoroutineScope()
    val merge = remember { Animatable(0f) }
    var clicking by remember { mutableStateOf(false) }
    var ticked by remember { mutableStateOf(false) }

    LaunchedEffect(source, layered) {
        if (!layered) merge.snapTo(0f)
        source.interactions.collect {
            when (it) {
                is PressInteraction.Press -> {
                    if (!clicking) { haptics.select(); ticked = true }
                    if (layered && !clicking) launch { merge.animateTo(1f, tween(MERGE_MILLIS)) }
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
        scope.launch {
            try {
                merge.animateTo(1f, tween(MERGE_MILLIS)) // короткое касание тоже показывает слияние
                onClick()
            } finally {
                clicking = false
            }
            merge.animateTo(0f, SPRING_BACK)
        }
    }

    val pressed by source.collectIsPressedAsState()
    val look = if (layered) Modifier.drawBehind { layers(merge.value) } else Modifier.clip(CircleShape)
        .background(if (pressed) scheme.primaryContainer else scheme.surfaceContainerHigh)
        .border(1.dp, if (pressed) scheme.primaryContainer else if (enabled) scheme.outline else scheme.outlineVariant, CircleShape)
    Box(
        modifier.heightIn(min = 52.dp).then(look)
            .then(if (focused) Modifier.border(2.dp, scheme.primary, CircleShape) else Modifier)
            .clickable(source, indication = null, enabled = enabled, role = Role.Button, onClick = ::click)
            .semantics { description?.let { contentDescription = it } },
        Alignment.Center,
    ) {
        Text(
            text,
            Modifier.padding(horizontal = 22.dp, vertical = 8.dp).graphicsLayer {
                if (layered) { // подпись лежит на стекле и опускается вместе с ним
                    translationX = SLIP_X.toPx() * (merge.value - 0.5f)
                    translationY = SLIP_Y.toPx() * (merge.value - 0.5f)
                }
            },
            color = if (enabled) scheme.onSurface else scheme.onSurface.copy(alpha = 0.38f),
            style = MaterialTheme.typography.labelLarge, maxLines = 1,
        )
    }
}

private val SPRING_BACK = Effects(motion = true).settle()

/** merge: 0 - стекло приподнято, 1 - слои слились. */
private fun DrawScope.layers(merge: Float) {
    val t = merge.coerceIn(0f, 1f)
    val apart = 1f - t
    val slip = Offset(SLIP_X.toPx(), SLIP_Y.toPx())
    val line = 1.dp.toPx()
    val body = Size(size.width - slip.x, size.height - slip.y)
    val round = CornerRadius(body.height / 2)
    fun plate(color: Color, at: Offset, alpha: Float = 1f) = drawRoundRect(color, at, body, round, alpha = alpha)
    fun plate(brush: Brush, at: Offset, alpha: Float) = drawRoundRect(brush, at, body, round, alpha = alpha)
    fun rim(brush: Brush, at: Offset, alpha: Float) = drawRoundRect(
        brush, at + Offset(line / 2, line / 2), Size(body.width - line, body.height - line), round, alpha = alpha, style = Stroke(line),
    )

    // Нижняя пластина: темнее, в глубине сверху тень.
    plate(lerp(PlateRest, Slate, t), slip)
    plate(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.4f), Color.Transparent), slip.y, slip.y + body.height * 0.6f), slip, apart)
    rim(Brush.verticalGradient(listOf(Steel.copy(alpha = 0.35f), Steel), slip.y, slip.y + body.height), slip, apart)

    // Стекло: сквозь него видна верхняя кромка пластины, сдвинутая вниз.
    val at = slip * t
    plate(Color.Black, at + Offset(0f, 1.5f * line), 0.3f * apart) // зазор между слоями
    plate(lerp(Raised.copy(alpha = OVERLAY_ALPHA), Slate, t), at)
    plate(Brush.verticalGradient(listOf(SHEEN.copy(alpha = 0.2f), SHEEN.copy(alpha = 0f)), at.y, at.y + body.height * 0.7f), at, apart)
    rim(ShaderBrush(specular(GlassEdge, Rect(at, body))), at, apart)
}
