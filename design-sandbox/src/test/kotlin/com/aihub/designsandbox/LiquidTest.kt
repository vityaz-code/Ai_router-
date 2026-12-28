package com.aihub.designsandbox

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.core.graphics.luminance
import com.aihub.designsandbox.ui.Effects
import com.aihub.designsandbox.ui.HapticLensTabs
import com.aihub.designsandbox.ui.HubColors
import com.aihub.designsandbox.ui.HubTheme
import com.aihub.designsandbox.ui.LensItem
import com.aihub.designsandbox.ui.SlideToConfirm
import com.aihub.designsandbox.ui.SurfaceLayer
import com.aihub.designsandbox.ui.TactileSlider
import com.aihub.designsandbox.ui.backdropSource
import com.aihub.designsandbox.ui.rememberBackdrop
import com.github.takahirom.roborazzi.captureRoboImage
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Стекло под пальцем: прозрачное, пока держат, и сплошное, когда отпустили. */
@RunWith(RobolectricTestRunner::class)
class LiquidTest {
    @get:Rule
    val screen = createAndroidComposeRule<ComponentActivity>()
    private val liquid = Effects(motion = true, depth = true, merge = true)
    private var chosen by mutableStateOf("a")
    private var step by mutableIntStateOf(2)
    private var confirmed = 0
    private var effects by mutableStateOf(liquid)

    private fun show(mode: Effects) {
        effects = mode
        screen.setContent {
            HubTheme(effects) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.padding(20.dp), Arrangement.spacedBy(20.dp)) {
                        val backdrop = rememberBackdrop()
                        Box(Modifier.fillMaxWidth()) {
                            Column(Modifier.backdropSource(backdrop)) { repeat(4) { Text("Строка $it под стеклом") } }
                            SurfaceLayer(Modifier.align(Alignment.BottomCenter), backdrop) {
                                HapticLensTabs(listOf(LensItem("a", "Coding", R.drawable.ic_coding), LensItem("b", "Study", R.drawable.ic_study), LensItem("c", "Daily", R.drawable.ic_daily)), chosen, fill = true, plain = true) { chosen = it }
                            }
                        }
                        TactileSlider(step, 5, "Шкала", "") { step = it }
                        SlideToConfirm("Стереть") { confirmed++ }
                    }
                }
            }
        }
    }

    private fun shot(name: String): Bitmap {
        val file = File("build/screenshots/$name.png")
        screen.onRoot().captureRoboImage(file)
        return BitmapFactory.decodeFile(file.path)
    }

    private val lens get() = screen.onNodeWithText("Coding")
    private val scale get() = screen.onNodeWithContentDescription("Шкала")
    private val thumb get() = screen.onNodeWithTag("thumb", useUnmergedTree = true)

    /** Заливка у края линзы и бегунка: подписи и линий там нет. */
    private fun fills(name: String): Pair<Float, Float> {
        val picture = shot(name)
        val tab = lens.fetchSemanticsNode().boundsInRoot
        val line = scale.fetchSemanticsNode().boundsInRoot
        return picture.getPixel(tab.left.toInt() + 24, tab.center.y.toInt()).luminance to
            picture.getPixel(line.center.x.toInt() + 5, line.center.y.toInt() - 14).luminance
    }

    private fun hold(name: String): Pair<Float, Float> {
        lens.performTouchInput { down(0, center) }
        screen.mainClock.advanceTimeBy(1_000)
        val first = fills("$name-lens").first
        lens.performTouchInput { up(0) }
        scale.performTouchInput { down(0, center) }
        screen.mainClock.advanceTimeBy(1_000)
        val second = fills("$name-scale").second
        scale.performTouchInput { up(0) }
        screen.waitForIdle()
        return first to second
    }

    @Test
    fun `held glass is clear and settles back`() {
        show(liquid)
        val rest = fills("liquid-rest")
        val held = hold("liquid-held")
        assertTrue("$rest $held", held.first < rest.first * 0.7f && held.second < rest.second * 0.8f)
        val back = fills("liquid-back")
        assertEquals(rest.first, back.first, 0.001f)
        assertEquals(rest.second, back.second, 0.001f)
    }

    /** Настоящие RenderEffect и AGSL: ошибка в шейдере здесь - исключение. */
    @Test
    fun `refraction shader runs`() {
        System.setProperty("robolectric.pixelCopyRenderMode", "hardware")
        try {
            show(liquid.copy(blur = true, refraction = true))
            val rest = fills("shader-rest")
            val held = hold("shader-held")
            assertTrue("$rest $held", held.first < rest.first * 0.7f)
            lens.performTouchInput { down(center); repeat(10) { moveBy(Offset(width * 0.05f, 0f)) } }
            shot("shader-drag")
            lens.performTouchInput { up() }
        } finally {
            System.clearProperty("robolectric.pixelCopyRenderMode")
        }
    }

    @Test
    fun `fallbacks do not change under the finger`() {
        show(Effects())
        for (mode in listOf(Effects(), Effects(motion = true), Effects(motion = true, depth = true))) { // без анимаций, мало памяти, старый Android
            effects = mode
            screen.waitForIdle()
            assertEquals(fills("plain-rest"), hold("plain-held"))
        }
    }

    @Test
    fun `slide fuses with its trail at the end`() {
        show(liquid)
        val at = screen.onNodeWithText("Стереть").fetchSemanticsNode().boundsInRoot
        val error = HubColors.error.toArgb()
        fun trail(name: String) = shot(name).getPixel(at.left.toInt() + 200, at.center.y.toInt() + 30)
        thumb.performTouchInput { down(center); repeat(6) { moveBy(Offset(at.width * 0.1f, 0f)) } }
        screen.mainClock.advanceTimeBy(1_000)
        assertFalse(trail("slide-held") == error)
        thumb.performTouchInput { repeat(5) { moveBy(Offset(at.width * 0.1f, 0f)) } }
        screen.mainClock.advanceTimeBy(1_000)
        assertEquals(error, trail("slide-fused"))
        assertEquals(0, confirmed) // палец ещё не отпущен
        thumb.performTouchInput { up() }
        screen.waitForIdle()
        assertEquals(1, confirmed)
        assertFalse(trail("slide-back") == error)
    }
}
