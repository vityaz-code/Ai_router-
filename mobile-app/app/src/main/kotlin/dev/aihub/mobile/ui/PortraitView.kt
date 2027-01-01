package dev.aihub.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.aihub.core.DimensionState
import dev.aihub.core.Gap
import dev.aihub.core.GapKind
import dev.aihub.core.LanguageProfile
import dev.aihub.core.Portrait
import dev.aihub.core.Requirement
import dev.aihub.core.Verification
import dev.aihub.core.gapSummary
import dev.aihub.core.label
import dev.aihub.core.number
import dev.aihub.core.percent
import dev.aihub.mobile.PortraitModel
import dev.aihub.mobile.openPage

private const val SCALE = 20.0
private const val SHOWN = 4

/** Портрет запрашивается при каждом открытии: после занятия пробелы уже другие. */
@Composable
private fun Loaded(model: PortraitModel, content: @Composable (Portrait) -> Unit) {
    LaunchedEffect(Unit) { model.refresh() }
    Status(model)
    val portrait = model.portrait
    if (portrait != null) content(portrait)
    else if (model.busy == null) Action("Обновить", onClick = model::refresh)
}

// --- школа ---

@Composable
fun SchoolGaps(model: PortraitModel, free: Boolean, onPractice: (subject: String, concept: String) -> Unit) = Loaded(model) { portrait ->
    val school = portrait.school
    if (school.subjects.isEmpty()) Muted("Уроков и контрольных на сервере пока нет, поэтому сравнивать не с чем.")
    for (subject in school.subjects) Section(subject.name) {
        subject.points?.let { points ->
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                Text("${number(points)} / 20", Modifier.alignByBaseline())
                Muted("цель ${number(school.target)}", Modifier.alignByBaseline())
            }
            ScaleBar((points / SCALE).toFloat(), goal = (school.target / SCALE).toFloat())
        }
        Muted(if (subject.topics == 0) "Темы этого предмета ещё не распознаны" else gapSummary(subject.counts).ifEmpty { "Пробелов нет" })
        GapList(subject.gaps, free) { onPractice(subject.subject, it.item) }
    }
}

// --- пробелы ---

@Composable
private fun GapList(gaps: List<Gap>, free: Boolean, onPractice: (Gap) -> Unit) {
    var all by rememberSaveable { mutableStateOf(false) }
    (if (all) gaps else gaps.take(SHOWN)).forEach { gap -> GapRow(gap, gaps, free) { onPractice(gap) } }
    if (gaps.size > SHOWN) Action(if (all) "Свернуть" else "Ещё ${gaps.size - SHOWN}") { all = !all }
}

@Composable
private fun GapRow(gap: Gap, gaps: List<Gap>, free: Boolean, onPractice: () -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    var open by rememberSaveable(gap.item) { mutableStateOf(false) }
    Text(gap.title)
    Text(gap.reason, color = tint(gap.kind), style = MaterialTheme.typography.bodyMedium)
    gap.testDue?.let { Muted("Контрольная: $it") }
    gap.missing?.let { id -> Muted("Сначала: ${gaps.find { it.item == id }?.title ?: id}") }
    if (open) gap.dimensions.forEach { DimensionRow(it) }
    Actions {
        if (gap.missing == null) Action("Заниматься", enabled = free, description = "Заниматься: ${gap.title}", onClick = onPractice)
        Action(if (open) "Скрыть оценки" else "Оценки", description = "Оценки: ${gap.title}") { open = !open }
    }
}

@Composable
private fun tint(kind: String?) = when (GapKind.of(kind)) {
    null, GapKind.UNSEEN -> MaterialTheme.colorScheme.onSurfaceVariant
    else -> Signals.warn
}

@Composable
private fun DimensionRow(state: DimensionState) = Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
        Text(label(state.name), Modifier.weight(1f).alignByBaseline())
        Muted(listOfNotNull(state.score?.let(::percent), "цель ${percent(state.goal)}").joinToString(", "), Modifier.alignByBaseline())
    }
    ScaleBar((state.score ?: 0.0).toFloat(), goal = state.goal.toFloat())
    Muted(state.evidence)
}

// --- вузы ---

