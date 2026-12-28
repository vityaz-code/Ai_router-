package dev.aihub.mobile.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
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

/** Высота нижней панели: страница уходит под неё, но прокручивается целиком. */
val LocalDock = compositionLocalOf { 0.dp }

/** Высота строки состояния: страница прокручивается под неё и там растворяется, а не обрезается по линии. */
val LocalTopInset = compositionLocalOf { 0.dp }

/** Поле или кнопка в фокусе не остаются ни под панелью, ни под строкой состояния. */
@OptIn(ExperimentalFoundationApi::class)
private class InSight(private val top: Float, private val dock: Float) : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float) =
        super.calculateScrollDistance(offset - top, size, (containerSize - top - dock).coerceAtLeast(0f))
}

private val FADE = 12.dp

/** Под значками строки состояния страница прозрачна, ниже за несколько dp проявляется полностью. */
@Composable
private fun Modifier.fadeTop(inset: Dp): Modifier {
    val page = MaterialTheme.colorScheme.background
    val depth = LocalEffects.current.depth
    fun mask(from: Color, to: Color, top: Float, end: Float) = Brush.verticalGradient(0f to from, (top * 0.7f / end) to from, 1f to to, startY = 0f, endY = end)
    // Без объёма фон ровный: хватает полосы его цвета, отдельный слой в памяти не нужен.
    return (if (depth) graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen } else this).drawWithContent {
        drawContent()
        val end = (inset + FADE).toPx()
        val strip = Size(size.width, end)
        if (depth) drawRect(mask(Color.Transparent, Color.Black, inset.toPx(), end), size = strip, blendMode = BlendMode.DstIn)
        else drawRect(mask(page, page.copy(alpha = 0f), inset.toPx(), end), size = strip)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Page(title: String, subtitle: String? = null, content: @Composable ColumnScope.() -> Unit) {
    val dock = LocalDock.current
    val top = LocalTopInset.current
    val sight = with(LocalDensity.current) { remember(this, top, dock) { InSight((top + FADE).toPx(), dock.toPx()) } }
    CompositionLocalProvider(LocalBringIntoViewSpec provides sight) {
        Column(
            Modifier.fillMaxSize().fadeTop(top).verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, top = top + 20.dp, bottom = 24.dp + dock),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Title(title)
                subtitle?.let { Muted(it) }
            }
            content()
        }
    }
}

@Composable
fun Title(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium)

private val LocalInCard = compositionLocalOf { false }

/** Раздел страницы - стеклянная карточка. Раздел внутри раздела отделяется только линией: карточек в карточках нет. */
@Composable
fun Section(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    val nested = LocalInCard.current
    val frame = if (nested) Modifier else Modifier.glass(MaterialTheme.shapes.large).padding(16.dp)
    CompositionLocalProvider(LocalInCard provides true) {
        Column(Modifier.fillMaxWidth().then(frame), Arrangement.spacedBy(12.dp)) {
            if (nested) HorizontalDivider()
            title?.let { Text(it, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium) }
            content()
        }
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
    shape = MaterialTheme.shapes.medium, colors = fieldColors(),
)

@Composable
fun fieldColors() = OutlinedTextFieldDefaults.colors(focusedLabelColor = LinkText)

/** Токен, ключ или пароль: на экране только точки, клавиатура ничего не запоминает. */
@Composable
fun SecretInput(
    value: String, label: String, placeholder: String? = null, support: String? = null, onChange: (String) -> Unit,
) = OutlinedTextField(
    value, onChange, Modifier.fillMaxWidth(),
    label = { Text(label) },
    placeholder = placeholder?.let { { Text(it) } },
    supportingText = support?.let { { Text(it) } },
    singleLine = true, shape = MaterialTheme.shapes.medium, colors = fieldColors(),
    visualTransformation = PasswordVisualTransformation(),
    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
)

/** Кнопка чуть проседает под пальцем. Масштаб меняется при рисовании, соседи не двигаются. */
@Composable
private fun Modifier.press(source: InteractionSource): Modifier {
    val down by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (down && LocalEffects.current.motion) 0.97f else 1f, LocalEffects.current.settle(), label = "press")
    return graphicsLayer { scaleX = scale; scaleY = scale }
}

/** Главная кнопка - стеклянная капсула: свет сверху, тонкая кромка, отклик на нажатие. */
@Composable
fun Primary(text: String, enabled: Boolean = true, wide: Boolean = true, description: String? = null, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val haptics = rememberHaptics()
    val scheme = MaterialTheme.colorScheme
    val glass = enabled && LocalEffects.current.depth
    val down by source.collectIsPressedAsState()
    val solid by animateFloatAsState(if (down) 1f else 0f, LocalEffects.current.settle(), label = "solid")
    Button(
        { haptics.select(); onClick() },
        (if (wide) Modifier.fillMaxWidth() else Modifier).heightIn(min = 52.dp).press(source).semantics { description?.let { contentDescription = it } }
            .drawBehind { // под пальцем градиент сходится в сплошной цвет, как у LayeredButton
                val round = CornerRadius(size.height / 2)
                if (glass) drawRoundRect(pill(0f, size.height), cornerRadius = round)
                if (glass) drawRoundRect(scheme.primaryContainer, cornerRadius = round, alpha = solid.coerceIn(0f, 1f))
            },
        enabled, CircleShape,
        colors = ButtonDefaults.buttonColors(if (glass) Color.Transparent else scheme.primaryContainer, scheme.onPrimaryContainer),
        border = if (enabled) BorderStroke(1.dp, rim(scheme.primary)) else null,
        interactionSource = source,
    ) {
        Text(text, maxLines = 1)
    }
}

