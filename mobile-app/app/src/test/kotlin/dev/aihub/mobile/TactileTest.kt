package dev.aihub.mobile

import android.app.ActivityManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertRangeInfoEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.core.graphics.luminance
import com.github.takahirom.roborazzi.captureRoboImage
import dev.aihub.mobile.ui.Choice
import dev.aihub.mobile.ui.Effects
import dev.aihub.mobile.ui.HapticLensTabs
import dev.aihub.mobile.ui.HubTheme
import dev.aihub.mobile.ui.Input
import dev.aihub.mobile.ui.LensItem
import dev.aihub.mobile.ui.meniscus
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.geometry.Size
import dev.aihub.mobile.ui.Page
import dev.aihub.mobile.ui.LocalTopInset
import dev.aihub.mobile.ui.LayeredButton
import dev.aihub.mobile.ui.HubColors
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.graphics.toArgb
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.background
import dev.aihub.mobile.ui.Primary
import dev.aihub.mobile.ui.SecretInput
import dev.aihub.mobile.ui.SlideToConfirm
import dev.aihub.mobile.ui.SurfaceLayer
import dev.aihub.mobile.ui.TactileSlider
import dev.aihub.mobile.ui.backdropSource
import dev.aihub.mobile.ui.lensAt
import dev.aihub.mobile.ui.rememberBackdrop
import dev.aihub.mobile.ui.rememberEffects
import java.io.File
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Тактильные элементы отдельно от экранов: жесты, вибрация, доступность, упрощения. */
@RunWith(RobolectricTestRunner::class)
class TactileTest {
    @get:Rule
    val screen = createAndroidComposeRule<ComponentActivity>()
    private val lively = Effects(motion = true)
    private lateinit var view: View
    private val haptic get() = shadowOf(view).lastHapticFeedbackPerformed()

    private fun show(effects: Effects = lively, content: @androidx.compose.runtime.Composable () -> Unit) =
        screen.setContent {
            view = LocalView.current
            HubTheme(effects) { Surface(Modifier.fillMaxSize()) { Column(Modifier.padding(20.dp), Arrangement.spacedBy(20.dp)) { content() } } }
        }

    // --- линза ---

    private var chosen by mutableStateOf("a")
    private val three = listOf("a" to "Занятие", "b" to "Школа", "c" to "История")
    private fun offset(from: String, to: String): Float {
        fun x(text: String) = screen.onNodeWithText(text).fetchSemanticsNode().boundsInRoot.center.x
        return x(to) - x(from)
    }

    @Test
    fun `tap moves the selection and clicks once`() {
        show { Choice(three, chosen) { chosen = it } }
        screen.onNodeWithText("Занятие").assertIsSelected().assertHeightIsAtLeast(48.dp)
        screen.onNodeWithText("История").performClick().assertIsSelected()
        assertEquals("c", chosen)
        assertEquals(HapticFeedbackConstants.CLOCK_TICK, haptic)
    }

    @Test
    fun `lens can be dragged and ticks at every segment`() {
        show { Choice(three, chosen) { chosen = it } }
        val way = offset("Занятие", "Школа")
        screen.onNodeWithText("Занятие").performTouchInput {
            down(center)
            repeat(12) { moveBy(Offset(way / 10, 0f)) }
        }
        assertEquals("a", chosen) // выбор меняется, только когда палец отпущен
        assertEquals(HapticFeedbackConstants.SEGMENT_TICK, haptic)
        screen.onRoot().captureRoboImage("build/screenshots/lens-drag.png")
        screen.onNodeWithText("Занятие").performTouchInput { up() }
        screen.onNodeWithText("Школа").assertIsSelected()
        assertEquals("b", chosen)
    }

    @Test
    fun `drag outside the lens selects nothing`() {
        show { Choice(three, chosen) { chosen = it } }
        val way = offset("История", "Занятие")
        screen.onNodeWithText("История").performTouchInput { down(center); repeat(5) { moveBy(Offset(way / 5, 0f)) }; up() }
        assertEquals("a", chosen)
    }

