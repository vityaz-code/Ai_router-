package dev.aihub.core

import java.io.File
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AdminTest {
    private val phone = Phone()
    private val server = MockWebServer()
    private val api by lazy { AdminApi(Endpoint.parse("http://127.0.0.1:${server.port}"), token(Admin)) }

    @Before
    fun start() = server.start()

    @After
    fun stop() = server.close()

    private fun reply(body: String, code: Int = 200) =
        server.enqueue(MockResponse.Builder().code(code).body(body).build())

    @Test
    fun `admin token has its own vault`() {
        phone.storage.setToken(Admin, token(Admin))
        assertEquals(token(Admin).value, phone.open().token(Admin)?.value)
        for (department in Department.entries) assertNull(phone.storage.token(department))
        // Файл не переносится ни в отдел, ни обратно
        val admin = File(phone.root, "admin/secrets/token")
        File(phone.root, "coding/secrets").mkdirs()
        admin.copyTo(File(phone.root, "coding/secrets/token"))
        assertNull(phone.storage.token(Department.CODING))
        phone.storage.setToken(Department.STUDY, token(Department.STUDY))
        File(phone.root, "study/secrets/token").copyTo(admin, overwrite = true)
        assertNull(phone.storage.token(Admin))

        phone.storage.setToken(Admin, token(Admin))
        assertFalse("-token-" in phone.files("").joinToString { it.readBytes().toString(Charsets.ISO_8859_1) })
        phone.storage.wipe()
        assertNull(phone.storage.token(Admin))
    }

    @Test
    fun `requests carry only the admin token`() = runBlocking {
        reply("""{"configured":true,"status":"unchecked","departments":{}}""")
        api.save(Provider.OPENAI, Form.API_KEY.body(mapOf("api_key" to " sk-1 ")))
        val request = server.takeRequest()
        assertEquals("/v1/admin/providers/openai", request.target)
        assertEquals("Bearer ${token(Admin).value}", request.headers["Authorization"])
        assertNull(request.headers["X-Department"])
        assertEquals("""{"api_key":"sk-1"}""", request.body!!.utf8())
        reply("""{"configured":true,"status":"ok"}""")
        assertEquals("ok", api.test(School.IMAP).status)
        assertEquals("/v1/admin/study/imap/test", server.takeRequest().target)
    }

    @Test
    fun `form bodies`() {
        val login = mapOf("url" to "https://x/eleve.html", "username" to "u", "password" to "p", "ent" to " ")
        assertTrue(Form.PRONOTE_PASSWORD.complete(login))
        assertFalse(Form.PRONOTE_PASSWORD.complete(login - "password"))
        assertEquals(
            """{"url":"https://x/eleve.html","username":"u","password":"p"}""",
            Form.PRONOTE_PASSWORD.body(login).toString(),
        )
        val parent = Form.PRONOTE_PASSWORD.body(login + ("child" to "Léa")).toString()
        assertTrue(parent, """"account":"parent"""" in parent)
        val oauth = mapOf("client_id" to "a", "client_secret" to "b", "refresh_token" to "c")
        assertEquals("""{"client_id":"a","client_secret":"b","refresh_token":"c"}""", Form.CLASSROOM.body(oauth).toString())
        assertEquals("""{"oauth":${Form.CLASSROOM.body(oauth)}}""", Form.GOOGLE_OAUTH.body(oauth).toString())
        val mail = mapOf("host" to "h", "user" to "u", "password" to "p", "senders" to "@x.fr")
        assertTrue(""""port":993""" in Form.IMAP.body(mail + ("port" to "993")).toString())
        assertThrows(IllegalArgumentException::class.java) { Form.IMAP.body(mail + ("port" to "x")) }
    }

    @Test
    fun `every secret field is hidden`() {
        val visible = Form.entries.flatMap { it.fields }.filterNot { it.secret }.map { it.name }.toSet()
        for (name in listOf("api_key", "password", "client_secret", "refresh_token", "token", "pin")) {
            assertFalse(name, name in visible)
        }
    }

    @Test
    fun `accounts of three departments are merged`() {
        fun account(name: String, status: String) = ProviderAccount(name, "app", "api_key", "…abcd", status)
        val status = ProviderStatus(
            true, "auth_error",
            mapOf(
                "coding" to ProviderPart("ok", listOf(account("app", "ok"), account("main", "ok"))),
                "study" to ProviderPart("auth_error", listOf(account("app", "auth_error"))),
                "daily" to ProviderPart("router_unavailable", emptyList()),
            ),
        )
        assertEquals(listOf("app" to "auth_error", "main" to "ok"), status.rows.map { it.account.name to it.account.status })
        assertEquals(listOf(listOf("coding", "study"), listOf("coding")), status.rows.map { it.departments })
        assertEquals(listOf("daily"), status.unreachable)
    }
}
