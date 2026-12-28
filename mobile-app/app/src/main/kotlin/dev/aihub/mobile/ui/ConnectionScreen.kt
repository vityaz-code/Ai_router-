package dev.aihub.mobile.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.aihub.core.Department
import dev.aihub.core.Form
import dev.aihub.core.SignInWay
import dev.aihub.mobile.AccountsModel
import dev.aihub.mobile.ConnectionModel
import dev.aihub.mobile.openPage

/** Главное - кнопка «Подключить» у каждой платформы. Адрес и токены нужны один раз, поэтому свёрнуты. */
@Composable
fun ConnectionScreen(model: ConnectionModel, accounts: AccountsModel, onPlatform: (String) -> Unit, onDone: () -> Unit) {
    var advanced by rememberSaveable { mutableStateOf(false) }
    val haptics = rememberHaptics()
    DisposableEffect(Unit) {
        accounts.load()
        onDispose {
            model.forgetInput()
            accounts.typedToken = ""
        }
    }
    Page("Связь", "Подключи платформы. Ключи и пароли хранит твой сервер, обратно он их не показывает.") {
        if (model.keysUnavailable) {
            Notice("Хранилище ключей телефона не отвечает, поэтому сохранённые токены сейчас не прочитать. Попробуй ещё раз или введи токены заново. Данные отделов не удалены.")
            Action("Прочитать ещё раз", enabled = model.busy == null, onClick = model::readKeysAgain)
        } else if (!model.ready && !advanced) {
            Notice("Отделы откроются, когда приложение узнает адрес твоего сервера и токен хотя бы одного отдела.")
            Action("Настроить сервер") { advanced = true }
        }
        if (model.ready) Action("К отделам", onClick = onDone)
        Status(accounts)
        Section("Модели") { MODELS.forEach { PlatformRow(accounts, it, onPlatform) } }
        Section("Школа") { SCHOOLS.forEach { PlatformRow(accounts, it, onPlatform) } }
        Section("Дополнительно: токены gateway") {
            Muted(if (model.saved.isEmpty()) "Адрес сервера, токены Coding, Study и Daily, ADMIN_TOKEN." else "Сохранены: ${model.saved.joinToString { it.title }}.")
            Action(
                if (advanced) "Свернуть" else "Развернуть",
                description = if (advanced) "Свернуть токены gateway" else "Развернуть токены gateway",
            ) { haptics.select(); advanced = !advanced }
            if (advanced) Advanced(model, accounts)
        }
    }
}

@Composable
private fun PlatformRow(model: AccountsModel, target: Any, onPlatform: (String) -> Unit) {
    val context = LocalActivity.current ?: LocalContext.current
    val title = titleOf(target)
    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title)
            Muted(SignInWay.brief(target))
            model.summary(target)?.let { Muted("Сейчас: $it") }
        }
        Column(Modifier.width(IntrinsicSize.Max), Arrangement.spacedBy(8.dp)) {
            Primary("Подключить", description = "Подключить: $title") {
                // Форма открывается сразу: после браузера человек вернётся к нужному полю.
                SignInWay.start(target)?.let { page -> model.openSite(target, firstForm(target), page) { openPage(context, it) } }
                onPlatform(idOf(target))
            }
            LayeredButton("Настройки", Modifier.fillMaxWidth(), description = "Настройки: $title") { onPlatform(idOf(target)) }
        }
    }
}

@Composable
fun EndpointInput(model: ConnectionModel) {
    OutlinedTextField(
        model.endpoint, { model.endpoint = it }, Modifier.fillMaxWidth(), label = { Text("Адрес gateway") },
        placeholder = { Text("http://100.64.0.1:8080") }, singleLine = true, shape = MaterialTheme.shapes.medium, colors = fieldColors(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
    )
    Muted("Gateway доступен только внутри твоей VPN: Tailscale или WireGuard.")
    if ("127.0.0.1" in model.endpoint || "localhost" in model.endpoint) {
        Muted("127.0.0.1 - это сам телефон. Подходит только для эмулятора или adb reverse.")
    }
}

@Composable
private fun Advanced(model: ConnectionModel, accounts: AccountsModel) {
    var wiping by remember { mutableStateOf(false) }
    EndpointInput(model)
    model.health?.let { CheckRow(it) }
    Muted("У каждого отдела свой токен и свой ключ шифрования на телефоне. Лишний отдел можно не заполнять.")
    for (department in Department.entries) {
        SecretInput(
            model.typed[department].orEmpty(), department.title,
            if (department in model.saved) "сохранён, введи новый для замены" else "GATEWAY_TOKEN_${department.name}",
            if (department in model.saved) "Токен сохранён" else null,
        ) { model.typed[department] = it }
        model.checks[department]?.let { CheckRow(it) }
    }
    Status(model)
    Primary("Сохранить и проверить", model.busy == null, onClick = model::saveAndCheck)
    if (accounts.hasToken) Section("ADMIN_TOKEN") {
        Muted("Сохранён на этом телефоне и зашифрован отдельным ключом.")
        Action("Обновить статусы", enabled = accounts.busy == null, onClick = accounts::load)
        SlideToConfirm("Убрать с телефона", enabled = accounts.busy == null, onConfirm = accounts::removeToken)
    } else {
        AdminToken(accounts, model, askAddress = false) // адрес уже есть выше
    }
    if (model.hasEndpoint || accounts.hasToken || model.keysUnavailable) Section("Сброс") {
        if (!wiping) Action("Стереть всё с этого телефона", color = MaterialTheme.colorScheme.error) { wiping = true }
        else {
            Text("Удалятся адрес, токены, история Coding и Study и сообщения Daily. Данные на сервере останутся.")
            SlideToConfirm("Стереть", enabled = model.busy == null) { wiping = false; model.wipe() }
            Action("Отмена") { wiping = false }
        }
    }
}

@Composable
private fun CheckRow(check: ConnectionModel.Check) = Row(
    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
) {
    Mark(check.ok)
    Muted(check.text)
}
