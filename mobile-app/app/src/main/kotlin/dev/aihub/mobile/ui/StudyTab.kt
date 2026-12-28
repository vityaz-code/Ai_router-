package dev.aihub.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.aihub.core.Concept
import dev.aihub.core.NOT_IN_PROGRAM
import dev.aihub.core.QuarantineEntry
import dev.aihub.core.SourceStatus
import dev.aihub.core.Step
import dev.aihub.core.Subject
import dev.aihub.core.SyncEvent
import dev.aihub.core.Verification
import dev.aihub.core.duration
import dev.aihub.core.percent
import dev.aihub.core.toMarkdown
import dev.aihub.mobile.StudyModel
import dev.aihub.mobile.hubApp

private val VIEWS = listOf("learn" to "Занятие", "school" to "Школа", "history" to "История")

@Composable
fun StudyTab(model: StudyModel) {
    LaunchedEffect(Unit) { if (model.subjects == null) model.refresh() }
    var view by remember { mutableStateOf("learn") }
    model.diary?.let { diary ->
        DiaryPage(diary, model, { model.diary = null })
        return
    }
    Page("Study", model.level.takeIf { it.isNotEmpty() }?.let { "Программа Франции, $it" }) {
        val waiting = model.quarantine.size
        Choice(VIEWS.map { (id, name) -> id to if (id == "school" && waiting > 0) "$name · $waiting" else name }, view) { view = it }
        Status(model)
        when (view) {
            "learn" -> Learn(model)
            "school" -> School(model)
            else -> {
                if (model.history.isEmpty()) Muted("Здесь появятся упражнения и оценки, полученные на этом телефоне.")
                History(model.history, "study-history.md", model::export)
            }
        }
    }
}

// --- занятие ---

@Composable
private fun Learn(model: StudyModel) {
    model.step?.let { CurrentStep(model, it) }
    Section("Предмет") {
        Choice(model.subjects.orEmpty().map { it.id to it.name }, model.subjectId) { model.subjectId = it }
        Action("Обновить", enabled = model.busy == null, onClick = model::refresh)
    }
    val subject = model.subject ?: return
    if (subject.concepts.isEmpty()) {
        Notice("Для этого предмета на сервере ещё нет графа понятий, поэтому занятия недоступны.")
        return
    }
    Primary("Следующий шаг", model.busy == null) { model.nextStep(subject.id, null) }
    Section("Темы") { subject.concepts.forEach { ConceptRow(model, subject, it) } }
}

@Composable
private fun ConceptRow(model: StudyModel, subject: Subject, concept: Concept) = Column {
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
        Text(concept.name, Modifier.weight(1f).alignByBaseline())
        Muted(if (concept.closed) "закрыта" else percent(concept.mastery), Modifier.alignByBaseline())
    }
    ScaleBar(concept.mastery.toFloat())
    concept.recheck?.let { Muted("Перепроверка: ${it.reason}") }
    if (concept.outsideProgram) Muted("Gemini не нашёл тему в программе")
    Actions {
        Action("Заниматься", enabled = model.busy == null) { model.nextStep(subject.id, concept.id) }
        Action("Дневник", enabled = model.busy == null) { model.openDiary(subject.id, concept.id, concept.name) }
    }
}

