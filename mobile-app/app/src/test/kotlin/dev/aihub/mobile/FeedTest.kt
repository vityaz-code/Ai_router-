package dev.aihub.mobile

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.aihub.core.Department
import dev.aihub.core.Endpoint
import dev.aihub.core.Token
import dev.aihub.mobile.ui.Effects
import dev.aihub.mobile.ui.FeedScreen
import dev.aihub.mobile.ui.HubTheme
import dev.aihub.mobile.ui.revealed
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** Лента языков: оба вида карточек, срок, запасной путь и режимы без движения. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
class FeedTest {
    private val app get() = ApplicationProvider.getApplicationContext<TestApp>()
    private val gateway = FakeGateway()
    private val practiced = mutableListOf<String?>()

    @get:Rule
    val screen = createAndroidComposeRule<ComponentActivity>()

    @Before
    fun start() {
        gateway.server.start()
        app.storage.endpoint = Endpoint.parse(gateway.url)
        app.storage.setToken(Department.STUDY, Token.parse(tokenOf(Department.STUDY)))
    }

    @After
    fun stop() = gateway.server.close()

    private fun show(effects: Effects, language: String = "es", skill: String? = null) {
        app.feed.open(language, skill)
        screen.setContent { HubTheme(effects) { Surface { FeedScreen(app.feed, "Español") { practiced += it.item } } } }
        screen.waitUntil(10_000) {
            screen.waitForIdle() // ответ приходит через главный поток, а сам он в Robolectric не крутится
            app.feed.busy == null && app.feed.feed != null || app.feed.error != null
        }
    }

    private fun page(index: Int) = screen.onNode(hasScrollToIndexAction()).performScrollToIndex(index)
    private fun wait(text: String) = screen.waitUntilAtLeastOneExists(hasText(text, substring = true), 10_000)
    private fun shot(name: String) = screen.onRoot().captureRoboImage("build/screenshots/$name.png")
    private fun count(text: String, expected: Int) = screen.onAllNodesWithText(text).assertCountEquals(expected)
    private fun click(text: String) {
        screen.waitUntil(10_000) {
            screen.onAllNodesWithText(text).fetchSemanticsNodes().firstOrNull()?.config?.contains(SemanticsProperties.Disabled) == false
        }
        screen.onAllNodesWithText(text).onFirst().performSemanticsAction(SemanticsActions.OnClick)
    }
    /** При ручных часах нажатие доходит до экрана не сразу: ждём, пока кнопка сменит подпись. */
    private fun press(text: String) {
        click(text)
        screen.waitUntil(10_000) {
            screen.mainClock.advanceTimeByFrame()
            screen.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty()
        }
    }
    private fun requests() = generateSequence { gateway.server.takeRequest(0, TimeUnit.SECONDS) }.toList()

    @Test
    fun `frames play one by one, stop on pause and at the end`() {
        screen.mainClock.autoAdvance = false
        app.feed.open("es")
        screen.setContent { HubTheme(LIVELY) { Surface { FeedScreen(app.feed, "Español") {} } } }
        screen.waitUntil(10_000) { screen.mainClock.advanceTimeByFrame(); app.feed.items.isNotEmpty() }
        screen.mainClock.advanceTimeBy(500)
        count("Я хочу воды", 1)
        count("quiero = я хочу", 0)
        screen.mainClock.advanceTimeBy(2_600)
        count("Я хочу воды", 0)
        count("quiero = я хочу", 1)
        shot("feed-build")
        press("Пауза")
        screen.mainClock.advanceTimeBy(20_000)
        count("quiero = я хочу", 1)
        shot("feed-animation")
        press("Продолжить")
        screen.mainClock.advanceTimeBy(3_500)
        count("дальше предмет", 1)
        screen.mainClock.advanceTimeBy(3_500)
        count("Сначала", 1) // по кругу не крутится
        press("Сначала")
        screen.mainClock.advanceTimeBy(100)
        count("Я хочу воды", 1)
    }

    @Test
    fun `without motion all frames stand still`() {
        show(Effects())
        screen.mainClock.advanceTimeBy(20_000)
        for (caption in listOf("Я хочу воды", "quiero = я хочу", "дальше предмет")) count(caption, 1)
        count("Пауза", 0)
        shot("feed-still")
    }

    @Test
    fun `low memory phone gets still frames too`() {
        show(Effects(motion = true))
        for (caption in listOf("Я хочу воды", "quiero = я хочу", "дальше предмет")) count(caption, 1)
        count("Пауза", 0)
    }

    @Test
    fun `talkback gets still frames`() {
        shadowOf(app.getSystemService(AccessibilityManager::class.java)).setTouchExplorationEnabled(true)
        show(LIVELY)
        count("дальше предмет", 1)
        count("Пауза", 0)
    }

