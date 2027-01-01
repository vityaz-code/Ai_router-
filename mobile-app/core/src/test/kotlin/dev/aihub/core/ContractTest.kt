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
    fun admin() = runBlocking {
        assumeTrue(scenario == "admin")
        for (token in tokens.values) {
            assertEquals(403, status { AdminApi(endpoint, token).connections() })
            assertEquals(403, status { AdminApi(endpoint, token).test(Provider.OPENAI) })
        }
        val admin = Token.parse(System.getenv("AIHUB_TOKEN_ADMIN"))
        assertEquals(401, status { ConnectionApi(endpoint).quota(Department.CODING, admin) })
        val api = AdminApi(endpoint, admin)
        val before = api.connections()
        assertEquals(Provider.entries.map { it.id }.toSet(), before.providers.keys)
        assertEquals(School.entries.associate { it.id to "not_configured" }, before.study.mapValues { it.value.status })

        for (provider in Provider.entries) {
            api.save(provider, Form.API_KEY.body(mapOf("api_key" to "sk-SECRET-from-the-phone-${provider.id}")))
            val row = api.test(provider).rows.first { it.account.source == "app" }
            assertEquals("ok" to 3, row.account.status to row.departments.size)
        }
        val oauth = mapOf("client_id" to "i", "client_secret" to "SECRET", "refresh_token" to "SECRET-refresh")
        val accounts = api.save(Provider.GEMINI, Form.GOOGLE_OAUTH.body(oauth)).rows.map { it.account.name }
        assertEquals(listOf("app", "app-oauth"), accounts.take(2))

        // Каждую форму, как её собирает приложение, принимает настоящий сервер
        val login = """{"pronote_url":"https://127.0.0.1:1/","username":"vd","password":"SECRET","uuid":"u","client_identifier":"c"}"""
        val filled = mapOf(
            Form.PRONOTE_PASSWORD to mapOf("url" to "https://127.0.0.1:1/eleve.html", "username" to "vd", "password" to "SECRET", "child" to "Léa"),
            Form.PRONOTE_TOKEN to mapOf("token" to login, "pin" to "1234"),
            Form.CLASSROOM to oauth,
            Form.IMAP to mapOf("host" to "127.0.0.1", "port" to "1", "user" to "u@x.fr", "password" to "SECRET", "senders" to "@x.fr"),
        )
        for (school in School.entries) for (form in Form.of(school)) {
            val saved = api.save(school, form.body(filled.getValue(form)))
            assertEquals(form.name, listOf(true, "unchecked", "app"), listOf(saved.configured, saved.status, saved.source))
        }
        assertEquals("unavailable", api.test(School.PRONOTE).status)
        assertEquals("unavailable", api.test(School.IMAP).status)
        assertEquals(422, status { api.save(School.IMAP, Form.IMAP.body(mapOf("host" to "h"))) })
        assertFalse("SECRET" in api.connections().toString())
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
        val done = api.runTask(TaskRequest("mobile", "phone-1", instructions = "Дальше", apply = true, runId = "run-1"))
        assertEquals("done", done.status)
        assertEquals(listOf(Change("a.txt", "text\n")), done.changes)
        assertTrue(done.applied)
        assertEquals("verified", done.answerCheck?.status)
        assertEquals(TaskState(running = false, result = done), api.task("phone-1"))
        assertEquals("run-1", done.runId)
        assertNull(api.task("missing"))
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
        assertNotNull(step.method)
        assertTrue("[UNVERIFIED]" in api.diary("maths", step.concept!!)!!)
        val graded = api.answer(step, "Réponse")
        assertEquals("graded" to "[UNVERIFIED]", graded.status to graded.verification)
        assertEquals(0.5, graded.scores!!.getValue("methode"), 0.0)
        assertEquals(409, status { api.answer(step, "Encore") })

        // Le cours, готовность и оценки
        val lesson = api.cours().review.single()
        assertEquals("concept_unknown" to "maths", lesson.reason to lesson.subject)
        assertTrue("suites" in lesson.candidates)
        api.resolveLesson(LessonDecision(lesson.id, concepts = listOf("derivation")))
        assertEquals(emptyList<LessonEntry>(), api.cours().review)
        assertEquals(422, status { api.resolveLesson(LessonDecision(lesson.id)) })
        val ready = api.readiness()
        assertEquals(Triple(16.0, "ok", "ok"), Triple(ready.target, ready.school, ready.cours.status))
        val exam = ready.tests.single()
        assertEquals(Triple("ds", "cours", 5), Triple(exam.kind, exam.scope, exam.daysLeft))
        assertEquals(setOf("suites", "derivation"), exam.topics.map { it.concept }.toSet())
        assertTrue(exam.topics.single { it.concept == "suites" }.methods.any { it.id == "somme_termes" && it.taught })
        assertEquals(listOf("gaps", "flaw_hunt", "boss"), exam.plan.map { it.phase })
        assertEquals(0.0 to false, exam.points to exam.ready)
        val covered = ready.subjects.single { it.subject == "maths" }
        assertEquals(Triple("cours", 2, 0), Triple(covered.basis, covered.lessons, covered.unmapped))
        val saved = api.saveGrade(GradeReport(subject = "maths", title = "DS suites", grade = 12.5, outOf = 20.0))
        assertEquals(12.5 to listOf("suites"), saved.points to saved.concepts)
        val explained = api.saveGrade(GradeReport(saved.id, losses = mapOf("redaction" to 3.0, "calcul" to 1.5)))
        assertEquals("teacher" to 3.0, explained.basis to explained.losses["redaction"])
        assertEquals(listOf(saved.id), api.readiness().grades.map { it.id })
        assertTrue(SCHOOL_ERRORS.all { status { api.saveGrade(GradeReport("0".repeat(12), losses = mapOf(it to 1.0))) } == 404 })

        val blocked = api.step("physique_chimie", "cinematique")
        assertTrue(blocked.status in setOf("step", "blocked"))
        assertEquals(404, status { api.step("eps") })
    }

    @Test
    fun modes() = runBlocking {
        assumeTrue(scenario == "modes")
        val api = StudyApi(endpoint, tokens.getValue(Department.STUDY))
        val locked = api.boss("maths")
        assertEquals(Triple("locked", 2, 0), Triple(locked.status, locked.needed, locked.ready))
        assertEquals("no_gaps", api.step("maths", activity = RAID).status)

        // В незнакомой теме чужие ошибки искать рано: сервер сначала даёт обычный шаг
        val first = api.step("maths", "calcul_litteral", FLAW_HUNT)
        assertEquals(STANDARD to null, first.activity to first.errorTags)
        api.answer(first, "Réponse", 1L)
        val hunt = api.step("maths", "calcul_litteral", FLAW_HUNT)
        assertEquals("step" to FLAW_HUNT, hunt.status to hunt.activity)
        assertNull(hunt.decision!!.errorTag) // спрятанную ошибку сервер не называет
        assertEquals("H", api.hint(hunt).hint)
        val found = api.answer(hunt, "Réponse", 1L, hunt.errorTags!!.keys.first())
        assertEquals("graded" to "verified", found.status to found.verification)
        assertNotNull(found.flaw)
        assertEquals(1, found.engine!!.hints)
        api.answer(api.step("maths", "probabilites"), "Réponse", 1L)

        val telemetry = api.telemetry()
        assertEquals(listOf(true, true, true), telemetry.recent.map { it.verified })
        assertEquals(1, telemetry.streakDays)
        assertTrue("proof_first" in telemetry.formatWeights.getValue("maths"))
        val tree = api.tree("maths")
        assertTrue(tree.fog > 0 && tree.nodes.any { it.state == "locked" && it.missing.isNotEmpty() })
        assertTrue(tree.nodes.all { label(it.id) == it.id }) // названия тем приходят с сервера

        val boss = api.boss("maths")
        assertEquals(setOf("calcul_litteral", "probabilites"), boss.concepts.map { it.id }.toSet())
        assertEquals(boss.bossId, api.boss("maths", concepts = listOf("probabilites")).bossId)
        assertTrue(boss.secondsLeft in 1300..1440)
        val result = api.answerBoss(boss, "Réponse")
        assertEquals(13.0, result.points!!, 0.01)
        assertEquals(Triple(true, false, listOf("probabilites")), Triple(result.onTime, result.defeated, result.recheck))
        val raid = api.step("maths", activity = RAID).raid!!
        assertEquals("probabilites" to "recheck", raid.targets.first().let { it.concept to it.reason })

        val languages = LanguageApi(endpoint, tokens.getValue(Department.STUDY))
        val overview = languages.overview()
        assertEquals(listOf("es", "fr", "en"), overview.languages.map { it.id })
        assertEquals(0L, overview.quota.used)
        // Все форматы сервера приложение умеет назвать по-русски
        val formats = overview.languages.flatMap { it.formats.keys } + telemetry.formatWeights.getValue("maths").keys
        for (id in formats + hunt.errorTags.keys) assertTrue(id, label(id) != id)
        for (language in overview.languages) {
            val item = language.items.first { it.missing == null }.id
            assertNull(languages.diary(language.id, item))
            val step = languages.step(language.id, item, language.formats.keys.first())
            assertEquals("step" to "verified", step.status to step.verification)
            assertEquals("H", languages.hint(step).hint)
            val graded = languages.answer(step, "Texto", 1L)
            assertEquals("graded", graded.status)
            assertNotNull(graded.srs)
            val event = graded.skillEvent!!
            // С подсказкой XP вдвое меньше, а конструкция ещё не считается знакомой: навык закрыт
            assertEquals(Triple("xp", 5, "verified"), Triple(event.kind, event.xp, event.verification))
            assertEquals("${language.id}.$item" to 0, event.skill.id to event.skill.tier)
            assertTrue(languages.overview().languages.single { it.id == language.id }.unlockedSkills().isEmpty())
            assertTrue("Texto" in languages.diary(language.id, item)!!)
        }
        assertTrue(languages.overview().quota.used > 0)

        val feeds = FeedApi(endpoint, tokens.getValue(Department.STUDY))
        val empty = feeds.feed("es")
        assertEquals("A1" to "disabled", empty.level to empty.tiktok.status) // TikTok по умолчанию выключен
        assertTrue(empty.items.isEmpty())
        val made = feeds.animate("es", empty.next.item)
        assertEquals("animation" to "verified", made.status to made.verification)
        val card = feeds.feed("es").visible(0).single()
        assertEquals(made.card!!.id, card.id)
        assertEquals(listOf("appear", "build", "highlight"), card.animation!!.frames.map { it.motion })
        assertTrue(card.ttlSeconds > 0)
        assertEquals("es.${card.item}" to card.skill!!.tier + 1, card.skillId to card.targetTier)
        assertEquals(card.id, feeds.feed("es", card.item).visible(0).first().id)
        val step = languages.step("es", card.item, reel = card.id)
        val event = languages.answer(step, "Texto").skillEvent!!
        assertEquals(Triple("unlocked", 1, card.id), Triple(event.kind, event.skill.tier, event.reel))
        assertEquals(listOf(event.skill), languages.overview().languages.single { it.id == "es" }.unlockedSkills())
        val portraits = PortraitApi(endpoint, tokens.getValue(Department.STUDY))
        val before = portraits.portrait()
        assertNull(before.universities.target)
        assertEquals(setOf("es", "fr", "en"), before.languages.map { it.language }.toSet())
        val spanish = before.languages.single { it.language == "es" }
        assertEquals(3, spanish.dimensions.size)
        assertTrue(spanish.open.isNotEmpty() && spanish.gaps.none { GapKind.of(it.kind) == GapKind.OTHER })
        assertTrue(spanish.dimensions.all { it.verified > 0 && it.lastVerified != null })
        assertEquals(spanish.open.first().item, feeds.feed("es", GAPS).next.item)
        val chosen = portraits.select("epfl_bachelor")
        assertEquals("EPFL", chosen.universities.target!!.name)
        assertEquals("B2", chosen.languages.single { it.language == "fr" }.requiredLevel)
        for (need in chosen.universities.requirements) { // каталог ещё никто не сверял
            assertEquals("[UNVERIFIED]" to "not_checked", need.verification to need.reason)
            assertTrue(need.page != null && need.retrieved in need.provenance)
        }
        assertEquals(chosen, portraits.portrait())
        assertEquals(404, status { portraits.select("nope") })
        assertNull(portraits.select(null).universities.selected)
        assertEquals(403, status { PortraitApi(endpoint, tokens.getValue(Department.DAILY)).portrait() })
        assertEquals(403, status { FeedApi(endpoint, tokens.getValue(Department.DAILY)).feed("es") })
        assertEquals(403, status { LanguageApi(endpoint, tokens.getValue(Department.CODING)).overview() })
    }

    @Test
    fun daily() = runBlocking {
        assumeTrue(scenario == "daily")
        val phone = Phone()
        val api = DailyApi(endpoint, tokens.getValue(Department.DAILY))
        val chat = DailyChat(phone.storage.daily)
        chat.send(api, "Привет", Attachment("a.txt", "файл"), factCheck = false) {}
        chat.send(api, "Проверь", null, factCheck = true) {}
        assertTrue(api.freeTokens()!! > 0)
        val answers = phone.storage.daily.messages().map { it.value }.filter { it.author == Author.ASSISTANT }
        assertEquals(listOf("openai answer", "openai answer"), answers.map { it.text })
        assertEquals(listOf("skipped", "verified"), answers.map { it.factCheck?.status })
    }
}
