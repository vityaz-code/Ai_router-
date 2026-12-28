package dev.aihub.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.aihub.core.FLAW_HUNT
import dev.aihub.core.GradeReport
import dev.aihub.core.LessonDecision
import dev.aihub.core.LessonEntry
import dev.aihub.core.Phase
import dev.aihub.core.SCHOOL_ERRORS
import dev.aihub.core.STANDARD
import dev.aihub.core.SchoolGrade
import dev.aihub.core.SubjectReadiness
import dev.aihub.core.TopicReadiness
import dev.aihub.core.UpcomingTest
import dev.aihub.core.daysLeft
import dev.aihub.core.explanation
import dev.aihub.core.label
import dev.aihub.core.number
import dev.aihub.core.parsePoints
import dev.aihub.core.phaseName
import dev.aihub.core.shortDate
import dev.aihub.mobile.StudyModel

private const val SCALE = 20
private val BASIS = mapOf(
    "teacher" to "причины указаны тобой",
    "feedback" to "причины найдены в словах учителя",
    "history" to "причина неизвестна, взяты твои частые ошибки в этой теме",
)

/** onOpen переходит к занятию (false) или к пробной контрольной (true). */
@Composable
fun ReadinessView(model: StudyModel, onOpen: (exam: Boolean) -> Unit) {
    val ready = model.readiness
    if (ready == null) {
        Muted(if (model.subjects == null) "Готовность ещё не загружена" else "Этот сервер готовность ещё не считает. Обнови его.")
        return
    }
    if (ready.school == "partial" || ready.cours.status == "partial") {
        Notice("Школа прочитана не полностью: контрольных и пройденных тем может быть больше.")
    }
    if (ready.tests.isEmpty()) Section("Контрольные") { Muted("Предстоящих контрольных в прочитанных данных нет.") }
    ready.tests.forEach { UpcomingTestView(model, it, ready.target, onOpen) }
    Covered(ready.subjects, ready.target, ready.cours.status)
    val review = model.cours?.review.orEmpty()
    if (review.isNotEmpty()) Section("Уроки без темы: ${review.size}") {
        Muted("Без темы урок не попадает в готовность.")
        review.forEach { Review(model, it) }
    }
    Grades(model, ready.grades, ready.target)
}

/** Балл, цель и слабое место одной строкой: TalkBack читает её целиком. */
@Composable
private fun Points(points: Double?, target: Double, weakest: String?, name: String) {
    if (points == null) return
    val spoken = "Готовность, $name: ${number(points)} из $SCALE, цель ${number(target)}"
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = spoken }, Arrangement.SpaceBetween) {
            Text("${number(points)} / $SCALE", Modifier.alignByBaseline(), style = MaterialTheme.typography.titleMedium)
            Muted("цель ${number(target)}", Modifier.alignByBaseline())
        }
        ScaleBar((points / SCALE).toFloat(), goal = (target / SCALE).toFloat())
        weakest?.let { Text("Слабее всего: ${label(it)}") }
    }
}

@Composable
private fun Dimensions(values: Map<String, Double?>) {
    if (values.values.all { it == null }) return
    Muted(values.entries.joinToString { (name, points) -> "${label(name)} ${points?.let(::number) ?: "не проверялось"}" })
}

@Composable
private fun UpcomingTestView(model: StudyModel, test: UpcomingTest, target: Double, onOpen: (Boolean) -> Unit) = Section(test.title) {
    Muted("${test.name}, ${if (test.kind == "interro") "короткая проверка" else "контрольная"} ${shortDate(test.due)}, ${daysLeft(test.daysLeft)}")
    Points(test.points, target, test.weakest, test.title)
    Dimensions(test.dimensions)
    val names = test.topics.associate { it.concept to it.name }
    when (test.scope) {
        "announced" -> Muted("Темы из названия: ${names.values.joinToString()}")
        "cours" -> Muted("${test.since?.let { "Пройдено после ${shortDate(it)}" } ?: "Всё пройденное на уроках"}: ${names.values.joinToString()}")
        "no_graph" -> Muted("По этому предмету нет графа понятий, поэтому готовность не считается.")
        else -> Muted("Темы неизвестны: в названии их нет, а уроков с темой после прошлой контрольной не найдено.")
    }
    test.plan.forEach { PhaseRow(model, test, it, names, onOpen) }
}

