package dev.aihub.core

import java.net.URI
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Портрет: router/gaps.py, universities.py, portrait.py. Пробелы, готовность и отметки проверки
// считает сервер, телефон их только показывает и на диск не пишет.

/** Вид пробела, важные первыми. */
enum class GapKind(val id: String, val label: String) {
    FRAGILE("fragile", "держится слабо"),
    UNVERIFIED_ONLY("unverified_only", "ответы есть, но не подтверждены"),
    STALE_HIGH("stale_high", "пора освежить"),
    UNSEEN("unseen", "ещё не проверялось"),
    /** Сервер новее приложения. */
    OTHER("", "пробел");

    companion object {
        fun of(id: String?): GapKind? = id?.let { entries.find { kind -> kind.id == it } ?: OTHER }
    }
}

/** Оценка по одному измерению: темы, конструкции или языка в среднем. */
@Serializable
data class DimensionState(
    val name: String,
    val score: Double? = null, // null - ещё не оценивалось
    val verified: Int, // ответы, подтверждённые Gemini
    @SerialName("last_verified") val lastVerified: String? = null, // null - не было или дата неизвестна
    val goal: Double,
    val gap: String? = null,
) {
    val evidence: String
        get() = when {
            score == null -> "оценок нет"
            verified == 0 -> "подтверждённых ответов нет"
            lastVerified == null -> "подтверждений: $verified, дата неизвестна"
            else -> "подтверждений: $verified, последнее $lastVerified"
        }
}

@Serializable
data class Gap(
    val item: String,
    val title: String,
    val kind: String,
    val dimension: String,
    val dimensions: List<DimensionState>,
    @SerialName("test_due") val testDue: String? = null, // школа: ближайшая контрольная по теме
    val missing: String? = null, // языки: что освоить раньше
) {
    val reason: String get() = "${label(dimension)}: ${GapKind.of(kind)!!.label}"
}

@Serializable
data class SchoolPortrait(
    val subject: String,
    val name: String,
    val points: Double? = null,
    val ready: Boolean,
    val topics: Int,
    val counts: Map<String, Int>,
    val gaps: List<Gap>,
)

@Serializable
data class SchoolTrack(val target: Double, val subjects: List<SchoolPortrait>)

@Serializable
data class UniversityTarget(val id: String, val name: String, val country: String, val programme: String, val intake: Int)

@Serializable
data class Requirement(
    val id: String,
    val kind: String, // subject | language | manual
    val text: String,
    val status: String, // met | gap | no_data | manual
    val verification: String,
    val reason: String? = null, // not_checked | outdated | intake_passed
    @SerialName("source_url") val sourceUrl: String,
    val retrieved: String,
    @SerialName("verified_on") val verifiedOn: String? = null,
    val name: String? = null,
    // subject
    val subject: String? = null,
    val points: Double? = null,
    val goal: Double? = null,
    @SerialName("goal_source") val goalSource: String? = null, // catalog | own_target
    val lacks: Double? = null,
    // language
    val language: String? = null,
    val level: String? = null,
    @SerialName("course_level") val courseLevel: String? = null,
    @SerialName("level_gap") val levelGap: Int? = null,
    @SerialName("weak_dimensions") val weakDimensions: List<String> = emptyList(),
) {
    /** Когда требование записано и сверено: видно всегда, и у проверенных тоже. */
    val provenance: String
        get() = when (reason) {
            "not_checked" -> "Записано $retrieved. Со страницей вуза ещё не сверено."
            "outdated" -> "Записано $retrieved, сверено $verifiedOn. Это давно: сверь ещё раз."
            "intake_passed" -> "Записано $retrieved для прошедшего набора." + (verifiedOn?.let { " Сверено $it." } ?: "")
            null -> "Записано $retrieved, сверено со страницей вуза $verifiedOn."
            else -> "Записано $retrieved, сверено: ${verifiedOn ?: "нет"}."
        }

    val progress: String
        get() = when (status) {
            "met" -> "По занятиям здесь выполнено"
            "gap" -> when {
                lacks != null -> "Не хватает: ${number(lacks)} из 20"
                (levelGap ?: 0) > 0 -> "Курс здесь $courseLevel, нужен $level"
                else -> "Есть пробелы"
            }
            "no_data" -> "Данных пока нет"
            else -> "Проверь сам"
        }

    /** Ссылка откроется в браузере со входами пользователя: только обычная страница по https. */
    val page: String?
        get() = sourceUrl.takeIf {
            val uri = runCatching { URI(it) }.getOrNull()
            uri != null && uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null
        }
}

@Serializable
data class RequirementSummary(
    val met: Int,
    val gap: Int,
    @SerialName("no_data") val noData: Int,
    val manual: Int,
    val unverified: Int,
)

@Serializable
data class UniversityTrack(
    val selected: String? = null,
    val catalog: List<UniversityTarget>,
    val requirements: List<Requirement>,
    val summary: RequirementSummary,
) {
    val target: UniversityTarget? get() = catalog.find { it.id == selected }
}

@Serializable
data class LanguageProfile(
    val language: String,
    val name: String,
    @SerialName("course_level") val courseLevel: String, // уровень материала, а не ученика
    @SerialName("required_level") val requiredLevel: String? = null,
    @SerialName("level_gap") val levelGap: Int? = null,
    @SerialName("goal_source") val goalSource: String, // catalog | default
    val started: Int,
    val total: Int,
    val dimensions: List<DimensionState>,
    val counts: Map<String, Int>,
    val gaps: List<Gap>,
) {
    /** Чем можно заняться сразу: остальное ждёт другой конструкции. */
    val open: List<Gap> get() = gaps.filter { it.missing == null }
}

@Serializable
data class Portrait(val school: SchoolTrack, val universities: UniversityTrack, val languages: List<LanguageProfile>)

/** "держится слабо: 2, ещё не проверялось: 5". Пусто - пробелов нет. */
fun gapSummary(counts: Map<String, Int>): String =
    GapKind.entries.mapNotNull { kind -> counts[kind.id]?.takeIf { it > 0 }?.let { "${kind.label}: $it" } }.joinToString()

class PortraitApi(endpoint: Endpoint, token: Token) {
    private val gateway = Gateway(endpoint, Department.STUDY, token)

    @Serializable
    private data class TargetRequest(val target: String?)

    /** Моделей не вызывает и квоту не тратит. */
    suspend fun portrait(): Portrait = ApiJson.decodeFromString(gateway.get("v1", "study", "portrait"))

    /** null - вуз не выбран. */
    suspend fun select(target: String?): Portrait {
        val body = ApiJson.encodeToString(TargetRequest(target))
        return ApiJson.decodeFromString(gateway.post(body, "v1", "study", "portrait", "target"))
    }
}
