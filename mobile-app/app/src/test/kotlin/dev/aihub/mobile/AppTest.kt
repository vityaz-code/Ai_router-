package dev.aihub.mobile

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.view.WindowManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import com.github.takahirom.roborazzi.captureRoboImage
import dev.aihub.core.Admin
import dev.aihub.core.Author
import dev.aihub.core.DailyMessage
import dev.aihub.core.DailyStore
import dev.aihub.core.Department
import dev.aihub.core.Endpoint
import dev.aihub.core.Form
import dev.aihub.core.Provider
import dev.aihub.core.School
import dev.aihub.core.Token
import dev.aihub.core.Verification
import java.io.File
import java.net.URI
import java.security.ProviderException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Настоящий экран приложения поверх подменного gateway. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
class AppTest {
    private val app get() = ApplicationProvider.getApplicationContext<TestApp>()
    private val gateway = FakeGateway()
    private val screen = createAndroidComposeRule<MainActivity>()

    /** Данные готовятся до запуска Activity. Тест "first run" начинает с пустого телефона. */
    private val setup = TestRule { base, description ->
        object : Statement() {
            override fun evaluate() {
                gateway.server.start()
                if (!description.methodName.startsWith("first run")) {
                    app.storage.endpoint = Endpoint.parse(gateway.url)
                    Department.entries.forEach { app.storage.setToken(it, Token.parse(tokenOf(it))) }
                }
                if (description.methodName.startsWith("keystore")) {
                    app.storage.daily.add(DailyMessage(Author.USER, "ВАЖНОЕ"))
                    app.storage.coding.remember("t", "x")
                    app.keystoreFailure = ProviderException("Keystore operation failed")
                }
                base.evaluate()
            }
        }
    }

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(setup).around(screen)

    @After
    fun stop() = gateway.server.close()

    private fun wait(text: String) = screen.waitUntilAtLeastOneExists(hasText(text, substring = true), 10_000)
    private fun until(done: () -> Boolean) = screen.waitUntil(10_000) {
        screen.waitForIdle() // выполняет то, что ждёт в главном потоке
        done()
    }
    /** Кнопки появляются и включаются по мере ответов сервера, поэтому нажатие их ждёт. */
    private fun click(text: String) {
        until { screen.onAllNodesWithText(text).fetchSemanticsNodes().firstOrNull()?.config?.contains(SemanticsProperties.Disabled) == false }
        screen.onAllNodesWithText(text).onFirst().performSemanticsAction(SemanticsActions.OnClick)
    }
    private fun press(description: String) = screen.onNodeWithContentDescription(description).performSemanticsAction(SemanticsActions.OnClick)
    private fun type(field: String, text: String) =
        screen.onNode(hasText(field) and hasSetTextAction()).performTextInput(text)
    private fun shot(name: String) = screen.onRoot().captureRoboImage("build/screenshots/$name.png")
    private fun requests() = generateSequence { gateway.server.takeRequest(0, TimeUnit.SECONDS) }.toList()
    private fun dailyFiles() = File(app.filesDir, "hub/daily/data").walk().filter { it.isFile }.count()

    @Test
    fun `first run connects and checks every token`() {
        wait("Отделы откроются, когда")
        screen.onAllNodesWithText("Подключить").assertCountEquals(6)
        screen.onAllNodes(hasSetTextAction()).assertCountEquals(0) // токены свёрнуты
        shot("connection-first")
        click("Настроить сервер")
        screen.onNode(hasText("Daily") and !hasSetTextAction()).assertIsNotEnabled() // вкладка закрыта
        type("Адрес gateway", "8.8.8.8:8080")
        type("Coding", tokenOf(Department.CODING))
        click("Сохранить и проверить")
        wait("Это публичный адрес")
        assertNull(app.storage.endpoint)

        screen.runOnUiThread { app.connection.endpoint = gateway.url }
        type("Study", tokenOf(Department.STUDY))
        type("Daily", tokenOf(Department.CODING).replace("coding-", "daily--")) // чужому токену gateway откажет
        click("Сохранить и проверить")
        wait("Gateway отвечает")
        wait("Токен принят, квота израсходована на 12%")
        wait("Доступ запрещён")
        shot("connection")
        press("Свернуть токены gateway")
        until { screen.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty() }
        wait("Сохранены: Coding, Study, Daily.")
        screen.onNode(hasText("Daily") and !hasSetTextAction()).assertIsEnabled()
        // Токен не остаётся на экране и не отправляется при проверке адреса
        screen.onAllNodesWithText("coding-token", substring = true).assertCountEquals(0)
        assertNull(requests().first { it.target == "/healthz" }.headers["Authorization"])
    }

    @Test
    fun `coding runs a task and keeps the marker`() {
        wait("Новая задача")
        type("Цель задачи", "Добавить кэш")
        type("Файлы проекта, по одному в строке", "src/app.py\n src/x.py ")
        click("Запустить")
        wait("[UNVERIFIED] не проверено")
        screen.onNodeWithText("Показать src/cache.py").performScrollTo()
        shot("coding")
        val body = requests().single { it.target == "/v1/coding/tasks" }.body!!.utf8()
        assertTrue(body, Regex(""""task_id":"phone-\d{8}-\d{6}","goal":"Добавить кэш","files":\["src/app.py","src/x.py"]""") in body)
        assertTrue("[UNVERIFIED]" in app.storage.coding.export())

        click("task-1")
        wait("Добавить запись")
        shot("diary")
        click("Продолжить эту задачу")
        wait("Продолжение задачи")
        click("Запустить")
        until { app.storage.coding.history().size == 2 }
        val second = requests().single { it.target == "/v1/coding/tasks" }.body!!.utf8()
        assertTrue(second, "\"task_id\":\"task-1\"" in second && "goal" !in second)
    }

    @Test
    fun `lost connection points to the diary`() {
        wait("Новая задача")
        until { app.coding.busy == null }
        gateway.server.close()
        type("Цель задачи", "Добавить кэш")
        click("Запустить")
        wait("её ход записан в дневнике phone-")
        assertEquals("Добавить кэш", app.coding.instructions) // текст не потерян
    }

