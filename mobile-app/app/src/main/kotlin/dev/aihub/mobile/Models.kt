package dev.aihub.mobile

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.aihub.core.ActiveTimer
import dev.aihub.core.Admin
import dev.aihub.core.AdminApi
import dev.aihub.core.ApiException
import dev.aihub.core.ApiJson
import dev.aihub.core.Attachment
import dev.aihub.core.Boss
import dev.aihub.core.BossResult
import dev.aihub.core.CodingApi
import dev.aihub.core.ConnectionApi
import dev.aihub.core.Connections
import dev.aihub.core.Cours
import dev.aihub.core.DailyApi
import dev.aihub.core.DailyChat
import dev.aihub.core.DailyMessage
import dev.aihub.core.Decision
import dev.aihub.core.Department
import dev.aihub.core.Endpoint
import dev.aihub.core.FLAW_HUNT
import dev.aihub.core.Field
import dev.aihub.core.Form
import dev.aihub.core.GoogleGrant
import dev.aihub.core.GoogleSignIn
import dev.aihub.core.GradeReport
import dev.aihub.core.Graded
import dev.aihub.core.HistoryEntry
import dev.aihub.core.KeyUnavailable
import dev.aihub.core.LessonDecision
import dev.aihub.core.PendingTask
import dev.aihub.core.Provider
import dev.aihub.core.ProviderStatus
import dev.aihub.core.QuarantineEntry
import dev.aihub.core.Readiness
import dev.aihub.core.STANDARD
import dev.aihub.core.School
import dev.aihub.core.SchoolStatus
import dev.aihub.core.SignInError
import dev.aihub.core.SignInState
import dev.aihub.core.SkillTree
import dev.aihub.core.Step
import dev.aihub.core.Stored
import dev.aihub.core.StudyApi
import dev.aihub.core.Subject
import dev.aihub.core.SyncReport
import dev.aihub.core.TaskRequest
import dev.aihub.core.TaskResult
import dev.aihub.core.Telemetry
import dev.aihub.core.Token
import dev.aihub.core.describe
import dev.aihub.core.toMarkdown
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Дневник, открытый для чтения. */
data class OpenDiary(val id: String, val title: String, val text: String)

/** Для чтения при создании моделей: сбой Keystore не должен ронять запуск. */
internal fun <T> ifKeyWorks(read: () -> T?): T? = try {
    read()
} catch (_: KeyUnavailable) {
    null
}

/** Один запрос за раз, ошибка - текстом. Запись на диск и разбор ответов - вне главного потока. */
abstract class Model(protected val app: HubApp) {
    var busy by mutableStateOf<String?>(null)
        private set
    var error by mutableStateOf<String?>(null)

    private var job: Job? = null

    /** Отменяет запрос и ждёт, пока он допишет своё. Вызывать из главного потока. */
    open suspend fun stop() {
        job?.cancelAndJoin()
        busy = null // отменённая до старта корутина сюда сама не дошла бы
    }

