package dev.aihub.mobile

import androidx.work.testing.WorkManagerTestInitHelper
import dev.aihub.core.Admin
import dev.aihub.core.Department
import dev.aihub.core.Owner
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest

/** Приложение с программными ключами вместо Android Keystore и управляемыми часами. */
class TestApp : HubApp() {
    val clock = AtomicLong(1_790_000_000_000L)
    private val keys: Map<Owner, SecretKey> = (Department.entries + Admin).associateWith {
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }

    /** На телефоне WorkManager запускает androidx.startup, в Robolectric его нет. */
    override fun onCreate() {
        WorkManagerTestInitHelper.initializeTestWorkManager(this)
        super.onCreate()
    }

    @Volatile var keystoreFailure: Exception? = null
    override fun vaultKey(owner: Owner) = keystoreFailure?.let { throw it } ?: keys.getValue(owner)
    override fun forgetKeys() = Unit
    override fun now() = clock.get()
}

fun tokenOf(owner: Owner) = "${owner.id}-token-".padEnd(40, 'x')

/**
 * Gateway с ответами в формате настоящего. Соответствие формата серверу проверяет
 * core/ContractTest, здесь нужны предсказуемые данные для экранов.
 */
class FakeGateway : Dispatcher() {
    val server = MockWebServer().also { it.dispatcher = this }
    val url get() = "http://127.0.0.1:${server.port}"
    val replies = ConcurrentHashMap<String, String>()
    val failures = ConcurrentHashMap<String, Int>() // запрос -> код ошибки
    /** Ответы на POST ждут, пока их не отпустят. */
    @Volatile var hold: CountDownLatch? = null

