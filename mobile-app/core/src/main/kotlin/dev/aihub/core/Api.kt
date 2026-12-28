package dev.aihub.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Типы и пути ниже повторяют router/app.py, router/coding.py и router/study.py. Движок занятий и
// языки - в Adaptive.kt и Languages.kt.
// Их сверяет tests/test_mobile_contract.py на настоящих gateway и router.

internal const val MODEL_TIMEOUT = 1830L // gateway ждёт задачу и шаг до 1800 с
private const val SYNC_TIMEOUT = 330L

@Serializable
data class FactCheck(val status: String, val reason: String? = null, val notes: String? = null)

@Serializable
data class Usage(@SerialName("total_tokens") val totalTokens: Int)

@Serializable
data class Quota(
    val department: String,
    @SerialName("share_tokens") val shareTokens: Long,
    @SerialName("used_tokens") val usedTokens: Long,
)

/** Проверки экрана подключения. */
class ConnectionApi(private val endpoint: Endpoint) {
    @Serializable
    private data class Health(val status: String, val service: String)

    /** Отвечает ли по адресу именно gateway. Токен не отправляется. */
    suspend fun healthz(): Boolean = runCatching {
        ApiJson.decodeFromString<Health>(Gateway(endpoint).get("healthz"))
    }.getOrElse { if (it is IllegalArgumentException) return false else throw it }
        .let { it.status == "ok" && it.service == "gateway" }

    /** Квота отдела. Чужой токен gateway отклонит с 403, неверный - с 401. */
    suspend fun quota(department: Department, token: Token): Quota =
        ApiJson.decodeFromString(Gateway(endpoint, department, token).get("v1", "quota"))
}

// --- Coding ---

@Serializable
data class TaskRequest(
    val project: String,
    @SerialName("task_id") val taskId: String,
    val goal: String? = null,
    val instructions: String? = null,
    val files: List<String> = emptyList(),
    val execute: Boolean = true,
    val apply: Boolean = false,
    @SerialName("run_id") val runId: String? = null,
)

@Serializable
data class Change(val path: String, val content: String)

@Serializable
data class Facts(val status: String, val reason: String? = null, val facts: String? = null)

@Serializable
data class TaskResult(
    @SerialName("task_id") val taskId: String,
    val project: String,
    val status: String, // prepared | done
    val dependencies: Facts,
    val verification: String,
    val provider: String? = null,
    val answer: String? = null,
    @SerialName("answer_check") val answerCheck: FactCheck? = null,
    val changes: List<Change> = emptyList(),
    val applied: Boolean = false,
    @SerialName("apply_note") val applyNote: String? = null,
    val usage: Usage,
    @SerialName("run_id") val runId: String? = null, // тот же, что был в запросе
)

/** Задача на сервере: идёт ли она сейчас и её последний полный ответ. */
@Serializable
data class TaskState(val running: Boolean, val result: TaskResult? = null)

/** Запущенная задача, ответ на которую телефон ещё не получил. Переживает перезапуск приложения. */
@Serializable
data class PendingTask(val taskId: String, val runId: String, val text: String)

class CodingApi(endpoint: Endpoint, token: Token) {
    private val gateway = Gateway(endpoint, Department.CODING, token)

    @Serializable
    private data class Projects(val projects: List<String>)

    @Serializable
    private data class ProjectCreate(val name: String)

    @Serializable
    private data class Diaries(val diaries: List<String>)

    @Serializable
    private data class Entry(val section: String, val author: String, val text: String)

    suspend fun projects(): List<String> =
        ApiJson.decodeFromString<Projects>(gateway.get("v1", "coding", "projects")).projects

    suspend fun createProject(name: String) {
        gateway.post(ApiJson.encodeToString(ProjectCreate(name)), "v1", "coding", "projects")
    }

    suspend fun diaries(): List<String> =
        ApiJson.decodeFromString<Diaries>(gateway.get("v1", "coding", "diaries")).diaries

    /** Дневник в Markdown. */
    suspend fun diary(taskId: String): String = gateway.get("v1", "coding", "diaries", taskId)

