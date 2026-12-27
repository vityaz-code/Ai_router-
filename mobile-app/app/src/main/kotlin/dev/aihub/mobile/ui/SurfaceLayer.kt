package dev.aihub.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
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
const val GLASS_ALPHA = 0.88f

/** Поверхность, лежащая над содержимым: матовое стекло или, без размытия, сплошная заливка. */
@Composable
fun SurfaceLayer(
    modifier: Modifier = Modifier,
    backdrop: Backdrop? = null,
    shape: Shape = MaterialTheme.shapes.large,
    content: @Composable () -> Unit,
) {
    val color = MaterialTheme.colorScheme.surfaceContainer
    val fill = if (backdrop == null) Modifier.background(color) else Modifier.glass(backdrop, color)
    Box(modifier.clip(shape).then(fill).border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)) { content() }
}

@Composable
private fun Modifier.glass(backdrop: Backdrop, color: Color): Modifier {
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
