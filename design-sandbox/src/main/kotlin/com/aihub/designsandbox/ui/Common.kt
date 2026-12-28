package com.aihub.designsandbox.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Высота нижней панели: страница уходит под неё, но прокручивается целиком. */
val LocalDock = compositionLocalOf { 0.dp }

/** Высота строки состояния: страница прокручивается под неё и там растворяется, а не обрезается по линии. */
val LocalTopInset = compositionLocalOf { 0.dp }

/** Поле или кнопка в фокусе не остаются ни под панелью, ни под строкой состояния. */
@OptIn(ExperimentalFoundationApi::class)
private class InSight(private val top: Float, private val dock: Float) : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float) =
        super.calculateScrollDistance(offset - top, size, (containerSize - top - dock).coerceAtLeast(0f))
}

private val FADE = 12.dp

/** Под значками строки состояния страница прозрачна, ниже за несколько dp проявляется полностью. */
@Composable
private fun Modifier.fadeTop(inset: Dp): Modifier {
    val page = MaterialTheme.colorScheme.background
    val depth = LocalEffects.current.depth
    fun mask(from: Color, to: Color, top: Float, end: Float) = Brush.verticalGradient(0f to from, (top * 0.7f / end) to from, 1f to to, startY = 0f, endY = end)
    // Без объёма фон ровный: хватает полосы его цвета, отдельный слой в памяти не нужен.
    return (if (depth) graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen } else this).drawWithContent {
        drawContent()
        val end = (inset + FADE).toPx()
        val strip = Size(size.width, end)
        if (depth) drawRect(mask(Color.Transparent, Color.Black, inset.toPx(), end), size = strip, blendMode = BlendMode.DstIn)
        else drawRect(mask(page, page.copy(alpha = 0f), inset.toPx(), end), size = strip)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Page(title: String, subtitle: String? = null, content: @Composable ColumnScope.() -> Unit) {
    val dock = LocalDock.current
    val top = LocalTopInset.current
    val sight = with(LocalDensity.current) { remember(this, top, dock) { InSight((top + FADE).toPx(), dock.toPx()) } }
    CompositionLocalProvider(LocalBringIntoViewSpec provides sight) {
        Column(
            Modifier.fillMaxSize().fadeTop(top).verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, top = top + 20.dp, bottom = 24.dp + dock),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Title(title)
                subtitle?.let { Muted(it) }
            }
            content()
        }
    }
}

@Composable
fun Title(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium)

internal val LocalInCard = compositionLocalOf { false }

/** Раздел страницы - стеклянная карточка. Раздел внутри раздела отделяется только линией: карточек в карточках нет. */
@Composable
fun Section(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    val nested = LocalInCard.current
    val frame = if (nested) Modifier else Modifier.glass(MaterialTheme.shapes.large).padding(16.dp)
    CompositionLocalProvider(LocalInCard provides true) {
        Column(Modifier.fillMaxWidth().then(frame), Arrangement.spacedBy(12.dp)) {
            if (nested) HorizontalDivider()
            title?.let { Text(it, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium) }
            content()
        }
    }
}

@Composable
fun Muted(text: String, modifier: Modifier = Modifier) = Text(
    text, modifier, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
)

/** Кнопка чуть проседает под пальцем. Масштаб меняется при рисовании, соседи не двигаются. */
@Composable
private fun Modifier.press(source: InteractionSource): Modifier {
    val down by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (down && LocalEffects.current.motion) 0.97f else 1f, LocalEffects.current.settle(), label = "press")
    return graphicsLayer { scaleX = scale; scaleY = scale }
}

/** Главная кнопка - стеклянная капсула: свет сверху, тонкая кромка, отклик на нажатие. */
@Composable
fun Primary(text: String, enabled: Boolean = true, wide: Boolean = true, description: String? = null, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val haptics = rememberHaptics()
    val scheme = MaterialTheme.colorScheme
    val glass = enabled && LocalEffects.current.depth
    val down by source.collectIsPressedAsState()
    val solid by animateFloatAsState(if (down) 1f else 0f, LocalEffects.current.settle(), label = "solid")
    Button(
        { haptics.select(); onClick() },
        (if (wide) Modifier.fillMaxWidth() else Modifier).heightIn(min = 52.dp).press(source).semantics { description?.let { contentDescription = it } }
            .drawBehind { // под пальцем градиент сходится в сплошной цвет, как у LayeredButton
                val round = CornerRadius(size.height / 2)
                if (glass) drawRoundRect(pill(0f, size.height), cornerRadius = round)
                if (glass) drawRoundRect(scheme.primaryContainer, cornerRadius = round, alpha = solid.coerceIn(0f, 1f))
            },
        enabled, CircleShape,
        colors = ButtonDefaults.buttonColors(if (glass) Color.Transparent else scheme.primaryContainer, scheme.onPrimaryContainer),
        border = if (enabled) BorderStroke(1.dp, rim(scheme.primary)) else null,
        interactionSource = source,
    ) {
        Text(text, maxLines = 1)
    }
}

/** description - для TalkBack, если рядом несколько кнопок с одинаковой подписью. */
@Composable
fun Secondary(text: String, enabled: Boolean = true, description: String? = null, onClick: () -> Unit) =
    LayeredButton(text, enabled = enabled, description = description, onClick = onClick)

/** Второстепенное действие: текст цветом акцента, выровненный по краю страницы. */
@Composable
fun Action(
    text: String, enabled: Boolean = true, color: Color = LinkText, description: String? = null, onClick: () -> Unit,
) = TextButton(
    onClick, Modifier.semantics { description?.let { contentDescription = it } }, enabled = enabled, shape = MaterialTheme.shapes.small,
    colors = ButtonDefaults.textButtonColors(contentColor = color), contentPadding = PaddingValues(vertical = 8.dp),
) { Text(text) }

@Composable
fun Actions(content: @Composable FlowRowScope.() -> Unit) =
    FlowRow(horizontalArrangement = Arrangement.spacedBy(24.dp), content = content)

@Composable
fun Notice(
    text: String,
    background: Color = if (LocalInCard.current) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surfaceContainer,
    color: Color = MaterialTheme.colorScheme.onSurface,
) = Box(Modifier.fillMaxWidth().glass(MaterialTheme.shapes.medium, background)) {
    Text(text, Modifier.padding(horizontal = 16.dp, vertical = 14.dp), color, style = MaterialTheme.typography.bodyMedium)
}

/** Выбор одного значения. */
@Composable
fun <T> Choice(options: List<Pair<T, String>>, selected: T?, onSelect: (T) -> Unit) =
    HapticLensTabs(options.map { (value, label) -> LensItem(value, label) }, selected, onSelect = onSelect)
