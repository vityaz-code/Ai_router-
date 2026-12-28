package dev.aihub.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Движок занятий: телеметрия, карта, рейд и контрольная. Все решения принимает сервер
// (router/telemetry.py, router/study_modes.py), здесь только их вид.

/** Состояние одной темы или конструкции. */
@Serializable
data class Engine(
    val tier: Int,
    val attempts: Int,
    val hints: Int,
    @SerialName("latency_ms") val latencyMs: Long? = null,
    @SerialName("error_tags") val errorTags: Map<String, Double> = emptyMap(), // частые первыми
)

/** Что решено до обращения к модели. */
@Serializable
data class StepPlan(
    val format: String,
    val tier: Int,
    @SerialName("error_tag") val errorTag: String? = null,
    val tired: Boolean = false,
)

@Serializable
data class Hint(val hint: String, val verification: String)

@Serializable
data class Fatigue(
    val level: String, // ok | tired | rest
    val score: Double,
    val minutes: Int,
    @SerialName("quality_drop") val qualityDrop: Double,
    @SerialName("latency_ratio") val latencyRatio: Double,
    @SerialName("break_until") val breakUntil: String? = null,
)

@Serializable
data class Attempt(
    val scope: String,
    val item: String,
    val activity: String,
    val format: String? = null,
    val tier: Int? = null,
    val quality: Double,
    val verified: Boolean,
    @SerialName("hint_used") val hintUsed: Boolean,
    @SerialName("latency_ms") val latencyMs: Long? = null,
    @SerialName("error_tag") val errorTag: String? = null,
)

@Serializable
data class Telemetry(
    @SerialName("streak_days") val streakDays: Int,
    @SerialName("best_streak") val bestStreak: Int,
    val fatigue: Fatigue,
    @SerialName("format_weights") val formatWeights: Map<String, Map<String, Double>>, // предмет или язык -> формат -> вес
    val recent: List<Attempt>,
)

@Serializable
data class RaidTarget(val concept: String, val reason: String, val done: Boolean)

@Serializable
data class Raid(val targets: List<RaidTarget>, val done: Int, val total: Int)

@Serializable
data class Flaw(val planted: String, val found: Boolean)

@Serializable
data class TreeNode(
    val id: String,
    val name: String,
    val state: String, // closed | recheck | started | open | locked
    val layer: Int,
    val missing: List<String>,
    val mastery: Double,
    val tier: Int,
)

/** fog - сколько тем ещё не видно. */
@Serializable
data class SkillTree(val subject: String, val nodes: List<TreeNode>, val fog: Int)

@Serializable
data class BossConcept(val id: String, val name: String)

@Serializable
data class Boss(
    val status: String, // boss | locked | rest | disputed
    val subject: String,
    @SerialName("boss_id") val bossId: String? = null,
    val concepts: List<BossConcept> = emptyList(),
    val question: String? = null,
    val points: Int = 20,
    @SerialName("pass_points") val passPoints: Int = 12,
    @SerialName("seconds_left") val secondsLeft: Long = 0,
    val needed: Int = 0, // только у locked
    val ready: Int = 0,
    val notes: String? = null,
    val verification: String? = null,
) {
    val names: Map<String, String> get() = concepts.associate { it.id to it.name }
}

@Serializable
data class BossResult(
    val status: String, // graded | disputed
    val subject: String,
    val scores: Map<String, Double>? = null,
    val points: Double? = null,
    val feedback: String? = null,
    @SerialName("on_time") val onTime: Boolean,
    val defeated: Boolean,
    val recheck: List<String> = emptyList(),
    @SerialName("answer_check") val answerCheck: FactCheck,
    val verification: String,
)

/**
 * Сколько ученик действительно думал: пока приложение свёрнуто, время не идёт.
 * null, если начало не застали (например, шаг открыт после перезапуска): выдумывать число нельзя.
 */
class ActiveTimer(private val clock: () -> Long) {
    private var spent = 0L
    private var since: Long? = null
    private var running = false

    val elapsed: Long? get() = if (running) spent + (since?.let { clock() - it } ?: 0) else null

    fun start() {
        spent = 0
        since = clock()
        running = true
    }

    fun pause() {
        since?.let { spent += clock() - it }
        since = null
    }

    fun resume() {
        if (running && since == null) since = clock()
    }

    fun stop() {
        running = false
        since = null
    }
}