@Composable
private fun CurrentStep(model: StudyModel, step: Step) = Section(step.name ?: "Шаг") {
    when (step.status) {
        "completed" -> Text("Все темы предмета закрыты.")
        "blocked" -> {
            Text("Сначала нужны темы из других предметов:")
            step.requires.forEach { Text("• $it") }
        }
        "not_in_program" -> {
            if (step.requestedConcept != null && step.requestedConcept != step.concept) {
                Muted("Проверена тема, которая нужна для «${step.requestedConcept}».")
            }
            Notice(NOT_IN_PROGRAM, MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
            Muted("Если это ошибка, сверь тему с Bulletin officiel и запроси её ещё раз.")
        }
        else -> {
            Verdict(Verification.of(step.verification))
            if (step.requestedConcept != null && step.requestedConcept != step.concept) {
                Notice("До темы «${step.requestedConcept}» не закрыта эта: начинаем с неё.")
            }
            Muted("Режим: ${step.mode}, внимание на: ${step.dimension}")
            if (step.status == "disputed") Notice("Gemini нашёл ошибки в упражнении, поэтому оно отклонено. Запроси новый шаг.")
            MarkdownText(step.toMarkdown().substringAfter('\n'))
        }
    }
    val graded = model.graded
    if (step.stepId != null && graded?.status != "graded") {
        Input(model.answer, "Твой ответ", lines = 4) { model.answer = it }
        Primary("Отправить ответ", model.busy == null, onClick = model::sendAnswer)
    }
    if (graded != null) {
        Verdict(Verification.of(graded.verification))
        MarkdownText(graded.toMarkdown().substringAfter('\n'))
        Text("Мастерство: ${percent(graded.mastery)}${if (graded.closed) ", тема закрыта" else ""}")
    }
    Action("Убрать", onClick = model::closeStep)
}

// --- школа ---

private val SOURCES = mapOf("pronote" to "PRONOTE", "classroom" to "Classroom", "mail" to "Почта")
private val STATUSES = mapOf(
    "ok" to "отвечает",
    "partial" to "прочитано не всё",
    "auth_error" to "вход отклонён или токен протух",
    "unavailable" to "не отвечает",
    "invalid_response" to "неожиданный ответ",
    "never_synced" to "опроса ещё не было",
    "not_configured" to "нет подключения",
)
private val EVENTS = mapOf(
    "new_homework" to "Новое задание",
    "new_test" to "Контрольная",
    "deadline_changed" to "Срок изменился",
    "low_grade" to "Низкая оценка",
    "quarantined" to "Нужно решение",
)
private val REASONS = mapOf(
    "unknown_subject" to "Предмет не распознан",
    "ambiguous_subject" to "Подходит несколько предметов",
    "subject_not_followed" to "Этого предмета нет у ученика",
    "ambiguous_duplicate" to "Похоже на несколько заданий",
    "no_due_date" to "Нет ясного срока",
    "concept_unknown" to "Непонятно, к какой теме относится оценка",
)

@Composable
private fun School(model: StudyModel) {
    Section("Источники") {
        val loaded = model.sync
        if (loaded == null) Muted("Состояние ещё не загружено")
        else for ((name, source) in loaded.report.sources) {
            SourceRow(SOURCES[name] ?: name, source, hubApp().now() - loaded.at)
        }
        model.lastRun?.let { run ->
            if (run.noNewTasks == true) Notice("Новых заданий нет: все источники прочитаны полностью.")
            if (run.noNewTasks == null) Notice("Есть ли новое, неизвестно: ответили не все источники или прочитано не всё.")
            run.events.forEach { EventRow(it) }
        }
        Primary("Опросить школу", model.busy == null) { model.runSync(false) }
        if (loaded?.report?.sources?.values?.any { it.status == "auth_error" } == true) {
            Muted("После отказа во входе сервер ждёт час, чтобы школа не заблокировала аккаунт.")
            Action("Я обновил данные входа, повторить сейчас", enabled = model.busy == null) { model.runSync(true) }
        }
    }
    if (model.quarantine.isNotEmpty()) Section("Карантин") { model.quarantine.forEach { Quarantined(model, it) } }
    val items = model.sync?.report?.items.orEmpty().filter { it.kind == "homework" || it.kind == "test" }
    if (items.isNotEmpty()) Section("Задания") {
        for (item in items) Column {
            Text("${if (item.kind == "test") "Контрольная: " else ""}${item.title}")
            Muted("${subjectName(model, item.subject)}, срок: ${item.due ?: "не указан"}, ${item.sources.joinToString { SOURCES[it] ?: it }}")
            if (item.dueConflict.isNotEmpty()) {
                Muted("Другой срок: " + item.dueConflict.entries.joinToString { "${SOURCES[it.key] ?: it.key} ${it.value}" })
            }
            if (item.text.isNotBlank() && item.text != item.title) Text(item.text)
        }
    }
}

private fun subjectName(model: StudyModel, id: String?) = model.subjects?.find { it.id == id }?.name ?: id.orEmpty()

@Composable
private fun SourceRow(name: String, source: SourceStatus, sinceLoaded: Long) = Row(
    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
) {
    if (source.status != "not_configured") Mark(!source.stale && source.status != "partial")
    Column {
        Text("$name: ${STATUSES[source.status] ?: source.status}")
        source.ageSeconds?.let {
            val age = duration(it * 1000 + sinceLoaded)
            Muted(if (source.stale) "Данные устарели: последний успех $age назад" else "Обновлено $age назад, записей: ${source.records}")
        }
        source.warnings.forEach { Muted(it) }
    }
}

@Composable
private fun EventRow(event: SyncEvent) {
    val details = listOfNotNull(event.grade, event.previousDue?.let { "было $it" }, event.due?.let { "срок $it" })
    Text("${EVENTS[event.type] ?: event.type}: ${event.title}${if (details.isEmpty()) "" else details.joinToString(prefix = " (", postfix = ")")}")
}

@Composable
private fun Quarantined(model: StudyModel, entry: QuarantineEntry) = Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    var value by remember(entry.id) { mutableStateOf<String?>(null) }
    var remember by remember(entry.id) { mutableStateOf(false) }
    Text(entry.record.title.ifEmpty { entry.record.label })
    Muted("${REASONS[entry.reason] ?: entry.reason}. ${SOURCES[entry.record.source] ?: entry.record.source}: ${entry.record.label}")
    val action = entry.actions.firstOrNull { it in setOf("assign", "merge", "concept", "due") }
    when (action) {
        "due" -> Input(value.orEmpty(), "Срок: ГГГГ-ММ-ДД") { value = it }
        "assign" -> {
            // Подсказки сервера, а если их нет - все предметы.
            val ids = entry.options.map { it.id }.ifEmpty { model.subjects.orEmpty().map { it.id } }
            Choice(ids.map { it to subjectName(model, it) }, value) { value = it }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(remember, { remember = it })
                Muted("Запомнить для названия «${entry.record.label}»")
            }
        }
        null -> Unit
        else -> Choice(entry.options.map { it.id to it.label }, value) { value = it }
    }
    Actions {
        val free = model.busy == null
        if (action != null) {
            Action(if (action == "merge") "Объединить" else "Назначить", enabled = free && !value.isNullOrBlank()) { model.resolve(entry, action, value?.trim(), remember) }
        }
        if ("separate" in entry.actions) Action("Отдельное", enabled = free) { model.resolve(entry, "separate", null, false) }
        Action("Убрать", enabled = free) { model.resolve(entry, "discard", null, false) }
    }
}
