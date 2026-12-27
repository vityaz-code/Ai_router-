package dev.aihub.mobile.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.aihub.core.Block
import dev.aihub.core.HistoryEntry
import dev.aihub.core.Markdown
import dev.aihub.core.Verification
import dev.aihub.mobile.Model
import dev.aihub.mobile.OpenDiary
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun Page(title: String, subtitle: String? = null, content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp),
) {
    Column {
        Text(title, style = MaterialTheme.typography.headlineMedium)
        subtitle?.let { Muted(it) }
    }
    content()
}

@Composable
fun Section(title: String? = null, content: @Composable ColumnScope.() -> Unit) = Card(
    Modifier.fillMaxWidth(),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        title?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
        content()
    }
}

@Composable
fun Muted(text: String, modifier: Modifier = Modifier) = Text(
    text, modifier, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
fun Input(value: String, label: String, lines: Int = 1, onChange: (String) -> Unit) = OutlinedTextField(
    value, onChange, Modifier.fillMaxWidth(),
    label = { Text(label) }, singleLine = lines == 1, minLines = lines, maxLines = maxOf(lines, 8),
    shape = MaterialTheme.shapes.medium,
)

/** Токен, ключ или пароль: на экране только точки, клавиатура ничего не запоминает. */
@Composable
fun SecretInput(
    value: String, label: String, placeholder: String? = null, support: String? = null, onChange: (String) -> Unit,
) = OutlinedTextField(
    value, onChange, Modifier.fillMaxWidth(),
    label = { Text(label) },
    placeholder = placeholder?.let { { Text(it) } },
    supportingText = support?.let { { Text(it) } },
    singleLine = true, shape = MaterialTheme.shapes.medium,
    visualTransformation = PasswordVisualTransformation(),
    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
)

@Composable
fun Primary(text: String, enabled: Boolean = true, onClick: () -> Unit) =
    Button(onClick, Modifier.fillMaxWidth(), enabled) { Text(text, Modifier.padding(vertical = 4.dp)) }

/** Ход запроса и ошибка: одинаково на всех вкладках. */
@Composable
fun Status(model: Model) {
    model.busy?.let {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            Muted(it)
        }
    }
    model.error?.let { Notice(it, MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer) }
}

@Composable
fun Notice(
    text: String,
    background: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    color: Color = MaterialTheme.colorScheme.onSurface,
) = Surface(Modifier.fillMaxWidth(), MaterialTheme.shapes.small, background) {
    Text(text, Modifier.padding(12.dp), color, style = MaterialTheme.typography.bodyMedium)
}

@Composable
fun Badge(verification: Verification) {
    val scheme = MaterialTheme.colorScheme
    val (background, color) = when (verification) {
        Verification.VERIFIED -> Color(0xFFDDE9D8) to Color(0xFF274A1D)
        Verification.UNVERIFIED -> Color(0xFFF7E4B8) to Color(0xFF5C3F00)
        Verification.DISPUTED -> scheme.errorContainer to scheme.onErrorContainer
        Verification.SKIPPED -> scheme.surfaceContainerHighest to scheme.onSurfaceVariant
    }
    Surface(shape = MaterialTheme.shapes.small, color = background) {
        Text(
            verification.label, Modifier.padding(horizontal = 10.dp, vertical = 4.dp), color,
            style = MaterialTheme.typography.labelMedium,
        )
    }
}

/** Выбор одного значения. Строка прокручивается, если не помещается. */
@Composable
fun <T> Choice(options: List<Pair<T, String>>, selected: T?, onSelect: (T) -> Unit) = Row(
    Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp),
) {
    options.forEach { (value, label) -> FilterChip(value == selected, { onSelect(value) }, { Text(label) }) }
}

@Composable
fun MarkdownText(text: String) {
    val blocks = remember(text) { Markdown.parse(text) }
    val scheme = MaterialTheme.colorScheme
    @Composable
    fun Inline(value: String, modifier: Modifier = Modifier, italic: Boolean = false) = Text(
        buildAnnotatedString {
            for (span in Markdown.spans(value)) {
                val style = SpanStyle(
                    fontWeight = if (span.bold) FontWeight.SemiBold else null,
                    fontFamily = if (span.code) FontFamily.Monospace else null,
                    background = if (span.code) scheme.surfaceContainerHigh else Color.Unspecified,
                )
                withStyle(style) { append(span.text) }
            }
        },
        modifier, style = MaterialTheme.typography.bodyLarge, fontStyle = if (italic) FontStyle.Italic else null,
    )
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (block in blocks) when (block) {
                is Block.Heading -> {
                    val type = MaterialTheme.typography
                    Text(block.text, style = if (block.level <= 2) type.titleLarge else type.titleMedium)
                }
                is Block.Paragraph -> Inline(block.text)
                is Block.Item -> Row(Modifier.padding(start = (block.depth * 16).dp)) {
                    Text("${block.marker} ", style = MaterialTheme.typography.bodyLarge)
                    Inline(block.text)
                }
                is Block.Quote -> Inline(block.text, Modifier.padding(start = 12.dp), italic = true)
                is Block.Code -> Surface(Modifier.fillMaxWidth(), MaterialTheme.shapes.small, scheme.surfaceContainerHigh) {
                    Text(
                        block.text, Modifier.horizontalScroll(rememberScrollState()).padding(12.dp),
                        style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, softWrap = false,
                    )
                }
            }
        }
    }
}

/** Сохраняет текст в файл, который выберет пользователь. Только для Coding и Study. */
@Composable
fun SaveButton(label: String, fileName: String, content: () -> String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var failed by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri: Uri? ->
        if (uri != null) scope.launch {
            failed = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(content().toByteArray()) }
                }.isFailure
            }
        }
    }
    TextButton({ launcher.launch(fileName) }) { Text(if (failed) "Не удалось сохранить, повторить" else label) }
}

@Composable
fun DiaryPage(diary: OpenDiary, model: Model, onClose: () -> Unit, extra: @Composable ColumnScope.() -> Unit = {}) {
    BackHandler(onBack = onClose)
    Page(diary.title) {
        Row {
            TextButton(onClose) { Text("← Назад") }
            SaveButton("Сохранить .md", "${diary.id}.md") { diary.text }
        }
        Status(model)
        extra()
        Section { MarkdownText(diary.text) }
    }
}

private val TIME = DateTimeFormatter.ofPattern("d.MM HH:mm")

fun time(millis: Long): String = TIME.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))

@Composable
fun History(entries: List<HistoryEntry>, fileName: String, export: () -> String) {
    if (entries.isEmpty()) return
    var open by remember { mutableStateOf<HistoryEntry?>(null) }
    Section("История на этом телефоне") {
        for (entry in entries.take(20)) {
            TextButton({ open = entry.takeIf { it != open } }) { Text("${time(entry.at)}  ${entry.title}") }
            if (entry == open) MarkdownText(entry.text)
        }
        SaveButton("Экспорт всей истории", fileName, export)
    }
}

@Composable
fun Dot(ok: Boolean) = Surface(
    Modifier.size(8.dp), MaterialTheme.shapes.small, if (ok) Color(0xFF5B8C4A) else MaterialTheme.colorScheme.error,
) {}