/** description - для TalkBack, если рядом несколько кнопок с одинаковой подписью. */
@Composable
fun Secondary(text: String, enabled: Boolean = true, description: String? = null, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    OutlinedButton(
        onClick, Modifier.heightIn(min = 52.dp).press(source).semantics { description?.let { contentDescription = it } }, enabled, CircleShape,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
        border = BorderStroke(1.dp, if (enabled) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.outlineVariant),
        interactionSource = source,
    ) {
        Text(text, maxLines = 1)
    }
}

/** Второстепенное действие: текст цветом акцента, выровненный по краю страницы. */
@Composable
fun Action(
    text: String, enabled: Boolean = true, color: Color = LinkText, description: String? = null, onClick: () -> Unit,
) = TextButton(
    onClick, Modifier.semantics { description?.let { contentDescription = it } }, enabled = enabled, shape = MaterialTheme.shapes.small,
    colors = ButtonDefaults.textButtonColors(contentColor = color), contentPadding = PaddingValues(vertical = 8.dp),
) { Text(text) }

@Composable
fun Actions(content: @Composable FlowRowScope.() -> Unit) =
    FlowRow(horizontalArrangement = Arrangement.spacedBy(24.dp), content = content)

/** Ход запроса и ошибка: одинаково на всех вкладках. */
@Composable
fun Status(model: Model) {
    model.busy?.let {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            // Без анимаций крутилка застыла бы на месте, хватает текста.
            if (LocalEffects.current.motion) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            Muted(it)
        }
    }
    model.error?.let { Notice(it, MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer) }
}

@Composable
fun Notice(
    text: String,
    background: Color = if (LocalInCard.current) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surfaceContainer,
    color: Color = MaterialTheme.colorScheme.onSurface,
) = Box(Modifier.fillMaxWidth().glass(MaterialTheme.shapes.medium, background)) {
    Text(text, Modifier.padding(horizontal = 16.dp, vertical = 14.dp), color, style = MaterialTheme.typography.bodyMedium)
}

/** Метка проверки ответа. Это смысл, а не украшение: [UNVERIFIED] обязана быть видна. */
@Composable
fun Verdict(verification: Verification) {
    val scheme = MaterialTheme.colorScheme
    val color = when (verification) {
        Verification.VERIFIED -> Signals.good
        Verification.UNVERIFIED -> Signals.warn
        Verification.DISPUTED -> scheme.error
        Verification.SKIPPED -> scheme.onSurfaceVariant
    }
    Text(verification.label, color = color, style = MaterialTheme.typography.labelLarge)
}

/** Выбор одного значения. */
@Composable
fun <T> Choice(options: List<Pair<T, String>>, selected: T?, onSelect: (T) -> Unit) =
    HapticLensTabs(options.map { (value, label) -> LensItem(value, label) }, selected, onSelect = onSelect)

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
                    fontFamily = if (span.code) Mono else null,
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
                    Text(block.text, style = MaterialTheme.typography.titleMedium)
                }
                is Block.Paragraph -> Inline(block.text)
                is Block.Item -> Row(Modifier.padding(start = (block.depth * 16).dp)) {
                    Text("${block.marker} ", style = MaterialTheme.typography.bodyLarge)
                    Inline(block.text)
                }
                is Block.Quote -> Inline(block.text, Modifier.padding(start = 12.dp), italic = true)
                is Block.Code -> Box(Modifier.fillMaxWidth().glass(MaterialTheme.shapes.small, scheme.surfaceContainerHigh)) {
                    Text(
                        block.text, Modifier.horizontalScroll(rememberScrollState()).padding(12.dp),
                        style = MaterialTheme.typography.bodySmall, fontFamily = Mono, softWrap = false,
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
    Action(if (failed) "Не удалось сохранить, повторить" else label) { launcher.launch(fileName) }
}

@Composable
fun DiaryPage(diary: OpenDiary, model: Model, onClose: () -> Unit, extra: @Composable ColumnScope.() -> Unit = {}) {
    BackHandler(onBack = onClose)
    Page(diary.title) {
        Actions {
            Action("← Назад", onClick = onClose)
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
            Action("${time(entry.at)}  ${entry.title}") { open = entry.takeIf { it != open } }
            if (entry == open) MarkdownText(entry.text)
        }
        SaveButton("Экспорт всей истории", fileName, export)
    }
}

/** Работает или нет: галочка или восклицательный знак. Форма разная, поэтому понятно и без цвета. */
@Composable
fun Mark(ok: Boolean) {
    val color = if (ok) Signals.good else MaterialTheme.colorScheme.error
    Canvas(Modifier.size(16.dp)) {
        val stroke = 2.dp.toPx()
        if (ok) {
            drawLine(color, Offset(size.width * 0.12f, size.height * 0.55f), Offset(size.width * 0.4f, size.height * 0.82f), stroke, StrokeCap.Round)
            drawLine(color, Offset(size.width * 0.4f, size.height * 0.82f), Offset(size.width * 0.9f, size.height * 0.22f), stroke, StrokeCap.Round)
        } else {
            drawLine(color, Offset(center.x, size.height * 0.14f), Offset(center.x, size.height * 0.58f), stroke, StrokeCap.Round)
            drawCircle(color, stroke * 0.65f, Offset(center.x, size.height * 0.85f))
        }
    }
}
