package dev.aihub.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Языки: router/languages.py. Со школой у них общий только токен отдела.

@Serializable
data class SrsState(val interval: Int, val due: String, val reps: Int, val lapses: Int)

@Serializable
data class LanguageItem(
    val id: String,
    val title: String,
    val about: String,
    val missing: String? = null, // что освоить раньше
    val mastery: Double,
    val closed: Boolean,
    val srs: SrsState? = null, // null - ещё не начато
    val engine: Engine,
    val skill: SkillNode? = null, // null - сервер старше навыков
    val gap: String? = null, // главный пробел, см. GapKind
    @SerialName("gap_dimension") val gapDimension: String? = null,
)

@Serializable
data class Language(
    val id: String,
    val name: String,
    val level: String,
    val formats: Map<String, String>, // id -> описание
    val due: Int,
    @SerialName("errors_due") val errorsDue: Int,
    @SerialName("errors_total") val errorsTotal: Int,
    @SerialName("new_left") val newLeft: Int,
    val items: List<LanguageItem>,
)

@Serializable
data class TrackQuota(val limit: Long, val used: Long)

@Serializable
data class LanguagesOverview(val languages: List<Language>, val telemetry: Telemetry, val quota: TrackQuota)

@Serializable
data class LanguageStep(
    val status: String, // step | disputed | rest | done_today
    val language: String,
    val item: String? = null,
    val title: String? = null,
    val kind: String? = null, // due | error | new | chosen
    val locale: String? = null,
    @SerialName("step_id") val stepId: String? = null,
    @SerialName("hint_available") val hintAvailable: Boolean = false,
    val decision: StepPlan? = null,
    val explanation: String? = null,
    val question: String? = null,
    val constraint: String? = null,
    val speak: String? = null,
    val tokens: List<String> = emptyList(),
    @SerialName("answer_check") val answerCheck: FactCheck? = null,
    val verification: String? = null,
    @SerialName("next_due") val nextDue: String? = null, // только у done_today
)

@Serializable
data class Correction(val wrong: String, val right: String)

@Serializable
data class Variant(val register: String, val text: String, val nuance: String)

@Serializable
data class LanguageGraded(
    val status: String, // graded | disputed
    val language: String,
    val item: String,
    val scores: Map<String, Double>? = null,
    val feedback: String? = null,
    @SerialName("error_tag") val errorTag: String? = null,
    val corrections: List<Correction> = emptyList(),
    val variants: List<Variant> = emptyList(),
    @SerialName("answer_check") val answerCheck: FactCheck,
    val verification: String,
    val mastery: Double,
    val closed: Boolean,
    val srs: SrsState? = null,
    val engine: Engine,
    @SerialName("skill_event") val skillEvent: SkillUnlockEvent? = null, // null - ответ навыку ничего не дал
)

class LanguageApi(endpoint: Endpoint, token: Token) {
    private val gateway = Gateway(endpoint, Department.STUDY, token)

    @Serializable
    private data class StepRequest(
        val language: String,
        val item: String? = null,
        val format: String? = null,
        @SerialName("ignore_fatigue") val ignoreFatigue: Boolean = false,
        val reel: String? = null,
    )

    @Serializable
    private data class HintRequest(val language: String, val item: String, @SerialName("step_id") val stepId: String)

    @Serializable
    private data class AnswerRequest(
        val language: String,
        val item: String,
        @SerialName("step_id") val stepId: String,
        val answer: String,
        @SerialName("latency_ms") val latencyMs: Long? = null,
    )

    suspend fun overview(): LanguagesOverview = ApiJson.decodeFromString(gateway.get("v1", "study", "languages"))

    /** reel - карточка ленты, с которой начали заниматься. */
    suspend fun step(
        language: String, item: String? = null, format: String? = null, ignoreFatigue: Boolean = false, reel: String? = null,
    ): LanguageStep {
        val body = ApiJson.encodeToString(StepRequest(language, item, format, ignoreFatigue, reel))
        return ApiJson.decodeFromString(gateway.post(body, "v1", "study", "languages", "step", timeout = MODEL_TIMEOUT))
    }

    suspend fun hint(step: LanguageStep): Hint {
        val body = ApiJson.encodeToString(HintRequest(step.language, step.item!!, step.stepId!!))
        return ApiJson.decodeFromString(gateway.post(body, "v1", "study", "languages", "hint"))
    }

    suspend fun answer(step: LanguageStep, text: String, latencyMs: Long? = null): LanguageGraded {
        val body = ApiJson.encodeToString(AnswerRequest(step.language, step.item!!, step.stepId!!, text, latencyMs))
        return ApiJson.decodeFromString(gateway.post(body, "v1", "study", "languages", "answer", timeout = MODEL_TIMEOUT))
    }

    /** null, если занятий ещё не было. */
    suspend fun diary(language: String, item: String): String? = try {
        gateway.get("v1", "study", "languages", "diaries", language, item)
    } catch (e: ApiException) {
        if (e.status == 404) null else throw e
    }
}

fun LanguageStep.toMarkdown(): String = buildString {
    appendLine("**${Verification.of(verification).label}**")
    explanation?.takeIf { it.isNotBlank() }?.let { appendLine("\n$it") }
    question?.let { appendLine("\n### Задание\n$it") }
    constraint?.let { appendLine("\nУсловие: $it") }
    speak?.let { appendLine("\nПовторить вслух: $it") }
    if (status == "disputed") answerCheck?.notes?.let { appendLine("\n$it") }
}.trim()

fun LanguageGraded.toMarkdown(): String = buildString {
    appendLine("**${Verification.of(verification).label}**")
    scores?.forEach { (name, score) -> appendLine("- ${label(name)}: ${percent(score)}") }
    skillEvent?.let { appendLine("\n${it.message}") }
    feedback?.let { appendLine("\n$it") }
    if (corrections.isNotEmpty()) {
        appendLine("\n### Исправления")
        corrections.forEach { appendLine("- ${it.wrong} → **${it.right}**") }
    }
    if (variants.isNotEmpty()) {
        appendLine("\n### Как это звучит в разных ситуациях")
        variants.forEach { appendLine("- ${it.register}: **${it.text}**. ${it.nuance}") }
    }
    if (status == "disputed") appendLine("\nОценка отклонена, расписание не изменилось. Ответить можно ещё раз.")
    if (verification != "verified") answerCheck.notes?.let { appendLine("\n$it") }
}.trim()
