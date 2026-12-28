package dev.aihub.core

import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SignInTest {
    @Volatile private var now = 0L
    private val google = MockWebServer().apply { start() }
    private val input = mapOf("client_id" to " 1-a.apps.googleusercontent.com ", "client_secret" to "CLIENT-SECRET", "refresh_token" to "")
    private val classroom = "https://www.googleapis.com/auth/classroom.courses.readonly https://www.googleapis.com/auth/classroom.coursework.me.readonly" +
        " https://www.googleapis.com/auth/classroom.courseworkmaterials.readonly"

    @After
    fun stop() = google.close()

    private fun signIn(form: Form = Form.CLASSROOM, values: Map<String, String> = input) =
        GoogleSignIn(form, values, { now }, google.url("/token").toString())

    private fun GoogleSignIn.visit(query: String): Pair<Int, String> {
        val connection = URI("${page.queryParameter("redirect_uri")}/$query").toURL().openConnection() as HttpURLConnection
        return connection.responseCode to (if (connection.responseCode == 200) connection.inputStream.reader().readText() else "")
    }

    private fun answer(body: String, code: Int = 200) = google.enqueue(MockResponse.Builder().code(code).body(body).build())
    private fun problem(block: suspend () -> Unit) = assertThrows(SignInError::class.java) { runBlocking { block() } }.message!!

    @Test
    fun `state lives ten minutes and only the exact link is accepted`() {
        val state = SignInState { now }
        assertTrue(state.accepts("aihub://auth/return?state=${state.value}"))
        for (bad in listOf(
            null, "", "aihub://auth/return", "aihub://auth/return?state=", "aihub://auth/return?state=${state.value}x",
            "aihub://auth/return?state=${state.value}&code=1", "aihub://evil/return?state=${state.value}", "https://auth/return?state=${state.value}",
            "aihub://auth/return?state=${SignInState { now }.value}",
        )) assertFalse("$bad", state.accepts(bad))
        now = SignInState.TTL_MILLIS - 1
        assertTrue(state.matches(state.value))
        now++
        assertFalse(state.matches(state.value))
        assertFalse(state.accepts(state.link))
        now = -1 // часы не могут идти назад: такое состояние недействительно
        assertFalse(state.matches(state.value))
        assertFalse(state.value in state.toString())
    }

    @Test
    fun `google page carries pkce and no secret`() = signIn().use { first ->
        signIn().use { second -> assertNotEquals(first.state.value, second.state.value) }
        val page = first.page
        assertEquals("https://accounts.google.com/o/oauth2/v2/auth", page.newBuilder().query(null).build().toString())
        assertEquals("1-a.apps.googleusercontent.com", page.queryParameter("client_id"))
        assertEquals(classroom, page.queryParameter("scope"))
        assertEquals("S256", page.queryParameter("code_challenge_method"))
        assertEquals(43, page.queryParameter("code_challenge")!!.length)
        assertEquals("127.0.0.1", page.queryParameter("redirect_uri")!!.toHttpUrl().host)
        assertFalse("SECRET" in page.toString() || "SECRET" in first.toString() || "verifier" in page.toString())
    }

    @Test
    fun `code returns to the phone and becomes a refresh token`() = runBlocking {
        answer("""{"access_token":"ACCESS","refresh_token":"REFRESH","scope":"$classroom","expires_in":3599}""")
        signIn().use { google ->
            val code = async(Dispatchers.IO) { google.awaitCode() }
            val (status, body) = google.visit("?state=${google.state.value}&code=4%2FCODE&scope=x")
            assertEquals(200, status)
            assertTrue(google.state.link in body)
            assertFalse("CODE" in body) // ссылку возврата может перехватить другое приложение
            assertEquals("4/CODE", code.await())
            val grant = google.exchange(code.await())
            assertEquals("REFRESH", grant.values["refresh_token"])
            assertFalse("REFRESH" in grant.toString())
            assertEquals(
                """{"client_id":"1-a.apps.googleusercontent.com","client_secret":"CLIENT-SECRET","refresh_token":"REFRESH"}""",
                Form.CLASSROOM.body(grant.values).toString(),
            )
            val sent = this@SignInTest.google.takeRequest().body!!.utf8().split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
            assertEquals("authorization_code", sent["grant_type"])
            val hash = MessageDigest.getInstance("SHA-256").digest(sent.getValue("code_verifier").toByteArray())
            assertEquals(google.page.queryParameter("code_challenge"), Base64.getUrlEncoder().withoutPadding().encodeToString(hash))
        }
    }

    @Test
    fun `foreign requests neither pass nor stop the waiting`() = runBlocking {
        signIn().use { google ->
            val code = async(Dispatchers.IO) { google.awaitCode() }
            val state = google.state.value
            for (bad in listOf("", "favicon.ico", "?code=x", "?state=wrong&code=x", "?state=$state", "?state=$state&state=wrong&code=x")) {
                assertEquals(bad, 404, google.visit(bad).first)
            }
            val port = google.page.queryParameter("redirect_uri")!!.toHttpUrl().port
            Socket("127.0.0.1", port).close()
            for (line in listOf("GET /?state=$state&code=%zz HTTP/1.1", "POST /?state=$state&code=x HTTP/1.1", "GET", "x".repeat(20_000))) {
                Socket("127.0.0.1", port).use { it.getOutputStream().write("$line\r\n\r\n".toByteArray()) }
            }
            assertTrue(code.isActive)
            google.visit("?state=$state&code=good")
            assertEquals("good", code.await())
        }
    }

    @Test
    fun `answer is read even if the tab was closed first`() = runBlocking {
        signIn().use { google ->
            // Приложение ещё не слушает: Android мог заморозить его, пока открыт браузер
            Socket("127.0.0.1", google.page.queryParameter("redirect_uri")!!.toHttpUrl().port).use {
                it.getOutputStream().write("GET /?state=${google.state.value}&code=late HTTP/1.1\r\n\r\n".toByteArray())
            }
            assertEquals("late", google.awaitCode())
        }
    }

    @Test
    fun `refusal, timeout and cancellation end the waiting`() {
        signIn().use { google ->
            thread { google.visit("?state=${google.state.value}&error=access_denied") }
            assertEquals("Доступ в Google не разрешён.", problem { google.awaitCode() })
        }
        signIn().use { google ->
            now += SignInState.TTL_MILLIS
            assertTrue("Время входа вышло" in problem { google.awaitCode() })
        }
        runBlocking {
            val google = signIn()
            val port = google.page.queryParameter("redirect_uri")!!.toHttpUrl().port
            async(start = CoroutineStart.UNDISPATCHED) { google.use { it.awaitCode() } }.cancelAndJoin() // отмена уже во время ожидания
            ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).close() // порт свободен
        }
    }

    @Test
    fun `homework still works without access to class materials`() = signIn().use { google ->
        answer("""{"refresh_token":"r","scope":"${classroom.substringBeforeLast(' ')}"}""")
        assertEquals("r", runBlocking { google.exchange("c") }.values["refresh_token"])
    }

    @Test
    fun `google errors are explained without repeating the answer`() = signIn().use { google ->
        answer("""{"error":"invalid_client","error_description":"SECRET-TEXT"}""", 401)
        assertEquals("Google не принял Client ID или Client secret.", problem { google.exchange("c") })
        answer("""{"error":"SECRET TEXT"}""", 400)
        assertEquals("Google не выдал токен.", problem { google.exchange("c") })
        answer("""{"access_token":"a","scope":"$classroom"}""")
        assertTrue("refresh token" in problem { google.exchange("c") })
        answer("""{"refresh_token":"r","scope":"https://www.googleapis.com/auth/classroom.courses.readonly"}""")
        assertTrue("не все доступы" in problem { google.exchange("c") })
        answer("<html>", 200)
        assertEquals("Google не выдал токен.", problem { google.exchange("c") })
    }

    @Test
    fun `wrong client is refused before the browser opens`() {
        for (values in listOf(input + ("client_id" to "123"), input + ("client_secret" to " "))) {
            assertThrows(IllegalArgumentException::class.java) { signIn(values = values) }
        }
        assertThrows(IllegalArgumentException::class.java) { signIn(Form.API_KEY) }
    }

    @Test
    fun `every form says honestly what the browser gives`() {
        val ways = Provider.entries.flatMap { p -> Form.of(p).map { it to SignInWay.of(p, it) } } +
            School.entries.flatMap { s -> Form.of(s).map { it to SignInWay.of(s, it) } }
        for ((form, way) in ways) {
            assertEquals(form.name, GoogleSignIn.supports(form), way.kind == SignInKind.OAUTH)
            way.page?.toHttpUrl()?.let { assertTrue(it.isHttps && it.query == null) }
        }
        for (provider in listOf(Provider.ANTHROPIC, Provider.OPENAI)) {
            val way = SignInWay.of(provider, Form.API_KEY)
            assertEquals(SignInKind.PASTE, way.kind)
            assertTrue("Подписк" in way.note)
            assertTrue("не заменяет" in SignInWay.brief(provider)) // видно до перехода в браузер
        }
        for (target in Provider.entries + School.entries) {
            val page = SignInWay.start(target)
            assertEquals(target == School.PRONOTE, page == null)
            page?.toHttpUrl()?.let { assertTrue(it.isHttps && it.query == null) }
        }
        assertEquals("https://0.index-education.net/pronote/eleve.html", SignInWay.schoolPage(" https://0.index-education.net/pronote/eleve.html "))
        for (bad in listOf("", "http://x.fr/eleve.html", "https://user:pass@x.fr/", "javascript:alert(1)")) assertNull(SignInWay.schoolPage(bad))
        assertNotNull(SignInWay.of(School.PRONOTE, Form.PRONOTE_TOKEN).note)
    }
}