@Composable
fun UniversitiesView(model: PortraitModel, onSubject: () -> Unit, onLanguage: (String) -> Unit) = Loaded(model) { portrait ->
    val track = portrait.universities
    val target = track.target
    Section("Цель") {
        if (track.catalog.isEmpty()) Muted("Каталог на сервере пуст: departments/study/universities.")
        Choice(listOf<Pair<String?, String>>(null to "Без вуза") + track.catalog.map { it.id to it.name }, track.selected) {
            if (it != track.selected) model.select(it)
        }
        if (target == null) Muted("Выбери вуз: его требования сравнятся с занятиями, а языковые профили получат его цели.")
        else {
            Text("${target.programme}, ${target.country}")
            Muted("Набор ${target.intake} года")
            val summary = track.summary
            Muted("Выполнено: ${summary.met}, есть разрыв: ${summary.gap}, нет данных: ${summary.noData}, проверить самому: ${summary.manual}")
            if (summary.unverified > 0) Notice("Не подтверждено требований: ${summary.unverified} из ${track.requirements.size}. Не опирайся на них, пока не сверишь со страницей вуза.")
            Muted("Разрыв считается по занятиям здесь. Это не решение приёмной комиссии.")
        }
    }
    track.requirements.forEach { RequirementCard(it, onSubject, onLanguage) }
}

@Composable
private fun RequirementCard(need: Requirement, onSubject: () -> Unit, onLanguage: (String) -> Unit) =
    Section(need.name?.let { if (need.level != null) "$it, ${need.level}" else it } ?: "Условие") {
        val context = LocalContext.current
        var failed by remember { mutableStateOf(false) }
        Text(need.text)
        Text(need.progress, color = if (need.status == "gap") Signals.warn else MaterialTheme.colorScheme.onSurface)
        need.goal?.let { goal ->
            ScaleBar(((need.points ?: 0.0) / SCALE).toFloat(), goal = (goal / SCALE).toFloat())
            val whose = if (need.goalSource == "catalog") "порог вуза" else "порога в каталоге нет, взята твоя цель"
            Muted(listOfNotNull(need.points?.let { "сейчас ${number(it)}" }, "$whose ${number(goal)}").joinToString(", "))
        }
        if (need.weakDimensions.isNotEmpty()) Muted("Слабее: ${need.weakDimensions.joinToString { label(it) }}")
        // Требования сверяет человек, а не Gemini, поэтому и подпись своя.
        if (need.verification == "verified") Text("Сверено с источником", color = Signals.good, style = MaterialTheme.typography.labelLarge)
        else Verdict(Verification.UNVERIFIED)
        Muted(need.provenance)
        if (failed) Notice("На телефоне нет браузера.")
        Actions {
            if (need.subject != null) Action("Пробелы предмета", onClick = onSubject)
            need.language?.let { code -> Action("Языковой профиль") { onLanguage(code) } }
            need.page?.let { url -> Action("Источник", description = "Открыть источник требования") { failed = !openPage(context, url) } }
        }
    }

// --- языки ---

@Composable
fun LanguageProfileView(model: PortraitModel, code: String?, free: Boolean, onFeed: (String) -> Unit, onPractice: (String) -> Unit) = Loaded(model) { portrait ->
    val profile = portrait.languages.find { it.language == code }
    if (profile == null) {
        Muted("Выбери язык.")
        return@Loaded
    }
    Section("Профиль: ${profile.name}") {
        val university = portrait.universities.target?.name
        Text(need(profile, university))
        Muted("Курс здесь идёт на ${profile.courseLevel}. Это уровень материала: твой CEFR приложение не измеряет, его подтверждает только экзамен.")
        Muted("Начато конструкций: ${profile.started} из ${profile.total}")
        profile.dimensions.forEach { DimensionRow(it) }
        if (university != null && profile.goalSource == "default") Muted("Цели по измерениям обычные: каталог вуза их не задаёт.")
    }
    Section("Пробелы") {
        Muted(gapSummary(profile.counts).ifEmpty { "Пробелов нет" })
        if (profile.open.isNotEmpty()) Primary("Тренировать в ленте") { onFeed(profile.language) }
        GapList(profile.gaps, free) { onPractice(it.item) }
    }
}

private fun need(profile: LanguageProfile, university: String?): String {
    val level = profile.requiredLevel
    return when {
        university == null -> "Вуз не выбран, поэтому требований к языку нет."
        level == null -> "$university: уровень этого языка в каталоге не назван."
        (profile.levelGap ?: 0) > 0 -> "$university требует $level, до него ступеней CEFR: ${profile.levelGap}."
        else -> "$university требует $level, курс не ниже."
    }
}