@Composable
private fun PhaseRow(model: StudyModel, test: UpcomingTest, phase: Phase, names: Map<String, String>, onOpen: (Boolean) -> Unit) = Column {
    val days = if (phase.from == phase.to) shortDate(phase.from) else "${shortDate(phase.from)}–${shortDate(phase.to)}"
    val state = when (phase.status) {
        "done" -> "сделано"
        "today" -> "сегодня"
        else -> days
    }
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, Arrangement.SpaceBetween) {
        Text(phaseName(phase.phase), Modifier.weight(1f).alignByBaseline())
        Muted(state, Modifier.alignByBaseline())
    }
    if (phase.status != "today") return@Column
    Muted("До ${shortDate(phase.to)}. Осталось: ${phase.concepts.joinToString { names[it] ?: it }}")
    Action(if (phase.phase == "boss") "К пробной контрольной" else "Начать: ${phaseName(phase.phase).lowercase()}", enabled = model.busy == null) {
        model.subjectId = test.subject
        if (phase.phase == "boss") {
            model.bossTopics = test.subject to phase.concepts // время пойдёт только после ползунка
        } else {
            model.nextStep(test.subject, phase.concepts.first(), if (phase.phase == "flaw_hunt") FLAW_HUNT else STANDARD)
        }
        onOpen(phase.phase == "boss")
    }
}

// --- le cours ---

@Composable
private fun Covered(subjects: List<SubjectReadiness>, target: Double, status: String) = Section("Le cours: пройдено и освоено") {
    if (status == "not_configured") Muted("Уроки приходят из PRONOTE или Classroom, а они не подключены.")
    if (subjects.isEmpty()) Muted("Пока нет ни уроков, ни занятий.")
    subjects.forEach { SubjectRow(it, target) }
}

@Composable
private fun SubjectRow(subject: SubjectReadiness, target: Double) = Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    var open by rememberSaveable(subject.subject) { mutableStateOf(false) }
    val total = subject.topics.size
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, Arrangement.SpaceBetween) {
        Text(subject.name, Modifier.weight(1f).alignByBaseline())
        if (total > 0) Muted("освоено ${subject.mastered} из $total", Modifier.alignByBaseline())
    }
    if (total > 0) ScaleBar(subject.mastered.toFloat() / total)
    val lessons = if (subject.basis == "practice") "уроков нет, учтены только занятия здесь" else "уроков: ${subject.lessons}"
    Muted(if (subject.unmapped > 0) "$lessons, из них без темы: ${subject.unmapped}" else lessons)
    if (total == 0) return@Column
    Points(subject.points, target, subject.weakest, subject.name)
    Action(if (open) "Скрыть темы" else "Показать темы") { open = !open }
    if (open) subject.topics.forEach { TopicRow(it) }
}

@Composable
private fun TopicRow(topic: TopicReadiness) = Column(Modifier.semantics(mergeDescendants = true) {}) {
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
        Text(topic.name, Modifier.weight(1f).alignByBaseline())
        Muted("${number(topic.points)} / $SCALE", Modifier.alignByBaseline())
    }
    val weakest = topic.weakest?.takeIf { !topic.ready }?.let { "слабее всего: ${label(it)}" }
    Muted(listOfNotNull(topic.explanation() ?: "готова", weakest, topic.lastLesson?.let { "урок ${shortDate(it)}" }).joinToString())
    val taught = topic.methods.filter { it.taught }
    if (taught.isNotEmpty()) {
        Muted("Методы с уроков: " + taught.joinToString { "${it.name} (${if (it.verified) number(it.points ?: 0.0) else "не проверен"})" })
    }
}

@Composable
private fun Review(model: StudyModel, entry: LessonEntry) = Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    var value by remember(entry.id, entry.reason) { mutableStateOf<String?>(null) }
    val subject = model.subjects?.find { it.id == entry.subject }
    val concepts = subject?.concepts.orEmpty().associate { it.id to it.name }
    Text(entry.title)
    Muted("${subject?.name ?: entry.label}, ${shortDate(entry.date)}${if (entry.count > 1) ", уроков: ${entry.count}" else ""}")
    if (entry.text.isNotBlank()) Muted(entry.text.take(160))
    // Сначала предмет, он запоминается для всех уроков с этим названием. Потом тема.
    val options = if (entry.subject == null) {
        entry.candidates.ifEmpty { model.subjects.orEmpty().map { it.id } }.map { it to model.subjectName(it) }
    } else {
        entry.candidates.map { it to (concepts[it] ?: it) }
    }
    Choice(options, value) { value = it }
    Actions {
        Action(if (entry.subject == null) "Назначить предмет" else "Назначить тему", enabled = model.busy == null && value != null) {
            val chosen = value ?: return@Action
            model.resolveLesson(if (entry.subject == null) LessonDecision(entry.id, subject = chosen) else LessonDecision(entry.id, concepts = listOf(chosen)))
        }
        Action("Не нужно", enabled = model.busy == null) { model.resolveLesson(LessonDecision(entry.id, ignore = true)) }
    }
}

