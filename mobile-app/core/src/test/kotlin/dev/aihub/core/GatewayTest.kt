package dev.aihub.core

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GatewayTest {
    private val server = MockWebServer()
    private val phone = Phone()
    private val endpoint by lazy { Endpoint.parse("http://127.0.0.1:${server.port}") }
    private val api by lazy { DailyApi(endpoint, token(Department.DAILY)) }
    private val chat by lazy { DailyChat(phone.storage.daily) }

    @Before
    fun start() = server.start()

    @After
    fun stop() = server.close()

    private fun reply(body: String, code: Int = 200, vararg headers: Pair<String, String>) {
        val response = MockResponse.Builder().code(code).body(body)
        headers.forEach { (name, value) -> response.addHeader(name, value) }
        server.enqueue(response.build())
    }

    private fun sse(vararg events: String) = events.joinToString("") { if (it.startsWith(":")) "$it\n\n" else "data: $it\n\n" }

    private fun text(value: String) = """{"choices":[{"index":0,"delta":{"content":"$value"},"finish_reason":null}]}"""

    private val finish = """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}],""" +
        """"fact_check":{"status":"skipped","provider":"gemini","reason":"not_requested","notes":null}}"""

    private fun error(block: suspend () -> Unit): Throwable =
        runCatching { runBlocking { block() } }.exceptionOrNull() ?: throw AssertionError("no error")

    private fun send(text: String = "вопрос", attachment: Attachment? = null) = runBlocking {
        chat.send(api, text, attachment, false) {}
    }

    @Test
    fun `each department sends only its own token`() = runBlocking {
        repeat(3) { reply("""{"projects":[],"level":"premiere","subjects":[],"department":"x","share_tokens":1,"used_tokens":0}""") }
        CodingApi(endpoint, token(Department.CODING)).projects()
        StudyApi(endpoint, token(Department.STUDY)).subjects()
        ConnectionApi(endpoint).quota(Department.DAILY, token(Department.DAILY))
        for (department in Department.entries) {
            val request = server.takeRequest()
            assertEquals("Bearer ${token(department).value}", request.headers["Authorization"])
            assertEquals(department.id, request.headers["X-Department"])
        }
    }

    @Test
    fun `healthz is checked without a token`() = runBlocking {
        reply("""{"status":"ok","service":"gateway"}""")
        assertTrue(ConnectionApi(endpoint).healthz())
        assertNull(server.takeRequest().headers["Authorization"])
        reply("<html>router login</html>")
        assertFalse(ConnectionApi(endpoint).healthz())
        reply("""{"status":"ok","service":"router"}""")
        assertFalse(ConnectionApi(endpoint).healthz())
    }

    @Test
    fun `redirect is not followed`() {
        reply("", 307, "Location" to "http://127.0.0.1:1/steal")
        assertEquals(307, (error { CodingApi(endpoint, token(Department.CODING)).projects() } as ApiException).status)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `errors are readable and do not leak the token`() {
        val coding = CodingApi(endpoint, token(Department.CODING))
        reply("""{"detail":"all providers are unavailable"}""", 503, "Retry-After" to "30")
        assertTrue("30 с" in describe(error { coding.projects() }))
        reply("""{"detail":[{"loc":["body","name"],"msg":"String should match pattern"}]}""", 422)
        assertTrue("name: String should match" in describe(error { coding.createProject("..") }))
        reply("""{"detail":"invalid department token"}""", 401)
        assertTrue("Токен не принят" in describe(error { coding.projects() }))
        server.close()
        val offline = error { coding.projects() }
        assertTrue(offline is IOException)
        assertTrue("VPN" in describe(offline))
        assertFalse("coding-token" in offline.stackTraceToString())
    }

    @Test
    fun `failed post is not repeated`() {
        server.enqueue(MockResponse.Builder().onRequestBody(SocketEffect.CloseSocket()).build())
        reply("{}")
        error { CodingApi(endpoint, token(Department.CODING)).runTask(TaskRequest("p", "t", "g")) }
        // Клиент видит обрыв раньше, чем сервер запишет запрос: счётчик сразу после ошибки бывает нулевым.
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertNull(server.takeRequest(500, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `chat streams and keeps context`() = runBlocking {
        reply(sse(": started", text("При"), ": keepalive", text("вет"), finish, "[DONE]"))
        val progress = mutableListOf<String>()
        chat.send(api, " вопрос ", Attachment("a.txt", "СОДЕРЖИМОЕ"), true) { progress += it }
        assertEquals(listOf("", "При", "Привет"), progress)
        val request = server.takeRequest()
        assertEquals("/v1/chat/completions", request.target)
        assertEquals("daily_fast", request.headers["X-Role"])
        assertEquals("true", request.headers["X-Fact-Check"])
        val body = request.body!!.utf8()
        assertTrue("\"stream\":true" in body && "СОДЕРЖИМОЕ" in body)
        val (question, answer) = phone.storage.daily.messages().map { it.value }
        assertEquals("вопрос", question.text)
        assertEquals("Привет", answer.text)
        assertEquals("skipped", answer.factCheck?.status)

        reply(sse(text("да"), finish, "[DONE]"))
        send("ещё")
        val second = server.takeRequest().body!!.utf8()
        assertTrue("Привет" in second && "был приложен файл" in second && "a.txt" in second)
        assertFalse("СОДЕРЖИМОЕ" in second) // файл оплачивается один раз

        // Через сутки в запрос не попадает ничего старого
        phone.now += DAY + 1000
        reply(sse(text("да"), finish, "[DONE]"))
        send("новый")
        assertEquals(1, Regex("\"role\"").findAll(server.takeRequest().body!!.utf8()).count())
    }

    @Test
    fun `many chunks arrive in order`() {
        val words = Array(2000) { text("$it ") }
        reply(sse(*words, finish, "[DONE]"))
        send()
        assertEquals(List(2000) { "$it " }.joinToString(""), phone.storage.daily.messages().last().value.text)
    }

    @Test
    fun `broken stream is marked and left out of context`() {
        val broken = """{"error":{"message":"provider failed in the middle","type":"upstream_error"}}"""
        reply(sse(text("нача"), broken, "[DONE]"))
        assertTrue("provider failed" in describe(error { chat.send(api, "a", null, false) {} }))
        reply(sse(text("ло"))) // соединение закрылось без [DONE]
        assertTrue(error { chat.send(api, "b", null, false) {} } is IncompleteAnswer)
        reply("""{"detail":"quota"}""", 429)
        assertTrue("квоты" in describe(error { chat.send(api, "c", null, false) {} }))

        val messages = phone.storage.daily.messages().map { it.value }
        assertEquals(listOf("a", "нача", "b", "ло"), messages.map { it.text })
        assertTrue(messages.all { it.failed })
        repeat(3) { server.takeRequest() }
        reply(sse(text("ок"), finish, "[DONE]"))
        send("d")
        val body = server.takeRequest(1, TimeUnit.SECONDS)!!.body!!.utf8()
        assertEquals("""{"stream":true,"messages":[{"role":"user","content":"d"}]}""", body)
    }

    @Test
    fun `old messages are dropped when the request is too large`() {
        val last = (0..2).map { phone.storage.daily.add(DailyMessage(Author.USER, "$it" + "x".repeat(150_000))) }.last()
        assertEquals(listOf('1', '2'), chat.context(last).map { it.content.first() })
        val long = phone.storage.daily.add(DailyMessage(Author.USER, "x".repeat(500_000)))
        assertTrue("длинное" in describe(error { chat.context(long) }))
    }

    @Test
    fun `history fits the rest of the quota`() {
        val last = (0..3).map { phone.storage.daily.add(DailyMessage(Author.USER, "$it" + "x".repeat(29_999))) }.last()
        fun kept(free: Long, check: Boolean = false) = chat.context(last, check, free).map { it.content.first() }.joinToString("")
        assertEquals("0123", kept(45_000))
        assertEquals("23", kept(25_000 + 1000)) // вопрос 10 000, ответ 4000, промпт 1000, ещё 11 000
        assertEquals("3", kept(26_000, check = true)) // место нужно проверке
        assertEquals("3", kept(-5)) // остатка нет: решает сервер, вопрос всё равно уходит
    }

    @Test
    fun `history can be left out`() {
        phone.storage.daily.add(DailyMessage(Author.USER, "old"))
        reply(sse(text("да"), finish, "[DONE]"))
        runBlocking { chat.send(api, "new", null, false, history = false, free = { error("not needed") }) {} }
        assertEquals("""{"stream":true,"messages":[{"role":"user","content":"new"}]}""", server.takeRequest().body!!.utf8())
    }

    @Test
    fun `free quota is optional`() = runBlocking {
        reply("""{"department":"daily","share_tokens":100,"used_tokens":30}""")
        reply("""{"detail":"x"}""", 502)
        assertEquals(70L, api.freeTokens())
        assertEquals(null, api.freeTokens())
    }

    @Test
    fun `task state`() = runBlocking {
        val coding = CodingApi(endpoint, token(Department.CODING))
        reply("""{"task_id":"t","running":true,"result":null}""")
        reply("""{"detail":"task not found: t"}""", 404)
        assertEquals(TaskState(true), coding.task("t"))
        assertEquals("/v1/coding/tasks/t", server.takeRequest().target)
        assertEquals(null, coding.task("t"))
    }

    @Test
    fun `only text attachments are accepted`() {
        assertEquals("a_b", Attachment.parse("a\"b", "текст".toByteArray()).name)
        for (bytes in listOf(byteArrayOf(-1, -40, 0), ByteArray(3), ByteArray(0), ByteArray(Attachment.MAX_BYTES + 1) { 65 })) {
            assertTrue(error { Attachment.parse("x", bytes) } is IllegalArgumentException)
        }
    }

    @Test
    fun `quarantine candidates of both kinds`() {
        val record = """"record":{"source":"pronote","label":"LV2","title":"T","key":"k"}"""
        val subject = """{"id":"a","ref":"r","reason":"ambiguous_subject","actions":["assign"],"subject":null,"candidates":["espagnol"],$record}"""
        val duplicate = """{"id":"b","reason":"ambiguous_duplicate","actions":["merge"],"subject":"maths",""" +
            """"candidates":[{"item_id":"1","title":"DM","due":"2026-10-12"},{"item_id":"2","title":"DS","due":null}],$record}"""
        val options = { json: String -> ApiJson.decodeFromString<QuarantineEntry>(json).options.map { it.id to it.label } }
        assertEquals(listOf("espagnol" to "espagnol"), options(subject))
        assertEquals(listOf("1" to "DM, 2026-10-12", "2" to "DS"), options(duplicate))
    }
}
