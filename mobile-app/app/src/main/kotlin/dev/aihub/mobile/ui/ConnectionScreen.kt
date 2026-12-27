package dev.aihub.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.aihub.core.Department
import dev.aihub.mobile.ConnectionModel

@Composable
fun ConnectionScreen(model: ConnectionModel, onDone: () -> Unit) {
    var wiping by remember { mutableStateOf(false) }
    Page("Подключение", "Gateway доступен только внутри твоей VPN: Tailscale или WireGuard.") {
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
                OutlinedTextField(
                    model.typed[department].orEmpty(), { model.typed[department] = it }, Modifier.fillMaxWidth(),
                    label = { Text(department.title) },
                    placeholder = { Text(if (department in model.saved) "сохранён, введи новый для замены" else "GATEWAY_TOKEN_${department.name}") },
                    supportingText = if (department in model.saved) ({ Text("Токен сохранён") }) else null,
                    singleLine = true, shape = MaterialTheme.shapes.medium,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                )
                model.checks[department]?.let { CheckRow(it) }
            }
        }
        Status(model)
        Primary("Сохранить и проверить", model.busy == null, model::saveAndCheck)
        if (model.ready) {
            TextButton(onDone, Modifier.fillMaxWidth()) { Text("К отделам") }
            TextButton({ wiping = true }, Modifier.fillMaxWidth()) {
                Text("Стереть всё с этого телефона", color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (wiping) AlertDialog(
        onDismissRequest = { wiping = false },
        title = { Text("Стереть данные?") },
        text = { Text("Удалятся адрес, токены, история Coding и Study и сообщения Daily. Данные на сервере останутся.") },
        confirmButton = { TextButton({ wiping = false; model.wipe() }) { Text("Стереть") } },
        dismissButton = { TextButton({ wiping = false }) { Text("Отмена") } },
    )
}

@Composable
private fun CheckRow(check: ConnectionModel.Check) = Row(
    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
) {
    Dot(check.ok)
    Muted(check.text)
}
