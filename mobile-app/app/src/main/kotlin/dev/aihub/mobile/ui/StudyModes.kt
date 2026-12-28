package dev.aihub.mobile.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.aihub.core.ActiveTimer
import dev.aihub.core.Boss
import dev.aihub.core.Engine
import dev.aihub.core.Raid
import dev.aihub.core.StepPlan
import dev.aihub.core.Subject
import dev.aihub.core.Telemetry
import dev.aihub.core.TreeNode
import dev.aihub.core.Verification
import dev.aihub.core.countdown
import dev.aihub.core.label
import dev.aihub.core.number
import dev.aihub.core.percent
import dev.aihub.core.toMarkdown
import dev.aihub.mobile.StudyModel
import dev.aihub.mobile.hubApp
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** Пока приложение свёрнуто или открыта другая вкладка, время ответа не идёт. */
@Composable
fun CountActiveTime(timer: ActiveTimer) = LifecycleResumeEffect(timer) {
    timer.resume()
    onPauseOrDispose { timer.pause() }
}

// --- телеметрия ---

/** Почему шаг именно такой: формат, сложность и на какую ошибку он нацелен. */
fun describe(plan: StepPlan): String = buildString {
    append("Формат: ${label(plan.format)}, сложность ${plan.tier} из 5")
    plan.errorTag?.let { append(", прицел на ошибку: ${label(it)}") }
    if (plan.tired) append(". Ты устал, поэтому на ступень проще")
}

fun describe(engine: Engine): String = buildString {
    append("Сложность ${engine.tier} из 5, ответов ${engine.attempts}")
    if (engine.hints > 0) append(", с подсказкой ${engine.hints}")
    engine.latencyMs?.let { append(", обычно ${seconds(it)}") }
    if (engine.errorTags.isNotEmpty()) append(". Ошибки: ${engine.errorTags.keys.joinToString { label(it) }}")
}

fun seconds(millis: Long): String =
    if (millis < 60_000) "${(millis / 1000.0).roundToInt()} с" else "${(millis / 60_000.0).roundToInt()} мин"

private val FATIGUE = mapOf("ok" to "Сил хватает", "tired" to "Заметна усталость", "rest" to "Пора сделать перерыв")

/** Числа, по которым сервер выбирает шаг. scope - предмет или язык, для него показаны веса форматов. */
@Composable
fun UnderTheHood(telemetry: Telemetry?, scope: String?, name: (String) -> String) {
    if (telemetry == null) return
    val haptics = rememberHaptics()
    var open by remember { mutableStateOf(false) }
    Section("Под капотом") {
        Text("Дней подряд: ${telemetry.streakDays}, лучшая серия: ${telemetry.bestStreak}")
        Text(FATIGUE[telemetry.fatigue.level] ?: telemetry.fatigue.level)
        Action(if (open) "Скрыть числа" else "Показать числа") { haptics.select(); open = !open }
        if (!open) return@Section
        val fatigue = telemetry.fatigue
        Column {
            Muted("Усталость ${percent(fatigue.score)}: занятие ${fatigue.minutes} мин, качество упало на ${percent(fatigue.qualityDrop)}, темп ×${number(fatigue.latencyRatio)}")
            ScaleBar(fatigue.score.toFloat(), Modifier.semantics { contentDescription = "Усталость" })
        }
        val weights = telemetry.formatWeights[scope].orEmpty()
        if (weights.isNotEmpty()) Muted("Вес формата растёт, когда после него ответы лучше прежнего уровня.")
        for ((format, weight) in weights) Column {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                Text(label(format), Modifier.weight(1f).alignByBaseline())
                Muted(number(weight), Modifier.alignByBaseline())
            }
            ScaleBar((weight / MAX_WEIGHT).toFloat(), Modifier.semantics { contentDescription = "Вес формата ${label(format)}" })
        }
        val recent = telemetry.recent.filter { it.scope == scope }
        if (recent.isNotEmpty()) Text("Последние ответы")
        for (attempt in recent) Column {
            Text(if (attempt.item == "boss") "Контрольная" else name(attempt.item))
            Muted(
                listOfNotNull(
                    percent(attempt.quality), label(attempt.activity), attempt.format?.let(::label),
                    attempt.tier?.let { "сложность $it" }, attempt.latencyMs?.let(::seconds),
                    "с подсказкой".takeIf { attempt.hintUsed }, attempt.errorTag?.let { "ошибка: ${label(it)}" },
                    "[UNVERIFIED]".takeIf { !attempt.verified },
                ).joinToString(),
            )
        }
    }
}

