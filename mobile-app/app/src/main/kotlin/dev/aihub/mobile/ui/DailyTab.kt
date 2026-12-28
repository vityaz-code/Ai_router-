package dev.aihub.mobile.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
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
    // Читается здесь, а не внутри списка: ответ меняет фоновый поток, и список мог потерять строку посреди измерения.
    val partial = model.partial
    val count = messages.size + if (partial != null) 1 else 0
    LaunchedEffect(count) { if (count > 0) list.animateScrollToItem(count - 1) }

    var clearing by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().padding(start = 20.dp, end = 20.dp, top = LocalTopInset.current + 20.dp, bottom = 12.dp + LocalDock.current),
        Arrangement.spacedBy(12.dp),
    ) {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Title("Daily")
            if (messages.isNotEmpty()) Action(if (clearing) "Отмена" else "Удалить сейчас", enabled = model.busy == null) { clearing = !clearing }
        }
        if (clearing && messages.isNotEmpty()) {
            SlideToConfirm("Удалить все сообщения", enabled = model.busy == null) { clearing = false; model.clear() }
        }
        val oldest = messages.firstOrNull()
        Muted(if (oldest == null) "Всё здесь удаляется с телефона через 24 часа." else "Старые записи удалятся через ${left(oldest, now)}")
        Timeline(messages, list, now)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), list, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            items(messages, key = { it.id }) { Bubble(it, now) }
            partial?.let { text -> item(key = "partial") { Answer(text.ifEmpty { "…" }) } }
        }
        model.error?.let { Status(model) }
        if (model.offerWithoutHistory) {
            Action("Отправить без истории", enabled = model.busy == null && model.draft.isNotBlank()) { model.send(history = false) }
        }
        Composer(model)
    }
}

/** Часы экрана отстают до 15 секунд, поэтому у нового сообщения вышло бы больше 24 часов. */
private fun left(stored: Stored<DailyMessage>, now: Long) = duration((stored.expiresAt - now).coerceAtMost(DailyStore.TTL_MILLIS))

/** Шкала сообщений: деление - сообщение, ведёшь пальцем - листается переписка. Нужна, только когда есть что листать. */
@Composable
private fun Timeline(messages: List<Stored<DailyMessage>>, list: LazyListState, now: Long) {
    val scope = rememberCoroutineScope()
    val scrolls by remember(list) { derivedStateOf { list.canScrollForward || list.canScrollBackward } }
    val top by remember(list) { derivedStateOf { if (list.canScrollForward) list.firstVisibleItemIndex else Int.MAX_VALUE } }
    if (!scrolls || messages.size < 3) return
    val index = minOf(top, messages.lastIndex)
    TactileSlider(
        index, messages.size, "Сообщения по времени",
        "${index + 1} из ${messages.size}, ещё ${left(messages[index], now)}",
    ) { scope.launch { list.scrollToItem(it) } }
}

@Composable
private fun Bubble(stored: Stored<DailyMessage>, now: Long) {
    val message = stored.value
    val left = "ещё ${left(stored, now)}"
    if (message.author == Author.USER) {
        Column(Modifier.fillMaxWidth().padding(start = 48.dp), horizontalAlignment = Alignment.End) {
            Box(Modifier.glass(MaterialTheme.shapes.large, MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.primary)) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Text(message.text, style = MaterialTheme.typography.bodyLarge)
                    message.attachment?.let { Text("Файл: $it", style = MaterialTheme.typography.bodyMedium) }
                }
            }
            Muted(if (message.failed) "нет полного ответа, $left" else left)
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Answer(message.text)
            message.factCheck?.takeIf { it.status != "skipped" }?.let { Verdict(Verification.of(it.status)) }
            Muted(if (message.failed) "ответ оборван, $left" else left)
        }
    }
}

@Composable
private fun Answer(text: String) = Box(Modifier.glass(MaterialTheme.shapes.large).padding(horizontal = 16.dp, vertical = 12.dp)) { MarkdownText(text) }

@Composable
private fun Composer(model: DailyModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = rememberHaptics()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) scope.launch {
            val file = withContext(Dispatchers.IO) { runCatching { read(context, uri) }.getOrNull() }
            if (file == null) model.error = "Не удалось прочитать файл" else model.attach(file.first, file.second)
        }
    }
    OutlinedTextField(
        model.draft, { model.draft = it }, Modifier.fillMaxWidth(),
        placeholder = { Text("Спроси что-нибудь") }, maxLines = 6, shape = MaterialTheme.shapes.medium,
    )
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        val file = model.attachment
        FilterChip(file != null, { haptics.select(); if (file == null) picker.launch(arrayOf("*/*")) else model.detach() }, {
            ChipText(if (file == null) "Файл" else "${file.name.take(12)} ×")
        })
        FilterChip(model.factCheck, { haptics.select(); model.factCheck = !model.factCheck }, { ChipText("Фактчек") })
        Row(Modifier.weight(1f), Arrangement.End) {
            Primary("Отправить", model.busy == null && model.draft.isNotBlank(), wide = false, onClick = { model.send() })
        }
    }
}

@Composable
private fun ChipText(text: String) = Text(text, style = MaterialTheme.typography.labelMedium, maxLines = 1)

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
