package com.aihub.designsandbox

import android.Manifest
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import com.aihub.designsandbox.ui.HubColors
import com.aihub.designsandbox.ui.Strength
import com.aihub.designsandbox.ui.Tuning
import com.github.takahirom.roborazzi.captureRoboImage
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class SandboxTest {
    @get:Rule
    val screen = createAndroidComposeRule<MainActivity>()

    private fun shot(name: String): Bitmap {
        val file = File("build/screenshots/$name.png")
        screen.onRoot().captureRoboImage(file)
        return BitmapFactory.decodeFile(file.path)
    }

    private val view: View get() = (screen.onRoot().fetchSemanticsNode().root as ViewRootForTest).view
    private val clip get() = screen.activity.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString()
    private fun open() = screen.onNodeWithText("Настройка стекла").assertHeightIsAtLeast(48.dp).performClick()
    private fun set(name: String, step: Float) = screen.onNodeWithContentDescription(name).performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { it(step) }
    private fun copy() = screen.onNodeWithText("Copy tokens").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)

    @Test
    fun `defaults are copied as valid Kotlin`() {
        open()
        shot("sheet")
        copy()
        assertEquals(Tuning().code(), clip)
        assertTrue("CARD_ALPHA = 0.80f" in clip && "MERGE_MILLIS = 140" in clip && "stiffness = 380f" in clip)
        screen.onNodeWithText("Скопировано").assertExists()
    }

    @Test
    fun `sliders change the tokens and the picture`() {
        val before = shot("details")
        open()
        set("Непрозрачность карточек", 0f)
        set("Блик на кромке", 15f)
        set("Свет фона", 20f)
        set("Время слияния", 27f)
        set("Жёсткость пружины", 70f)
        screen.onNodeWithText("Сильно").performScrollTo().performSemanticsAction(SemanticsActions.OnClick).assertIsSelected()
        copy()
        for (line in listOf("CARD_ALPHA = 0.30f", "RIM_OPACITY = 1.50f", "AMBIENT = 2.00f", "MERGE_MILLIS = 600", "stiffness = 1500f", "LONG_PRESS")) assertTrue(line, line in clip)
        open()
        val after = shot("details-tuned")
        assertNotEquals(before.getPixel(60, 200), after.getPixel(60, 200)) // фон
        screen.onNodeWithText("Подключить").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(HapticFeedbackConstants.LONG_PRESS, shadowOf(view).lastHapticFeedbackPerformed())
        open()
        screen.onNodeWithText("Вернуть как в ai-hub").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        copy()
        assertEquals(Tuning().code(), clip)
    }

    @Test
    fun `fallback switches act at once`() {
        open()
        screen.onNodeWithText("Мало памяти").performScrollTo().performSemanticsAction(SemanticsActions.OnClick).assertIsOn()
        screen.onNodeWithText("объём нет, живое стекло нет", substring = true).assertExists()
        screen.onNodeWithText("анимации да", substring = true).assertExists()
        screen.onNodeWithText("Без анимаций").performScrollTo().performSemanticsAction(SemanticsActions.OnClick).assertIsOn()
        screen.onNodeWithText("анимации нет", substring = true).assertExists()
        open()
        val flat = shot("details-plain")
        assertEquals(HubColors.background.toArgb(), flat.getPixel(10, 300)) // фон ровный
    }

    @Test
    fun `haptics can be switched off`() {
        open()
        screen.onNodeWithText("Нет").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        val before = shadowOf(view).lastHapticFeedbackPerformed()
        open()
        screen.onNodeWithText("Настройки").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        screen.waitForIdle()
        screen.onNodeWithText("Нажатий: 1", substring = true).assertExists()
        assertEquals(before, shadowOf(view).lastHapticFeedbackPerformed())
        assertEquals(Strength.OFF.tick, 0)
    }

    @Test
    fun `components react`() {
        screen.mainClock.autoAdvance = false
        screen.onNodeWithText("Настройки").performTouchInput { down(Offset(width * 0.2f, centerY)) }
        screen.mainClock.advanceTimeBy(200) // внутри прокрутки нажатие засчитывается не сразу
        shot("details-held")
        screen.mainClock.autoAdvance = true
        screen.onNodeWithText("Настройки").performTouchInput { up() }
        screen.onNodeWithText("Карта").performScrollTo().performSemanticsAction(SemanticsActions.OnClick).assertIsSelected()
        screen.onNodeWithText("Daily").performScrollTo().assertHeightIsAtLeast(48.dp).performTouchInput { down(center); up() }
        screen.onNodeWithText("Daily").assertIsSelected()
        screen.onNodeWithContentDescription("Проба шкалы").performScrollTo().performTouchInput { down(center) }
        screen.mainClock.advanceTimeBy(500)
        shot("details-scale")
        screen.onNodeWithContentDescription("Проба шкалы").performTouchInput { up() }
        screen.onNodeWithText("Сдвинь, чтобы стереть").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        screen.onNodeWithText("Подтверждено: 1").assertExists()
        screen.onNodeWithText("Уведомление", substring = true).performScrollTo()
        shot("details-end")
    }

    @Test
    fun `mock screens have no inputs`() {
        screen.onNodeWithText("Экраны").performClick()
        shot("mock-connection")
        screen.onNodeWithText("Развернуть").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        screen.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        screen.onNode(hasScrollAction()).performTouchInput { swipeUp() }
        screen.onNodeWithText("Свернуть").assertExists()
        shot("mock-gateway")
        screen.onNode(hasText("Study") and isSelectable()).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        shot("mock-study")
        screen.onNodeWithText("освоено 7 из 12", substring = true).assertExists()
    }

    @Test
    fun `settings survive recreation`() {
        open()
        set("Свет фона", 0f)
        screen.activityRule.scenario.recreate()
        copy()
        assertTrue("AMBIENT = 0.00f" in clip)
    }

    @Test
    fun `app has no network access`() {
        val app = screen.activity
        assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(Manifest.permission.INTERNET))
        val asked = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
        assertFalse(asked.joinToString(), asked.any { it.startsWith("android.permission.") })
    }

    @Test
    fun `defaults stay readable and the warning can trigger`() {
        assertTrue(Tuning().mutedContrast() >= 4.5f)
        assertTrue(Tuning(surface = 0.3f, ambient = 2f).mutedContrast() < 4.5f)
    }
}
