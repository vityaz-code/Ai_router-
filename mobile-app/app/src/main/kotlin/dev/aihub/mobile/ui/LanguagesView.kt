package dev.aihub.mobile.ui

import android.speech.tts.TextToSpeech
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.aihub.core.GAPS
import dev.aihub.core.GapKind
import dev.aihub.core.Language
import dev.aihub.core.LanguageItem
import dev.aihub.core.LanguageStep
import dev.aihub.core.Verification
import dev.aihub.core.label
import dev.aihub.core.percent
import dev.aihub.core.toMarkdown
import dev.aihub.mobile.LanguageModel
import dev.aihub.mobile.PortraitModel
import java.util.Locale

private val VIEWS = listOf("learn" to "Занятие", "profile" to "Профиль", "items" to "Конструкции", "skills" to "Навыки", "history" to "История")
private val KINDS = mapOf("new" to "Новое", "due" to "Повторение по сроку", "error" to "Возвращаем твою ошибку")

@Composable
fun LanguagesView(
    model: LanguageModel, portrait: PortraitModel, view: String, onView: (String) -> Unit, onFeed: (language: String, skill: String?) -> Unit,
) {
    LaunchedEffect(Unit) { if (model.overview == null) model.refresh() }
    CountActiveTime(model.timer)
    Choice(model.overview?.languages.orEmpty().map { it.id to it.name }, model.languageId, model::choose)
    Choice(VIEWS, view, onView)
    Status(model)
    val language = model.language
    when (view) {
        "learn" -> {
            model.step?.let { CurrentStep(model, it, onFeed) }
            if (language == null) Action("Обновить", enabled = model.busy == null, onClick = model::refresh) else Learn(model, language, onFeed)
        }
        "items" -> language?.items?.let { items ->
            Section("Конструкции") { items.forEach { ItemRow(model, it, items) } }
        }
        "skills" -> model.overview?.languages?.let { all -> SkillsView(all, onFeed) }
        "profile" -> LanguageProfileView(portrait, model.languageId, model.busy == null, { onFeed(it, GAPS) }) { item ->
            model.nextStep(item)
            onView("learn")
        }
        else -> {
            if (model.history.isEmpty()) Muted("Здесь появятся задания и ответы по языкам. В историю школы они не попадают.")
            History(model.history, "languages-history.md", model::export)
        }
    }
}

@Composable
private fun Learn(model: LanguageModel, language: Language, onFeed: (String, String?) -> Unit) {
    Section("${language.name}, ${language.level}") {
        Text("К повторению: ${language.due}, своих ошибок: ${language.errorsDue}, нового на сегодня: ${language.newLeft}")
        Choice(listOf<Pair<String?, String>>(null to "по телеметрии") + language.formats.keys.map { it to label(it) }, model.format) { model.format = it }
        Muted(model.format?.let { language.formats[it] } ?: "Формат выберет сервер: по весам и по тому, что было недавно.")
        Primary("Дальше", model.busy == null) { model.nextStep() }
        Secondary("Лента объяснений") { onFeed(language.id, null) }
    }
    UnderTheHood(model.overview?.telemetry, language.id) { id -> language.items.find { it.id == id }?.title ?: id }
    model.overview?.quota?.let { Muted("Токены языков сегодня: ${percent(it.used.toDouble() / it.limit)} от их лимита.") }
}

@Composable
private fun CurrentStep(model: LanguageModel, step: LanguageStep, onFeed: (String, String?) -> Unit) = Section(step.title ?: "Шаг") {
    when (step.status) {
        "rest" -> Rest(model.busy == null) { model.nextStep(ignoreFatigue = true) }
        "done_today" -> {
            Text("На сегодня всё.")
            step.nextDue?.let { Muted("Следующее повторение: $it. Любую конструкцию можно взять самому.") }
        }
        "disputed" -> {
            Verdict(Verification.DISPUTED)
            Notice("Gemini нашёл ошибки в задании, поэтому оно отклонено. Запроси новое.")
            step.answerCheck?.notes?.let { MarkdownText(it) }
        }
        else -> Task(model, step)
    }
    model.graded?.let { graded ->
        Verdict(Verification.of(graded.verification))
        MarkdownText(graded.toMarkdown().substringAfter('\n'))
        Text("Освоено: ${percent(graded.mastery)}")
        graded.skillEvent?.takeIf { it.reel != null }?.let { event ->
            Action("Вернуться в ленту") { onFeed(event.skill.language, event.skill.item) }
        }
        graded.srs?.let { Muted("Следующее повторение: ${it.due}") }
        Muted(describe(graded.engine))
    }
    Action("Убрать", onClick = model::closeStep)
}