private const val MAX_WEIGHT = 3.0 // WEIGHT_MAX в router/telemetry.py

/** Сервер советует отдохнуть. Решает всё равно ученик. */
@Composable
fun Rest(enabled: Boolean, onIgnore: () -> Unit) {
    Notice("Судя по ответам и времени, пора сделать перерыв на 20 минут: сейчас ты запомнишь меньше.")
    Action("Продолжить всё равно", enabled, onClick = onIgnore)
}

// --- рейд ---

@Composable
fun RaidProgress(raid: Raid, name: (String) -> String) {
    val haptics = rememberHaptics()
    LaunchedEffect(raid.done, raid.total) { if (raid.done > 0) haptics.confirm() }
    Column {
        Text(if (raid.done == raid.total) "Рейд пройден" else "Рейд: закрыто ${raid.done} из ${raid.total}")
        ScaleBar(raid.done.toFloat() / raid.total, Modifier.semantics { contentDescription = "Ход рейда" })
        for (target in raid.targets) {
            val why = if (target.reason == "recheck") "перепроверка" else "слабое место"
            Muted("${name(target.concept)}: ${if (target.done) "закрыто" else why}")
        }
    }
}

// --- карта ---

private val STATES = mapOf(
    "closed" to "освоена", "recheck" to "перепроверка", "started" to "начата", "open" to "доступна", "locked" to "пока закрыта",
)

@Composable
fun TreeView(model: StudyModel, subject: Subject, onStudy: (String) -> Unit) {
    LaunchedEffect(subject.id) { if (model.tree?.subject != subject.id) model.openTree(subject.id) }
    val tree = model.tree?.takeIf { it.subject == subject.id }
    if (tree == null) {
        Action("Загрузить карту", enabled = model.busy == null) { model.openTree(subject.id) }
        return
    }
    val names = subject.concepts.associate { it.id to it.name }
    for ((layer, nodes) in tree.nodes.groupBy { it.layer }) {
        Section(if (layer == 0) "Начало" else "Уровень $layer") { nodes.forEach { TreeRow(it, names, model.busy == null, onStudy) } }
    }
    if (tree.fog > 0) Section { Muted("В тумане ещё тем: ${tree.fog}. Они откроются, когда закроешь ближайшие.") }
}

@Composable
private fun TreeRow(node: TreeNode, names: Map<String, String>, enabled: Boolean, onStudy: (String) -> Unit) =
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        NodeMark(node.state)
        Column(Modifier.weight(1f)) {
            Text(node.name)
            val state = STATES[node.state] ?: node.state
            Muted(if (node.state == "started" || node.state == "recheck") "$state, ${percent(node.mastery)}" else state)
            if (node.missing.isNotEmpty()) Muted("Сначала: ${node.missing.joinToString { names[it] ?: it }}")
            if (node.state != "locked") {
                Action("Заниматься", enabled) { onStudy(node.id) }
            }
        }
    }

/** Закрашен - закрыта, половина - начата, кольцо - доступна, пунктир - в тумане. Смысл есть и в тексте рядом. */
@Composable
private fun NodeMark(state: String) {
    val scheme = MaterialTheme.colorScheme
    val warn = Signals.warn
    Canvas(Modifier.size(20.dp)) {
        val line = 2.dp.toPx()
        val radius = size.minDimension / 2 - line
        when (state) {
            "closed" -> drawCircle(scheme.primary, radius)
            "locked" -> drawCircle(scheme.outline, radius, style = Stroke(line, pathEffect = PathEffect.dashPathEffect(floatArrayOf(line * 1.5f, line * 1.5f))))
            else -> {
                val color = if (state == "recheck") warn else scheme.primary
                drawCircle(color, radius, style = Stroke(line))
                if (state != "open") drawArc(color, 90f, 180f, true, Offset(center.x - radius, center.y - radius), Size(radius * 2, radius * 2))
            }
        }
    }
}

