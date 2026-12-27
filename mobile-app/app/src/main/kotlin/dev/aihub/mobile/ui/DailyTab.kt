package dev.aihub.mobile.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.aihub.core.Attachment
import dev.aihub.core.Author
import dev.aihub.core.DailyMessage
import dev.aihub.core.DailyStore
import dev.aihub.core.Stored
import dev.aihub.core.Verification
import dev.aihub.core.duration
import dev.aihub.mobile.DailyModel
import dev.aihub.mobile.hubApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun DailyTab(model: DailyModel) {
    val app = hubApp()
    var now by remember { mutableLongStateOf(app.now()) }
    LaunchedEffect(Unit) {
        while (true) { // просроченное исчезает и с открытого экрана
            model.refresh()
            now = app.now()
            delay(15_000)
        }
    }
    val messages = model.messages.filter { it.expiresAt > now }
    val list = rememberLazyListState()
    val count = messages.size + if (model.partial != null) 1 else 0
    LaunchedEffect(count) { if (count > 0) list.animateScrollToItem(count - 1) }

    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp), Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Text("Daily", style = MaterialTheme.typography.headlineMedium)
            if (messages.isNotEmpty()) TextButton(model::clear, enabled = model.busy == null) { Text("Удалить сейчас") }
        }
        Expiry(messages.firstOrNull()?.expiresAt?.minus(now))
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), list, verticalArrangement = Arrangement.spacedBy(14.dp)) {
            items(messages, key = { it.id }) { Bubble(it, now) }
            model.partial?.let { text -> item(key = "partial") { MarkdownText(text.ifEmpty { "…" }) } }
        }
        model.error?.let { Status(model) }
        Composer(model)
    }
}

/** Сколько осталось самой старой записи. */
@Composable
private fun Expiry(left: Long?) = Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    if (left == null) {
        Muted("Всё здесь удаляется с телефона через 24 часа.")
        return@Column
    }
    Muted("Старые записи удалятся через ${duration(left)}")
    LinearProgressIndicator({ left.toFloat() / DailyStore.TTL_MILLIS }, Modifier.fillMaxWidth(), drawStopIndicator = {})
}

@Composable
private fun Bubble(stored: Stored<DailyMessage>, now: Long) {
    val message = stored.value
    val left = "ещё ${duration(stored.expiresAt - now)}"
    if (message.author == Author.USER) {
        Column(Modifier.fillMaxWidth().padding(start = 48.dp), horizontalAlignment = Alignment.End) {
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Text(message.text, style = MaterialTheme.typography.bodyLarge)
                    message.attachment?.let { Muted("Файл: $it") }
                }
            }
            Muted(if (message.failed) "нет полного ответа, $left" else left)
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            MarkdownText(message.text)
            message.factCheck?.takeIf { it.status != "skipped" }?.let { Badge(Verification.of(it.status)) }
            Muted(if (message.failed) "ответ оборван, $left" else left)
        }
    }
}

@Composable
private fun Composer(model: DailyModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) scope.launch {
            val file = withContext(Dispatchers.IO) { runCatching { read(context, uri) }.getOrNull() }
            if (file == null) model.error = "Не удалось прочитать файл" else model.attach(file.first, file.second)
        }
    }
    OutlinedTextField(
        model.draft, { model.draft = it }, Modifier.fillMaxWidth(),
        placeholder = { Text("Спроси что-нибудь") }, maxLines = 6, shape = MaterialTheme.shapes.large,
    )
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        val file = model.attachment
        FilterChip(file != null, { if (file == null) picker.launch(arrayOf("*/*")) else model.detach() }, {
            Text(if (file == null) "Файл" else "${file.name.take(12)} ×", maxLines = 1)
        })
        FilterChip(model.factCheck, { model.factCheck = !model.factCheck }, { Text("Фактчек") })
        Row(Modifier.weight(1f), Arrangement.End) {
            Button(model::send, enabled = model.busy == null && model.draft.isNotBlank()) { Text("Отправить", maxLines = 1) }
        }
    }
}

/** Имя и содержимое. Читается не больше предела, чтобы видеофайл не занял всю память. */
private fun read(context: Context, uri: Uri): Pair<String, ByteArray> {
    val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }
    val bytes = context.contentResolver.openInputStream(uri)!!.use { input ->
        val buffer = ByteArray(Attachment.MAX_BYTES + 1)
        var size = 0
        while (size < buffer.size) {
            val count = input.read(buffer, size, buffer.size - size)
            if (count < 0) break
            size += count
        }
        buffer.copyOf(size)
    }
    return (name ?: "file") to bytes
}
