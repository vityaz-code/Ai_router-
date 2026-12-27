package dev.aihub.mobile

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.aihub.core.ApiException
import dev.aihub.core.ApiJson
import dev.aihub.core.Attachment
import dev.aihub.core.CodingApi
import dev.aihub.core.ConnectionApi
import dev.aihub.core.DailyApi
import dev.aihub.core.DailyChat
import dev.aihub.core.DailyMessage
import dev.aihub.core.Decision
import dev.aihub.core.Department
import dev.aihub.core.Endpoint
import dev.aihub.core.Graded
import dev.aihub.core.HistoryEntry
import dev.aihub.core.QuarantineEntry
import dev.aihub.core.Step
import dev.aihub.core.Stored
import dev.aihub.core.StudyApi
import dev.aihub.core.Subject
import dev.aihub.core.SyncReport
import dev.aihub.core.TaskRequest
import dev.aihub.core.TaskResult
import dev.aihub.core.Token
import dev.aihub.core.describe
import dev.aihub.core.toMarkdown
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Дневник, открытый для чтения. */
data class OpenDiary(val id: String, val title: String, val text: String)

/** Один запрос за раз, ошибка - текстом. Запись на диск и разбор ответов - вне главного потока. */
abstract class Model(protected val app: HubApp) {
    var busy by mutableStateOf<String?>(null)
        private set
    var error by mutableStateOf<String?>(null)

    protected fun run(label: String, block: suspend () -> Unit) {
        if (busy != null) return
        busy = label
        error = null
        app.scope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = describe(e)
            } finally {
                busy = null
            }
        }
    }

    protected fun <T> connected(department: Department, create: (Endpoint, Token) -> T): T {
        val endpoint = app.storage.endpoint
        val token = app.storage.token(department)
        require(endpoint != null && token != null) { "Укажи адрес и токен ${department.title} в подключении" }
        return create(endpoint, token)
    }
}

class ConnectionModel(app: HubApp) : Model(app) {
    data class Check(val ok: Boolean, val text: String)

    var endpoint by mutableStateOf(app.storage.endpoint?.toString().orEmpty())
    /** Только что введённые токены. Сохранённые на экран не возвращаются. */
    val typed = mutableStateMapOf<Department, String>()
    var saved by mutableStateOf(savedTokens())
        private set
    var health by mutableStateOf<Check?>(null)
        private set
    val checks = mutableStateMapOf<Department, Check>()

    private var hasEndpoint by mutableStateOf(app.storage.endpoint != null)

    /** Состояние Compose, а не чтение с диска: от него зависит доступность вкладок. */
    val ready get() = hasEndpoint && saved.isNotEmpty()

    private fun savedTokens() = Department.entries.filter { app.storage.token(it) != null }.toSet()

    fun saveAndCheck() = run("Проверяю подключение") {
        health = null
        checks.clear()
        val parsed = Endpoint.parse(endpoint)
        val fresh = typed.filterValues { it.isNotBlank() }.mapValues { (department, text) ->
            try {
                Token.parse(text)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("${department.title}: ${e.message}")
            }
        }
        val all = Department.entries.mapNotNull { d -> (fresh[d] ?: app.storage.token(d))?.let { d to it } }.toMap()
        require(all.isNotEmpty()) { "Введи токен хотя бы одного отдела" }
        require(all.values.map { it.value }.toSet().size == all.size) { "Токены отделов должны быть разными" }

        app.storage.endpoint = parsed
        endpoint = parsed.toString()
        hasEndpoint = true
        fresh.forEach { (department, token) -> app.storage.setToken(department, token) }
        typed.clear()
        saved = savedTokens()

        val api = ConnectionApi(parsed)
        try {
            // Токены отправляются, только если по адресу действительно отвечает gateway.
            check(api.healthz()) { "По этому адресу отвечает не ai-hub gateway" }
            health = Check(true, "Gateway отвечает")
        } catch (e: IllegalStateException) {
            health = Check(false, e.message!!)
            return@run
        } catch (e: IOException) {
            health = Check(false, describe(e))
            return@run
        }
        for ((department, token) in all) {
            checks[department] = try {
                val quota = api.quota(department, token)
                val used = if (quota.shareTokens > 0) quota.usedTokens * 100 / quota.shareTokens else 0
                Check(true, "Токен принят, квота израсходована на $used%")
            } catch (e: IOException) {
                Check(false, describe(e))
            }
        }
    }

    fun wipe() = run("Стираю данные") {
        app.storage.wipe()
        hasEndpoint = false
        endpoint = ""
        typed.clear()
        checks.clear()
        health = null
        saved = emptySet()
        app.coding.forget()
        app.study.forget()
        app.daily.forget()
    }
}