// --- контрольная ---

/** Когда напомнить об остатке времени. */
private val ALERTS = listOf(300L, 60L, 0L)

@Composable
fun BossFight(model: StudyModel, subject: Subject) {
    val boss = model.boss?.takeIf { it.subject == subject.id }
    if (boss == null || boss.status == "disputed" || boss.status == "locked" || boss.status == "rest") {
        Text("Контрольная на время по двум-трём пройденным темам. Подсказок нет, для победы нужно 12 из 20, и ни одна тема не ниже половины.")
        when (boss?.status) {
            "locked" -> Notice("Нужно хотя бы ${boss.needed} темы с проверенным ответом, пока есть ${boss.ready}.")
            "disputed" -> Notice("Gemini нашёл ошибки в задании, поэтому оно отклонено. Запроси новое.")
            "rest" -> {
                Notice("Сейчас заметна усталость, и результат покажет её, а не знания.")
                Action("Начать всё равно", enabled = model.busy == null) { model.startBoss(subject.id, ignoreFatigue = true) }
            }
        }
        model.bossTopics?.takeIf { it.first == subject.id }?.let { (_, topics) ->
            Muted("Сначала темы школьной контрольной: ${topics.joinToString { id -> subject.concepts.find { it.id == id }?.name ?: id }}. Берутся те, где уже есть проверенный ответ.")
        }
        SlideToConfirm("Сдвинь, чтобы начать", enabled = model.busy == null) { model.startBoss(subject.id) }
        Muted("Если контрольная уже идёт, откроется она же: время на сервере не останавливается.")
        return
    }
    Exam(model, boss)
}

@Composable
private fun Exam(model: StudyModel, boss: Boss) {
    val result = model.bossResult
    if (result?.status != "graded") Countdown(model.bossEndsAt)
    Verdict(Verification.of(boss.verification))
    Muted(boss.concepts.joinToString { it.name })
    MarkdownText(boss.question.orEmpty())
    if (result != null) {
        val haptics = rememberHaptics()
        LaunchedEffect(result) { if (result.defeated) haptics.confirm() }
        Section(if (result.defeated) "Победа" else "Результат") {
            Verdict(Verification.of(result.verification))
            MarkdownText(result.toMarkdown(boss.names).substringAfter('\n'))
            if (result.recheck.isNotEmpty()) Notice("На перепроверку ушли темы: ${result.recheck.joinToString { boss.names[it] ?: it }}. Их закроет рейд.")
        }
    }
    if (result?.status == "graded") {
        Action("Убрать", onClick = model::closeBoss)
    } else {
        Input(model.bossAnswer, "Твоя работа", lines = 8) { model.bossAnswer = it }
        SlideToConfirm("Сдвинь, чтобы сдать", enabled = model.busy == null && model.bossAnswer.isNotBlank(), onConfirm = model::sendBoss)
    }
}

@Composable
private fun Countdown(endsAt: Long) {
    val app = hubApp()
    val haptics = rememberHaptics()
    var left by remember(endsAt) { mutableLongStateOf((endsAt - app.elapsed()) / 1000) }
    LaunchedEffect(endsAt) {
        while (left > 0) {
            delay(1000)
            val now = (endsAt - app.elapsed()) / 1000
            if (ALERTS.any { it in now..<left }) haptics.threshold()
            left = now
        }
    }
    Column {
        // Для TalkBack - минуты: меняющиеся каждую секунду цифры не дали бы дочитать задание.
        val spoken = if (left > 0) "Осталось минут: ${left / 60}" else "Время вышло"
        Text(if (left > 0) "Осталось ${countdown(left)}" else "Время вышло", Modifier.semantics { contentDescription = spoken }, style = MaterialTheme.typography.titleMedium)
        if (left <= 0) Muted("Работу можно сдать, но победой она уже не станет.")
    }
}
