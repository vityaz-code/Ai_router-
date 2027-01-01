package dev.aihub.mobile.ui

import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.aihub.core.AnimationFrame
import dev.aihub.core.FeedReelItem
import dev.aihub.core.GAPS
import dev.aihub.core.GapKind
import dev.aihub.core.Verification
import dev.aihub.mobile.FeedModel
import dev.aihub.mobile.openPage
import kotlin.math.ceil
import kotlin.math.min
import kotlinx.coroutines.delay

private val REASONS = mapOf(
    "due" to "пора повторить", "error" to "здесь была ошибка", "new" to "новое", "started" to "уже знакомо",
)
private const val EXPIRY_CHECK = 60_000L

/** Лента на весь экран: одна карточка - одна страница, последняя предлагает сделать следующее объяснение. */
@Composable
fun FeedScreen(model: FeedModel, name: String, onPractice: (FeedReelItem) -> Unit) {
    BackHandler(onBack = model::close)
    LaunchedEffect(model.feed) {
        while (model.items.isNotEmpty()) {
            delay(EXPIRY_CHECK)
            model.expire()
        }
    }
    val items = model.items
    val pager = rememberPagerState { items.size + 1 }
    // Для навыка ещё нет объяснения: предложение сделать его идёт первой страницей, а не последней.
    val offerFirst = model.first != null && items.isNotEmpty() && items.none { it.item == model.first }
    fun at(page: Int) = items.getOrNull(if (offerFirst) page - 1 else page)
    // Пейджер держится за ключ страницы. С одним ключом «ещё» он после загрузки открыл бы ленту с конца.
    val last = if (items.isEmpty()) "empty" else "more"
    LaunchedEffect(model.fresh, items) {
        val index = items.indexOfFirst { it.id == model.fresh }
        if (index >= 0) {
            pager.scrollToPage(if (offerFirst) index + 1 else index)
            model.fresh = null
        }
    }
    val resumed = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.RESUMED)
    Column(
        Modifier.fillMaxSize().padding(top = LocalTopInset.current + 8.dp, bottom = LocalDock.current + 12.dp).padding(horizontal = 20.dp),
        Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
            Action("← Назад", onClick = model::close)
            Muted(listOfNotNull("Лента", name, model.feed?.level).joinToString(" · "), Modifier.semantics { heading() })
        }
        Status(model)
        VerticalPager(pager, Modifier.weight(1f), pageSpacing = 12.dp, key = { at(it)?.id ?: last }) { page ->
            val item = at(page)
            when {
                item == null -> More(model, ending(items.isEmpty(), offerFirst, model.focus))
                item.animation != null -> Explainer(item, resumed && pager.settledPage == page) { onPractice(item) }
                else -> Video(item)
            }
        }
    }
}

private fun ending(empty: Boolean, offerFirst: Boolean, focus: String?) = when {
    empty -> "Лента пока пуста"
    !offerFirst -> "Это всё на сейчас"
    focus == GAPS -> "Для главного пробела объяснения ещё нет"
    else -> "Для этого навыка объяснения ещё нет"
}

/** Страница ленты: сверху то, что можно прокрутить, снизу кнопки, которые видны всегда. */
@Composable
private fun Card(content: @Composable ColumnScope.() -> Unit, actions: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxSize().glass(MaterialTheme.shapes.large).padding(16.dp), Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp), content = content)
        actions()
    }

@Composable
private fun CardTitle(text: String) = Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)

// --- объяснение ---

/**
 * Кадры сменяются сами, только если телефону это по силам и пользователь этого не отключил. При малой памяти,
 * «Удалить анимации» и с TalkBack все кадры сразу стоят списком: содержание то же, движения нет.
 */
@Composable
private fun Explainer(item: FeedReelItem, active: Boolean, onPractice: () -> Unit) {
    val frames = item.animation!!.frames
    val effects = LocalEffects.current
    val animated = effects.motion && effects.depth && !rememberTouchExploration()
    var index by rememberSaveable(item.id) { mutableIntStateOf(0) }
    var playing by rememberSaveable(item.id) { mutableStateOf(true) }
    if (animated) LaunchedEffect(active, playing, index) {
        if (!active || !playing) return@LaunchedEffect
        delay(frames[index].ms)
        if (index < frames.lastIndex) index++ else playing = false
    }
    Card({
        Verdict(Verification.of(item.verification))
        CardTitle(item.title)
        item.skill?.let { SkillBadge(it, item.targetTier) }
        GapKind.of(item.gap)?.let { Muted("Пробел: ${it.label}") }
        Muted(listOfNotNull(item.level, REASONS[item.kind].takeIf { item.skill?.due != true }, item.provider?.let { "кадры: $it" }).joinToString(" · "))
        if (animated) {
            ScaleBar((index + 1f) / frames.size)
            MovingFrame(frames[index], index, active && playing)
        } else {
            frames.forEach { Frame(it, it.text.length, lit = true) }
        }
    }) {
        if (animated) Actions {
            val ended = !playing && index == frames.lastIndex
            Action(if (playing) "Пауза" else if (ended) "Сначала" else "Продолжить") {
                if (ended) index = 0
                playing = !playing
            }
            Action("Следующий кадр", enabled = index < frames.lastIndex) { index++ }
        }
        Primary("Заниматься", onClick = onPractice)
    }
}

