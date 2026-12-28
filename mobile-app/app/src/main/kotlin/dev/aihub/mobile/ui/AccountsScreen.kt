package dev.aihub.mobile.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.aihub.core.Department
import dev.aihub.core.Form
import dev.aihub.core.Provider
import dev.aihub.core.ProviderStatus
import dev.aihub.core.School
import dev.aihub.core.SchoolStatus
import dev.aihub.core.SignInKind
import dev.aihub.core.SignInWay
import dev.aihub.mobile.AccountsModel
import dev.aihub.mobile.ConnectionModel
import dev.aihub.mobile.openPage
import java.time.OffsetDateTime

private val STATUS = mapOf(
    "ok" to "работает",
    "unchecked" to "сохранено, проверки ещё не было",
    "rate_limit" to "лимит провайдера исчерпан",
    "unavailable" to "не отвечает",
    "invalid_response" to "неожиданный ответ",
    "auth_error" to "вход отклонён",
    "not_configured" to "не настроено",
    "router_unavailable" to "сервер отдела не ответил",
)

/** Платформы в том порядке, в каком они стоят на экране «Связь». */
val MODELS: List<Any> = Provider.entries
val SCHOOLS: List<Any> = listOf(School.CLASSROOM, School.IMAP, School.PRONOTE)

fun titleOf(target: Any) = if (target is Provider) target.title else (target as School).title
fun idOf(target: Any) = if (target is Provider) target.id else (target as School).id
fun firstForm(target: Any) = if (target is Provider) Form.of(target).first() else Form.of(target as School).first()
fun platformOf(id: String?): Any? = (MODELS + SCHOOLS).find { idOf(it) == id }

/** Статус одним словом. null - сервер ещё не спрашивали. */
fun AccountsModel.summary(target: Any): String? {
    val all = connections ?: return null
    val status = if (target is Provider) {
        val rows = all.providers[target.id]?.rows.orEmpty()
        rows.firstOrNull { it.account.status == "ok" }?.account?.status ?: rows.firstOrNull()?.account?.status ?: all.providers[target.id]?.status
    } else {
        all.study[idOf(target)]?.status
    }
    return STATUS[status] ?: status
}

/** Форма одной платформы: вход на её сайте, поля и статус на сервере. */
@Composable
fun AccountsScreen(model: AccountsModel, connection: ConnectionModel, target: Any, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val activity = LocalActivity.current
    DisposableEffect(Unit) {
        model.enter()
        onDispose {
            model.forgetInput()
            // Экран закрыли - вход отменяется. Поворот или выгрузка экрана, пока открыт браузер, его не прерывают.
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && activity?.isChangingConfigurations != true) model.cancelSignIn()
        }
    }
    Page(titleOf(target), SignInWay.brief(target)) {
        Action("← Назад", onClick = onClose)
        val provider = model.connections?.providers?.get(idOf(target))
        val school = model.connections?.study?.get(idOf(target))
        if (target is Provider) Target(
            model, target, Form.of(target), provider?.configured == true, { provider?.holds(it) == true },
            { model.save(target, it) }, { model.test(target) }, { provider?.let { ProviderRows(it) } },
        ) { AdminToken(model, connection) }
        else if (target is School) Target(
            model, target, Form.of(target), school?.configured == true, { school?.source == "app" },
            { model.save(target, it) }, { model.test(target) }, { school?.let { SchoolRow(it) } },
        ) { AdminToken(model, connection) }
        Status(model)
    }
}

/** Без ADMIN_TOKEN сервер не примет подключение. Спрашивается один раз, на том же экране, чтобы не потерять введённый ключ. */
@Composable
fun AdminToken(model: AccountsModel, connection: ConnectionModel, askAddress: Boolean = !connection.hasEndpoint) {
    if (model.hasToken) {
        if (model.connections == null) Action("Загрузить статусы", enabled = model.busy == null, onClick = model::load)
        return
    }
    Section("Доступ к серверу") {
        Muted("Подключения хранит твой сервер. Чтобы записать туда ключ, один раз введи ADMIN_TOKEN из .env. Токены отделов здесь не подходят.")
        if (askAddress) EndpointInput(connection)
        SecretInput(model.typedToken, "ADMIN_TOKEN") { model.typedToken = it }
        Secondary("Войти", model.busy == null && model.typedToken.isNotBlank(), onClick = model::saveToken)
    }
}

