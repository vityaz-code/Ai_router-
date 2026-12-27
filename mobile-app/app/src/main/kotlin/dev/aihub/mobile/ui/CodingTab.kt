package dev.aihub.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
        Projects(model)
        if (model.projects?.isNotEmpty() == true) TaskForm(model)
        model.result?.let { Result(it) }
        if (model.diaries.isNotEmpty()) Section("Дневники задач") {
            model.diaries.take(30).forEach { id -> TextButton({ model.openDiary(id) }) { Text(id) } }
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
    Row {
        TextButton({ model.createProject(name); name = "" }, enabled = name.isNotBlank() && model.busy == null) { Text("Создать") }
        TextButton(model::refresh, enabled = model.busy == null) { Text("Обновить") }
    }
}

@Composable
private fun TaskForm(model: CodingModel) = Section(if (model.continued == null) "Новая задача" else "Продолжение задачи") {
    model.continued?.let {
        Muted("Дневник: $it. Пустое поле - выполнить «Следующий шаг».")
        TextButton(model::startNew) { Text("Начать другую задачу") }
    }
    Input(model.instructions, if (model.continued == null) "Цель задачи" else "Указания", lines = 3) { model.instructions = it }
    Input(model.files, "Файлы проекта, по одному в строке", lines = 2) { model.files = it }
    Toggle("Выполнить задачу", "Выключено: только проверить зависимости и завести дневник", model.execute) { model.execute = it }
    if (model.execute) {
        Toggle("Записать файлы в проект", "Только если ответ целый и Gemini не нашёл ошибок", model.apply) { model.apply = it }
    }
    Primary("Запустить", model.busy == null && model.project != null, model::runTask)
}

@Composable
fun Toggle(title: String, hint: String, checked: Boolean, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f).padding(end = 12.dp)) {
        Text(title)
        Muted(hint)
    }
    Switch(checked, onChange)
}

@Composable
private fun Result(result: TaskResult) = Section("Результат") {
    Badge(Verification.of(result.verification))
    // Метка уже показана значком, поэтому первая строка отчёта пропускается.
    MarkdownText(result.toMarkdown().substringAfter('\n'))
    for (change in result.changes) {
        var open by remember(change) { mutableStateOf(false) }
        TextButton({ open = !open }) { Text(if (open) "Скрыть ${change.path}" else "Показать ${change.path}") }
        if (open) MarkdownText("````\n${change.content}\n````")
    }
}

@Composable
private fun DiaryActions(model: CodingModel) {
    val diary = model.diary ?: return
    var text by remember { mutableStateOf("") }
    var section by remember { mutableStateOf("next_step") }
    Primary("Продолжить эту задачу", model.busy == null) { model.continueTask(diary) }
    Section("Добавить запись") {
        Choice(listOf("next_step" to "Следующий шаг", "decisions" to "Решение", "done" to "Сделано"), section) { section = it }
        Input(text, "Текст", lines = 2) { text = it }
        TextButton({ model.addEntry(diary.id, section, text); text = "" }, enabled = text.isNotBlank() && model.busy == null) {
            Text("Записать")
        }
    }
}
