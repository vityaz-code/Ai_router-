package dev.aihub.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.aihub.core.Department
import dev.aihub.mobile.ConnectionModel

@Composable
fun ConnectionScreen(model: ConnectionModel, onAccounts: () -> Unit, onDone: () -> Unit) {
    var wiping by remember { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose(model::forgetInput) }
    Page("Подключение", "Gateway доступен только внутри твоей VPN: Tailscale или WireGuard.") {
        if (model.keysUnavailable) {
            Notice("Хранилище ключей телефона не отвечает, поэтому сохранённые токены сейчас не прочитать. Попробуй ещё раз или введи токены заново. Данные отделов не удалены.")
            Action("Прочитать ещё раз", enabled = model.busy == null, onClick = model::readKeysAgain)
        }
        Section("Адрес gateway") {
            OutlinedTextField(
                model.endpoint, { model.endpoint = it }, Modifier.fillMaxWidth(),
                placeholder = { Text("http://100.64.0.1:8080") }, singleLine = true, shape = MaterialTheme.shapes.medium,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
            )
            if ("127.0.0.1" in model.endpoint || "localhost" in model.endpoint) {
                Muted("127.0.0.1 - это сам телефон. Подходит только для эмулятора или adb reverse.")
            }
            model.health?.let { CheckRow(it) }
        }
        Section("Токены отделов") {
            Muted("У каждого отдела свой токен и свой ключ шифрования на телефоне. Лишний отдел можно не заполнять.")
            for (department in Department.entries) {
                SecretInput(
                    model.typed[department].orEmpty(), department.title,
                    if (department in model.saved) "сохранён, введи новый для замены" else "GATEWAY_TOKEN_${department.name}",
                    if (department in model.saved) "Токен сохранён" else null,
                ) { model.typed[department] = it }
                model.checks[department]?.let { CheckRow(it) }
            }
        }
        Status(model)
        Primary("Сохранить и проверить", model.busy == null, onClick = model::saveAndCheck)
        if (model.hasEndpoint) Section("Подключения сервера") {
            Muted("Ключи Claude, OpenAI и Gemini, входы в PRONOTE, Classroom и почту. Нужен ADMIN_TOKEN.")
            Action("Открыть подключения", onClick = onAccounts)
        }
        if (model.ready) Action("К отделам", onClick = onDone)
        if (model.ready || model.keysUnavailable) {
            Section("Сброс") {
                if (!wiping) Action("Стереть всё с этого телефона", color = MaterialTheme.colorScheme.error) { wiping = true }
                else {
                    Text("Удалятся адрес, токены, история Coding и Study и сообщения Daily. Данные на сервере останутся.")
                    SlideToConfirm("Стереть", enabled = model.busy == null) { wiping = false; model.wipe() }
                    Action("Отмена") { wiping = false }
                }
            }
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
