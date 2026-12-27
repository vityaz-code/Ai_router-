package dev.aihub.mobile.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import dev.aihub.core.Department
import dev.aihub.core.Form
import dev.aihub.core.Provider
import dev.aihub.core.ProviderStatus
import dev.aihub.core.School
import dev.aihub.core.SchoolStatus
import dev.aihub.mobile.AccountsModel
import java.time.OffsetDateTime

private val STATUS = mapOf(
    "ok" to "работает",
    "unchecked" to "сохранено, проверки ещё не было",
    "rate_limit" to "лимит провайдера исчерпан",
    "unavailable" to "не отвечает",
    "invalid_response" to "неожиданный ответ",
    "auth_error" to "вход отклонён",
    "not_configured" to "не настроено",
    "router_unavailable" to "сервер отдела не ответил",
)
private val HINTS = mapOf(
    Provider.ANTHROPIC to "Ключ из Claude Console. Подписка Claude сюда не подходит.",
    School.PRONOTE to "Не проверяй неверный пароль много раз подряд: PRONOTE может заблокировать вход.",
    School.IMAP to "Для Gmail нужен пароль приложения.",
)

@Composable
fun AccountsScreen(model: AccountsModel, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    DisposableEffect(Unit) {
        model.load()
        onDispose(model::forgetInput)
    }
    var school by rememberSaveable { mutableStateOf(false) }
    Page("Подключения", "Сохранённые ключи и пароли сервер не показывает: только статус.") {
        TextButton(onClose) { Text("← Назад") }
        Section("ADMIN_TOKEN") {
            if (model.hasToken) {
                Muted("Сохранён на этом телефоне и зашифрован отдельным ключом.")
                Row {
                    TextButton(model::load, enabled = model.busy == null) { Text("Обновить статусы") }
                    TextButton(model::removeToken, enabled = model.busy == null) { Text("Убрать с телефона") }
                }
            } else {
                Muted("Отдельный токен из .env на сервере. Токены отделов здесь не подходят.")
                SecretInput(model.typedToken, "ADMIN_TOKEN") { model.typedToken = it }
                Primary("Войти", model.busy == null && model.typedToken.isNotBlank(), model::saveToken)
            }
            if (model.active == null) Status(model)
        }
        val connections = model.connections ?: return@Page
        Choice(listOf(false to "Модели", true to "Школа"), school) { school = it }
        if (school) for (item in School.entries) {
            val status = connections.study[item.id] ?: continue
            Target(
                model, item, item.title, Form.of(item), status.configured == true,
                { model.save(item, it) }, { model.test(item) },
            ) { SchoolRow(status) }
        } else for (item in Provider.entries) {
            val status = connections.providers[item.id] ?: continue
            Target(
                model, item, item.title, Form.of(item), status.configured,
                { model.save(item, it) }, { model.test(item) },
            ) { ProviderRows(status) }
        }
    }
}

/** Карточка одного подключения: статус, форма, кнопки и итог последнего действия. */
@Composable
private fun Target(
    model: AccountsModel, target: Any, title: String, forms: List<Form>, configured: Boolean,
    onSave: (Form) -> Unit, onTest: () -> Unit, status: @Composable () -> Unit,
) = Section(title) {
    var form by rememberSaveable(title) { mutableStateOf(forms.first()) }
    status()
    if (forms.size > 1) Choice(forms.map { it to it.title }, form) { form = it }
    for (field in form.fields) {
        if (field.secret) SecretInput(model.value(target, field), field.label) { model.type(target, field, it) }
        else Input(model.value(target, field), field.label) { model.type(target, field, it) }
    }
    HINTS[target]?.let { Muted(it) }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        val free = model.busy == null
        Button({ onSave(form) }, enabled = free && model.complete(target, form)) { Text("Сохранить") }
        OutlinedButton(onTest, enabled = free && configured) { Text("Проверить") }
    }
    if (model.active == target) Status(model)
}

@Composable
private fun ProviderRows(status: ProviderStatus) {
    if (status.rows.isEmpty() && status.unreachable.isEmpty()) StatusRow("not_configured", "Ключа нет")
    for ((account, departments) in status.rows) {
        val origin = if (account.source == "app") "С телефона" else ".env, ${account.name}"
        val kind = if (account.kind == "oauth") " OAuth" else ""
        val scope = if (departments.size == Department.entries.size) null else "только ${departments.joinToString()}"
        StatusRow(account.status, "$origin$kind ${account.hint}", account.detail, account.updatedAt, scope)
    }
    if (status.unreachable.isNotEmpty()) StatusRow("router_unavailable", status.unreachable.joinToString())
}

@Composable
private fun SchoolRow(status: SchoolStatus) {
    val origin = if (status.source == "app") "С телефона" else ".env"
    val title = if (status.configured == true) "$origin, ${status.hint}" else "Вход"
    StatusRow(status.status, title, status.detail, status.updatedAt)
}

@Composable
private fun StatusRow(status: String, title: String, detail: String? = null, updatedAt: String? = null, scope: String? = null) =
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (status != "unchecked" && status != "not_configured") Dot(status == "ok")
        Column {
            Text("$title: ${STATUS[status] ?: status}", style = MaterialTheme.typography.bodyLarge)
            val saved = updatedAt?.let { "изменено ${time(OffsetDateTime.parse(it).toInstant().toEpochMilli())}" }
            val more = listOfNotNull(detail.takeIf { status != "ok" }, scope, saved)
            if (more.isNotEmpty()) Muted(more.joinToString(", "))
        }
    }