@Composable
private fun Task(model: LanguageModel, step: LanguageStep) {
    Verdict(Verification.of(step.verification))
    KINDS[step.kind]?.let { Muted(it) }
    step.decision?.let { Muted(describe(it)) }
    step.explanation?.takeIf { it.isNotBlank() }?.let { MarkdownText(it) }
    MarkdownText("### Задание\n${step.question.orEmpty()}")
    step.constraint?.let { Notice("Условие: $it") }
    step.speak?.let { Speak(it, step.locale.orEmpty()) }
    if (model.graded?.status == "graded") return
    if (step.tokens.isNotEmpty()) Tokens(step.tokens, model.answer) { model.answer = it }
    model.hint?.let { Notice(it) }
    if (step.hintAvailable && model.hint == null) {
        Action("Подсказка: ответ с ней весит меньше", enabled = model.busy == null, onClick = model::showHint)
    }
    Input(model.answer, "Твой ответ", lines = 3) { model.answer = it }
    Primary("Отправить ответ", model.busy == null, onClick = model::sendAnswer)
}

/** Слова в случайном порядке. Нажатие добавляет слово в конец ответа, поле можно править и руками. */
@Composable
private fun Tokens(tokens: List<String>, answer: String, onChange: (String) -> Unit) {
    val haptics = rememberHaptics()
    Actions {
        for (token in tokens) Action(token) {
            haptics.select()
            onChange(if (answer.isBlank()) token else "${answer.trimEnd()} $token")
        }
    }
    if (answer.isNotBlank()) Action("Убрать последнее слово") {
        haptics.select()
        onChange(answer.trimEnd().substringBeforeLast(' ', ""))
    }
}

/** Фраза для повторения вслух. Голос - системный, запись с микрофона не ведётся. */
@Composable
private fun Speak(text: String, locale: String) {
    val context = LocalContext.current.applicationContext
    var engine by remember { mutableStateOf<TextToSpeech?>(null) }
    var failed by remember { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose { engine?.shutdown() } }

    fun say(tts: TextToSpeech) {
        val known = tts.setLanguage(Locale.forLanguageTag(locale)) >= TextToSpeech.LANG_AVAILABLE
        failed = !known || tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "shadowing") != TextToSpeech.SUCCESS
    }
    Notice(text)
    Action("Прослушать") {
        val ready = engine
        if (ready != null) say(ready) else {
            var created: TextToSpeech? = null
            created = TextToSpeech(context) { status ->
                if (status == TextToSpeech.SUCCESS) created?.let(::say) else failed = true
            }
            engine = created
        }
    }
    if (failed) Muted("На телефоне нет голоса для этого языка. Его можно добавить в настройках синтеза речи.")
}

/** «Не проверялось» у каждой новой конструкции ничего не сообщает. */
private fun gapOf(item: LanguageItem): String? =
    GapKind.of(item.gap)?.takeIf { it != GapKind.UNSEEN || item.engine.attempts > 0 }?.let { kind ->
        listOfNotNull(item.gapDimension?.let(::label), kind.label).joinToString(": ")
    }

@Composable
private fun ItemRow(model: LanguageModel, item: LanguageItem, items: List<LanguageItem>) = Column {
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
        Text(item.title, Modifier.weight(1f).alignByBaseline())
        Muted(if (item.closed) "освоено" else percent(item.mastery), Modifier.alignByBaseline())
    }
    ScaleBar(item.mastery.toFloat())
    Muted(item.about)
    gapOf(item)?.let { Muted("Пробел: $it") }
    item.missing?.let { id -> Muted("Сначала: ${items.find { it.id == id }?.title ?: id}") }
    item.srs?.let { Muted("Повторить: ${it.due}, срывов: ${it.lapses}") }
    if (item.engine.attempts > 0) Muted(describe(item.engine))
    Actions {
        if (item.missing == null) Action("Заниматься", enabled = model.busy == null) { model.nextStep(item.id) }
        if (item.engine.attempts > 0) Action("Дневник", enabled = model.busy == null) { model.openDiary(item.id, item.title) }
    }
}