    protected fun run(label: String, block: suspend () -> Unit) {
        if (busy != null || app.wiping) return
        busy = label
        error = null
        job = app.scope.launch {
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
    /** Токены могут быть на месте, но прочитать их сейчас нельзя. */
    var keysUnavailable by mutableStateOf(false)
        private set
    var saved by mutableStateOf(savedTokens())
        private set
    var health by mutableStateOf<Check?>(null)
        private set
    val checks = mutableStateMapOf<Department, Check>()

    var hasEndpoint by mutableStateOf(app.storage.endpoint != null)
        private set

    /** Состояние Compose, а не чтение с диска: от него зависит доступность вкладок. */
    val ready get() = hasEndpoint && saved.isNotEmpty()

    private fun savedTokens(): Set<Department> {
        var failed = false
        val found = Department.entries.filter {
            try {
                app.storage.token(it) != null
            } catch (_: KeyUnavailable) {
                failed = true
                false
            }
        }
        keysUnavailable = failed
        return found.toSet()
    }

    fun readKeysAgain() {
        saved = savedTokens()
    }

    /** Экран закрыт: недописанные токены не остаются в памяти. */
    fun forgetInput() = typed.clear()

    /** Адрес без токенов отделов: хватает для подключений платформ. Сохраняется, только если там gateway. */
    suspend fun saveEndpoint(): Endpoint {
        val parsed = Endpoint.parse(endpoint)
        check(ConnectionApi(parsed).healthz()) { "По этому адресу отвечает не ai-hub gateway" }
        app.storage.endpoint = parsed
        endpoint = parsed.toString()
        hasEndpoint = true
        return parsed
    }

    fun saveAndCheck() {
        val entered = typed.toMap() // уйти с экрана можно и до начала проверки
        run("Проверяю подключение") { saveAndCheck(entered) }
    }

    private suspend fun saveAndCheck(entered: Map<Department, String>) {
        health = null
        checks.clear()
        val parsed = Endpoint.parse(endpoint)
        val fresh = entered.filterValues { it.isNotBlank() }.mapValues { (department, text) ->
            try {
                Token.parse(text)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("${department.title}: ${e.message}")
            }
        }
        val all = Department.entries.mapNotNull { d -> (fresh[d] ?: ifKeyWorks { app.storage.token(d) })?.let { d to it } }.toMap()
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
            return
        } catch (e: IOException) {
            health = Check(false, describe(e))
            return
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
        val models = listOf(app.accounts, app.coding, app.study, app.languages, app.feed, app.portrait, app.daily)
        try {
            // Сначала останавливаются все отделы: иначе ответ, пришедший позже, снова лёг бы на диск.
            withContext(Dispatchers.Main) {
                app.wiping = true
                models.forEach { it.stop() }
            }
            erase()
        } finally {
            withContext(NonCancellable + Dispatchers.Main) { app.wiping = false }
        }
    }

    private fun erase() {
        app.storage.wipe()
        runCatching { app.forgetKeys() } // данных уже нет, поэтому сбой Keystore не страшен
        keysUnavailable = false
        hasEndpoint = false
        endpoint = ""
        typed.clear()
        checks.clear()
        health = null
        saved = emptySet()
        app.accounts.forget()
        app.coding.forget()
        app.study.forget()
        app.languages.forget()
        app.feed.forget()
        app.portrait.forget()
        app.daily.forget()
    }
}

/** Подключения сервера: ключи моделей и школьные входы. Введённое хранится только в памяти до отправки. */
class AccountsModel(app: HubApp) : Model(app) {
    var typedToken by mutableStateOf("")
    var hasToken by mutableStateOf(ifKeyWorks { app.storage.token(Admin) } != null)
        private set
    var connections by mutableStateOf<Connections?>(null)
        private set

    /** Карточка, к которой относятся busy и error: Provider, School или null для всего экрана. */
    var active by mutableStateOf<Any?>(null)
        private set
    private val typed = mutableStateMapOf<Pair<Any, String>, String>()

    /** Открыта страница платформы, человек сейчас в браузере. waiting - ответ придёт в приложение сам. */
    data class Handoff(val target: Any, val form: Form, val waiting: Boolean)

    var handoff by mutableStateOf<Handoff?>(null)
        private set
    private var signIn: Job? = null
    private var returnState: SignInState? = null
    /** Экран открыт: только тогда введённое можно держать в памяти. */
    private var shown = false

    fun value(target: Any, field: Field) = typed[target to field.name].orEmpty()
    fun type(target: Any, field: Field, value: String) {
        typed[target to field.name] = value
    }

    fun complete(target: Any, form: Form) = form.complete(values(target, form))
    private fun values(target: Any, form: Form) = form.fields.associate { it.name to value(target, it) }

    private fun api(token: Token? = app.storage.token(Admin)): AdminApi {
        val endpoint = app.storage.endpoint
        require(endpoint != null && token != null) { "Укажи адрес gateway и ADMIN_TOKEN" }
        return AdminApi(endpoint, token)
    }

    private fun act(target: Any?, label: String, block: suspend () -> Unit) {
        if (busy != null) return
        active = target
        run(label, block)
    }

    /** Токен сохраняется, только если gateway его принял. */
    fun saveToken() = act(null, "Проверяю ADMIN_TOKEN") {
        val token = Token.parse(typedToken)
        require(Department.entries.none { ifKeyWorks { app.storage.token(it) }?.value == token.value }) {
            "Это токен отдела. ADMIN_TOKEN - отдельный, из .env на сервере"
        }
        // Токен уходит, только если по адресу действительно отвечает gateway.
        if (app.storage.endpoint == null) app.connection.saveEndpoint()
        connections = api(token).connections()
        app.storage.setToken(Admin, token)
        typedToken = ""
        hasToken = true
    }

    /** Открыта форма платформы. */
    fun enter() {
        shown = true
        if (connections == null && error == null) load()
    }

    fun load() {
        if (hasToken) act(null, "Загружаю статусы") { connections = api().connections() }
    }

    fun save(provider: Provider, form: Form) = act(provider, "Сохраняю") {
        update(provider, api().save(provider, form.body(values(provider, form))))
        clear(provider, form)
    }

    fun save(school: School, form: Form) = act(school, "Сохраняю") {
        update(school, api().save(school, form.body(values(school, form))))
        clear(school, form)
    }

    fun test(provider: Provider) = act(provider, "Проверяю ключ") { update(provider, api().test(provider)) }

    fun test(school: School) = act(school, "Проверяю вход") { update(school, api().test(school)) }

    /** Открывает страницу платформы. Ключ оттуда человек принесёт сам. */
    fun openSite(target: Any, form: Form, url: String, open: (String) -> Boolean) {
        cancelSignIn()
        val opened = open(url)
        if (opened) handoff = Handoff(target, form, waiting = false)
        if (busy != null) return // итог идущего запроса важнее
        active = target
        error = if (opened) null else NO_BROWSER
    }

    /** Вход Google: ждёт ответа браузера до 10 минут, меняет код на refresh token и отдаёт его серверу. */
    fun signInWithGoogle(target: Any, form: Form, open: (String) -> Boolean) {
        if (busy != null || app.wiping) return
        cancelSignIn()
        active = target
        error = null
        val input = values(target, form)
        val waiting = Handoff(target, form, waiting = true)
        handoff = waiting
        signIn = app.scope.launch {
            try {
                withContext(Dispatchers.IO) { GoogleSignIn(form, input, app::elapsed, app.googleTokenUrl) }.use { google ->
                    returnState = google.state
                    if (!open(google.page.toString())) throw SignInError(NO_BROWSER)
                    val code = google.awaitCode()
                    handoff = null
                    while (busy != null) delay(100) // обновление статусов не должно съесть вход
                    act(target, "Завершаю вход") { finish(target, form, google.exchange(code)) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                active = target
                error = describe(e)
            } finally {
                if (handoff === waiting) handoff = null
            }
        }
    }

    private suspend fun finish(target: Any, form: Form, grant: GoogleGrant) {
        try {
            val body = form.body(grant.values)
            if (target is Provider) update(target, api().save(target, body)) else update(target as School, api().save(target, body))
            clear(target, form)
        } catch (e: IOException) {
            // Google уже выдал токен, второй раз входить незачем. Если экран закрыт, секрет не остаётся.
            withContext(Dispatchers.Main) { if (shown) form.fields.forEach { typed[target to it.name] = grant.values[it.name].orEmpty() } }
            throw e
        }
    }

    /** Ссылка возврата. Чужая, просроченная или использованная не делает ничего. */
    fun returned(uri: String?): Boolean {
        val known = returnState?.accepts(uri) == true
        if (known) returnState = null
        return known
    }

    /** "Я вернулся", "Отмена" или уход с экрана. */
    fun cancelSignIn() {
        signIn?.cancel()
        signIn = null
        returnState = null
        handoff = null
    }

    override suspend fun stop() {
        val running = signIn
        cancelSignIn()
        running?.join()
        super.stop()
    }

    private fun clear(target: Any, form: Form) = form.fields.forEach { typed.remove(target to it.name) }

    private fun update(provider: Provider, status: ProviderStatus) {
        connections = connections?.let { it.copy(providers = it.providers + (provider.id to status)) }
    }

    private fun update(school: School, status: SchoolStatus) {
        connections = connections?.let { it.copy(study = it.study + (school.id to status)) }
    }

    /** Экран закрыт: недописанные секреты не остаются в памяти. */
    fun forgetInput() {
        shown = false
        typed.clear()
        typedToken = ""
        error = null
    }

    fun removeToken() {
        app.storage.setToken(Admin, null)
        cancelSignIn()
        forget()
    }

    fun forget() {
        forgetInput()
        hasToken = false
        connections = null
    }

    private companion object {
        const val NO_BROWSER = "На телефоне нет браузера. Открой сайт на другом устройстве и впиши данные вручную."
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

    /** Задача, ответ на которую не дошёл: его ещё можно забрать с сервера. */
    var pending by mutableStateOf(
        ifKeyWorks { app.storage.coding.get(PENDING) }?.let { ApiJson.decodeFromString<PendingTask>(it) },
    )
        private set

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
            runId = UUID.randomUUID().toString(),
        )
        val since = app.storage.coding.generation
        setPending(PendingTask(id, request.runId!!, text), since)
        val done = try {
            api().runTask(request)
        } catch (e: ApiException) {
            // Дневник сервер создаёт до вызова моделей, поэтому он мог уже появиться.
            if (e.status !in setOf(502, 503, 504)) {
                setPending(null, since)
                throw e
            }
            throw interrupted(id, e)
        } catch (e: IOException) {
            throw interrupted(id, e)
        }
        accept(done, text, since)
    }

    private suspend fun accept(done: TaskResult, text: String, since: Int) {
        result = done
        app.storage.coding.remember("${done.project}: ${text.ifEmpty { done.taskId }.take(80)}", done.toMarkdown(), since)
        setPending(null, since)
        if (instructions.trim() == text) instructions = ""
        continued = done.taskId
        load()
    }

    private fun setPending(task: PendingTask?, since: Int) {
        app.storage.coding.put(PENDING, task?.let { ApiJson.encodeToString(it) }, since)
        pending = task
    }

    private fun interrupted(id: String, cause: IOException) = IllegalArgumentException(
        "${describe(cause)}\nЕсли сервер успел принять задачу, он её доделает, а её ход записан в дневнике $id.", cause,
    )

    /** Сервер хранит последний полный ответ, поэтому код не пропадает вместе со связью. */
    fun takeResult() = run("Забираю результат") {
        val task = pending ?: return@run
        val since = app.storage.coding.generation
        val state = api().task(task.taskId)
        val done = state?.result?.takeIf { it.runId == task.runId }
        if (done != null) return@run accept(done, task.text, since)
        require(state?.running != true) { "Задача ещё выполняется. Повтори через минуту." }
        setPending(null, since)
        throw IllegalArgumentException(
            if (state == null) "Сервер эту задачу не получил. Запусти её ещё раз."
            else "Задача завершилась без ответа. Подробности в дневнике ${task.taskId}.",
        )
    }

    /** Последний полный ответ по задаче из дневника, с содержимым файлов. */
    fun openResult(id: String) = run("Загружаю результат") {
        result = requireNotNull(api().task(id)?.result) { "Полного ответа по этой задаче на сервере нет" }
        diary = null
    }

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
        pending = null
    }

    private companion object {
        const val PENDING = "pending"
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
    var step by mutableStateOf(storedStep())
        private set
    var answer by mutableStateOf("")
    var graded by mutableStateOf<Graded?>(null)
        private set
    var diary by mutableStateOf<OpenDiary?>(null)
    var history by mutableStateOf<List<HistoryEntry>>(emptyList())
        private set

    var activity by mutableStateOf(STANDARD)
    /** Flaw Hunt: какой тип ошибки выбрал ученик. */
    var errorTag by mutableStateOf<String?>(null)
    var hint by mutableStateOf<String?>(null)
        private set
    /** Просили поиск ошибки, но тема новая, и сервер начал с обычного шага. */
    var tooEarly by mutableStateOf(false)
        private set
    /** null и у старого сервера: без телеметрии занятия работают как раньше. */
    var telemetry by mutableStateOf<Telemetry?>(null)
        private set
    var tree by mutableStateOf<SkillTree?>(null)
        private set
    var boss by mutableStateOf<Boss?>(null)
        private set
    var bossEndsAt by mutableLongStateOf(0) // по часам app.elapsed()
        private set
    var bossAnswer by mutableStateOf("")
    var bossResult by mutableStateOf<BossResult?>(null)
        private set
    /** null и у старого сервера. */
    var readiness by mutableStateOf<Readiness?>(null)
        private set
    var cours by mutableStateOf<Cours?>(null)
        private set
    /** Предмет и темы школьной контрольной, к которой готовит пробная. */
    var bossTopics by mutableStateOf<Pair<String, List<String>>?>(null)
    val timer = ActiveTimer(app::elapsed)

    val subject get() = subjects?.find { it.id == subjectId }

    private fun storedStep() = ifKeyWorks { app.storage.study.get(STEP) }?.let { ApiJson.decodeFromString<Step>(it) }

    private fun api() = connected(Department.STUDY, ::StudyApi)

    fun refresh() = run("Загружаю предметы") {
        if (step == null) step = storedStep() // при запуске Keystore мог не ответить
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
        telemetry = try {
            api.telemetry()
        } catch (e: ApiException) {
            if (e.status == 404) null else throw e
        }
        tree?.let { tree = api.tree(it.subject) } // открытая карта не должна отставать
        loadReadiness(api)
    }

    private suspend fun loadReadiness(api: StudyApi) {
        try {
            readiness = api.readiness()
            cours = api.cours()
        } catch (e: ApiException) {
            if (e.status != 404) throw e
            readiness = null
            cours = null
        }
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
        loadReadiness(api)
    }

    fun resolveLesson(decision: LessonDecision) = run("Сохраняю решение") {
        val api = api()
        api.resolveLesson(decision)
        loadReadiness(api)
    }

    /** onSaved очищает форму: при ошибке введённое остаётся. */
    fun saveGrade(report: GradeReport, onSaved: () -> Unit) = run("Сохраняю оценку") {
        val api = api()
        api.saveGrade(report)
        onSaved()
        loadSubjects(api)
    }

    fun resolve(entry: QuarantineEntry, action: String, value: String?, remember: Boolean) = run("Сохраняю решение") {
        val api = api()
        api.resolve(Decision.of(entry, action, value, remember))
        loadSchool(api)
    }

    fun nextStep(subject: String, concept: String?, kind: String = activity, ignoreFatigue: Boolean = false) = run("Готовлю шаг. Это может занять пару минут") {
        val api = api()
        val since = app.storage.study.generation
        val next = api.step(subject, concept, kind, ignoreFatigue)
        setCurrent(next, since)
        tooEarly = kind == FLAW_HUNT && next.status == "step" && next.activity == STANDARD
        if (next.stepId != null) timer.start()
        when (next.status) {
            "step" -> remember("${next.name}: exercice", next.toMarkdown(), since)
            "not_in_program" -> remember("${next.name}: hors programme", next.toMarkdown(), since)
        }
        loadSubjects(api)
    }

    fun sendAnswer() = run("Проверяю ответ. Это может занять пару минут") {
        val current = requireNotNull(step)
        val text = answer.trim()
        require(text.isNotEmpty()) { "Напиши ответ" }
        require(current.errorTags == null || errorTag != null) { "Выбери тип ошибки" }
        val api = api()
        val since = app.storage.study.generation
        val result = try {
            api.answer(current, text, timer.elapsed, errorTag.takeIf { current.errorTags != null })
        } catch (e: ApiException) {
            // Вопрос уже закрыт: ответ учтён раньше или запрошен другой шаг.
            if (e.status == 409 && "not pending" in e.detail) app.storage.study.put(STEP, null, since)
            throw e
        }
        graded = result
        remember("${current.name}: réponse", "$text\n\n${result.toMarkdown()}", since)
        if (result.status == "graded") {
            timer.stop()
            app.storage.study.put(STEP, null, since)
            answer = ""
        }
        loadSubjects(api)
    }

    fun showHint() = run("Открываю подсказку") { hint = api().hint(requireNotNull(step)).hint }

    fun openTree(subject: String) = run("Загружаю карту") { tree = api().tree(subject) }

    /** Отсчёт ведёт сервер, телефон показывает остаток, полученный вместе с заданием. */
    fun startBoss(subject: String, ignoreFatigue: Boolean = false) = run("Готовлю контрольную. Это может занять пару минут") {
        val since = app.storage.study.generation
        val next = api().boss(subject, ignoreFatigue, bossTopics?.takeIf { it.first == subject }?.second.orEmpty())
        if (next.bossId != boss?.bossId) bossAnswer = ""
        boss = next
        bossResult = null
        bossEndsAt = app.elapsed() + next.secondsLeft * 1000
        if (next.status == "boss") remember("Контрольная: ${subjectName(subject)}", next.question.orEmpty(), since)
    }

    fun sendBoss() = run("Проверяю контрольную. Это может занять пару минут") {
        val current = requireNotNull(boss)
        val text = bossAnswer.trim()
        require(text.isNotEmpty()) { "Напиши ответ" }
        val api = api()
        val since = app.storage.study.generation
        val result = api.answerBoss(current, text)
        bossResult = result
        remember("Контрольная: ${subjectName(current.subject)}, ответ", "$text\n\n${result.toMarkdown(current.names)}", since)
        if (result.status == "graded") bossAnswer = ""
        loadSubjects(api)
    }

    fun closeBoss() {
        boss = null; bossResult = null; bossAnswer = ""
    }

    fun subjectName(id: String) = subjects?.find { it.id == id }?.name ?: id

    fun openDiary(subject: String, concept: String, name: String) = run("Открываю дневник") {
        val text = requireNotNull(api().diary(subject, concept)) { "По теме «$name» ещё не было занятий" }
        diary = OpenDiary("$subject-$concept", name, text)
    }

    fun closeStep() {
        app.storage.study.put(STEP, null)
        timer.stop()
        step = null
        hint = null
        errorTag = null
        graded = null
        answer = ""
    }

    private fun setCurrent(next: Step, since: Int) {
        // Совет отдохнуть и "пробелов нет" верны только сейчас, после перезапуска они устареют.
        val lasting = next.status != "rest" && next.status != "no_gaps"
        app.storage.study.put(STEP, ApiJson.encodeToString(next).takeIf { lasting }, since)
        step = next
        hint = null
        errorTag = null
        graded = null
        answer = ""
    }

    private fun remember(title: String, text: String, since: Int) {
        app.storage.study.remember(title, text, since)
        history = app.storage.study.history()
    }

    fun export(): String = app.storage.study.export()

    fun forget() {
        subjects = null; subjectId = null; sync = null; lastRun = null; quarantine = emptyList()
        step = null; graded = null; answer = ""; diary = null; history = emptyList()
        activity = STANDARD; hint = null; errorTag = null; telemetry = null; tree = null; tooEarly = false
        readiness = null; cours = null; bossTopics = null
        timer.stop()
        closeBoss()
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
    /** Запрос с историей не поместился в квоту, а один вопрос ещё может поместиться. */
    var offerWithoutHistory by mutableStateOf(false)
        private set

    /** Удаляет просроченное с диска и с экрана. */
    @Synchronized
    fun reload() {
        try {
            messages = app.storage.daily.messages()
            if (error == KeyUnavailable.TEXT) error = null
        } catch (e: KeyUnavailable) {
            error = describe(e)
        }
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

    fun send(history: Boolean = true) {
        val text = draft.trim()
        if (text.isEmpty() || busy != null) return
        offerWithoutHistory = false
        run("Отвечаю") {
            val api = connected(Department.DAILY, ::DailyApi)
            val file = attachment
            draft = ""
            attachment = null
            partial = ""
            val hadHistory = messages.any { !it.value.failed }
            try {
                chat.send(api, text, file, factCheck, history, api::freeTokens) {
                    if (it.isEmpty()) reload() // вопрос сохранён, ответа ещё нет
                    partial = it
                }
            } catch (e: ApiException) {
                if (e.status == 429) { // вопрос возвращается в поле ввода
                    draft = listOf(text, draft).filter(String::isNotBlank).joinToString("\n\n")
                    attachment = attachment ?: file
                    offerWithoutHistory = history && hadHistory
                }
                throw e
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

    @Synchronized
    fun forget() {
        messages = emptyList(); partial = null; draft = ""; attachment = null; offerWithoutHistory = false
    }
}
