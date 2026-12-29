package dev.aihub.mobile

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.aihub.core.ActiveTimer
import dev.aihub.core.ApiException
import dev.aihub.core.ApiJson
import dev.aihub.core.Department
import dev.aihub.core.HistoryEntry
import dev.aihub.core.LanguageApi
import dev.aihub.core.LanguageGraded
import dev.aihub.core.LanguageStep
import dev.aihub.core.LanguagesOverview
import dev.aihub.core.SkillUnlockEvent
import dev.aihub.core.toMarkdown

/** Языки. Со StudyModel общего состояния нет: другое хранилище, другие запросы, свой шаг. */
class LanguageModel(app: HubApp) : Model(app) {
    var overview by mutableStateOf<LanguagesOverview?>(null)
        private set
    var languageId by mutableStateOf<String?>(null)
    /** null - формат выбирает сервер по телеметрии. */
    var format by mutableStateOf<String?>(null)
    var step by mutableStateOf(storedStep())
        private set
    var hint by mutableStateOf<String?>(null)
        private set
    var answer by mutableStateOf("")
    var graded by mutableStateOf<LanguageGraded?>(null)
        private set
    var diary by mutableStateOf<OpenDiary?>(null)
    var history by mutableStateOf<List<HistoryEntry>>(emptyList())
        private set
    /** Новость о навыке для всплывающей плашки; после показа null. */
    var news by mutableStateOf<SkillUnlockEvent?>(null)
    val timer = ActiveTimer(app::elapsed)

    val language get() = overview?.languages?.find { it.id == languageId }

    private fun storedStep() =
        ifKeyWorks { app.storage.languages.get(STEP) }?.let { ApiJson.decodeFromString<LanguageStep>(it) }

    private fun api() = connected(Department.STUDY, ::LanguageApi)

    fun refresh() = run("Загружаю языки") {
        if (step == null) step = storedStep()
        history = app.storage.languages.history()
        overview = api().overview()
        if (languageId == null) languageId = step?.language
    }

    fun choose(id: String) {
        if (id != languageId) format = null // форматы у языков разные
        languageId = id
    }

    fun nextStep(item: String? = null, ignoreFatigue: Boolean = false, reel: String? = null) = run("Готовлю шаг. Это может занять пару минут") {
        val api = api()
        val since = app.storage.languages.generation
        val next = api.step(requireNotNull(languageId), item, format, ignoreFatigue, reel)
        app.storage.languages.put(STEP, ApiJson.encodeToString(next).takeIf { next.stepId != null }, since)
        step = next
        graded = null
        hint = null
        answer = ""
        if (next.stepId != null) {
            timer.start()
            remember("${next.title}: задание", next.toMarkdown(), since)
        }
        overview = api.overview()
    }

    fun showHint() = run("Открываю подсказку") { hint = api().hint(requireNotNull(step)).hint }

    fun sendAnswer() = run("Проверяю ответ. Это может занять пару минут") {
        val current = requireNotNull(step)
        val text = answer.trim()
        require(text.isNotEmpty()) { "Напиши ответ" }
        val api = api()
        val since = app.storage.languages.generation
        val result = try {
            api.answer(current, text, timer.elapsed)
        } catch (e: ApiException) {
            if (e.status == 409 && "not pending" in e.detail) app.storage.languages.put(STEP, null, since)
            throw e
        }
        graded = result
        news = result.skillEvent
        remember("${current.title}: ответ", "$text\n\n${result.toMarkdown()}", since)
        if (result.status == "graded") {
            timer.stop()
            app.storage.languages.put(STEP, null, since)
            answer = ""
        }
        overview = api.overview()
    }

    fun openDiary(item: String, title: String) = run("Открываю дневник") {
        val language = requireNotNull(languageId)
        val text = requireNotNull(api().diary(language, item)) { "«$title» ещё не было в занятиях" }
        diary = OpenDiary("lang_$language-$item", title, text)
    }

    fun closeStep() {
        app.storage.languages.put(STEP, null)
        timer.stop()
        step = null
        graded = null
        hint = null
        answer = ""
    }

    private fun remember(title: String, text: String, since: Int) {
        app.storage.languages.remember(title, text, since)
        history = app.storage.languages.history()
    }

    fun export(): String = app.storage.languages.export("Языки")

    fun forget() {
        timer.stop()
        overview = null; languageId = null; format = null; step = null; hint = null; answer = ""
        graded = null; diary = null; history = emptyList(); news = null
    }

    private companion object {
        const val STEP = "step"
    }
}