class CodingModel(app: HubApp) : Model(app) {
    var projects by mutableStateOf<List<String>?>(null)
        private set
    var diaries by mutableStateOf<List<String>>(emptyList())
        private set
    var history by mutableStateOf<List<HistoryEntry>>(emptyList())
        private set
    var diary by mutableStateOf<OpenDiary?>(null)
    var result by mutableStateOf<TaskResult?>(null)

    // Форма задачи
    var project by mutableStateOf<String?>(null)
    var continued by mutableStateOf<String?>(null) // дневник, который продолжаем
    var instructions by mutableStateOf("")
    var files by mutableStateOf("")
    var execute by mutableStateOf(true)
    var apply by mutableStateOf(false)

    private fun api() = connected(Department.CODING, ::CodingApi)

    fun refresh() = run("Загружаю проекты") { load() }

    private suspend fun load() {
        history = app.storage.coding.history()
        val api = api()
        projects = api.projects()
        diaries = api.diaries().sortedDescending()
        if (project !in projects.orEmpty()) project = projects?.singleOrNull()
    }

    fun createProject(name: String) = run("Создаю проект") {
        api().createProject(name.trim())
        load()
        project = name.trim()
    }

    fun openDiary(id: String) = run("Открываю дневник") { diary = OpenDiary(id, id, api().diary(id)) }

    fun addEntry(id: String, section: String, text: String) = run("Записываю") {
        val api = api()
        api.addEntry(id, section, text.trim())
        diary = OpenDiary(id, id, api.diary(id))
    }

    fun runTask() = run("Задача выполняется. Это может занять несколько минут") {
        val project = requireNotNull(project) { "Выбери проект" }
        val text = instructions.trim()
        require(text.isNotEmpty() || continued != null) { "Опиши задачу" }
        // ID задаёт телефон: если связь оборвётся, дневник задачи всё равно можно найти.
        val id = continued ?: "phone-${LocalDateTime.now().format(TASK_ID)}"
        val request = TaskRequest(
            project = project,
            taskId = id,
            goal = text.takeIf { continued == null },
            instructions = text.takeIf { continued != null && it.isNotEmpty() },
            files = files.lines().map(String::trim).filter(String::isNotEmpty),
            execute = execute,
            apply = execute && apply,
        )
        val done = try {
            api().runTask(request)
        } catch (e: ApiException) {
            // Дневник сервер создаёт до вызова моделей, поэтому он мог уже появиться.
            if (e.status !in setOf(502, 503, 504)) throw e
            throw interrupted(id, e)
        } catch (e: IOException) {
            throw interrupted(id, e)
        }
        result = done
        app.storage.coding.remember("${done.project}: ${text.ifEmpty { done.taskId }.take(80)}", done.toMarkdown())
        instructions = ""
        continued = done.taskId
        load()
    }

    private fun interrupted(id: String, cause: IOException) = IllegalArgumentException(
        "${describe(cause)}\nЕсли сервер успел принять задачу, её ход записан в дневнике $id.", cause,
    )

    fun startNew() {
        continued = null
        result = null
        instructions = ""
    }

    fun continueTask(diary: OpenDiary) {
        continued = diary.id
        // Проект задачи записан в шапке дневника.
        project = Regex("(?m)^- Проект: (.+)$").find(diary.text)?.groupValues?.get(1)?.trim() ?: project
        result = null
        this.diary = null
    }

    fun export(): String = app.storage.coding.export()

    fun forget() {
        projects = null; diaries = emptyList(); history = emptyList(); diary = null; project = null
        startNew()
        files = ""
    }

    private companion object {
        val TASK_ID: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    }
}

class StudyModel(app: HubApp) : Model(app) {
    /** Возраст источников растёт и после загрузки, поэтому момент загрузки запоминается. */
    data class Loaded(val report: SyncReport, val at: Long)

    var subjects by mutableStateOf<List<Subject>?>(null)
        private set
    var level by mutableStateOf("")
        private set
    var subjectId by mutableStateOf<String?>(null)
    var sync by mutableStateOf<Loaded?>(null)
        private set
    /** Итог последнего опроса школы с этого экрана. */
    var lastRun by mutableStateOf<SyncReport?>(null)
        private set
    var quarantine by mutableStateOf<List<QuarantineEntry>>(emptyList())
        private set
    var step by mutableStateOf(app.storage.study.get(STEP)?.let { ApiJson.decodeFromString<Step>(it) })
        private set
    var answer by mutableStateOf("")
    var graded by mutableStateOf<Graded?>(null)
        private set
    var diary by mutableStateOf<OpenDiary?>(null)
    var history by mutableStateOf<List<HistoryEntry>>(emptyList())
        private set

    val subject get() = subjects?.find { it.id == subjectId }

