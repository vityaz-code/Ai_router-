package com.aihub.designsandbox.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.LinearGradientShader
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.dp

/** Содержимое, которое видно сквозь стекло. Живёт в памяти GPU, на диск не попадает. */
class Backdrop(val layer: GraphicsLayer) {
    var origin = Offset.Zero
}

/** null, если размытие выключено: тогда содержимое не записывается второй раз и ничего не стоит. */
@Composable
fun rememberBackdrop(): Backdrop? {
    if (!LocalEffects.current.blur) return null
    val layer = rememberGraphicsLayer()
    return remember(layer) { Backdrop(layer) }
}

fun Modifier.backdropSource(backdrop: Backdrop?): Modifier = if (backdrop == null) this else this
    .onPlaced { backdrop.origin = it.positionInRoot() }
    .drawWithContent {
        backdrop.layer.record { this@drawWithContent.drawContent() }
        drawLayer(backdrop.layer)
    }

/** Непрозрачность стекла. При ней текст читается поверх любого фона, это проверяет ThemeTest. */
const val GLASS_ALPHA = 0.92f

/** Свет на верхней части поверхности. */
internal val SHEEN = Color(0xFF9DBEE2).copy(alpha = 0.07f)

/**
 * Стекло: полупрозрачная заливка, свет сверху и кромка, яркая слева вверху и тихая справа внизу.
 * С backdrop сквозь него видно размытое содержимое. При малой памяти и «Удалить анимации» -
 * непрозрачная заливка и ровная линия.
 */
@Composable
fun Modifier.glass(
    shape: Shape,
    color: Color = MaterialTheme.colorScheme.surfaceContainer,
    edge: Color = MaterialTheme.colorScheme.outlineVariant,
    backdrop: Backdrop? = null,
    floating: Boolean = false, // лежит поверх текста: без размытия просвечивать нельзя
): Modifier {
    val effects = LocalEffects.current
    val depth = effects.depth
    val fill = when {
        backdrop != null -> Modifier.frosted(backdrop, color)
        depth && !floating -> Modifier.background(color.copy(alpha = effects.surface))
        else -> Modifier.background(color)
    }
    return clip(shape).then(fill).then(if (depth) Modifier.thick(shape, effects.rim) else Modifier)
        .border(1.dp, rim(edge), shape)
}

/** Свет сверху и толщина стекла: вдоль кромки внутри идёт мягкая светлая полоса, ярче слева сверху. */
private fun Modifier.thick(shape: Shape, shine: Float) = drawWithCache {
    val top = sheen(96.dp.toPx())
    val outline = shape.createOutline(size, layoutDirection, this)
    val band = Stroke(6.dp.toPx()) // внешнюю половину срезает контур
    val light = Brush.linearGradient(listOf(SHEEN, SHEEN.copy(alpha = 0.02f), SHEEN.copy(alpha = 0.05f)), Offset.Zero, Offset(size.width, size.height))
    onDrawBehind { drawRect(top); drawOutline(outline, light, alpha = shine.coerceAtMost(1f), style = band) }
}

private fun sheen(depth: Float) = Brush.verticalGradient(listOf(SHEEN, SHEEN.copy(alpha = 0f)), 0f, depth)

/** Кромка цвета edge с направленным бликом. Без объёма - просто edge. */
@Composable
fun rim(edge: Color): Brush {
    val effects = LocalEffects.current
    return if (effects.depth) remember(edge, effects.rim) { Specular(edge, effects.rim) } else SolidColor(edge)
}

private class Specular(private val edge: Color, private val shine: Float) : ShaderBrush() {
    override fun createShader(size: Size) = specular(edge, Rect(Offset.Zero, size), shine)
}

/** Свет падает слева сверху: верхняя кромка светлее нижней при любой форме, хоть у карточки, хоть у длинной панели. */
internal fun specular(edge: Color, area: Rect, shine: Float): Shader {
    val across = 0.45f / area.width.coerceAtLeast(1f)
    val down = 0.55f / area.height.coerceAtLeast(1f)
    val end = Offset(across, down) / (across * across + down * down)
    fun lit(share: Float) = Color.White.copy(alpha = (share * shine).coerceIn(0f, 1f)).compositeOver(edge)
    return LinearGradientShader(
        area.topLeft, area.topLeft + end,
        listOf(lit(0.42f), lit(0.16f), edge, edge.copy(alpha = edge.alpha * (1f - 0.45f * shine.coerceAtMost(1f)))), listOf(0f, 0.4f, 0.6f, 1f),
    )
}

/** Заливка кнопок и линзы на высоте от top до bottom. */
internal fun pill(top: Float, bottom: Float) = Brush.verticalGradient(listOf(PillTop, PillBottom), top, bottom)

/** Мягкий свет позади страницы. К нижней панели он сходит на нет: под ней фон ровный. */
@Composable
fun Modifier.ambient(): Modifier {
    val page = MaterialTheme.colorScheme.background
    val effects = LocalEffects.current
    if (!effects.depth) return background(page)
    return drawWithCache {
        fun glow(color: Color, x: Float, y: Float, reach: Float) =
            Brush.radialGradient(wash(color, effects.ambient).let { listOf(it, it.copy(alpha = 0f)) }, Offset(size.width * x, size.height * y), size.height * reach)
        val top = glow(WashTop, 0.1f, 0.05f, 0.55f)
        val side = glow(WashSide, 1.05f, 0.55f, 0.35f)
        onDrawBehind { drawRect(page); drawRect(side); drawRect(top) }
    }
}

/** Поверхность, лежащая над содержимым: матовое стекло или, без размытия, сплошная заливка. */
@Composable
fun SurfaceLayer(
    modifier: Modifier = Modifier,
    backdrop: Backdrop? = null,
    shape: Shape = MaterialTheme.shapes.extraLarge,
    content: @Composable () -> Unit,
) = Box(modifier.glass(shape, backdrop = backdrop, floating = true)) { content() }

@Composable
private fun Modifier.frosted(backdrop: Backdrop, color: Color): Modifier {
    val blurred = rememberGraphicsLayer()
    val place = remember { Backdrop(blurred) }
    val page = MaterialTheme.colorScheme.background
    return onPlaced { place.origin = it.positionInRoot() }.drawBehind {
        val radius = 18.dp.toPx()
        blurred.renderEffect = BlurEffect(radius, radius)
        blurred.record {
            val shift = backdrop.origin - place.origin
            translate(shift.x, shift.y) { drawLayer(backdrop.layer) }
        }
        drawRect(page) // иначе сквозь стекло видна и резкая копия содержимого
        drawLayer(blurred)
        drawRect(color, alpha = GLASS_ALPHA)
    }
}