    /** section: done | decisions | next_step. Раздел с фактами пишет только сервер. */
    suspend fun addEntry(taskId: String, section: String, text: String) {
        val entry = ApiJson.encodeToString(Entry(section, "mobile", text))
        gateway.post(entry, "v1", "coding", "diaries", taskId, "entries")
    }

    suspend fun runTask(request: TaskRequest): TaskResult = ApiJson.decodeFromString(
        gateway.post(ApiJson.encodeToString(request), "v1", "coding", "tasks", timeout = MODEL_TIMEOUT),
    )

    /** null, если сервер о такой задаче не знает. */
    suspend fun task(taskId: String): TaskState? = try {
        ApiJson.decodeFromString<TaskState>(gateway.get("v1", "coding", "tasks", taskId))
    } catch (e: ApiException) {
        if (e.status == 404) null else throw e
    }
}

// --- Study ---

@Serializable
data class Recheck(val reason: String, val since: String)

@Serializable
data class Concept(
    val id: String,
    val name: String,
    val level: String,
    val requires: List<String>,
    val mastery: Double,
    val closed: Boolean,
    val recheck: Recheck? = null,
    @SerialName("outside_program") val outsideProgram: Boolean = false,
    val engine: Engine? = null,
)

@Serializable
data class Subject(val id: String, val name: String, val concepts: List<Concept>)

@Serializable
data class Subjects(val level: String, val subjects: List<Subject>)

@Serializable
data class SourceStatus(
    val status: String,
    val detail: String? = null,
    @SerialName("age_seconds") val ageSeconds: Long? = null,
    val stale: Boolean = false,
    val records: Int = 0,
    val warnings: List<String> = emptyList(),
)

@Serializable
data class SyncEvent(
    val type: String,
    val title: String,
    val subject: String? = null,
    val due: String? = null,
    @SerialName("previous_due") val previousDue: String? = null,
    val grade: String? = null,
)

@Serializable
data class SchoolItem(
    val subject: String,
    val kind: String,
    val title: String,
    val text: String,
    val due: String? = null,
    val sources: List<String>,
    @SerialName("due_conflict") val dueConflict: Map<String, String> = emptyMap(),
)

@Serializable
data class SyncReport(
    val status: String,
    val sources: Map<String, SourceStatus>,
    val events: List<SyncEvent>,
    val quarantine: Int,
    val items: List<SchoolItem> = emptyList(), // только у GET
    // Только у POST. null - неизвестно: ответили не все источники или прочитано не всё.
    @SerialName("no_new_tasks") val noNewTasks: Boolean? = null,
)

@Serializable
data class SchoolRecord(val source: String, val label: String, val title: String, val text: String = "", val due: String? = null)

@Serializable
data class QuarantineEntry(
    val id: String,
    val reason: String,
    val actions: List<String>,
    val subject: String? = null,
    val candidates: JsonArray,
    val record: SchoolRecord,
) {
    data class Option(val id: String, val label: String)

    /** Предметы и понятия приходят строками, возможные дубли - объектами. */
    val options: List<Option>
        get() = candidates.map {
            if (it !is JsonObject) return@map Option(it.jsonPrimitive.content, it.jsonPrimitive.content)
            val due = it["due"]?.jsonPrimitive?.content?.takeIf { value -> value != "null" }
            Option(it.text("item_id"), listOfNotNull(it.text("title"), due).joinToString(", "))
        }
}

private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content

/** Решение по карантину: заполняется только поле, которое нужно действию. */
@Serializable
data class Decision(
    val id: String,
    val action: String,
    val subject: String? = null,
    @SerialName("item_id") val itemId: String? = null,
    val due: String? = null,
    val concept: String? = null,
    val remember: Boolean = false,
) {
    companion object {
        fun of(entry: QuarantineEntry, action: String, value: String? = null, remember: Boolean = false) = Decision(
            entry.id,
            action,
            subject = value.takeIf { action == "assign" },
            itemId = value.takeIf { action == "merge" },
            due = value.takeIf { action == "due" },
            concept = value.takeIf { action == "concept" },
            remember = remember && action == "assign",
        )
    }
}

