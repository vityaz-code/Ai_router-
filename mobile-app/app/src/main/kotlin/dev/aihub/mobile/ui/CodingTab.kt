package dev.aihub.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Switch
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
import dev.aihub.core.TaskResult
import dev.aihub.core.Verification
import dev.aihub.core.toMarkdown
import dev.aihub.mobile.CodingModel

@Composable
fun CodingTab(model: CodingModel) {
    LaunchedEffect(Unit) { if (model.projects == null) model.refresh() }
    model.diary?.let { diary ->
        DiaryPage(diary, model, { model.diary = null }) { DiaryActions(model) }
        return
    }
    Page("Coding", "Проекты, дневники и задачи") {
        Status(model)
        model.pending?.takeIf { model.busy == null }?.let {
            Notice("Ответ на задачу ${it.taskId} до телефона не дошёл. Готовый ответ вместе с файлами хранится на сервере.")
            Action("Забрать результат", onClick = model::takeResult)
        }
        Projects(model)
        if (model.projects?.isNotEmpty() == true) TaskForm(model)
        model.result?.let { Result(it) }
        if (model.diaries.isNotEmpty()) Section("Дневники задач") {
            model.diaries.take(30).forEach { id -> Action(id, enabled = model.busy == null) { model.openDiary(id) } }
        }
        History(model.history, "coding-history.md", model::export)
    }
}

@Composable
private fun Projects(model: CodingModel) = Section("Проект") {
    var name by remember { mutableStateOf("") }
    val projects = model.projects
    if (projects?.isEmpty() == true) Muted("Проектов пока нет. Создай первый.")
    Choice(projects.orEmpty().map { it to it }, model.project) { model.project = it }
    Input(name, "Новый проект: латиница, цифры, - и _") { name = it }
    Actions {
        Action("Создать", enabled = name.isNotBlank() && model.busy == null) { model.createProject(name); name = "" }
        Action("Обновить", enabled = model.busy == null, onClick = model::refresh)
    }
}

@Composable
private fun TaskForm(model: CodingModel) = Section(if (model.continued == null) "Новая задача" else "Продолжение задачи") {
    model.continued?.let {
        Muted("Дневник: $it. Пустое поле - выполнить «Следующий шаг».")
        Action("Начать другую задачу", onClick = model::startNew)
    }
    Input(model.instructions, if (model.continued == null) "Цель задачи" else "Указания", lines = 3) { model.instructions = it }
    Input(model.files, "Файлы проекта, по одному в строке", lines = 2) { model.files = it }
    Toggle("Выполнить задачу", "Выключено: только проверить зависимости и завести дневник", model.execute) { model.execute = it }
    if (model.execute) {
        Toggle("Записать файлы в проект", "Только если ответ целый и Gemini не нашёл ошибок", model.apply) { model.apply = it }
    }
    Primary("Запустить", model.busy == null && model.project != null, onClick = model::runTask)
}

@Composable
fun Toggle(title: String, hint: String, checked: Boolean, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f).padding(end = 12.dp)) {
        Text(title)
        Muted(hint)
    }
    val haptics = rememberHaptics()
    Switch(checked, { haptics.select(); onChange(it) })
}

@Composable
private fun Result(result: TaskResult) = Section("Результат") {
    Verdict(Verification.of(result.verification))
    // Метка уже показана выше, поэтому первая строка отчёта пропускается.
    MarkdownText(result.toMarkdown().substringAfter('\n'))
    for (change in result.changes) {
        var open by remember(change) { mutableStateOf(false) }
        Action(if (open) "Скрыть ${change.path}" else "Показать ${change.path}") { open = !open }
        if (open) MarkdownText("````\n${change.content}\n````")
    }
}

@Composable
private fun DiaryActions(model: CodingModel) {
    val diary = model.diary ?: return
    var text by remember { mutableStateOf("") }
    var section by remember { mutableStateOf("next_step") }
    Primary("Продолжить эту задачу", model.busy == null) { model.continueTask(diary) }
    Action("Последний ответ с файлами", enabled = model.busy == null) { model.openResult(diary.id) }
    Section("Добавить запись") {
        Choice(listOf("next_step" to "Следующий шаг", "decisions" to "Решение", "done" to "Сделано"), section) { section = it }
        Input(text, "Текст", lines = 2) { text = it }
        Action("Записать", enabled = text.isNotBlank() && model.busy == null) { model.addEntry(diary.id, section, text); text = "" }
    }
}