    init {
        fun provider(status: String, vararg accounts: String): String {
            val part = """{"configured":${accounts.isNotEmpty()},"status":"$status","accounts":[${accounts.joinToString()}]}"""
            val all = Department.entries.joinToString { """"${it.id}":$part""" }
            return """{"configured":${accounts.isNotEmpty()},"status":"$status","departments":{$all}}"""
        }
        fun account(name: String, source: String, status: String, hint: String = "…9f3a") =
            """{"name":"$name","source":"$source","kind":"api_key","hint":"$hint","status":"$status","detail":null,
            "checked_at":null,"updated_at":${if (source == "app") "\"2026-12-27T18:00:00+00:00\"" else "null"}}"""
        val empty = """{"configured":false,"status":"not_configured"}"""
        replies["GET /v1/admin/connections"] = """{"providers":{
            "anthropic":${provider("auth_error", account("main", "env", "auth_error"))},
            "openai":${provider("ok", account("main", "env", "ok", "…77c1"))},
            "gemini":${provider("not_configured")}},"study":{"pronote":$empty,"classroom":$empty,"imap":$empty}}"""
        replies["POST /v1/admin/providers/anthropic"] =
            provider("auth_error", account("app", "app", "unchecked", "…hone"), account("main", "env", "auth_error"))
        replies["POST /v1/admin/providers/anthropic/test"] =
            provider("ok", account("app", "app", "ok", "…hone"), account("main", "env", "auth_error"))
        replies["POST /v1/admin/study/imap"] = """{"configured":true,"status":"unchecked","detail":null,"source":"app",
            "hint":"v…@example.com","checked_at":null,"updated_at":"2026-12-27T18:00:00+00:00"}"""
        replies["POST /v1/admin/study/imap/test"] = """{"configured":true,"status":"auth_error","detail":"login rejected",
            "source":"app","hint":"v…@example.com","checked_at":null,"updated_at":"2026-12-27T18:00:00+00:00"}"""
        replies["GET /healthz"] = """{"status":"ok","service":"gateway"}"""
        replies["GET /v1/coding/projects"] = """{"projects":["ai-hub"]}"""
        replies["GET /v1/coding/diaries"] = """{"diaries":["task-1"]}"""
        replies["GET /v1/coding/diaries/task-1"] =
            "# Дневник\n\n- Проект: ai-hub\n\n## Цель\n> Добавить кэш\n\n## Следующий шаг\n> Написать тест"
        replies["POST /v1/coding/tasks"] = """{"task_id":"task-2","project":"ai-hub","status":"done",
            "dependencies":{"status":"unverified","reason":"gemini_unavailable","facts":null},
            "verification":"[UNVERIFIED]","provider":"claude",
            "answer":"<summary>\nДобавлен **кэш** ответов\n</summary>\n<file path=\"src/cache.py\">\nCACHE = {}\n</file>",
            "answer_check":{"status":"unverified","reason":"gemini_unavailable","notes":null},
            "changes":[{"path":"src/cache.py","content":"CACHE = {}\n"}],"applied":false,"apply_note":null,
            "usage":{"total_tokens":900}}"""
        replies["GET /v1/study/subjects"] = """{"level":"premiere","subjects":[
            {"id":"maths","name":"Mathématiques","tracks":[],"concepts":[
              {"id":"calcul_litteral","name":"Calcul littéral","level":"seconde","requires":[],"mastery":0.92,
               "closed":true,"dimensions":{},"recheck":null},
              {"id":"derivation","name":"Dérivation","level":"premiere","requires":["calcul_litteral"],"mastery":0.4,
               "closed":false,"dimensions":{},"recheck":{"reason":"note 7.5/20 : DS dérivation","since":"2026-12-01"}}]},
            {"id":"espagnol","name":"Espagnol","tracks":[],"concepts":[]}]}"""
        replies["GET /v1/study/sync"] = """{"status":"partial","sources":{
            "pronote":{"status":"auth_error","detail":"login rejected","last_success_at":"x","age_seconds":187200,
              "stale":true,"records":4,"warnings":[]},
            "classroom":{"status":"ok","detail":null,"last_success_at":"x","age_seconds":600,"stale":false,
              "records":2,"warnings":[]},
            "mail":{"status":"not_configured"}},"events":[],"quarantine":1,"items":[
            {"id":"1","subject":"maths","kind":"homework","title":"DM n°3","text":"Exercices 1 à 4","due":"2026-12-30",
             "sources":["pronote","classroom"],"due_conflict":{"classroom":"2027-01-02"}}]}"""
        replies["POST /v1/study/sync"] = """{"status":"partial","sources":{},"events":[],"quarantine":1,"no_new_tasks":null}"""
        replies["GET /v1/study/quarantine"] = """{"entries":[{"id":"aaaaaaaaaaaa","ref":"r","reason":"ambiguous_subject",
            "actions":["assign","discard"],"subject":null,"candidates":["espagnol","allemand"],
            "record":{"source":"pronote","kind":"homework","label":"LV2","title":"Vocabulaire, page 12","text":""}}]}"""
        replies["POST /v1/study/quarantine"] = """{"id":"aaaaaaaaaaaa","action":"assign","events":[]}"""
        replies["POST /v1/study/step"] = """{"status":"step","subject":"maths","concept":"derivation","name":"Dérivation",
            "requested_concept":null,"mode":"reprise","dimension":"methode","step_id":"0123456789ab",
            "explanation":"Le nombre dérivé est la **pente** de la tangente.\n\n[UNVERIFIED] contenu non vérifié par Gemini",
            "question":"Calculer `f'(2)` pour f(x) = x² + 3x.",
            "program_check":{"status":"unverified","reason":"gemini_unavailable","facts":null},
            "answer_check":{"status":"unverified","reason":"gemini_unavailable","notes":null},
            "verification":"[UNVERIFIED]"}"""
        replies["POST /v1/study/answer"] = """{"status":"graded","subject":"maths","concept":"derivation",
            "scores":{"methode":0.8},"feedback":"Bonne méthode.","gap":null,
            "answer_check":{"status":"verified","reason":null,"notes":null},
            "verification":"verified","mastery":0.6,"closed":false}"""
        replies["POST /v1/chat/completions"] = """data: {"choices":[{"delta":{"content":"Поставь "}}]}

data: {"choices":[{"delta":{"content":"**чайник**."}}]}

data: {"choices":[{"delta":{}}],"fact_check":{"status":"unverified","reason":"gemini_unavailable","notes":null}}

data: [DONE]

"""
    }

    override fun dispatch(request: RecordedRequest): MockResponse {
        val department = Department.entries.find { request.headers["Authorization"] == "Bearer ${tokenOf(it)}" }
        if (request.target == "/v1/quota") return if (department?.id == request.headers["X-Department"]) {
            reply("""{"department":"${department?.id}","share_tokens":500000,"used_tokens":60000}""")
        } else reply("""{"detail":"token does not belong to the requested department"}""", 403)
        if (request.target.startsWith("/v1/admin/") && request.headers["Authorization"] != "Bearer ${tokenOf(Admin)}") {
            return reply("""{"detail":"department tokens cannot manage connections"}""", 403)
        }
        if (request.method == "POST") hold?.await(20, TimeUnit.SECONDS)
        failures["${request.method} ${request.target}"]?.let { return reply("""{"detail":"failure"}""", it) }
        val body = replies["${request.method} ${request.target}"] ?: return reply("""{"detail":"not found"}""", 404)
        return reply(body)
    }

    private fun reply(body: String, code: Int = 200) = MockResponse.Builder().code(code).body(body).build()
}