@Serializable
data class Step(
    val status: String, // step | disputed | not_in_program | blocked | completed | rest | no_gaps
    val subject: String,
    val concept: String? = null,
    val name: String? = null,
    @SerialName("requested_concept") val requestedConcept: String? = null,
    val mode: String? = null,
    val dimension: String? = null,
    @SerialName("step_id") val stepId: String? = null,
    val explanation: String? = null,
    val question: String? = null,
    @SerialName("program_check") val programCheck: Facts? = null,
    @SerialName("answer_check") val answerCheck: FactCheck? = null,
    val verification: String? = null,
    val requires: List<String> = emptyList(), // только у blocked
    val activity: String = STANDARD,
    val decision: StepPlan? = null,
    @SerialName("error_tags") val errorTags: Map<String, String>? = null, // flaw_hunt: из чего выбирать
    @SerialName("hint_available") val hintAvailable: Boolean = false,
    val raid: Raid? = null,
    val method: MethodRef? = null, // какой метод темы тренируется
)

@Serializable
data class Graded(
    val status: String, // graded | disputed
    val subject: String,
    val concept: String,
    val scores: Map<String, Double>? = null,
    val feedback: String? = null,
    val gap: String? = null,
    @SerialName("answer_check") val answerCheck: FactCheck,
    val verification: String,
    val mastery: Double,
    val closed: Boolean,
    @SerialName("error_tag") val errorTag: String? = null,
    val flaw: Flaw? = null,
    val raid: Raid? = null,
    val engine: Engine? = null,
)

const val STANDARD = "standard"
const val FLAW_HUNT = "flaw_hunt"
const val RAID = "raid"

class StudyApi(endpoint: Endpoint, token: Token) {
    private val gateway = Gateway(endpoint, Department.STUDY, token)

    @Serializable
    private data class SyncRequest(val force: Boolean)

    @Serializable
    private data class Quarantine(val entries: List<QuarantineEntry>)

    @Serializable
    private data class StepRequest(
        val subject: String,
        val concept: String?,
        val activity: String = STANDARD,
        @SerialName("ignore_fatigue") val ignoreFatigue: Boolean = false,
    )

    @Serializable
    private data class HintRequest(val subject: String, val concept: String, @SerialName("step_id") val stepId: String)

    @Serializable
    private data class BossRequest(val subject: String, val concepts: List<String> = emptyList(), @SerialName("ignore_fatigue") val ignoreFatigue: Boolean = false)

    @Serializable
    private data class BossAnswer(val subject: String, @SerialName("boss_id") val bossId: String, val answer: String)

    @Serializable
    private data class AnswerRequest(
        val subject: String,
        val concept: String,
        @SerialName("step_id") val stepId: String,
        val answer: String,
        @SerialName("latency_ms") val latencyMs: Long? = null,
        @SerialName("error_tag") val errorTag: String? = null,
    )

    suspend fun subjects(): Subjects = ApiJson.decodeFromString(gateway.get("v1", "study", "subjects"))

    /** Последнее известное состояние, школа не опрашивается. */
    suspend fun syncStatus(): SyncReport = ApiJson.decodeFromString(gateway.get("v1", "study", "sync"))

    suspend fun sync(force: Boolean): SyncReport = ApiJson.decodeFromString(
        gateway.post(ApiJson.encodeToString(SyncRequest(force)), "v1", "study", "sync", timeout = SYNC_TIMEOUT),
    )

    suspend fun quarantine(): List<QuarantineEntry> =
        ApiJson.decodeFromString<Quarantine>(gateway.get("v1", "study", "quarantine")).entries

    suspend fun resolve(decision: Decision) {
        gateway.post(ApiJson.encodeToString(decision), "v1", "study", "quarantine")
    }

    suspend fun step(
        subject: String, concept: String? = null, activity: String = STANDARD, ignoreFatigue: Boolean = false,
    ): Step {
        val body = ApiJson.encodeToString(StepRequest(subject, concept, activity, ignoreFatigue))
        return ApiJson.decodeFromString(gateway.post(body, "v1", "study", "step", timeout = MODEL_TIMEOUT))
    }

    /** Показ подсказки запоминает сервер: оценка с ней весит меньше. */
    suspend fun hint(step: Step): Hint {
        val body = ApiJson.encodeToString(HintRequest(step.subject, step.concept!!, step.stepId!!))
        return ApiJson.decodeFromString(gateway.post(body, "v1", "study", "hint"))
    }