    @Test
    fun `video is a link with a warning, tiktok is not contacted`() {
        val browser = ComponentName("com.example.browser", "com.example.browser.Main")
        val packages = shadowOf(app.packageManager)
        show(LIVELY)
        screen.onNodeWithText("Quiero: чего я хочу").assertIsDisplayed() // лента открывается с начала
        screen.onNode(hasScrollToIndexAction()).performTouchInput { swipeUp() }
        wait("Второе объяснение")
        page(2)
        wait("TikTok · @prof.ana")
        count("[UNVERIFIED] не проверено", 1)
        wait("Уровень автор не указал, искали для A1.")
        wait("#aprenderespanol")
        shot("feed-video")
        packages.addActivityIfNotPresent(browser)
        packages.addIntentFilterForActivity(browser, IntentFilter(Intent.ACTION_VIEW).apply {
            addCategory(Intent.CATEGORY_DEFAULT); addCategory(Intent.CATEGORY_BROWSABLE); addDataScheme("https")
        })
        assertNull(shadowOf(app).nextStartedActivity)
        click("Открыть в TikTok")
        assertEquals("https://www.tiktok.com/@prof.ana/video/738", shadowOf(app).nextStartedActivity.dataString)
        assertEquals(listOf("/v1/study/languages/feed/es"), requests().map { it.target })
    }

    @Test
    fun `explainer shows its skill, video has none`() {
        show(LIVELY)
        screen.onAllNodesWithText("Навык: ступень 1 из 5").onFirst().assertIsDisplayed()
        screen.onAllNodesWithText("14 из 20 XP до ступени 2 · пора повторить").onFirst().assertIsDisplayed()
        shot("feed-skill")
        page(2)
        wait("TikTok · @prof.ana")
        assertNull(app.feed.items.last().skillId)
    }

    @Test
    fun `skill without an explainer is offered first`() {
        gateway.replies["GET /v1/study/languages/feed/es/hay"] = gateway.replies.getValue("GET /v1/study/languages/feed/es")
        show(LIVELY, skill = "hay")
        screen.onNodeWithText("Для этого навыка объяснения ещё нет").assertIsDisplayed()
        page(1)
        wait("Quiero: чего я хочу")
        assertEquals("/v1/study/languages/feed/es/hay", requests().single().target)
    }

    @Test
    fun `cards leave when their time is over`() {
        show(LIVELY)
        assertEquals(3, app.feed.items.size)
        app.clock.addAndGet(3_601_000)
        screen.mainClock.advanceTimeBy(61_000)
        screen.waitForIdle()
        assertEquals(listOf("aaaaaaaaaaaa", "bbbbbbbbbbbb"), app.feed.items.map { it.id })
        app.clock.addAndGet(1_000_000_000)
        screen.mainClock.advanceTimeBy(61_000)
        wait("Лента пока пуста")
    }

    @Test
    fun `empty feed offers an explainer and spends the quota only on request`() {
        show(LIVELY, "fr")
        wait("Лента пока пуста")
        wait("Поиск видео TikTok на сервере выключен.")
        shot("feed-empty")
        assertTrue(requests().none { it.method == "POST" })
        gateway.replies["GET /v1/study/languages/feed/fr"] = gateway.replies.getValue("GET /v1/study/languages/feed/es")
        click("Сделать объяснение")
        wait("Quiero: чего я хочу")
        assertEquals("""{"language":"fr","item":"querer"}""", requests().single { it.method == "POST" }.body!!.utf8())
        click("Заниматься")
        assertEquals(listOf("querer"), practiced)
    }

    @Test
    fun `rejected explainer, failures and an older server`() {
        show(LIVELY, "fr")
        gateway.replies["POST /v1/study/languages/feed/animation"] = """{"status":"disputed","language":"fr","item":"querer","card":null,
            "answer_check":{"status":"disputed","reason":null,"notes":"так не говорят"},"verification":"disputed"}"""
        click("Сделать объяснение")
        wait("так не говорят")
        gateway.failures["POST /v1/study/languages/feed/animation"] = 429
        click("Сделать объяснение")
        wait("не помещается в остаток")
        gateway.replies.remove("GET /v1/study/languages/feed/fr")
        click("Обновить")
        wait("На сервере ещё нет ленты")
    }

    @Test
    fun `nothing of the feed is written to the phone`() {
        show(LIVELY)
        assertTrue(app.storage.languages.history().isEmpty())
        assertFalse("tiktok" in app.languages.export())
        screen.runOnUiThread { app.feed.forget() }
        assertNull(app.feed.feed)
        assertTrue(app.feed.items.isEmpty())
    }

    @Test
    fun `phrase is revealed word by word`() {
        assertEquals(listOf(0, 6, 9, 14, 14), listOf(0f, 0.2f, 0.5f, 0.9f, 1f).map { revealed("Quiero un café", it) })
        assertEquals(4, revealed("Hola", 0.01f))
    }

    private companion object {
        val LIVELY = Effects(motion = true, depth = true)
    }
}
