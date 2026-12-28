package com.aihub.designsandbox

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.aihub.designsandbox.ui.Action
import com.aihub.designsandbox.ui.Choice
import com.aihub.designsandbox.ui.HapticLensTabs
import com.aihub.designsandbox.ui.LayeredButton
import com.aihub.designsandbox.ui.LensItem
import com.aihub.designsandbox.ui.Muted
import com.aihub.designsandbox.ui.Notice
import com.aihub.designsandbox.ui.Page
import com.aihub.designsandbox.ui.Primary
import com.aihub.designsandbox.ui.ScaleBar
import com.aihub.designsandbox.ui.Section
import com.aihub.designsandbox.ui.rememberHaptics

private const val MADE_UP = "Макет: данные выдуманы, кнопки ничего не отправляют"

/** Макеты экранов ai-hub: только примитивы и выдуманные данные. */
@Composable
fun Mocks() {
    var study by rememberSaveable { mutableStateOf(false) }
    Page(if (study) "Study" else "Связь", MADE_UP) {
        HapticLensTabs(listOf(LensItem(false, "Связь"), LensItem(true, "Study")), study, Modifier.fillMaxWidth(), fill = true) { study = it }
        if (study) StudyMock() else ConnectionMock()
    }
}

@Composable
private fun ConnectionMock() {
    val haptics = rememberHaptics()
    var open by rememberSaveable { mutableStateOf(false) }
    Notice("Отделы откроются, когда приложение узнает адрес твоего сервера и токен хотя бы одного отдела.")
    Section("Модели") {
        Platform("Claude", "Нужен API-ключ. Подписка Claude его не заменяет.", "не настроено")
        Platform("ChatGPT / OpenAI", "Нужен API-ключ. Подписка ChatGPT его не заменяет.", "работает")
        Platform("Gemini", "Нужен API-ключ из Google AI Studio.", "не настроено")
    }
    Section("Школа") {
        Platform("Google Classroom", "Вход через Google, нужен свой OAuth client.", "не настроено")
        Platform("PRONOTE", "Нужны адрес школы, логин и пароль.", "вход отклонён")
    }
    Section("Дополнительно: токены gateway") {
        Muted("Адрес сервера, токены Coding, Study и Daily, ADMIN_TOKEN.")
        Action(if (open) "Свернуть" else "Развернуть") { haptics.select(); open = !open }
        // Полей ввода нет намеренно: вставлять сюда настоящие токены незачем.
        if (open) for (name in listOf("Coding", "Study", "Daily")) Line(name, "токен сохранён")
    }
}

@Composable
private fun Platform(title: String, hint: String, state: String) =
    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title)
            Muted(hint)
            Muted("Сейчас: $state")
        }
        Column(Modifier.width(IntrinsicSize.Max), Arrangement.spacedBy(8.dp)) {
            Primary("Подключить", description = "Подключить: $title") {}
            LayeredButton("Настройки", Modifier.fillMaxWidth(), description = "Настройки: $title") {}
        }
    }

@Composable
private fun StudyMock() {
    var mode by rememberSaveable { mutableStateOf("ready") }
    Choice(listOf("lesson" to "Занятие", "ready" to "Готовность", "map" to "Карта", "school" to "Школа"), mode) { mode = it }
    Section("DS nº2") {
        Muted("Mathématiques, контрольная через 4 дн")
        Line("14,1 / 20", "цель 16", strong = true)
        ScaleBar(14.1f / 20, goal = 0.8f)
        Text("Слабее всего: оформление")
        Muted("термины 17,5, метод 15, оформление 12,4")
        Primary("Закрыть пробелы") {}
    }
    Section("Освоение") {
        Mastery("Mathématiques", 7, 12)
        Mastery("Physique-Chimie", 4, 9)
        Mastery("Français", 5, 6)
        Mastery("Espagnol", 0, 8)
    }
}

@Composable
private fun Mastery(subject: String, done: Int, total: Int) = Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Line(subject, "освоено $done из $total")
    ScaleBar(done.toFloat() / total)
}

@Composable
private fun Line(name: String, value: String, strong: Boolean = false) =
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, Arrangement.SpaceBetween) {
        Text(name, Modifier.weight(1f).alignByBaseline(), style = if (strong) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge)
        Muted(value, Modifier.alignByBaseline())
    }