    suspend fun readiness(): Readiness = ApiJson.decodeFromString(gateway.get("v1", "study", "readiness"))

    suspend fun cours(): Cours = ApiJson.decodeFromString(gateway.get("v1", "study", "cours"))

    suspend fun resolveLesson(decision: LessonDecision) {
        gateway.post(ApiJson.encodeToString(decision), "v1", "study", "cours")
    }

    suspend fun saveGrade(report: GradeReport): SchoolGrade =
        ApiJson.decodeFromString(gateway.post(ApiJson.encodeToString(report), "v1", "study", "grades"))

    suspend fun telemetry(): Telemetry = ApiJson.decodeFromString(gateway.get("v1", "study", "telemetry"))

    suspend fun tree(subject: String): SkillTree = ApiJson.decodeFromString(gateway.get("v1", "study", "tree", subject))

    /** Начатая контрольная возвращается та же, с оставшимся временем. */
    suspend fun boss(subject: String, ignoreFatigue: Boolean = false, concepts: List<String> = emptyList()): Boss {
        val body = ApiJson.encodeToString(BossRequest(subject, concepts, ignoreFatigue))
        return ApiJson.decodeFromString(gateway.post(body, "v1", "study", "boss", timeout = MODEL_TIMEOUT))
    }

    suspend fun answerBoss(boss: Boss, text: String): BossResult {
        val body = ApiJson.encodeToString(BossAnswer(boss.subject, boss.bossId!!, text))
        return ApiJson.decodeFromString(gateway.post(body, "v1", "study", "boss", "answer", timeout = MODEL_TIMEOUT))
    }

    suspend fun answer(step: Step, text: String, latencyMs: Long? = null, errorTag: String? = null): Graded {
        val request = AnswerRequest(step.subject, step.concept!!, step.stepId!!, text, latencyMs, errorTag)
        val body = ApiJson.encodeToString(request)
        return ApiJson.decodeFromString(gateway.post(body, "v1", "study", "answer", timeout = MODEL_TIMEOUT))
    }

    /** null, если занятий по понятию ещё не было. */
    suspend fun diary(subject: String, concept: String): String? = try {
        gateway.get("v1", "study", "diaries", subject, concept)
    } catch (e: ApiException) {
        if (e.status == 404) null else throw e
    }
}

// --- Daily ---

@Serializable
data class ChatMessage(val role: String, val content: String)

sealed interface ChatEvent {
    data class Text(val text: String) : ChatEvent
    data class Checked(val factCheck: FactCheck) : ChatEvent
}

class DailyApi(endpoint: Endpoint, token: Token) {
    private val gateway = Gateway(endpoint, Department.DAILY, token)

    @Serializable
    private data class ChatRequest(val stream: Boolean, val messages: List<ChatMessage>)

    @Serializable
    private data class Delta(val content: String? = null)

    @Serializable
    private data class Choice(val delta: Delta)

    @Serializable
    private data class Chunk(
        val choices: List<Choice> = emptyList(),
        @SerialName("fact_check") val factCheck: FactCheck? = null,
        val error: JsonElement? = null,
    )

    /** Остаток доли отдела. null, если сервер его не сообщил: тогда решает сам router. */
    suspend fun freeTokens(): Long? = try {
        ApiJson.decodeFromString<Quota>(gateway.get("v1", "quota")).let { it.shareTokens - it.usedTokens }
    } catch (_: ApiException) {
        null
    }

    fun chat(messages: List<ChatMessage>, factCheck: Boolean): Flow<ChatEvent> {
        val body = ApiJson.encodeToString(ChatRequest(stream = true, messages))
        val headers = mapOf("X-Role" to "daily_fast", "X-Fact-Check" to factCheck.toString())
        return gateway.stream(body, headers, "v1", "chat", "completions")
            .map { ApiJson.decodeFromString<Chunk>(it) }
            .mapNotNull { chunk ->
                chunk.error?.let { throw IncompleteAnswer(it.jsonObject.text("message")) }
                val text = chunk.choices.firstOrNull()?.delta?.content
                when {
                    chunk.factCheck != null -> ChatEvent.Checked(chunk.factCheck)
                    !text.isNullOrEmpty() -> ChatEvent.Text(text)
                    else -> null
                }
            }
    }
}