// --- оценки ---

@Composable
private fun Grades(model: StudyModel, grades: List<SchoolGrade>, target: Double) = Section("Оценки ниже ${number(target)}") {
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    if (grades.isEmpty()) Muted("Таких оценок нет.")
    for (grade in grades) Column {
        Text("${grade.title}: ${number(grade.grade)}/${number(grade.outOf)}")
        val names = model.subjects?.find { it.id == grade.subject }?.concepts.orEmpty().associate { it.id to it.name }
        val topics = grade.concepts.joinToString { names[it] ?: it }.ifEmpty { "тема неизвестна" }
        Muted("${model.subjectName(grade.subject)}, ${shortDate(grade.date)}, $topics")
        if (grade.losses.isNotEmpty()) {
            Muted("Потеряно: ${grade.losses.entries.joinToString { "${label(it.key)} ${number(it.value)}" }}${BASIS[grade.basis]?.let { " ($it)" }.orEmpty()}")
        }
        Action(if (open == grade.id) "Закрыть" else "Указать, за что сняли") { open = grade.id.takeIf { it != open } }
        if (open == grade.id) GradeForm(model, grade) { open = null }
    }
    if (open == NEW) GradeForm(model, null) { open = null }
    Action(if (open == NEW) "Закрыть" else "Записать оценку") { open = NEW.takeIf { it != open } }
}

private const val NEW = "new"

@Composable
private fun GradeForm(model: StudyModel, known: SchoolGrade?, onSaved: () -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    var subjectId by rememberSaveable { mutableStateOf(known?.subject ?: model.subjectId) }
    var title by rememberSaveable { mutableStateOf("") }
    var grade by rememberSaveable { mutableStateOf("") }
    var outOf by rememberSaveable { mutableStateOf("$SCALE") }
    var concept by rememberSaveable { mutableStateOf<String?>(null) }
    var tag by rememberSaveable { mutableStateOf<String?>(null) }
    var lost by rememberSaveable { mutableStateOf("") }
    var losses by remember { mutableStateOf<Map<String, Double>>(emptyMap()) }
    var feedback by rememberSaveable { mutableStateOf("") }
    if (known == null) {
        Choice(model.subjects.orEmpty().map { it.id to it.name }, subjectId) { subjectId = it; concept = null }
        Input(title, "Название работы") { title = it }
        Input(grade, "Оценка") { grade = it }
        Input(outOf, "Из скольки") { outOf = it }
    }
    val concepts = model.subjects?.find { it.id == subjectId }?.concepts.orEmpty()
    if (concepts.isNotEmpty() && known?.concepts.isNullOrEmpty()) {
        Text("О какой теме работа?")
        Choice(concepts.map { it.id to it.name }, concept) { concept = it }
    }
    Input(feedback, "Что написал учитель", lines = 2) { feedback = it }
    Text("Или точно: за что и сколько баллов сняли")
    Choice(SCHOOL_ERRORS.map { it to label(it) }, tag) { tag = it }
    Input(lost, "Снято баллов") { lost = it }
    if (losses.isNotEmpty()) Muted("Снято: ${losses.entries.joinToString { "${label(it.key)} ${number(it.value)}" }}")
    val current = tag?.let { name -> parsePoints(lost)?.takeIf { it > 0 }?.let { name to it } }
    Action("Добавить ещё одну причину", enabled = current != null) {
        losses = losses + listOfNotNull(current)
        tag = null
        lost = ""
    }
    val all = losses + listOfNotNull(current)
    val points = parsePoints(grade)
    val detailed = concept != null || all.isNotEmpty() || feedback.isNotBlank()
    val complete = if (known != null) detailed else subjectId != null && title.isNotBlank() && points != null && parsePoints(outOf) != null
    Primary("Сохранить", model.busy == null && complete) {
        val report = GradeReport(concepts = listOfNotNull(concept), losses = all, feedback = feedback.trim().ifEmpty { null })
        model.saveGrade(
            if (known != null) report.copy(id = known.id)
            else report.copy(subject = subjectId, title = title.trim(), grade = points, outOf = parsePoints(outOf)),
            onSaved,
        )
    }
}