    @Test
    fun `locked tabs stay locked`() {
        show {
            HapticLensTabs(listOf(LensItem("a", "Coding", enabled = false), LensItem("b", "Связь")), "b", fill = true) { chosen = it }
        }
        screen.onNodeWithText("Coding").assertIsNotEnabled()
        val way = offset("Связь", "Coding")
        screen.onNodeWithText("Связь").performTouchInput { down(center); repeat(5) { moveBy(Offset(way / 5, 0f)) }; up() }
        assertEquals("a", chosen) // начальное значение, onSelect не вызван
        screen.onNodeWithText("Связь").assertIsSelected()
    }

    @Test
    fun `long list scrolls instead of dragging the lens`() {
        val many = (1..12).map { "$it" to "Matière $it" }
        chosen = "1"
        show { Choice(many, chosen) { chosen = it } }
        screen.onNodeWithText("Matière 1").performTouchInput { down(center); repeat(5) { moveBy(Offset(60f, 0f)) }; up() }
        assertEquals("1", chosen)
        screen.onNodeWithText("Matière 12").performSemanticsAction(SemanticsActions.OnClick)
        screen.onNodeWithText("Matière 12").assertIsSelected()
        val bounds = screen.onNodeWithText("Matière 12").fetchSemanticsNode().boundsInRoot
        assertTrue("$bounds", bounds.right <= screen.onRoot().fetchSemanticsNode().boundsInRoot.right) // выбранное видно
    }

    @Test
    fun `lens geometry`() {
        val places = listOf(Rect(0f, 0f, 10f, 4f), Rect(10f, 0f, 40f, 4f))
        assertEquals(Rect(5f, 0f, 25f, 4f), lensAt(0.5f, 2, places::getOrNull))
        assertEquals(places[1], lensAt(1f, 2, places::getOrNull))
        assertEquals(-1f, lensAt(-0.1f, 2, places::getOrNull)!!.left, 0.01f) // перелёт пружины
        assertEquals(places[0], lensAt(0f, 1, places::getOrNull))
        assertNull(lensAt(0f, 3, { null }))
    }

    // --- сдвинуть для подтверждения ---

    private var confirmed = 0

    @Test
    fun `only a full slide confirms`() {
        show { SlideToConfirm("Стереть") { confirmed++ } }
        val thumb = screen.onNodeWithTag("thumb", useUnmergedTree = true)
        val track = screen.onNodeWithText("Стереть").fetchSemanticsNode().boundsInRoot.width
        thumb.performTouchInput { click() }
        screen.onNodeWithText("Стереть").performTouchInput { click(center) }
        thumb.performTouchInput { down(center); repeat(10) { moveBy(Offset(track * 0.06f, 0f)) }; up() }
        screen.waitForIdle()
        assertEquals(0, confirmed)
        assertTrue(thumb.fetchSemanticsNode().boundsInRoot.left < track * 0.1f) // бегунок вернулся

        thumb.performTouchInput { down(center); repeat(10) { moveBy(Offset(track * 0.1f, 0f)) } }
        assertEquals(0, confirmed) // порог пройден, но палец ещё не отпущен
        assertEquals(HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE, haptic)
        screen.onRoot().captureRoboImage("build/screenshots/slide.png")
        thumb.performTouchInput { up() }
        screen.waitForIdle()
        assertEquals(1, confirmed)
        assertEquals(HapticFeedbackConstants.CONFIRM, haptic)
    }

    @Test
    fun `slide can be taken back before release`() {
        show { SlideToConfirm("Стереть") { confirmed++ } }
        val track = screen.onNodeWithText("Стереть").fetchSemanticsNode().boundsInRoot.width
        screen.onNodeWithTag("thumb", useUnmergedTree = true).performTouchInput {
            down(center)
            repeat(10) { moveBy(Offset(track * 0.1f, 0f)) }
            repeat(5) { moveBy(Offset(-track * 0.1f, 0f)) }
            up()
        }
        screen.waitForIdle()
        assertEquals(0, confirmed)
    }