    @Test
    fun `result lost with the connection is taken from the server`() {
        val task = "POST /v1/coding/tasks"
        wait("Новая задача")
        gateway.failures[task] = 504
        type("Цель задачи", "Добавить кэш")
        click("Запустить")
        wait("Забрать результат")
        val sent = requests().single { it.target == "/v1/coding/tasks" }.body!!.utf8()
        val (id, run) = listOf("task_id", "run_id").map { Regex(""""$it":"([^"]+)"""").find(sent)!!.groupValues[1] }
        assertEquals(id, CodingModel(app).pending?.taskId) // помнит и после перезапуска

        val done = gateway.replies.getValue(task).replace("task-2", id)
        val state = "GET /v1/coding/tasks/$id"
        gateway.replies[state] = """{"running":true,"result":null}"""
        click("Забрать результат")
        wait("Задача ещё выполняется")
        gateway.replies[state] = """{"running":false,"result":${done.replaceFirst("{", """{"run_id":"$run",""")}}"""
        click("Забрать результат")
        wait("Показать src/cache.py")
        until { app.coding.busy == null }
        assertNull(app.coding.pending)
        assertNull(app.storage.coding.get("pending"))
        assertEquals("", app.coding.instructions)
        assertEquals(1, app.storage.coding.history().size)

        // Ответ прошлого запуска не выдаётся за новый
        gateway.replies["GET /v1/coding/tasks/$id"] = gateway.replies.getValue(state)
        type("Указания", "ещё")
        click("Запустить")
        wait("Забрать результат")
        click("Забрать результат")
        wait("Задача завершилась без ответа")
        assertNull(app.coding.pending)
    }

    @Test
    fun `diary opens the last full answer`() {
        gateway.replies["GET /v1/coding/tasks/task-1"] = """{"running":false,"result":${gateway.replies["POST /v1/coding/tasks"]}}"""
        wait("task-1")
        click("task-1")
        wait("Последний ответ с файлами")
        click("Последний ответ с файлами")
        wait("Показать src/cache.py")
    }

    @Test
    fun `study warns about a concept outside the program and a partial sync`() {
        gateway.replies["POST /v1/study/step"] = """{"status":"not_in_program","subject":"maths","concept":"derivation",
            "name":"Dérivation","requested_concept":null,"step_id":null,"explanation":null,"question":null,
            "program_check":{"status":"none","reason":null,"facts":null},"verification":"skipped"}"""
        gateway.replies["GET /v1/study/sync"] = """{"status":"partial","sources":{"pronote":{"status":"partial","age_seconds":60,
            "stale":false,"records":4,"warnings":["tests unavailable: X"]}},"events":[],"quarantine":0,"items":[]}"""
        gateway.replies["POST /v1/study/sync"] = """{"status":"partial","sources":{},"events":[{"type":"new_homework","title":"DM 9"}],
            "quarantine":0,"no_new_tasks":null}"""
        click("Study")
        wait("Mathématiques")
        click("Mathématiques")
        click("Следующий шаг")
        wait("Gemini не нашёл эту тему в действующей программе")
        shot("study-outside")
        screen.onAllNodesWithText("Отправить ответ").assertCountEquals(0)
        assertTrue("не нашёл эту тему" in app.storage.study.export())
        click("Школа · 1")
        wait("PRONOTE: прочитано не всё")
        screen.onNodeWithText("tests unavailable: X").assertExists()
        click("Опросить школу")
        wait("прочитано не всё.")
        wait("Новое задание: DM 9") // найденное показывается и при неполном опросе
    }

    @Test
    fun `study shows freshness, quarantine and an adaptive step`() {
        click("Study")
        wait("Программа Франции, premiere")
        click("Школа · 1")
        wait("PRONOTE: вход отклонён или токен протух")
        screen.onNodeWithText("Данные устарели: последний успех 2 дн назад", substring = true).assertExists()
        screen.onNodeWithText("Почта: нет подключения").assertExists()
        click("Опросить школу")
        wait("Есть ли новое, неизвестно")
        shot("study-school")
        screen.onNodeWithText("Другой срок: Classroom 2027-01-02").assertExists()
        click("Espagnol")
        click("Назначить")
        until { app.study.busy == null }
        val decision = requests().single { it.target == "/v1/study/quarantine" && it.method == "POST" }.body!!.utf8()
        assertEquals("""{"id":"aaaaaaaaaaaa","action":"assign","subject":"espagnol"}""", decision)

        click("Занятие")
        click("Mathématiques")
        click("Следующий шаг")
        wait("Calculer")
        screen.onNodeWithText("[UNVERIFIED] не проверено").assertExists()
        shot("study-step")
        type("Твой ответ", "f'(2) = 7")
        click("Отправить ответ")
        wait("Мастерство: 60%")
        assertNull(app.storage.study.get("step"))
    }

    private fun maths() {
        click("Study")
        wait("Mathématiques")
        click("Mathématiques")
    }
    private fun sent(path: String) = requests().single { it.target == path && it.method == "POST" }.body!!.utf8()

    @Test
    fun `flaw hunt asks for the error type and reports active time`() {
        maths()
        click("Найти ошибку")
        click("Следующий шаг")
        wait("Тема для тебя новая") // ответ сервера - обычный шаг
        requests()
        gateway.replies["POST /v1/study/step"] = """{"status":"step","subject":"maths","concept":"derivation","name":"Dérivation",
            "mode":"reprise","dimension":"transfert","step_id":"0123456789ab","explanation":"x","question":"Trouver l'erreur.",
            "program_check":{"status":"verified"},"verification":"verified","activity":"flaw_hunt","hint_available":true,
            "decision":{"format":"counterexample","tier":3,"error_tag":null,"tired":true},
            "error_tags":{"calcul":"счёт","hypothese":"условие"}}"""
        gateway.replies["POST /v1/study/hint"] = """{"hint":"Regarde le signe","verification":"verified"}"""
        gateway.replies["POST /v1/study/answer"] = """{"status":"graded","subject":"maths","concept":"derivation","scores":{"transfert":0.5},
            "feedback":"Non.","gap":null,"answer_check":{"status":"verified"},"verification":"verified","mastery":0.5,"closed":false,
            "error_tag":"calcul","flaw":{"planted":"calcul","found":false}}"""
        click("Следующий шаг")
        wait("Какая здесь ошибка?")
        screen.onNodeWithText("Ты устал, поэтому на ступень проще", substring = true).assertExists()
        shot("study-flaw")
        type("Твой ответ", "signe")
        click("Отправить ответ")
        wait("Выбери тип ошибки")
        click("Подсказка: ответ с ней весит меньше")
        wait("Regarde le signe")
        app.clock.addAndGet(30_000)
        screen.activityRule.scenario.moveToState(Lifecycle.State.CREATED) // свёрнуто: время не идёт
        app.clock.addAndGet(600_000)
        screen.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        app.clock.addAndGet(15_000)
        click("условие применения")
        click("Отправить ответ")
        wait("В решении была другая ошибка: вычисление")
        val requests = requests().associate { it.target to it.body?.utf8().orEmpty() }
        assertEquals("""{"subject":"maths","activity":"flaw_hunt"}""", requests["/v1/study/step"])
        assertTrue(requests["/v1/study/answer"]!!, """"latency_ms":45000,"error_tag":"hypothese"""" in requests["/v1/study/answer"]!!)
    }

    @Test
    fun `raid shows its targets and rest is only advice`() {
        gateway.replies["POST /v1/study/step"] = """{"status":"rest","subject":"maths"}"""
        maths()
        click("Рейд")
        click("Следующий шаг")
        wait("пора сделать перерыв")
        assertNull(app.storage.study.get("step"))
        requests()
        gateway.replies["POST /v1/study/step"] = """{"status":"step","subject":"maths","concept":"derivation","name":"Dérivation",
            "step_id":"0123456789ab","explanation":"x","question":"Q","verification":"verified","activity":"raid",
            "raid":{"targets":[{"concept":"derivation","reason":"recheck","done":false},{"concept":"calcul_litteral","reason":"weak","done":true}],
            "done":1,"total":2}}"""
        click("Продолжить всё равно")
        wait("Рейд: закрыто 1 из 2")
        screen.onNodeWithText("Dérivation: перепроверка").assertExists()
        assertEquals("""{"subject":"maths","activity":"raid","ignore_fatigue":true}""", sent("/v1/study/step"))
        shot("study-raid")
    }

    @Test
    fun `map hides what is in the fog`() {
        maths()
        click("Контрольная")
        click("Карта")
        wait("В тумане ещё тем: 7")
        screen.onNodeWithText("Сначала: Dérivation").assertExists()
        screen.onAllNodesWithText("Заниматься").assertCountEquals(2) // закрытую предпосылками тему не начать
        shot("study-map")
        click("Заниматься")
        wait("Calculer") // шаг открылся на первом виде
    }

    @Test
    fun `boss fight runs against the clock`() {
        maths()
        click("Контрольная")
        click("Сдвинь, чтобы начать")
        wait("Осталось 24:00")
        screen.onNodeWithText("[UNVERIFIED] не проверено").assertExists()
        shot("study-boss")
        type("Твоя работа", "f'(x) = 2x")
        app.clock.addAndGet(24 * 60_000)
        screen.mainClock.advanceTimeBy(1_100)
        wait("Время вышло")
        click("Сдвинь, чтобы сдать")
        wait("13 / 20")
        screen.onNodeWithText("Dérivation: 40%", substring = true).assertExists()
        wait("На перепроверку ушли темы: Dérivation")
        shot("study-boss-result")
        gateway.replies["POST /v1/study/boss"] = """{"status":"locked","subject":"maths","needed":2,"ready":1}"""
        click("Убрать")
        click("Сдвинь, чтобы начать")
        wait("Нужно хотя бы 2 темы с проверенным ответом, пока есть 1")
    }

    @Test
    fun `readiness leads from the test to today's exercise`() {
        maths()
        click("Готовность")
        wait("DS n°2")
        screen.onNodeWithContentDescription("Готовность, DS n°2: 14,1 из 20, цель 16").assertExists()
        screen.onAllNodesWithText("Слабее всего: оформление").assertCountEquals(2)
        screen.onNodeWithText("термины 17,5, метод 15, перенос на новую задачу не проверялось, оформление 12,4").assertExists()
        screen.onNodeWithText("Пройдено после 01.12: Dérivation, Calcul littéral").assertExists()
        screen.onNodeWithText("нет графа понятий", substring = true).assertExists()
        screen.onNodeWithText("освоено 1 из 2").assertExists()
        shot("study-ready")
        click("Показать темы")
        wait("в школе сняли баллы")
        screen.onNodeWithText("Методы с уроков: Équation de la tangente (не проверен)").performScrollTo()
        shot("study-ready-topics")
        requests()
        click("Начать: закрыть пробелы")
        wait("Calculer")
        assertEquals("""{"subject":"maths","concept":"derivation"}""", sent("/v1/study/step"))
    }

    @Test
    fun `school test topics go into the mock exam`() {
        gateway.replies.computeIfPresent("GET /v1/study/readiness") { _, body ->
            body.replace(""""to":"2026-12-29","status":"next"""", """"to":"2026-12-29","status":"today"""")
        }
        maths()
        click("Готовность")
        click("К пробной контрольной")
        wait("Сначала темы школьной контрольной: Dérivation, Calcul littéral")
        requests()
        click("Сдвинь, чтобы начать")
        wait("Осталось 24:00")
        assertEquals("""{"subject":"maths","concepts":["derivation","calcul_litteral"]}""", sent("/v1/study/boss"))
    }

    @Test
    fun `lesson and lost points are explained once`() {
        maths()
        click("Готовность")
        wait("Уроки без темы: 1")
        requests()
        screen.onAllNodesWithText("Dérivation").onFirst().performScrollTo()
        click("Dérivation")
        click("Назначить тему")
        until { app.study.busy == null }
        assertEquals("""{"id":"cccccccccccc","concepts":["derivation"]}""", sent("/v1/study/cours"))

        click("Указать, за что сняли")
        click("вычисление")
        type("Снято баллов", "1,5")
        click("Добавить ещё одну причину")
        wait("Снято: вычисление 1,5")
        click("оформление")
        type("Снято баллов", "3")
        shot("study-ready-grade")
        click("Сохранить")
        until { screen.onAllNodesWithText("Снято баллов").fetchSemanticsNodes().isEmpty() }
        assertEquals("""{"id":"bbbbbbbbbbbb","losses":{"calcul":1.5,"redaction":3.0}}""", sent("/v1/study/grades"))

        click("Записать оценку")
        type("Название работы", "Interro")
        type("Оценка", "11,5")
        type("Что написал учитель", "Calculs faux")
        gateway.failures["POST /v1/study/grades"] = 503
        click("Сохранить")
        until { app.study.error != null }
        screen.onNodeWithText("Interro").assertExists() // введённое не пропало
        gateway.failures.clear()
        requests()
        click("Сохранить")
        until { screen.onAllNodesWithText("Снято баллов").fetchSemanticsNodes().isEmpty() }
        assertEquals("""{"subject":"maths","title":"Interro","grade":11.5,"out_of":20.0,"feedback":"Calculs faux"}""", sent("/v1/study/grades"))
    }

    @Test
    @Config(qualifiers = "+night")
    fun `readiness in the dark`() {
        maths()
        click("Готовность")
        wait("DS n°2")
        shot("study-ready-dark")
    }

    @Test
    fun `telemetry is shown under the hood`() {
        maths()
        wait("Дней подряд: 4, лучшая серия: 9")
        screen.onNodeWithText("Заметна усталость").assertExists()
        click("Показать числа")
        wait("Усталость 41%")
        screen.onNodeWithText("45%, поиск ошибки, контрпример, сложность 3, 2 мин, с подсказкой, ошибка: вычисление, [UNVERIFIED]").assertExists()
        screen.onNodeWithContentDescription("Вес формата сначала доказательство").performScrollTo()
        shot("study-telemetry")
    }

    @Test
    fun `languages live apart from the school`() {
        click("Study")
        wait("Mathématiques")
        click("Языки")
        wait("Español")
        click("Español")
        click("собрать фразу")
        click("Дальше")
        wait("Собери")
        screen.onNodeWithText("[UNVERIFIED] не проверено").assertExists()
        assertEquals("""{"language":"es","format":"assembly"}""", sent("/v1/study/languages/step"))
        click("Quiero")
        click("agua")
        shot("languages-step")
        assertEquals("Quiero agua", app.languages.answer)
        click("Убрать последнее слово")
        assertEquals("Quiero", app.languages.answer)
        click("agua")
        click("Подсказка: ответ с ней весит меньше")
        wait("Начни с глагола")
        click("Отправить ответ")
        wait("Quisiera agua")
        wait("Следующее повторение: 2026-12-29")
        shot("languages-graded")
        assertNull(app.storage.languages.get("step"))

        assertTrue("Quiero agua" in app.languages.export())
        assertTrue(app.storage.study.history().isEmpty())
        assertFalse("Quiero" in app.study.export())
        assertNull(app.study.step)

        click("Конструкции")
        wait("Сначала: Quiero + infinitivo")
        shot("languages-items")
        gateway.replies["POST /v1/study/languages/step"] = """{"status":"step","language":"en","item":"querer","title":"Third",
            "kind":"due","locale":"en-US","step_id":"feedfeedfeed","explanation":"","question":"Repeat, then write your own.",
            "speak":"I figured it out.","tokens":[],"verification":"verified"}"""
        click("Занятие")
        click("Дальше")
        wait("I figured it out.")
        screen.onNodeWithText("Прослушать").assertExists()
        shot("languages-speak")
        click("Убрать")
        click("Конструкции")
        gateway.replies["POST /v1/study/languages/step"] = """{"status":"done_today","language":"es","next_due":"2026-12-30"}"""
        click("Занятие")
        click("Дальше")
        wait("На сегодня всё.")
        click("Лицей")
        wait("Mathématiques")
    }

    @Test
    fun `feed opens from the languages and leads to practice`() {
        click("Study")
        wait("Mathématiques")
        click("Языки")
        wait("Español")
        click("Español")
        click("Лента объяснений")
        wait("Quiero: чего я хочу")
        shot("feed-app")
        click("Заниматься")
        wait("Собери")
        assertEquals("""{"language":"es","item":"querer","reel":"aaaaaaaaaaaa"}""", sent("/v1/study/languages/step"))
        click("Лента объяснений")
        wait("Quiero: чего я хочу")
        screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() }
        wait("К повторению")
        assertNull(app.feed.language)
    }

    @Test
    fun `confirmed answer grows the skill and the feed trains it`() {
        click("Study")
        wait("Mathématiques")
        click("Языки")
        wait("Español")
        click("Español")
        click("Лента объяснений")
        wait("Навык: ступень 1 из 5")
        click("Заниматься")
        wait("Собери")
        click("Quiero")
        click("Отправить ответ")
        wait("Скрыть")
        screen.onAllNodesWithText("Quiero + infinitivo: ступень 2 из 5. +10 XP").onFirst().assertExists()
        shot("skill-news")
        click("Навыки") // плашка ничего не закрывает
        wait("Español · es, навыков: 1")
        wait("Пора повторить")
        wait("14 из 20 XP, подтверждений: 2")
        wait("Пробел: держится слабо")
        screen.onAllNodesWithText("Пробелы в ленте").onFirst().assertExists()
        shot("skills")
        click("Занятие")
        click("Вернуться в ленту") // к карточкам этого же навыка
        until { app.feed.items.isNotEmpty() }
        assertEquals("es" to "querer", app.feed.language to app.feed.focus)
        screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() }
        click("Навыки")
        click("Тренировать в ленте")
        until { app.feed.items.map { it.id } == listOf("aaaaaaaaaaaa") }
        assertTrue(app.storage.study.history().isEmpty()) // школа о навыках не знает
    }

    @Test
    fun `university target binds the school and the language profile`() {
        click("Study")
        wait("Mathématiques")
        click("Вузы")
        wait("Выбери вуз")
        gateway.replies["GET /v1/study/portrait"] = gateway.replies.getValue("POST /v1/study/portrait/target")
        click("Uni Test")
        wait("Не хватает: 1,9 из 20")
        assertEquals("""{"target":"uni"}""", sent("/v1/study/portrait/target"))
        wait("Записано 2026-12-01, сверено со страницей вуза 2026-12-20.")
        screen.onAllNodesWithText("Записано 2026-12-01. Со страницей вуза ещё не сверено.").assertCountEquals(2)
        screen.onAllNodesWithText(Verification.UNVERIFIED.label).assertCountEquals(2)
        wait("Сверено с источником")
        screen.onAllNodesWithText(Verification.VERIFIED.label).assertCountEquals(0) // Gemini требования не проверяет
        wait("Не подтверждено требований: 2 из 3")
        wait("Это не решение приёмной комиссии")
        shot("universities")

        click("Языковой профиль")
        wait("Uni Test требует B2, до него ступеней CEFR: 3.")
        wait("твой CEFR приложение не измеряет")
        wait("подтверждений: 4, последнее 2026-10-01")
        wait("Сначала: Quiero + infinitivo")
        shot("language-profile")
        click("Тренировать в ленте")
        until { app.feed.items.map { it.id } == listOf("bbbbbbbbbbbb", "aaaaaaaaaaaa") }
        wait("Пробел: держится слабо")
        shot("feed-gaps")
        screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() }

        click("Вузы")
        click("Пробелы предмета")
        wait("оформление: держится слабо")
        wait("Контрольная: 2026-12-30")
        press("Оценки: Dérivation")
        wait("подтверждений: 2, дата неизвестна")
        shot("school-gaps")
        requests()
        press("Заниматься: Dérivation")
        until { app.study.step != null && app.study.busy == null }
        assertEquals("""{"subject":"maths","concept":"derivation"}""", sent("/v1/study/step"))
    }

    @Test
    fun `older server without a portrait is named`() {
        gateway.failures["GET /v1/study/portrait"] = 404
        click("Study")
        wait("Mathématiques")
        click("Вузы")
        wait("На сервере ещё нет портрета")
    }

    @Test
    fun `skill news leaves by itself`() {
        click("Study")
        wait("Mathématiques")
        click("Языки")
        wait("Español")
        click("Español")
        click("Дальше")
        wait("Собери")
        click("Quiero")
        click("Отправить ответ")
        until { app.languages.news != null }
        until { app.languages.news == null }
        wait("Quiero + infinitivo: ступень 2 из 5. +10 XP") // осталась в оценке
    }

    @Test
    @Config(qualifiers = "+night")
    fun `languages in the dark`() {
        click("Study")
        click("Языки")
        wait("Español")
        click("Español")
        wait("К повторению: 1")
        shot("languages-dark")
    }

    @Test
    fun `an older server without telemetry still gives lessons`() {
        for (path in listOf("telemetry", "languages", "readiness", "cours")) gateway.replies.remove("GET /v1/study/$path")
        maths()
        click("Следующий шаг")
        wait("Calculer")
        screen.onAllNodesWithText("Под капотом").assertCountEquals(0)
        click("Готовность")
        wait("Этот сервер готовность ещё не считает")
    }

    @Test
    fun `open question survives restart`() {
        click("Study")
        wait("Mathématiques")
        click("Mathématiques")
        click("Следующий шаг")
        wait("Calculer")
        val restarted = StudyModel(app)
        assertEquals("0123456789ab", restarted.step?.stepId)
    }

    @Test
    fun `daily answers, shows the timer and forgets after 24 hours`() {
        click("Daily")
        wait("удаляется с телефона через 24 часа")
        type("Спроси что-нибудь", "Как заварить чай?")
        screen.runOnUiThread { app.daily.attach("список.txt", "DAILY-FILE".toByteArray()) }
        click("Отправить")
        wait("[UNVERIFIED] не проверено")
        wait("Файл: список.txt")
        screen.onNodeWithText("Старые записи удалятся через 24 ч 00 мин").assertExists()
        app.clock.addAndGet(5 * 3_600_000 + 60_000)
        screen.mainClock.advanceTimeBy(20_000)
        wait("Старые записи удалятся через 18 ч 59 мин")
        shot("daily")
        assertEquals(3, dailyFiles())

        // Daily не попадает в историю и экспорт других отделов
        for (store in listOf(app.storage.coding, app.storage.study)) {
            assertTrue(store.history().isEmpty())
            assertFalse(Regex("чай|чайник|DAILY-FILE") in store.export())
        }

        // Экран открыт в момент истечения срока
        app.clock.addAndGet(DailyStore.TTL_MILLIS)
        screen.mainClock.advanceTimeBy(20_000)
        wait("удаляется с телефона через 24 часа")
        screen.onAllNodesWithText("Как заварить чай?").assertCountEquals(0)
        until { dailyFiles() == 0 }
    }

    @Test
    fun `opening the app removes expired daily records`() {
        screen.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        app.storage.daily.add(DailyMessage(Author.USER, "x", "f"), "file")
        app.clock.addAndGet(DailyStore.TTL_MILLIS)
        assertEquals(2, dailyFiles())
        screen.activityRule.scenario.moveToState(Lifecycle.State.RESUMED) // открыта вкладка Coding
        until { dailyFiles() == 0 }
    }

    @Test
    fun `wipe returns to the connection screen`() {
        app.storage.coding.remember("t", "x")
        click("Связь")
        press("Развернуть токены gateway")
        click("Стереть всё с этого телефона")
        click("Стереть")
        until { !app.connection.ready && app.connection.busy == null }
        assertNull(app.storage.token(Department.CODING))
        assertTrue(app.storage.coding.history().isEmpty())
    }

    @Test
    fun `wipe waits for running work and nothing comes back`() {
        val hold = CountDownLatch(1)
        wait("Новая задача")
        until { app.coding.busy == null }
        gateway.hold = hold
        screen.runOnUiThread {
            app.coding.project = "ai-hub"
            app.coding.instructions = "Задача"
            app.coding.runTask()
            app.study.nextStep("maths", null)
            app.daily.draft = "Вопрос"
            app.daily.send()
        }
        until { gateway.server.requestCount >= 6 && dailyFiles() == 1 && app.storage.coding.get("pending") != null }
        screen.runOnUiThread { app.connection.wipe() }
        until { app.connection.busy == null }
        hold.countDown()
        assertEquals(emptyList<File>(), File(app.filesDir, "hub").walk().filter { it.isFile }.toList())
        for (model in listOf(app.coding, app.study, app.daily)) assertNull(model.busy)
        until { !app.wiping }
        Thread.sleep(300) // ответы, отпущенные сервером, уже некому записать
        assertEquals(emptyList<File>(), File(app.filesDir, "hub").walk().filter { it.isFile }.toList())
        assertTrue(app.daily.messages.isEmpty() && app.coding.pending == null)
    }

    @Test
    fun `keystore failure keeps the data and does not break the start`() {
        wait("Хранилище ключей телефона не отвечает")
        shot("keystore")
        screen.runOnUiThread { app.daily.reload() }
        assertEquals(1, dailyFiles())
        app.keystoreFailure = null
        click("Прочитать ещё раз")
        until { app.connection.ready }
        click("К отделам")
        click("Daily")
        wait("ВАЖНОЕ")
        assertEquals(1, app.storage.coding.history().size)
    }

    @Test
    fun `unfinished tokens are forgotten with the screen`() {
        click("Связь")
        press("Развернуть токены gateway")
        type("Coding", "secret-typed-token")
        assertEquals(1, app.connection.typed.size)
        click("К отделам")
        until { app.connection.typed.isEmpty() }
    }

    @Test
    fun `question over the quota can be sent without history`() {
        app.storage.daily.add(DailyMessage(Author.USER, "СТАРОЕ"))
        click("Daily")
        wait("СТАРОЕ")
        gateway.failures["POST /v1/chat/completions"] = 429
        type("Спроси что-нибудь", "Новое")
        screen.runOnUiThread { app.daily.attach("a.txt", "ТЕКСТ".toByteArray()) }
        click("Отправить")
        wait("Отправить без истории")
        assertEquals("Новое" to "a.txt", app.daily.draft to app.daily.attachment?.name) // вопрос не потерян
        assertEquals(1, dailyFiles())
        shot("daily-quota")
        requests()
        gateway.failures.clear()
        click("Отправить без истории")
        wait("[UNVERIFIED] не проверено")
        val body = requests().single { it.method == "POST" }.body!!.utf8()
        assertTrue("ТЕКСТ" in body && "СТАРОЕ" !in body)
        screen.onAllNodesWithText("Отправить без истории").assertCountEquals(0)
    }

    private fun secure() = screen.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    @Test
    @Config(sdk = [26])
    fun `old android hides daily and key screens from recents`() {
        wait("Новая задача")
        assertFalse(secure())
        for ((tab, hidden) in listOf("Daily" to true, "Study" to false, "Связь" to true, "К отделам" to false)) {
            click(tab)
            until { secure() == hidden }
        }
    }

    /** Вход с ADMIN_TOKEN и форма одной платформы. */
    private fun openAccounts(platform: String? = null) {
        click("Связь")
        press("Развернуть токены gateway")
        wait("Токены отделов здесь не подходят")
        type("ADMIN_TOKEN", tokenOf(Admin))
        click("Войти")
        wait("вход отклонён")
        platform?.let(::openForm)
    }

    private fun openForm(platform: String) {
        press("Настройки: $platform")
        wait("← Назад")
    }

    @Test
    fun `every platform has its own connect button`() {
        installBrowser(tabs = true)
        openAccounts()
        press("Свернуть токены gateway")
        for (fake in listOf("Подписка Claude его не заменяет", "Подписка ChatGPT его не заменяет")) {
            screen.onNodeWithText(fake, substring = true).assertExists()
        }
        screen.onNodeWithText("Модели").performScrollTo()
        shot("connection-platforms")
        val pages = mapOf(
            "Claude" to "https://platform.claude.com/keys/api-keys",
            "ChatGPT / OpenAI" to "https://platform.openai.com/api-keys",
            "Gemini" to "https://aistudio.google.com/apikey",
            "Google Classroom" to "https://console.cloud.google.com/auth/clients",
            "Gmail и другая почта" to "https://myaccount.google.com/apppasswords",
        )
        for ((platform, page) in pages) {
            press("Подключить: $platform")
            val intent = opened()
            assertEquals(page, intent.dataString)
            assertTrue(intent.hasExtra("android.support.customtabs.extra.SESSION"))
            wait("Сюда она ничего не передаст") // под браузером уже форма этой платформы
            click("← Назад")
            wait("Подключи платформы")
            assertNull(app.accounts.handoff)
        }
        // Адрес PRONOTE у каждой школы свой, выдумывать его нельзя
        press("Подключить: PRONOTE")
        wait("Вход выполняет сервер")
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun `key is not lost while the server is still unknown`() {
        installBrowser(tabs = true)
        screen.runOnUiThread { app.connection.wipe() }
        until { !app.connection.ready && app.connection.busy == null }
        press("Подключить: Claude")
        opened()
        type("API-ключ", "sk-ant-from-the-phone")
        screen.onNodeWithText("Сохранить").assertIsNotEnabled()
        type("Адрес gateway", gateway.url)
        type("ADMIN_TOKEN", tokenOf(Admin))
        shot("signin-no-server")
        click("Войти")
        wait("вход отклонён")
        assertEquals(gateway.url, app.storage.endpoint.toString().trimEnd('/'))
        assertNull(requests().first { it.target == "/healthz" }.headers["Authorization"])
        click("Сохранить")
        wait("С телефона …hone")
    }

    @Test
    fun `admin token is checked before it is stored`() {
        click("Связь")
        press("Развернуть токены gateway")
        type("ADMIN_TOKEN", tokenOf(Department.CODING))
        click("Войти")
        wait("Это токен отдела")
        assertTrue(requests().none { it.target.startsWith("/v1/admin") }) // чужой токен даже не отправлен
        screen.runOnUiThread { app.accounts.typedToken = "w".repeat(40) }
        click("Войти")
        wait("Доступ запрещён")
        assertNull(app.storage.token(Admin))
        assertNull(app.accounts.connections)

        screen.runOnUiThread { app.accounts.typedToken = tokenOf(Admin) }
        click("Войти")
        wait("Обновить статусы")
        assertEquals(tokenOf(Admin), app.storage.token(Admin)?.value)
        assertEquals("", app.accounts.typedToken)
        click("Убрать с телефона")
        wait("Токены отделов здесь не подходят")
        assertNull(app.storage.token(Admin))
    }

    @Test
    fun `new provider key is sent once and disappears from the screen`() {
        openAccounts("Gemini")
        screen.onNodeWithText("Проверить").assertIsNotEnabled() // у Gemini ключа ещё нет
        click("← Назад")
        openForm("Claude")
        val key = "sk-ant-from-the-phone"
        val input = screen.onAllNodes(hasText("API-ключ") and hasSetTextAction()).onFirst()
        input.performTextInput(key)
        val shown = input.fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertEquals("•".repeat(key.length), shown)
        shot("accounts-typing")
        click("Сохранить")
        wait("С телефона …hone: сохранено, проверки ещё не было")
        assertTrue(Provider.entries.all { app.accounts.value(it, Form.API_KEY.fields[0]) == "" })
        val sent = requests().filter { key in it.body?.utf8().orEmpty() }
        assertEquals(listOf("/v1/admin/providers/anthropic"), sent.map { it.target })
        assertFalse(File(app.filesDir, "hub").walk().filter { it.isFile }.any { key in it.readText(Charsets.ISO_8859_1) })
        click("Проверить")
        wait("С телефона …hone: работает")
        shot("accounts")
    }

    @Test
    fun `school password stays in the form only until it is accepted`() {
        openAccounts("Gmail и другая почта")
        val fields = Form.IMAP.fields.associateBy { it.name }
        fun fill(name: String, value: String) = screen.runOnUiThread { app.accounts.type(School.IMAP, fields.getValue(name), value) }
        fill("host", "imap.example.com")
        fill("user", "v.dupont@example.com")
        fill("password", "SECRET")
        fill("senders", "@ac-paris.fr")
        val reply = gateway.replies.remove("POST /v1/admin/study/imap")!!
        fun save() = click("Сохранить")
        save()
        wait("Ошибка 404")
        assertEquals("SECRET", app.accounts.value(School.IMAP, fields.getValue("password"))) // можно повторить
        gateway.replies["POST /v1/admin/study/imap"] = reply
        save()
        wait("С телефона, v…@example.com")
        assertTrue(fields.values.all { app.accounts.value(School.IMAP, it) == "" })
        val body = requests().last { it.target == "/v1/admin/study/imap" }.body!!.utf8()
        assertEquals("""{"host":"imap.example.com","user":"v.dupont@example.com","password":"SECRET","senders":"@ac-paris.fr"}""", body)
        click("Проверить")
        wait("login rejected")
        shot("accounts-school")
    }

    private val browser = "com.example.browser"

    /** На телефоне появляется браузер, с Custom Tabs или без. */
    private fun installBrowser(tabs: Boolean) {
        val packages = shadowOf(app.packageManager)
        fun filter(action: String, scheme: String? = null) = IntentFilter(action).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addCategory(Intent.CATEGORY_BROWSABLE)
            scheme?.let(::addDataScheme)
        }
        val page = ComponentName(browser, "$browser.Main")
        packages.addActivityIfNotPresent(page)
        for (scheme in listOf("http", "https")) packages.addIntentFilterForActivity(page, filter(Intent.ACTION_VIEW, scheme))
        if (tabs) {
            val service = ComponentName(browser, "$browser.Tabs")
            packages.addServiceIfNotPresent(service)
            packages.addIntentFilterForService(service, filter("android.support.customtabs.action.CustomTabsService"))
        }
    }

    private fun opened(): Intent {
        var intent: Intent? = null
        until { shadowOf(app).nextStartedActivity?.let { intent = it } != null || intent != null }
        return intent!!
    }

    @Test
    fun `claude and openai open the key page and expect a paste`() {
        installBrowser(tabs = true)
        openAccounts("Claude")
        screen.onNodeWithText("Браузер и вставка ключа").assertExists()
        shot("signin-providers")
        click("Войти в Claude Console")
        val intent = opened()
        assertEquals("https://platform.claude.com/keys/api-keys", intent.dataString)
        assertEquals(browser, intent.`package`)
        assertTrue(intent.hasExtra("android.support.customtabs.extra.SESSION")) // признак Custom Tab
        wait("Сюда она ничего не передаст")
        screen.onNodeWithText("Я вернулся").performScrollTo()
        shot("signin-paste")
        // Ручной ввод доступен и во время перехода, и после него
        screen.onAllNodes(hasText("API-ключ") and hasSetTextAction()).onFirst().performTextInput("sk-ant-from-the-phone")
        click("Я вернулся")
        assertNull(app.accounts.handoff)
        click("Сохранить")
        wait("С телефона …hone")
        click("← Назад")
        openForm("ChatGPT / OpenAI")
        click("Войти на OpenAI Platform")
        assertEquals("https://platform.openai.com/api-keys", opened().dataString)
    }

    @Test
    fun `without custom tabs the page opens in the browser, without a browser input stays manual`() {
        openAccounts()
        shadowOf(app).checkActivities(true)
        press("Подключить: Claude")
        wait("На телефоне нет браузера")
        assertNull(app.accounts.handoff)
        screen.onAllNodes(hasText("API-ключ") and hasSetTextAction()).onFirst().assertIsEnabled()
        installBrowser(tabs = false)
        click("Войти в Claude Console")
        val intent = opened()
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertNull(intent.`package`)
        assertFalse(intent.hasExtra("android.support.customtabs.extra.SESSION"))
    }

    private fun googleClient() {
        installBrowser(tabs = true)
        app.googleTokens = "${gateway.url}/token"
        openAccounts("Google Classroom")
        wait("Вход с возвратом (OAuth, PKCE)")
        screen.runOnUiThread {
            app.accounts.type(School.CLASSROOM, Form.CLASSROOM.fields[0], "1-a.apps.googleusercontent.com")
            app.accounts.type(School.CLASSROOM, Form.CLASSROOM.fields[1], "CLIENT-SECRET")
        }
        click("Войти через Google")
        requests()
    }

    private val granted = """{"refresh_token":"REFRESH-SECRET","scope":"https://www.googleapis.com/auth/classroom.courses.readonly
        https://www.googleapis.com/auth/classroom.coursework.me.readonly
        https://www.googleapis.com/auth/classroom.courseworkmaterials.readonly"}""".replace(Regex("\\s+"), " ")

    private fun answerGoogle(page: Uri, query: String = "code=CODE") = thread {
        val url = "${page.getQueryParameter("redirect_uri")}/?state=${page.getQueryParameter("state")}&$query"
        URI(url).toURL().readText()
    }

    @Test
    fun `google sign in returns to the app and reaches only the school router`() {
        gateway.replies["POST /token"] = granted
        gateway.replies["POST /v1/admin/study/classroom"] = """{"configured":true,"status":"unchecked","source":"app","hint":"…CRET"}"""
        googleClient()
        val page = opened().data!!
        assertEquals("accounts.google.com", page.host)
        assertFalse("SECRET" in page.toString())
        wait("Жду ответа Google")
        screen.onNodeWithText("Отменить вход").performScrollTo()
        shot("signin-google")
        screen.activityRule.scenario.recreate() // поворот, пока открыт браузер
        wait("Жду ответа Google")
        answerGoogle(page).join()
        wait("С телефона, …CRET")
        assertNull(app.accounts.handoff)
        val sent = requests()
        assertEquals(listOf("/token", "/v1/admin/study/classroom"), sent.filter { it.method == "POST" }.map { it.target })
        assertNull(sent.first { it.target == "/token" }.headers["Authorization"]) // ADMIN_TOKEN в Google не уходит
        assertTrue("REFRESH-SECRET" in sent.last().body!!.utf8())
        assertTrue(Form.CLASSROOM.fields.all { app.accounts.value(School.CLASSROOM, it) == "" })
        assertFalse(File(app.filesDir, "hub").walk().filter { it.isFile }.any { "SECRET" in it.readText(Charsets.ISO_8859_1) })

        // Ссылка возврата: своя срабатывает один раз, чужая - никогда
        val state = page.getQueryParameter("state")
        fun follow(uri: String): Intent? {
            Robolectric.buildActivity(ReturnActivity::class.java, Intent(Intent.ACTION_VIEW, uri.toUri())).create().use {
                assertTrue(it.get().isFinishing)
                return shadowOf(it.get()).nextStartedActivity
            }
        }
        assertNull(follow("aihub://auth/return?state=foreign"))
        assertEquals(MainActivity::class.java.name, follow("aihub://auth/return?state=$state")!!.component!!.className)
        assertNull(follow("aihub://auth/return?state=$state"))
        assertEquals(ReturnActivity::class.java.name, app.packageManager.resolveActivity(Intent(Intent.ACTION_VIEW, "aihub://auth/return?state=x".toUri()), 0)!!.activityInfo.name)
    }

    @Test
    fun `refused or cancelled google sign in leaves manual input`() {
        googleClient()
        answerGoogle(opened().data!!, "error=access_denied")
        wait("Доступ в Google не разрешён.")
        click("Войти через Google")
        val page = opened().data!!
        click("Отменить вход")
        until { app.accounts.handoff == null }
        assertFalse(app.accounts.returned("aihub://auth/return?state=${page.getQueryParameter("state")}"))
        assertEquals("CLIENT-SECRET", app.accounts.value(School.CLASSROOM, Form.CLASSROOM.fields[1])) // можно повторить
        screen.runOnUiThread { app.accounts.type(School.CLASSROOM, Form.CLASSROOM.fields[2], "pasted") }
        until { app.accounts.complete(School.CLASSROOM, Form.CLASSROOM) }
        assertTrue(requests().none { it.method == "POST" })

        click("Войти через Google")
        wait("Жду ответа Google")
        click("Study") // уход с экрана прерывает вход и стирает введённое
        until { app.accounts.handoff == null }
        assertEquals("", app.accounts.value(School.CLASSROOM, Form.CLASSROOM.fields[1]))
    }

    @Test
    fun `token that did not reach the server can be sent again`() {
        gateway.replies["POST /token"] = granted
        googleClient()
        answerGoogle(opened().data!!)
        wait("Ошибка 404")
        assertEquals("REFRESH-SECRET", app.accounts.value(School.CLASSROOM, Form.CLASSROOM.fields[2]))
        click("Study")
        until { app.accounts.value(School.CLASSROOM, Form.CLASSROOM.fields[2]) == "" }
    }

    @Test
    fun `pronote opens the typed school address only over https`() {
        installBrowser(tabs = true)
        openAccounts("PRONOTE")
        wait("Вход выполняет сервер")
        val url = Form.PRONOTE_PASSWORD.fields[0]
        screen.onNodeWithText("Открыть PRONOTE в браузере").assertIsNotEnabled()
        screen.runOnUiThread { app.accounts.type(School.PRONOTE, url, "http://school.example/eleve.html") }
        screen.onNodeWithText("Открыть PRONOTE в браузере").assertIsNotEnabled()
        screen.runOnUiThread { app.accounts.type(School.PRONOTE, url, "https://school.example/eleve.html") }
        screen.onNodeWithText("Открыть PRONOTE в браузере").performScrollTo()
        shot("signin-school")
        click("Открыть PRONOTE в браузере")
        assertEquals("https://school.example/eleve.html", opened().dataString)
    }

    @Test
    fun `leaving the screen drops unfinished secrets`() {
        openAccounts("ChatGPT / OpenAI")
        val field = Form.API_KEY.fields[0]
        screen.runOnUiThread { app.accounts.type(Provider.OPENAI, field, "sk-unfinished") }
        click("Study")
        wait("Программа Франции")
        assertEquals("", app.accounts.value(Provider.OPENAI, field))
        click("Связь")
        wait("Подключи платформы") // снова список, а не форма
        press("Развернуть токены gateway")
        click("Стереть всё с этого телефона")
        click("Стереть")
        until { !app.connection.ready && app.connection.busy == null }
        assertNull(app.storage.token(Admin))
        assertFalse(app.accounts.hasToken)
    }

    @Test
    fun `saved key is replaced only by a full slide`() {
        openAccounts("Claude")
        val field = Form.API_KEY.fields[0]
        fun posts() = requests().count { it.method == "POST" && it.target == "/v1/admin/providers/anthropic" }
        screen.runOnUiThread { app.accounts.type(Provider.ANTHROPIC, field, "sk-ant-first") }
        click("Сохранить") // первого ключа с телефона ещё нет, жест не нужен
        wait("С телефона …hone")
        assertEquals(1, posts())
        screen.onNodeWithText("Проверить").performScrollTo() // ниже бегунка, поэтому он сам окажется над панелью
        val slide = screen.onNodeWithText("Сдвинь, чтобы заменить")
        slide.assertIsNotEnabled() // поле пустое
        screen.runOnUiThread { app.accounts.type(Provider.ANTHROPIC, field, "sk-ant-second") }
        slide.performClick()
        assertEquals(0, posts())
        slide(slide)
        until { app.accounts.busy == null && app.accounts.value(Provider.ANTHROPIC, field) == "" }
        assertEquals(1, posts())
        shot("accounts-replace")
    }

    /** Ведёт бегунок до конца дорожки. */
    private fun slide(track: SemanticsNodeInteraction) = track.performTouchInput {
        down(Offset(30.dp.toPx(), centerY))
        repeat(10) { moveBy(Offset(width * 0.1f, 0f)) }
        up()
    }

    @Test
    fun `daily is cleared by a slide and scrolled by the scale`() {
        repeat(12) { app.storage.daily.add(DailyMessage(Author.USER, "Вопрос $it\n".repeat(4))) }
        click("Daily")
        wait("Вопрос 11")
        screen.onAllNodesWithText("24 ч 01 мин", substring = true).assertCountEquals(0)
        val scale = screen.onNodeWithContentDescription("Сообщения по времени")
        scale.performTouchInput { click(Offset(12.dp.toPx(), centerY)) }
        wait("Вопрос 0")
        shot("daily-scale")
        click("Удалить сейчас")
        val track = screen.onNodeWithText("Удалить все сообщения")
        track.performClick()
        screen.waitForIdle()
        assertEquals(12, dailyFiles())
        slide(track)
        until { dailyFiles() == 0 }
        wait("удаляется с телефона через 24 часа")
    }

    @Test
    fun `tabs switch by dragging the lens`() {
        wait("Новая задача")
        val tabs = Department.entries.map { screen.onNode(hasText(it.title) and isSelectable()) }
        val step = tabs[1].fetchSemanticsNode().boundsInRoot.left - tabs[0].fetchSemanticsNode().boundsInRoot.left
        tabs[0].performTouchInput { down(center); repeat(11) { moveBy(Offset(step * 0.2f, 0f)) }; up() }
        wait("удаляется с телефона через 24 часа")
        tabs[2].assertIsSelected()
    }

    @Test
    fun `quarantined entry is dropped only by a slide`() {
        click("Study")
        click("Школа · 1")
        wait("Vocabulaire, page 12")
        requests()
        fun decisions() = requests().filter { it.target == "/v1/study/quarantine" && it.method == "POST" }
        click("Убрать")
        val track = screen.onNodeWithText("Сдвинь, чтобы убрать")
        screen.onRoot().performTouchInput { swipeUp() } // из-под нижней панели
        screen.waitForIdle()
        track.performClick()
        screen.waitForIdle()
        assertTrue(decisions().isEmpty())
        shot("study-discard")
        slide(track)
        until { app.study.busy == null }
        assertEquals("""{"id":"aaaaaaaaaaaa","action":"discard"}""", decisions().single().body!!.utf8())
    }

    @Test
    fun `system bars stay light on dark in the day mode`() {
        val window = screen.activity.window
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        assertFalse(bars.isAppearanceLightStatusBars || bars.isAppearanceLightNavigationBars)
    }

    @Test
    @Config(qualifiers = "+night")
    fun `dark theme`() {
        click("Study")
        wait("Mathématiques")
        click("Mathématiques")
        wait("Перепроверка")
        shot("study-dark")
    }
}

/** Фоновая очистка без открытого экрана. */
@RunWith(RobolectricTestRunner::class)
class DailyCleanupTest {
    private val app get() = ApplicationProvider.getApplicationContext<TestApp>()

    @Test
    fun `worker deletes only expired daily records`() {
        app.storage.coding.remember("t", "coding")
        app.storage.daily.add(DailyMessage(Author.USER, "old", "f"), "file")
        app.clock.addAndGet(DailyStore.TTL_MILLIS / 2)
        app.storage.daily.add(DailyMessage(Author.USER, "new"))
        app.clock.addAndGet(DailyStore.TTL_MILLIS / 2)

        val result = TestListenableWorkerBuilder<DailyCleanup>(app).build().doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(1, File(app.filesDir, "hub/daily/data").list()!!.size)
        assertEquals(listOf("new"), app.daily.messages.map { it.value.text })
        assertEquals(1, app.storage.coding.history().size)
    }

    @Test
    fun `cleanup is scheduled every hour without conditions`() {
        DailyCleanup.schedule(app)
        DailyCleanup.schedule(app) // второй запуск приложения не создаёт дубль
        val work = WorkManager.getInstance(app).getWorkInfosForUniqueWork(DailyCleanup.NAME).get().single()
        assertEquals(WorkInfo.State.ENQUEUED, work.state)
        assertEquals(TimeUnit.HOURS.toMillis(1), work.periodicityInfo?.repeatIntervalMillis)
        assertEquals(androidx.work.Constraints.NONE, work.constraints)
    }
}
