package dev.aihub.mobile

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.aihub.core.ApiException
import dev.aihub.core.Department
import dev.aihub.core.FeedApi
import dev.aihub.core.FeedReelItem
import dev.aihub.core.GAPS
import dev.aihub.core.LanguageFeed

/** Лента языков. Только в памяти: ни карточки, ни ссылки на телефон не записываются. */
class FeedModel(app: HubApp) : Model(app) {
    /** Язык открытой ленты; null - лента закрыта. */
    var language by mutableStateOf<String?>(null)
        private set
    var feed by mutableStateOf<LanguageFeed?>(null)
        private set
    var items by mutableStateOf<List<FeedReelItem>>(emptyList())
        private set
    /** Конструкция навыка, который тренируют: его карточки идут первыми. GAPS - тренируют пробелы. */
    var focus by mutableStateOf<String?>(null)
        private set
    /** Конструкция, с которой начинается тренировка. */
    val first get() = if (focus == GAPS) feed?.next?.item else focus
    /** Почему последнее объяснение отклонено. */
    var disputed by mutableStateOf<String?>(null)
        private set
    /** Только что сделанная карточка: к ней перейдёт экран. */
    var fresh by mutableStateOf<String?>(null)

    private var received = 0L

    private fun api() = connected(Department.STUDY, ::FeedApi)

    fun open(id: String, skill: String? = null) {
        if (id != language || skill != focus) clear()
        language = id
        focus = skill
        refresh()
    }

    fun close() {
        language = null
    }

    fun refresh() = run("Собираю ленту") { load(requireNotNull(language)) }

    private suspend fun load(id: String) {
        val asked = app.elapsed()
        val wanted = focus
        val loaded = try {
            api().feed(id, wanted)
        } catch (e: ApiException) {
            require(e.status != 404) { "На сервере ещё нет ленты. Обнови его." }
            throw e
        }
        if (id != language || wanted != focus) return // за время запроса открыли другой язык или закрыли ленту
        received = asked
        feed = loaded
        expire()
    }

    /** Убирает карточки, срок которых вышел, пока лента открыта. */
    fun expire() {
        items = feed?.visible(app.elapsed() - received).orEmpty()
    }

    fun animate() = run("Готовлю объяснение. Это может занять пару минут") {
        val id = requireNotNull(language)
        disputed = null
        val made = api().animate(id, feed?.next?.item)
        if (made.status == "disputed") disputed = made.answerCheck.notes.orEmpty()
        load(id)
        fresh = made.card?.id
    }

    private fun clear() {
        feed = null; items = emptyList(); disputed = null; fresh = null; error = null
    }

    fun forget() {
        close()
        focus = null
        clear()
    }
}
