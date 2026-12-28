package dev.aihub.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Готовность к контрольным и le cours. Баллы и план считает сервер (router/study_readiness.py).

/** Типы ошибок, за которые в школе снимают баллы. */
val SCHOOL_ERRORS = listOf("hypothese", "methode", "definition", "logique", "calcul", "lecture", "redaction")

@Serializable
data class MethodRef(val id: String, val name: String)

@Serializable
data class MethodReadiness(
    val id: String,
    val name: String,
    val taught: Boolean,
    val points: Double? = null, // null - ещё не тренировали
    val verified: Boolean,
)

@Serializable
data class TopicReadiness(
    val concept: String,
    val name: String,
    val points: Double,
    val ready: Boolean,
    val reason: String? = null, // почему ещё не готова
    val weakest: String? = null,
    val methods: List<MethodReadiness> = emptyList(),
    val lessons: Int = 0,
    @SerialName("last_lesson") val lastLesson: String? = null,
)

@Serializable
data class Phase(
    val phase: String, // gaps | flaw_hunt | boss
    val from: String,
    val to: String,
    val status: String, // today | next | done
    val concepts: List<String>, // что осталось, важное первым
)

@Serializable
data class UpcomingTest(
    val id: String,
    val subject: String,
    val name: String,
    val title: String,
    val kind: String, // ds | interro
    val due: String,
    @SerialName("days_left") val daysLeft: Int,
    val since: String? = null,
    val scope: String, // announced | cours | unknown | no_graph
    val points: Double? = null, // null - темы неизвестны, оценивать нечего
    val ready: Boolean,
    val weakest: String? = null,
    val dimensions: Map<String, Double?> = emptyMap(),
    val topics: List<TopicReadiness>,
    val plan: List<Phase>,
)

@Serializable
data class SubjectReadiness(
    val subject: String,
    val name: String,
    val basis: String, // cours | practice: уроков нет, учтены только занятия
    val lessons: Int,
    val unmapped: Int,
    val points: Double? = null,
    val ready: Boolean,
    val weakest: String? = null,
    val dimensions: Map<String, Double?> = emptyMap(),
    val mastered: Int,
    val topics: List<TopicReadiness>,
)

@Serializable
data class SchoolGrade(
    val id: String,
    val subject: String,
    val title: String,
    val date: String,
    val grade: Double,
    @SerialName("out_of") val outOf: Double,
    val points: Double,
    val concepts: List<String>,
    val losses: Map<String, Double>,
    val basis: String, // teacher | feedback | history | none
)

/** status: ok | partial | not_configured. partial - пройденного может быть больше. */
@Serializable
data class CoursStatus(val status: String)

@Serializable
data class Readiness(
    val target: Double,
    val tests: List<UpcomingTest>,
    val subjects: List<SubjectReadiness>,
    val grades: List<SchoolGrade>,
    val school: String,
    val cours: CoursStatus,
)

@Serializable
data class LessonEntry(
    val id: String,
    val date: String,
    val label: String,
    val title: String,
    val text: String = "",
    val subject: String? = null,
    val reason: String? = null,
    val candidates: List<String> = emptyList(),
    val count: Int = 1,
)

@Serializable
data class Cours(val status: String, val total: Int, val review: List<LessonEntry>)

/** Ровно одно: предмет, темы или "не нужно". */
@Serializable
data class LessonDecision(
    val id: String,
    val subject: String? = null,
    val concepts: List<String>? = null,
    val ignore: Boolean? = null,
)

/** Новая оценка (subject, title, grade, outOf) или причина потерь у известной (id). */
@Serializable
data class GradeReport(
    val id: String? = null,
    val subject: String? = null,
    val title: String = "",
    val grade: Double? = null,
    @SerialName("out_of") val outOf: Double? = null,
    val concepts: List<String> = emptyList(),
    val losses: Map<String, Double> = emptyMap(),
    val feedback: String? = null,
)

private val PHASES = mapOf("gaps" to "Закрыть пробелы", "flaw_hunt" to "Искать ошибки", "boss" to "Пробная контрольная")
private val REASONS = mapOf(
    "not_started" to "ещё не начата",
    "recheck" to "нужна перепроверка",
    "school_grade" to "в школе сняли баллы, нужно два сильных ответа",
    "weak" to "ниже цели",
    "unproven" to "мало проверенных ответов",
    "methods" to "есть метод с урока без проверенного ответа",
)

fun phaseName(phase: String): String = PHASES[phase] ?: phase

fun TopicReadiness.explanation(): String? = reason?.let { REASONS[it] ?: it }

/** "2026-12-30" -> "30.12". Незнакомый вид показывается как есть. */
fun shortDate(iso: String): String =
    Regex("""\d{4}-(\d\d)-(\d\d)""").matchEntire(iso)?.destructured?.let { (month, day) -> "$day.$month" } ?: iso

fun daysLeft(days: Int): String = when (days) {
    0 -> "сегодня"
    1 -> "завтра"
    else -> "через $days дн"
}

/** "12,5" и "12.5". null - не число. */
fun parsePoints(text: String): Double? =
    text.trim().replace(',', '.').takeIf { Regex("""\d{1,3}(\.\d{1,2})?""").matches(it) }?.toDouble()