/** Статус, вход на сайте, поля и кнопки. access - запрос ADMIN_TOKEN, пока его нет. */
@Composable
private fun Target(
    model: AccountsModel, target: Any, forms: List<Form>, configured: Boolean, replaces: (Form) -> Boolean,
    onSave: (Form) -> Unit, onTest: () -> Unit, status: @Composable () -> Unit, access: @Composable () -> Unit,
) = Section {
    var form by rememberSaveable(idOf(target)) { mutableStateOf(forms.first()) }
    status()
    if (forms.size > 1) Choice(forms.map { it to it.title }, form) { form = it }
    val free = model.busy == null
    // Ключ сначала берут на сайте. Для остальных способов сайту или Google нужны поля, поэтому вход под ними.
    val siteFirst = SignInWay.of(target, form).kind == SignInKind.PASTE
    if (siteFirst) SignIn(model, target, form, free, replaces(form))
    for (field in form.fields) {
        if (field.secret) SecretInput(model.value(target, field), field.label) { model.type(target, field, it) }
        else Input(model.value(target, field), field.label) { model.type(target, field, it) }
    }
    if (!siteFirst) SignIn(model, target, form, free, replaces(form))
    access()
    // Пока статус не известен, нельзя понять, заменит ли запись прежний ключ.
    val ready = free && model.connections != null && model.complete(target, form)
    // Введённое с телефона нельзя прочитать обратно, поэтому замена требует жеста. Первая запись - нет.
    if (replaces(form)) SlideToConfirm("Сдвинь, чтобы заменить", enabled = ready) { onSave(form) }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!replaces(form)) Primary("Сохранить", ready, wide = false) { onSave(form) }
        Secondary("Проверить", free && configured, onClick = onTest)
    }
}

/** Вход или регистрация на сайте платформы. Подпись честно говорит, что вернётся оттуда само, а что нет. */
@Composable
private fun SignIn(model: AccountsModel, target: Any, form: Form, free: Boolean, replaces: Boolean) {
    val context = LocalActivity.current ?: LocalContext.current
    val way = SignInWay.of(target, form)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(way.kind.title)
        Muted(way.note)
    }
    val open = { url: String -> openPage(context, url) }
    val handoff = model.handoff?.takeIf { it.target == target && it.form == form }
    if (handoff?.waiting == true) {
        Notice("Жду ответа Google, не больше 10 минут. После разрешения нажми «Вернуться в ai-hub» или закрой вкладку.")
        Action("Отменить вход", onClick = model::cancelSignIn)
        return
    }
    if (way.kind == SignInKind.OAUTH) {
        val ready = free && model.connections != null && listOf("client_id", "client_secret").none { id -> model.value(target, form.fields.first { it.name == id }).isBlank() }
        if (replaces) SlideToConfirm("Сдвинь, чтобы войти заново", enabled = ready) { model.signInWithGoogle(target, form, open) }
        else Secondary(way.action!!, ready) { model.signInWithGoogle(target, form, open) }
        Action("Создать OAuth client в Google Cloud") { model.openSite(target, form, SignInWay.GOOGLE_CLIENTS, open) }
    } else if (way.action != null) {
        val page = way.page ?: SignInWay.schoolPage(model.value(target, form.fields.first { it.name == "url" }))
        Secondary(way.action!!, page != null) { model.openSite(target, form, page!!, open) }
    }
    if (handoff != null) {
        Notice("Страница открыта в браузере. Сюда она ничего не передаст: вернись и впиши данные в форму.")
        Action("Я вернулся", onClick = model::cancelSignIn)
    }
}

/** На сервере уже есть такой же ключ, введённый с телефона. */
private fun ProviderStatus.holds(form: Form) =
    rows.any { it.account.source == "app" && (it.account.kind == "oauth") == (form == Form.GOOGLE_OAUTH) }

@Composable
private fun ProviderRows(status: ProviderStatus) {
    if (status.rows.isEmpty() && status.unreachable.isEmpty()) StatusRow("not_configured", "Ключа нет")
    for ((account, departments) in status.rows) {
        val origin = if (account.source == "app") "С телефона" else ".env, ${account.name}"
        val kind = if (account.kind == "oauth") " OAuth" else ""
        val scope = if (departments.size == Department.entries.size) null else "только ${departments.joinToString()}"
        StatusRow(account.status, "$origin$kind ${account.hint}", account.detail, account.updatedAt, scope)
    }
    if (status.unreachable.isNotEmpty()) StatusRow("router_unavailable", status.unreachable.joinToString())
}

@Composable
private fun SchoolRow(status: SchoolStatus) {
    val origin = if (status.source == "app") "С телефона" else ".env"
    val title = if (status.configured == true) "$origin, ${status.hint}" else "Вход"
    StatusRow(status.status, title, status.detail, status.updatedAt)
}

@Composable
private fun StatusRow(status: String, title: String, detail: String? = null, updatedAt: String? = null, scope: String? = null) =
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (status != "unchecked" && status != "not_configured") Mark(status == "ok")
        Column {
            Text("$title: ${STATUS[status] ?: status}", style = MaterialTheme.typography.bodyLarge)
            val saved = updatedAt?.let { "изменено ${time(OffsetDateTime.parse(it).toInstant().toEpochMilli())}" }
            val more = listOfNotNull(detail.takeIf { status != "ok" }, scope, saved)
            if (more.isNotEmpty()) Muted(more.joinToString(", "))
        }
    }
