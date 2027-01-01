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
    override fun elapsed() = clock.get()
    @Volatile var googleTokens = "http://127.0.0.1:1/token"
    override val googleTokenUrl get() = googleTokens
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
        val engine = """{"tier":3,"attempts":4,"hints":1,"latency_ms":95000,"error_tags":{"calcul":1.8}}"""
        val fatigue = """{"level":"tired","score":0.41,"minutes":52,"quality_drop":0.2,"latency_ratio":1.3,"break_until":null}"""
        replies["GET /v1/study/telemetry"] = """{"streak_days":4,"best_streak":9,"fatigue":$fatigue,
            "format_weights":{"maths":{"proof_first":1.4,"counterexample":0.8,"code_analogy":1.0,"drill":1.0}},
            "recent":[{"at":"x","scope":"maths","item":"derivation","activity":"flaw_hunt","format":"counterexample","tier":3,
              "quality":0.45,"verified":false,"hint_used":true,"latency_ms":95000,"error_tag":"calcul"}]}"""
        replies["GET /v1/study/tree/maths"] = """{"subject":"maths","nodes":[
            {"id":"calcul_litteral","name":"Calcul littéral","level":"seconde","state":"closed","layer":0,"requires":[],"missing":[],"mastery":0.92,"tier":3},
            {"id":"derivation","name":"Dérivation","level":"premiere","state":"recheck","layer":1,"requires":["calcul_litteral"],"missing":[],"mastery":0.4,"tier":2},
            {"id":"variations","name":"Variations","level":"premiere","state":"locked","layer":2,"requires":["derivation"],"missing":["derivation"],"mastery":0.0,"tier":2}],
            "fog":7}"""
        replies["POST /v1/study/boss"] = """{"status":"boss","subject":"maths","boss_id":"abcdefabcdef",
            "concepts":[{"id":"calcul_litteral","name":"Calcul littéral"},{"id":"derivation","name":"Dérivation"}],
            "question":"**Exercice 1.** Étudier les variations de f.","points":20,"pass_points":12,"seconds":1440,"seconds_left":1440,
            "verification":"[UNVERIFIED]"}"""
        replies["POST /v1/study/boss/answer"] = """{"status":"graded","subject":"maths","scores":{"derivation":0.4,"calcul_litteral":0.9},
            "points":13.0,"feedback":"La dérivée est fausse.","on_time":true,"defeated":false,"recheck":["derivation"],
            "answer_check":{"status":"verified","reason":null,"notes":null},"verification":"verified"}"""
        fun topic(id: String, name: String, points: Double, ready: Boolean, reason: String?, methods: String) =
            """{"concept":"$id","name":"$name","points":$points,"ready":$ready,"reason":${reason?.let { "\"$it\"" }},"weakest":"redaction",
            "dimensions":{},"methods":[$methods],"lessons":2,"last_lesson":"2026-12-18"}"""
        val method = """{"id":"equation_tangente","name":"Équation de la tangente","taught":true,"points":null,"verified":false}"""
        val topics = topic("derivation", "Dérivation", 11.2, false, "school_grade", method) + "," +
            topic("calcul_litteral", "Calcul littéral", 17.0, true, null, "")
        val dimensions = """"dimensions":{"terminologie":17.5,"methode":15.0,"transfert":null,"redaction":12.4}"""
        fun phase(name: String, from: String, to: String, status: String, concepts: String) =
            """{"phase":"$name","from":"2026-$from","to":"2026-$to","status":"$status","activity":"x","concepts":[$concepts]}"""
        replies["GET /v1/study/readiness"] = """{"target":16.0,"out_of":20,"tests":[
            {"id":"t1","subject":"maths","name":"Mathématiques","title":"DS n°2","kind":"ds","due":"2026-12-30","days_left":4,"since":"2026-12-01",
             "scope":"cours","points":14.1,"ready":false,"weakest":"redaction",$dimensions,"topics":[$topics],"plan":[
             ${phase("gaps", "12-26", "12-26", "today", "\"derivation\"")},
             ${phase("flaw_hunt", "12-26", "12-27", "done", "")},
             ${phase("boss", "12-28", "12-29", "next", "\"derivation\",\"calcul_litteral\"")}]},
            {"id":"t2","subject":"espagnol","name":"Espagnol","title":"Interro vocabulaire","kind":"interro","due":"2026-12-27","days_left":1,
             "since":null,"scope":"no_graph","points":null,"ready":false,"weakest":null,"dimensions":{},"topics":[],"plan":[]}],
            "subjects":[{"subject":"maths","name":"Mathématiques","basis":"cours","lessons":9,"unmapped":1,"points":14.1,"ready":false,
             "weakest":"redaction",$dimensions,"mastered":1,"topics":[$topics]}],
            "grades":[{"id":"bbbbbbbbbbbb","subject":"maths","title":"DS dérivation","source":"school","date":"2026-12-15","grade":13.0,"out_of":20.0,
             "points":13.0,"concepts":["derivation"],"scope":"title","losses":{"calcul":7.0},"basis":"history","feedback":null}],
            "school":"ok","cours":{"status":"ok","sources":{}}}"""
        replies["GET /v1/study/cours"] = """{"status":"ok","sources":{},"lessons":[],"total":9,"review":[
            {"id":"cccccccccccc","source":"pronote","date":"2026-12-18","label":"MATHEMATIQUES","title":"Chapitre 4","text":"Fiche","subject":"maths",
             "status":"review","reason":"concept_unknown","concepts":[],"methods":[],"candidates":["calcul_litteral","derivation"],"count":2}]}"""
        replies["POST /v1/study/cours"] = """{"id":"cccccccccccc","review":0}"""
        replies["POST /v1/study/grades"] = """{"id":"bbbbbbbbbbbb","subject":"maths","title":"DS","source":"manual","date":"2026-12-15","grade":13.0,
            "out_of":20.0,"points":13.0,"concepts":["derivation"],"scope":"manual","losses":{"redaction":3.0},"basis":"teacher","feedback":null}"""
        fun skill(item: String, title: String, tier: Int, xp: Int, due: Boolean, language: String = "es") = """{"id":"$language.$item",
            "language":"$language","item":"$item","title":"$title","unlocked":${tier > 0},"tier":$tier,"max_tier":5,"xp":$xp,
            "tier_xp":${if (tier < 2) 0 else 20},"next_xp":${if (tier < 2) 20 else 45},"evidence":2,"unverified":1,
            "verification":${if (tier > 0) "\"verified\"" else "null"},"due":$due}"""
        fun item(id: String, title: String, missing: String?, attempts: Int) = """{"id":"$id","title":"$title","about":"желания и планы",
            "missing":${missing?.let { "\"$it\"" }},"mastery":${if (attempts > 0) 0.6 else 0.0},"closed":false,"dimensions":{},
            "srs":${if (attempts > 0) """{"interval":2,"due":"2026-12-30","reps":2,"lapses":1}""" else "null"},
            "engine":{"tier":2,"attempts":$attempts,"hints":0,"latency_ms":null,"error_tags":{}},"gap":"${if (attempts > 0) "fragile" else "unseen"}","gap_dimension":"usage",
            "skill":${skill(id, title, if (attempts > 0) 1 else 0, if (attempts > 0) 14 else 0, attempts > 0)}}"""
        fun language(id: String, name: String, level: String, formats: String) = """{"id":"$id","name":"$name","level":"$level",
            "formats":{$formats},"due":1,"errors_due":2,"errors_total":3,"new_left":3,
            "items":[${item("querer", "Quiero + infinitivo", null, 2)},${item("poder", "¿Puedo…?", "querer", 0)}]}"""
        replies["GET /v1/study/languages"] = """{"languages":[
            ${language("es", "Español", "с нуля", "\"pattern\":\"одна конструкция\",\"micro_dialogue\":\"диалог\",\"assembly\":\"фраза из слов\"")},
            ${language("fr", "Français", "B2", "\"upgrade\":\"живее\"")},${language("en", "English", "пассивный", "\"shadowing\":\"вслух\"")}],
            "telemetry":{"streak_days":2,"best_streak":2,"fatigue":$fatigue,"format_weights":{"es":{"assembly":1.2}},"recent":[]},
            "quota":{"limit":140000,"used":7000}}"""
        replies["POST /v1/study/languages/step"] = """{"status":"step","language":"es","item":"querer","title":"Quiero + infinitivo",
            "kind":"new","locale":"es-ES","step_id":"feedfeedfeed","hint_available":true,
            "decision":{"format":"assembly","tier":2,"error_tag":null,"tired":false},"explanation":"**Quiero** + инфинитив: «я хочу».",
            "question":"Собери: «Я хочу воды».","constraint":null,"speak":null,"tokens":["agua","Quiero"],
            "answer_check":{"status":"unverified","reason":"gemini_unavailable","notes":null},"verification":"[UNVERIFIED]"}"""
        replies["POST /v1/study/languages/hint"] = """{"hint":"Начни с глагола","verification":"[UNVERIFIED]"}"""
        replies["POST /v1/study/languages/answer"] = """{"status":"graded","language":"es","item":"querer",
            "scores":{"exactitude":0.9},"feedback":"Верно.","error_tag":null,"corrections":[{"wrong":"Quero","right":"Quiero"}],
            "variants":[{"register":"вежливо","text":"Quisiera agua","nuance":"мягче, в кафе"}],
            "answer_check":{"status":"verified","reason":null,"notes":null},"verification":"verified","mastery":0.6,"closed":false,
            "srs":{"interval":1,"due":"2026-12-29","reps":1,"lapses":0},"engine":$engine,
            "skill_event":{"id":"feedfeedfeed","kind":"level_up","xp":10,"verification":"verified","reel":"aaaaaaaaaaaa",
            "skill":${skill("querer", "Quiero + infinitivo", 2, 24, false)}}}"""
        fun card(id: String, title: String, kind: String, verification: String, ttl: Int = 1_000_000) = """{"type":"animation_spec","id":"$id",
            "language":"es","level":"A1","level_source":"course","item":"querer","kind":"$kind","title":"$title","verification":"$verification",
            "provider":"claude","created_at":"x","expires_at":"x","ttl_seconds":$ttl,"skill_id":"es.querer","target_tier":2,"skill":${skill("querer", "Quiero + infinitivo", 1, 14, true)},"animation_spec":{"version":1,"frames":[
            {"motion":"appear","text":"Quiero agua","highlight":null,"caption":"Я хочу воды","ms":2500},
            {"motion":"build","text":"Quiero un café con leche","highlight":"Quiero","caption":"quiero = я хочу","ms":3000},
            {"motion":"highlight","text":"Quiero un café con leche","highlight":"un café con leche","caption":"дальше предмет","ms":3000}]}}"""
        val video = """{"type":"tiktok_educational","id":"738","language":"es","level":"A1","level_source":"query","title":"Cinco frases con querer",
            "query":"#aprenderespanol #learnspanish","source_url":"https://www.tiktok.com/@prof.ana/video/738","author":"prof.ana",
            "verification":"[UNVERIFIED]","created_at":"x","expires_at":"x","ttl_seconds":3600}"""
        fun feed(items: String, tiktok: String) =
            """{"language":"es","level":"A1","items":[$items],"next":{"item":"querer","title":"Quiero + infinitivo"},"tiktok":{"status":"$tiktok"}}"""
        val first = card("aaaaaaaaaaaa", "Quiero: чего я хочу", "due", "verified")
        // Свои тексты: соседняя страница ленты уже собрана, и тест не должен путать её с текущей.
        val second = card("bbbbbbbbbbbb", "Второе объяснение", "new", "[UNVERIFIED]").replace("Я хочу воды", "Воды!")
            .replace("quiero = я хочу", "глагол").replace("дальше предмет", "предмет")
        replies["GET /v1/study/languages/feed/es"] = feed("$first,$second,$video", "ok")
        replies["GET /v1/study/languages/feed/es/querer"] = feed(first, "disabled")
        replies["GET /v1/study/languages/feed/es/gaps"] = feed(
            listOf(second, first).joinToString(",") { it.replace("\"kind\":", "\"gap\":\"fragile\",\"kind\":") }, "disabled",
        )
        fun cell(name: String, score: Double?, verified: Int, last: String?, gap: String?) =
            """{"name":"$name","score":$score,"verified":$verified,"last_verified":${last?.let { "\"$it\"" }},"goal":0.85,"gap":${gap?.let { "\"$it\"" }}}"""
        fun gap(item: String, title: String, kind: String, dimension: String, cells: String, more: String) =
            """{"item":"$item","title":"$title","kind":"$kind","dimension":"$dimension","dimensions":[$cells],$more}"""
        val schoolCells = listOf(
            cell("terminologie", 0.9, 3, "2026-12-20", null), cell("methode", 0.9, 0, null, "unverified_only"),
            cell("transfert", null, 0, null, "unseen"), cell("redaction", 0.5, 2, null, "fragile"),
        ).joinToString(",")
        val spoken = listOf(
            cell("exactitude", 0.9, 4, "2026-10-01", "stale_high"), cell("usage", 0.7, 3, "2026-12-20", "fragile"),
            cell("production", null, 0, null, "unseen"),
        ).joinToString(",")
        fun profile(id: String, name: String, level: String, required: String?, gap: Int?) = """{"language":"$id","name":"$name",
            "course_level":"$level","required_level":${required?.let { "\"$it\"" }},"level_gap":$gap,"goal_source":"default","started":1,"total":2,
            "dimensions":[$spoken],"counts":{"fragile":1,"unverified_only":0,"stale_high":0,"unseen":1},"gaps":[
            ${gap("querer", "Quiero + infinitivo", "fragile", "usage", spoken, "\"missing\":null")},
            ${gap("poder", "¿Puedo…?", "unseen", "exactitude", spoken, "\"missing\":\"querer\"")}]}"""
        fun need(id: String, kind: String, text: String, status: String, trust: String, more: String = "") = """{"id":"$id","kind":"$kind",
            "text":"$text","status":"$status","source_url":"https://uni.example/admission","retrieved":"2026-12-01",$trust$more}"""
        val checked = "\"verification\":\"verified\",\"reason\":null,\"verified_on\":\"2026-12-20\""
        val unchecked = "\"verification\":\"[UNVERIFIED]\",\"reason\":\"not_checked\",\"verified_on\":null"
        fun portrait(selected: Boolean) = """{"school":{"target":16.0,"subjects":[{"subject":"maths","name":"Mathématiques","points":14.1,
            "ready":false,"topics":3,"counts":{"fragile":1,"unverified_only":0,"stale_high":1,"unseen":0},"gaps":[
            ${gap("derivation", "Dérivation", "fragile", "redaction", schoolCells, "\"test_due\":\"2026-12-30\"")},
            ${gap("calcul_litteral", "Calcul littéral", "stale_high", "methode", schoolCells, "\"test_due\":null")}]}]},
            "universities":{"selected":${if (selected) "\"uni\"" else "null"},"catalog":[
            {"id":"uni","name":"Uni Test","country":"Нидерланды","programme":"BSc Engineering","intake":2027}],
            "requirements":[${if (!selected) "" else listOf(
            need("maths", "subject", "Spécialité Mathématiques", "gap", checked,
                ""","subject":"maths","name":"Mathématiques","points":14.1,"goal":16.0,"goal_source":"own_target","lacks":1.9"""),
            need("spanish", "language", "Испанский B2", "gap", unchecked,
                ""","language":"es","name":"Español","level":"B2","course_level":"A1","level_gap":3,"weak_dimensions":["usage"]"""),
            need("selection", "manual", "Есть отбор", "manual", unchecked),
        ).joinToString(",")}],
            "summary":{"met":0,"gap":${if (selected) 2 else 0},"no_data":0,"manual":${if (selected) 1 else 0},"unverified":${if (selected) 2 else 0}}},
            "languages":[${if (selected) profile("es", "Español", "A1", "B2", 3) else profile("es", "Español", "A1", null, null)},
            ${profile("fr", "Français", "B2", null, null)},${profile("en", "English", "B1", null, null)}]}"""
        replies["GET /v1/study/portrait"] = portrait(selected = false)
        replies["POST /v1/study/portrait/target"] = portrait(selected = true)
        replies["GET /v1/study/languages/feed/fr"] = feed("", "disabled").replace("\"es\"", "\"fr\"").replace("A1", "B2")
        replies["POST /v1/study/languages/feed/animation"] = """{"status":"animation","language":"es","item":"querer","card":$first,
            "answer_check":{"status":"verified","reason":null,"notes":null},"verification":"verified","provider":"claude"}"""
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