/** На паузе кадр показан целиком. */
@Composable
private fun MovingFrame(frame: AnimationFrame, index: Int, moving: Boolean) {
    val progress = remember(index) { Animatable(if (moving) 0f else 1f) }
    LaunchedEffect(index, moving) {
        if (moving) progress.animateTo(1f, tween(min(1_200, (frame.ms / 3).toInt()), easing = LinearEasing)) else progress.snapTo(1f)
    }
    val build = frame.motion == "build"
    // Пересборка текста - на каждое слово, а не на каждый кадр экрана.
    val shown by remember(index) { derivedStateOf { if (build) revealed(frame.text, progress.value) else frame.text.length } }
    val lit by remember(index) { derivedStateOf { progress.value >= if (frame.motion == "highlight") 0.5f else 1f } }
    Frame(frame, shown, lit, if (frame.motion == "appear") Modifier.graphicsLayer { alpha = progress.value } else Modifier)
}

/** Сколько знаков видно, если фраза появляется по словам. */
internal fun revealed(text: String, progress: Float): Int {
    val ends = text.indices.filter { text[it] == ' ' } + text.length
    val words = ceil(ends.size * progress.coerceIn(0f, 1f)).toInt()
    return if (words == 0) 0 else ends[words - 1]
}

/** Ещё не показанные слова прозрачны, поэтому строки не переносятся заново. Выделение - цвет и линия. */
@Composable
private fun Frame(frame: AnimationFrame, shown: Int, lit: Boolean, modifier: Modifier = Modifier) =
    Column(modifier.fillMaxWidth().padding(vertical = 8.dp), Arrangement.spacedBy(6.dp)) {
        val phrase = buildAnnotatedString {
            append(frame.text)
            val start = frame.highlight?.let(frame.text::indexOf) ?: -1
            if (lit && start >= 0) addStyle(SpanStyle(LinkText, textDecoration = TextDecoration.Underline), start, start + frame.highlight!!.length)
            if (shown < frame.text.length) addStyle(SpanStyle(Color.Transparent), shown, frame.text.length)
        }
        Text(phrase, style = MaterialTheme.typography.headlineMedium)
        Text(frame.caption, style = MaterialTheme.typography.bodyLarge)
    }

/** TalkBack читает экран сам: текст, который сменяется под ним, прочитать нельзя. */
@Composable
private fun rememberTouchExploration(): Boolean {
    val manager = LocalContext.current.getSystemService(AccessibilityManager::class.java)
    var enabled by remember { mutableStateOf(manager.isTouchExplorationEnabled) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { enabled = it }
        manager.addTouchExplorationStateChangeListener(listener)
        onDispose { manager.removeTouchExplorationStateChangeListener(listener) }
    }
    return enabled
}

// --- видео ---

/** Само видео здесь не загружается: приложение не обращается к TikTok, страницу открывает браузер. */
@Composable
private fun Video(item: FeedReelItem) {
    val context = LocalContext.current
    var failed by remember { mutableStateOf(false) }
    Card({
        Verdict(Verification.of(item.verification))
        CardTitle("TikTok · @${item.author}")
        Text(item.title)
        Muted(if (item.levelSource == "author") "Уровень указал автор: ${item.level}." else "Уровень автор не указал, искали для ${item.level}.")
        Muted("Содержание видео никто не проверял: ошибки возможны.")
        item.query?.let { Muted("Найдено по запросу: $it") }
        if (failed) Notice("На телефоне нет браузера.")
    }) {
        Primary("Открыть в TikTok") { failed = !openPage(context, item.sourceUrl!!) }
    }
}

// --- конец ленты ---

@Composable
private fun More(model: FeedModel, title: String) = Card({
    val feed = model.feed
    CardTitle(title)
    if (feed != null) {
        Text("Следующее объяснение: ${feed.next.title}")
        Muted("Кадры напишет модель на сервере, проверит Gemini. Это тратит токены языков, поэтому только по кнопке.")
        feed.tiktok.note?.let { Muted(it) }
    }
    model.disputed?.let {
        Verdict(Verification.DISPUTED)
        Notice("Gemini нашёл ошибки в объяснении, поэтому оно отклонено. Попробуй ещё раз.")
        MarkdownText(it)
    }
}) {
    Action("Обновить", enabled = model.busy == null, onClick = model::refresh)
    Primary("Сделать объяснение", model.busy == null && model.feed != null, onClick = model::animate)
}