    @Test
    fun `slide is a button for assistive tools`() {
        var enabled by mutableStateOf(true)
        show { SlideToConfirm("Стереть", enabled = enabled) { confirmed++ } }
        val button = screen.onNodeWithText("Стереть")
        button.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button))
        button.performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(1, confirmed)
        enabled = false
        button.assertIsNotEnabled().assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
        val track = button.fetchSemanticsNode().boundsInRoot.width
        screen.onNodeWithTag("thumb", useUnmergedTree = true).performTouchInput { down(center); repeat(10) { moveBy(Offset(track * 0.1f, 0f)) }; up() }
        assertEquals(1, confirmed)
    }

    // --- шкала ---

    private var step by mutableStateOf(0)

    @Test
    fun `scale follows the finger and is adjustable by assistive tools`() {
        show { TactileSlider(step, 5, "Сообщения", "${step + 1} из 5") { step = it } }
        val scale = screen.onNodeWithContentDescription("Сообщения")
        scale.assertRangeInfoEquals(ProgressBarRangeInfo(0f, 0f..4f, 3)).assertHeightIsAtLeast(48.dp)
        scale.performTouchInput { down(Offset(width * 0.05f, centerY)); repeat(10) { moveBy(Offset(width * 0.05f, 0f)) } }
        assertEquals(2, step)
        assertEquals(HapticFeedbackConstants.SEGMENT_TICK, haptic)
        screen.onRoot().captureRoboImage("build/screenshots/scale.png")
        scale.performTouchInput { up() }
        scale.performTouchInput { click(Offset(width * 0.98f, centerY)) }
        assertEquals(4, step)
        scale.performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
        assertEquals(1, step)
        scale.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "2 из 5"))
    }

    // --- упрощения ---

    @Test
    fun `reduced motion jumps and drops frequent ticks`() {
        show(Effects()) {
            TactileSlider(step, 5, "Сообщения", "") { step = it }
            Choice(three, chosen) { chosen = it }
            SlideToConfirm("Стереть") { confirmed++ }
        }
        screen.onNodeWithContentDescription("Сообщения").performTouchInput { down(Offset(1f, centerY)); repeat(10) { moveBy(Offset(width * 0.1f, 0f)) }; up() }
        assertEquals(4, step)
        assertEquals(-1, haptic) // щелчков при ведении нет
        screen.mainClock.autoAdvance = false
        screen.onNodeWithText("История").performSemanticsAction(SemanticsActions.OnClick)
        screen.mainClock.advanceTimeByFrame()
        screen.mainClock.advanceTimeByFrame()
        screen.onNodeWithText("История").assertIsSelected()
        assertEquals(HapticFeedbackConstants.CLOCK_TICK, haptic) // отклик на выбор остался
        screen.mainClock.autoAdvance = true
        val track = screen.onNodeWithText("Стереть").fetchSemanticsNode().boundsInRoot.width
        screen.onNodeWithTag("thumb", useUnmergedTree = true).performTouchInput { down(center); repeat(10) { moveBy(Offset(track * 0.1f, 0f)) }; up() }
        screen.waitForIdle()
        assertEquals(1, confirmed) // жест подтверждения работает и без анимаций
    }

    private fun systemEffects(): () -> Effects {
        lateinit var effects: Effects
        screen.setContent { effects = rememberEffects() }
        return { screen.waitForIdle(); effects }
    }

    @Test
    fun `system setting removes motion while the app is open`() {
        val effects = systemEffects()
        assertTrue(effects().motion)
        val resolver = screen.activity.contentResolver
        Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        screen.waitUntil { !effects().motion }
        assertEquals(Effects(), effects())
        Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        screen.waitUntil { effects().motion }
    }

    @Test
    fun `low ram and unknown gpu mean no glass`() {
        shadowOf(screen.activity.getSystemService(ActivityManager::class.java)).setIsLowRamDevice(true)
        val effects = systemEffects()()
        assertFalse(effects.blur || effects.refraction)
        assertFalse(effects.depth)
        assertTrue(effects.motion) // пружины дешёвые, остаются
    }

    // --- поля ввода ---

    @Test
    fun `fields keep their semantics in every mode`() {
        var effects by mutableStateOf(Effects())
        var secret by mutableStateOf("")
        var text by mutableStateOf("")
        screen.setContent {
            HubTheme(effects) {
                Column {
                    SecretInput(secret, "API-ключ") { secret = it }
                    Input(text, "Логин") { text = it }
                }
            }
        }
        for (mode in listOf(Effects(), lively, Effects(motion = true, depth = true, blur = true, refraction = true))) {
            effects = mode
            secret = ""; text = ""
            val field = screen.onNodeWithText("API-ключ").assert(hasSetTextAction()).assert(isEnabled())
            field.performTextInput("sk-secret")
            screen.onNodeWithText("Логин").performTextInput("vd")
            val config = field.fetchSemanticsNode().config
            assertEquals("•".repeat(9), config[SemanticsProperties.EditableText].text)
            assertTrue(SemanticsProperties.Password in config)
            assertEquals("vd", screen.onNodeWithText("Логин").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        }
    }

    // --- стекло ---

    private fun glass(effects: Effects) {
        show(effects) {
            val backdrop = rememberBackdrop()
            Box(Modifier.fillMaxWidth()) {
                Column(Modifier.backdropSource(backdrop)) {
                    repeat(6) { Text("Строка $it под стеклом", style = MaterialTheme.typography.headlineMedium, color = if (it % 2 == 0) Color.Unspecified else MaterialTheme.colorScheme.primary) }
                }
                SurfaceLayer(Modifier.align(Alignment.BottomCenter).padding(12.dp), backdrop) {
                    HapticLensTabs(listOf(LensItem("a", "Coding", R.drawable.ic_coding), LensItem("b", "Study", R.drawable.ic_study), LensItem("c", "Daily", R.drawable.ic_daily)), chosen, fill = true, plain = true) { chosen = it }
                }
            }
        }
        val way = offset("Coding", "Study")
        screen.onNodeWithText("Coding").performTouchInput { down(center); repeat(10) { moveBy(Offset(way * 0.07f, 0f)) } }
    }

    /** Яркость верхней и нижней кромки панели над серединой пункта Daily. */
    private fun edges(picture: Bitmap): Pair<Float, Float> {
        val tab = screen.onNodeWithText("Daily").fetchSemanticsNode().boundsInRoot
        return picture.getPixel(tab.center.x.toInt(), tab.top.toInt()).luminance to picture.getPixel(tab.center.x.toInt(), tab.bottom.toInt() - 1).luminance
    }

    /** Настоящие RenderEffect и AGSL: ошибка в шейдере здесь - исключение. */
    @Test
    fun `full glass draws`() {
        System.setProperty("robolectric.pixelCopyRenderMode", "hardware")
        try {
            glass(Effects(motion = true, depth = true, blur = true, refraction = true))
            val file = File("build/screenshots/glass-full.png")
            screen.onRoot().captureRoboImage(file)
            // Полоса панели между подписями: под ней крупный текст, но резких границ быть не должно.
            val picture = BitmapFactory.decodeFile(file.path)
            fun place(text: String) = screen.onNodeWithText(text).fetchSemanticsNode().boundsInRoot
            val y = place("Daily").top.toInt() + 6
            val row = (place("Daily").left.toInt() until place("Daily").right.toInt() - 48).map { picture.getPixel(it, y).luminance }
            assertTrue("${row.min()}..${row.max()}", row.zipWithNext { a, b -> abs(a - b) }.max() < 0.03f)
            // Сверху вниз по краю панели, где нет подписей: за стеклом строки и просветы между ними.
            val tab = place("Daily")
            val column = (tab.top.toInt() + 6 until tab.bottom.toInt() - 6).map { picture.getPixel(tab.right.toInt() - 40, it).luminance }
            assertTrue("размытие должно оставлять след фона: ${column.min()}..${column.max()}", column.max() - column.min() > 0.0015f)
            val (top, bottom) = edges(picture)
            assertTrue("блик на верхней кромке: $top, $bottom", top > bottom + 0.02f)
        } finally {
            System.clearProperty("robolectric.pixelCopyRenderMode")
        }
    }

    /** Энергосбережение, старый Android, неизвестный GPU: размытия нет, но стекло не превращается в плоский прямоугольник. */
    @Test
    fun `depth does not need blur`() {
        glass(Effects(motion = true, depth = true))
        val file = File("build/screenshots/glass-depth.png")
        screen.onRoot().captureRoboImage(file)
        val picture = BitmapFactory.decodeFile(file.path)
        val (top, bottom) = edges(picture)
        assertTrue("$top, $bottom", top > bottom + 0.02f)
        // Резкие буквы страницы сквозь панель не видны.
        val tab = screen.onNodeWithText("Daily").fetchSemanticsNode().boundsInRoot
        val row = (tab.left.toInt() until tab.right.toInt() - 48).map { picture.getPixel(it, tab.top.toInt() + 6).luminance }
        assertTrue("${row.min()}..${row.max()}", row.max() - row.min() < 0.002f)
    }

    @Test
    fun `main button is a pill with a sheen and a tick`() {
        var clicks = 0
        fun colors(name: String): Pair<Float, Float> {
            val file = File("build/screenshots/$name.png")
            screen.onRoot().captureRoboImage(file)
            val picture = BitmapFactory.decodeFile(file.path)
            val at = screen.onNodeWithContentDescription("Подключить: Claude").assertHeightIsAtLeast(48.dp).fetchSemanticsNode().boundsInRoot
            val x = at.left.toInt() + 40
            assertEquals(picture.getPixel(2, 2), picture.getPixel(at.left.toInt() + 2, at.top.toInt() + 2)) // углы капсулы пусты
            return picture.getPixel(x, at.top.toInt() + 12).luminance to picture.getPixel(x, at.bottom.toInt() - 12).luminance
        }
        var effects by mutableStateOf(Effects(motion = true, depth = true))
        screen.setContent {
            view = LocalView.current
            HubTheme(effects) { Surface(Modifier.fillMaxSize()) { Box(Modifier.padding(20.dp)) { Primary("Подключить", wide = false, description = "Подключить: Claude") { clicks++ } } } }
        }
        val (top, bottom) = colors("pill")
        assertTrue("$top, $bottom", top > bottom + 0.02f)
        screen.onNodeWithContentDescription("Подключить: Claude").performClick()
        assertEquals(1, clicks)
        assertEquals(HapticFeedbackConstants.CLOCK_TICK, haptic)
        effects = Effects()
        val (flatTop, flatBottom) = colors("pill-plain")
        assertEquals(flatTop, flatBottom, 0.001f)
    }

    // --- два слоя ---

    private var opened = 0
    private fun layered(effects: Effects) = show(effects) { LayeredButton("Настройки", description = "Настройки: Claude") { opened++ } }
    private val settings get() = screen.onNodeWithContentDescription("Настройки: Claude")

    /** Цвета слева от подписи сверху вниз, без кромок: стекло, затем край нижней пластины. */
    private fun slice(name: String): List<Int> {
        val file = File("build/screenshots/$name.png")
        screen.onRoot().captureRoboImage(file)
        val picture = BitmapFactory.decodeFile(file.path)
        val at = settings.fetchSemanticsNode().boundsInRoot
        return (at.top.toInt() + 14 until at.bottom.toInt() - 4).map { picture.getPixel(at.left.toInt() + 40, it) }
    }

    @Test
    fun `keycap merges into the button under the finger`() {
        layered(Effects(motion = true, depth = true, merge = true))
        settings.assertHeightIsAtLeast(48.dp).assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button))
        assertTrue(slice("layers-rest").toSet().size > 5) // стекло, просвет и пластина различимы
        settings.performTouchInput { down(center) }
        screen.mainClock.advanceTimeBy(1_000)
        assertEquals(HapticFeedbackConstants.CLOCK_TICK, haptic)
        assertEquals(setOf(HubColors.primaryContainer.toArgb()), slice("layers-pressed").toSet()) // один сплошной слой
        assertEquals(0, opened)
        settings.performTouchInput { up() }
        screen.waitForIdle()
        assertEquals(1, opened)
        assertTrue(slice("layers-back").toSet().size > 5)
        settings.performSemanticsAction(SemanticsActions.OnClick) // TalkBack
        screen.waitForIdle()
        assertEquals(2, opened)
        settings.performTouchInput { down(center); moveBy(Offset(0f, 2000f)); up() } // палец ушёл - не нажатие
        screen.waitForIdle()
        assertEquals(2, opened)
    }

    @Test
    fun `without depth the button swaps its colour at once`() {
        var effects by mutableStateOf(Effects())
        screen.setContent {
            view = LocalView.current
            HubTheme(effects) { Surface(Modifier.fillMaxSize()) { Box(Modifier.padding(20.dp)) { LayeredButton("Настройки", description = "Настройки: Claude") { opened++ } } } }
        }
        for (mode in listOf(Effects(), Effects(motion = true), Effects(motion = true, depth = true))) { // «Удалить анимации», мало памяти, старый Android
            effects = mode
            screen.waitForIdle()
            assertEquals(setOf(HubColors.surfaceContainerHigh.toArgb()), slice("layers-plain").toSet())
            screen.mainClock.autoAdvance = false
            settings.performTouchInput { down(center) }
            screen.mainClock.advanceTimeBy(200) // задержка нажатия внутри прокрутки
            assertEquals(setOf(HubColors.primaryContainer.toArgb()), slice("layers-plain-pressed").toSet())
            settings.performTouchInput { up() }
            screen.mainClock.autoAdvance = true
            screen.waitForIdle()
        }
        assertEquals(3, opened)
    }

    @Test
    fun `colour spreads from the finger like a drop between two glasses`() {
        layered(Effects(motion = true, depth = true, merge = true))
        val at = settings.fetchSemanticsNode().boundsInRoot
        screen.mainClock.autoAdvance = false
        settings.performTouchInput { down(Offset(width * 0.2f, centerY)) }
        screen.mainClock.advanceTimeBy(96)
        val file = File("build/screenshots/layers-drop.png")
        screen.onRoot().captureRoboImage(file)
        val picture = BitmapFactory.decodeFile(file.path)
        fun wet(y: Float) = (at.left.toInt() until at.right.toInt()).filter { picture.getPixel(it, y.toInt()) == HubColors.primaryContainer.toArgb() }
        val edge = wet(at.top + 5)
        val near = wet(at.top + at.height * 0.2f)
        assertTrue("$edge", edge.isNotEmpty() && edge.max() < at.right - 12) // ещё не дошла до дальнего края
        assertTrue("${edge.max()} ${near.max()}", edge.max() > near.max() + 4) // по краю бежит впереди середины
        settings.performTouchInput { cancel() }
        screen.mainClock.autoAdvance = true
        screen.waitForIdle()
        assertEquals(0, opened)
    }

    @Test
    fun `drop covers the whole button wherever it starts`() {
        val size = Size(200f, 52f)
        for (x in listOf(0f, 60f, 200f)) {
            val drop = Path().also { meniscus(it, x, size, 1f) }
            for (corner in listOf(Offset(1f, 26f), Offset(199f, 26f), Offset(1f, 1f), Offset(199f, 51f))) {
                val dot = Path().apply { addRect(Rect(corner, 0.4f)) }
                assertFalse("$x $corner", Path.combine(PathOperation.Intersect, drop, dot).isEmpty)
            }
        }
    }

    // --- верх страницы ---

    @Test
    fun `page dissolves under the status bar instead of being cut`() {
        var effects by mutableStateOf(Effects(motion = true, depth = true))
        screen.setContent {
            HubTheme(effects) {
                Surface(Modifier.fillMaxSize()) {
                    CompositionLocalProvider(LocalTopInset provides 40.dp) {
                        Page("Связь") { repeat(20) { Box(Modifier.fillMaxWidth().height(100.dp).background(Color.White)) } }
                    }
                }
            }
        }
        val density = screen.density.density
        assertTrue(screen.onNodeWithText("Связь").fetchSemanticsNode().boundsInRoot.top >= 60 * density) // заголовок целиком ниже строки состояния
        screen.onNode(hasScrollAction()).performTouchInput { swipeUp() }
        for (mode in listOf(effects, Effects())) {
            effects = mode
            screen.waitForIdle()
            val file = File("build/screenshots/top-fade.png")
            screen.onRoot().captureRoboImage(file)
            val picture = BitmapFactory.decodeFile(file.path)
            val column = (0 until (52 * density).toInt()).map { picture.getPixel(picture.width / 2, it).luminance }
            assertTrue(column.take((26 * density).toInt()).max() < 0.02f) // под значками пусто
            assertTrue("$mode ${column.max()}", column.zipWithNext { a, b -> abs(a - b) }.max() < 0.12f) // нет резкой линии
        }
    }

    @Test
    fun `plain surface draws`() {
        glass(lively)
        val file = File("build/screenshots/glass-plain.png")
        screen.onRoot().captureRoboImage(file)
        val (top, bottom) = edges(BitmapFactory.decodeFile(file.path))
        assertEquals(top, bottom, 0.002f) // без стекла кромка ровная
    }

    /** Самый старый поддерживаемый Android: шрифты с осями, без шейдеров и новых констант вибрации. */
    @Test
    @Config(sdk = [26])
    fun `works on android 8`() {
        glass(lively)
        screen.onNodeWithText("Coding").performTouchInput { up() }
        assertEquals("b", chosen)
    }
}