    private fun api() = connected(Department.STUDY, ::StudyApi)

    fun refresh() = run("Загружаю предметы") {
        history = app.storage.study.history()
        val api = api()
        loadSubjects(api)
        loadSchool(api)
    }

    private suspend fun loadSubjects(api: StudyApi) {
        val loaded = api.subjects()
        level = loaded.level
        // Сначала предметы, по которым есть граф и можно заниматься.
        subjects = loaded.subjects.sortedBy { it.concepts.isEmpty() }
    }

    private suspend fun loadSchool(api: StudyApi) {
        sync = Loaded(api.syncStatus(), app.now())
        quarantine = api.quarantine()
    }

    fun runSync(force: Boolean) = run("Опрашиваю школу") {
        val api = api()
        lastRun = null
        lastRun = api.sync(force)
        loadSchool(api)
    }

    fun resolve(entry: QuarantineEntry, action: String, value: String?, remember: Boolean) = run("Сохраняю решение") {
        val api = api()
        api.resolve(Decision.of(entry, action, value, remember))
        loadSchool(api)
    }

    fun nextStep(subject: String, concept: String?) = run("Готовлю шаг. Это может занять пару минут") {
        val api = api()
        val next = api.step(subject, concept)
        setCurrent(next)
        if (next.status == "step") remember("${next.name}: exercice", next.toMarkdown())
        loadSubjects(api)
    }

    fun sendAnswer() = run("Проверяю ответ. Это может занять пару минут") {
        val current = requireNotNull(step)
        val text = answer.trim()
        require(text.isNotEmpty()) { "Напиши ответ" }
        val api = api()
        val result = try {
            api.answer(current, text)
        } catch (e: ApiException) {
            // Вопрос уже закрыт: ответ учтён раньше или запрошен другой шаг.
            if (e.status == 409 && "not pending" in e.detail) app.storage.study.put(STEP, null)
            throw e
        }
        graded = result
        remember("${current.name}: réponse", "$text\n\n${result.toMarkdown()}")
        if (result.status == "graded") {
            app.storage.study.put(STEP, null)
            answer = ""
        }
        loadSubjects(api)
    }

    fun openDiary(subject: String, concept: String, name: String) = run("Открываю дневник") {
        val text = requireNotNull(api().diary(subject, concept)) { "По теме «$name» ещё не было занятий" }
        diary = OpenDiary("$subject-$concept", name, text)
    }

    fun closeStep() {
        app.storage.study.put(STEP, null)
        step = null
        graded = null
        answer = ""
    }

    private fun setCurrent(next: Step) {
        app.storage.study.put(STEP, ApiJson.encodeToString(next))
        step = next
        graded = null
        answer = ""
    }

    private fun remember(title: String, text: String) {
        app.storage.study.remember(title, text)
        history = app.storage.study.history()
    }

    fun export(): String = app.storage.study.export()

    fun forget() {
        subjects = null; subjectId = null; sync = null; lastRun = null; quarantine = emptyList()
        step = null; graded = null; answer = ""; diary = null; history = emptyList()
    }

    private companion object {
        const val STEP = "step"
    }
}

class DailyModel(app: HubApp) : Model(app) {
    private val chat = DailyChat(app.storage.daily)

    var messages by mutableStateOf<List<Stored<DailyMessage>>>(emptyList())
        private set
    var partial by mutableStateOf<String?>(null) // ответ, который сейчас приходит
        private set
    var draft by mutableStateOf("")
    var attachment by mutableStateOf<Attachment?>(null)
        private set
    var factCheck by mutableStateOf(false)

    /** Удаляет просроченное с диска и с экрана. */
    fun reload() {
        messages = app.storage.daily.messages()
    }

    fun refresh() {
        app.scope.launch(Dispatchers.IO) { reload() }
    }

    fun attach(name: String, bytes: ByteArray) {
        error = null
        try {
            attachment = Attachment.parse(name, bytes)
        } catch (e: IllegalArgumentException) {
            error = e.message
        }
    }

    fun detach() {
        attachment = null
    }

    fun send() {
        val text = draft.trim()
        if (text.isEmpty() || busy != null) return
        run("Отвечаю") {
            val api = connected(Department.DAILY, ::DailyApi)
            val file = attachment
            draft = ""
            attachment = null
            partial = ""
            try {
                chat.send(api, text, file, factCheck) {
                    if (it.isEmpty()) reload() // вопрос сохранён, ответа ещё нет
                    partial = it
                }
            } finally {
                reload()
                partial = null
            }
        }
    }

    fun clear() = run("Удаляю") {
        app.storage.daily.clear()
        reload()
    }

    fun forget() {
        messages = emptyList(); partial = null; draft = ""; attachment = null
    }
}
