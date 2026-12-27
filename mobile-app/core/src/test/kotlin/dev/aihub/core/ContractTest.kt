package dev.aihub.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Клиент против настоящих gateway и router. Провайдеры и школа - моки.
 * Запускается из tests/test_mobile_contract.py, сам по себе пропускается.
 */
class ContractTest {
    private lateinit var endpoint: Endpoint
    private lateinit var tokens: Map<Department, Token>
    private val scenario get() = System.getenv("AIHUB_SCENARIO")

    @Before
    fun connect() {
        val url = System.getenv("AIHUB_CONTRACT").orEmpty()
        assumeTrue("needs a running stack", url.isNotEmpty())
        endpoint = Endpoint.parse(url)
        tokens = Department.entries.associateWith { Token.parse(System.getenv("AIHUB_TOKEN_${it.name}")) }
    }

    private fun status(block: suspend () -> Unit) =
        (runCatching { runBlocking { block() } }.exceptionOrNull() as ApiException).status

    @Test
    fun connection() = runBlocking {
        val api = ConnectionApi(endpoint)
        assertTrue(api.healthz())
        for ((department, token) in tokens) {
            assertEquals(department.id, api.quota(department, token).department)
            for (other in Department.entries - department) assertEquals(403, status { api.quota(other, token) })
        }
        assertEquals(401, status { api.quota(Department.DAILY, Token.parse("x".repeat(40))) })
        // Токен чужого отдела не открывает API, даже если клиент перепутает его место
        assertEquals(403, status { CodingApi(endpoint, tokens.getValue(Department.DAILY)).projects() })
        assertEquals(403, status { StudyApi(endpoint, tokens.getValue(Department.CODING)).subjects() })
    }

    @Test
    fun coding() = runBlocking {
        assumeTrue(scenario == "coding")
        val api = CodingApi(endpoint, tokens.getValue(Department.CODING))
        api.createProject("mobile")
        assertEquals(listOf("mobile"), api.projects())
        assertEquals(422, status { api.createProject("../x") })
        assertEquals(404, status { api.diary("missing") })

        val prepared = api.runTask(TaskRequest("mobile", "phone-1", "Цель", execute = false))
        assertEquals("prepared" to "checked", prepared.status to prepared.dependencies.status)
        val done = api.runTask(TaskRequest("mobile", "phone-1", instructions = "Дальше", apply = true))
        assertEquals("done", done.status)
        assertEquals(listOf(Change("a.txt", "text\n")), done.changes)
        assertTrue(done.applied)
        assertEquals("verified", done.answerCheck?.status)
        api.addEntry("phone-1", "next_step", "С телефона")
        assertEquals(listOf("phone-1"), api.diaries())
        assertTrue("С телефона" in api.diary("phone-1"))
        assertEquals(409, status { api.runTask(TaskRequest("mobile", "phone-1", "Другая цель")) })
    }

    @Test
    fun study() = runBlocking {
        assumeTrue(scenario == "study")
        val api = StudyApi(endpoint, tokens.getValue(Department.STUDY))
        val maths = api.subjects().subjects.single { it.id == "maths" }
        assertFalse(maths.concepts.first().closed)

        assertEquals("never_synced", api.syncStatus().sources.getValue("classroom").status)
        val report = api.sync(force = false)
        assertEquals("ok" to false, report.status to report.noNewTasks)
        assertEquals("not_configured", report.sources.getValue("pronote").status)
        assertTrue(report.events.any { it.type == "new_homework" && it.subject == "maths" })
        val entry = api.quarantine().single()
        assertEquals("ambiguous_subject", entry.reason)
        api.resolve(Decision.of(entry, "assign", entry.options.first { it.id == "espagnol" }.id, remember = true))
        assertEquals(emptyList<QuarantineEntry>(), api.quarantine())
        val status = api.syncStatus()
        assertEquals(setOf("maths", "espagnol"), status.items.map { it.subject }.toSet())
        assertFalse(status.sources.getValue("classroom").stale)

        assertNull(api.diary("maths", "calcul_litteral"))
        val step = api.step("maths")
        assertEquals("step" to "[UNVERIFIED]", step.status to step.verification) // Gemini в сценарии выключен
        assertNotNull(step.stepId)
        assertTrue("[UNVERIFIED]" in api.diary("maths", step.concept!!)!!)
        val graded = api.answer(step, "Réponse")
        assertEquals("graded" to "[UNVERIFIED]", graded.status to graded.verification)
        assertEquals(0.5, graded.scores!!.getValue("methode"), 0.0)
        assertEquals(409, status { api.answer(step, "Encore") })

        val blocked = api.step("physique_chimie", "cinematique")
        assertTrue(blocked.status in setOf("step", "blocked"))
        assertEquals(404, status { api.step("eps") })
    }

    @Test
    fun daily() = runBlocking {
        assumeTrue(scenario == "daily")
        val phone = Phone()
        val api = DailyApi(endpoint, tokens.getValue(Department.DAILY))
        val chat = DailyChat(phone.storage.daily)
        chat.send(api, "Привет", Attachment("a.txt", "файл"), factCheck = false) {}
        chat.send(api, "Проверь", null, factCheck = true) {}
        val answers = phone.storage.daily.messages().map { it.value }.filter { it.author == Author.ASSISTANT }
        assertEquals(listOf("openai answer", "openai answer"), answers.map { it.text })
        assertEquals(listOf("skipped", "verified"), answers.map { it.factCheck?.status })
    }
}
