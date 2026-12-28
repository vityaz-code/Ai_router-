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

@Composable
fun AccountsScreen(model: AccountsModel, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val activity = LocalActivity.current
    DisposableEffect(Unit) {
        model.load()
        onDispose {
            model.forgetInput()
            // Экран закрыли - вход отменяется. Поворот или выгрузка экрана, пока открыт браузер, его не прерывают.
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && activity?.isChangingConfigurations != true) model.cancelSignIn()
        }
    }
    var school by rememberSaveable { mutableStateOf(false) }
    Page("Подключения", "Сохранённые ключи и пароли сервер не показывает: только статус.") {
        Action("← Назад", onClick = onClose)
        Section("ADMIN_TOKEN") {
            if (model.hasToken) {
                Muted("Сохранён на этом телефоне и зашифрован отдельным ключом.")
                Action("Обновить статусы", enabled = model.busy == null, onClick = model::load)
                SlideToConfirm("Убрать с телефона", enabled = model.busy == null, onConfirm = model::removeToken)
            } else {
                Muted("Отдельный токен из .env на сервере. Токены отделов здесь не подходят.")
                SecretInput(model.typedToken, "ADMIN_TOKEN") { model.typedToken = it }
                Primary("Войти", model.busy == null && model.typedToken.isNotBlank(), onClick = model::saveToken)
            }
            if (model.active == null) Status(model)
        }
        val connections = model.connections ?: return@Page
        Choice(listOf(false to "Модели", true to "Школа"), school) { school = it }
        if (school) for (item in School.entries) {
            val status = connections.study[item.id] ?: continue
            Target(
                model, item, item.title, Form.of(item), status.configured == true, { status.source == "app" },
                { model.save(item, it) }, { model.test(item) },
            ) { SchoolRow(status) }
        } else for (item in Provider.entries) {
            val status = connections.providers[item.id] ?: continue
            Target(
                model, item, item.title, Form.of(item), status.configured, { status.holds(it) },
                { model.save(item, it) }, { model.test(item) },
            ) { ProviderRows(status) }
        }
    }
}

/** Карточка одного подключения: статус, форма, кнопки и итог последнего действия. */
@Composable
private fun Target(
    model: AccountsModel, target: Any, title: String, forms: List<Form>, configured: Boolean, replaces: (Form) -> Boolean,
    onSave: (Form) -> Unit, onTest: () -> Unit, status: @Composable () -> Unit,
) = Section(title) {
    var form by rememberSaveable(title) { mutableStateOf(forms.first()) }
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
    val ready = free && model.complete(target, form)
    // Введённое с телефона нельзя прочитать обратно, поэтому замена требует жеста. Первая запись - нет.
    if (replaces(form)) SlideToConfirm("Сдвинь, чтобы заменить", enabled = ready) { onSave(form) }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!replaces(form)) Primary("Сохранить", ready, wide = false) { onSave(form) }
        Secondary("Проверить", free && configured, onTest)
    }
    if (model.active == target) Status(model)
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
        val ready = free && listOf("client_id", "client_secret").none { id -> model.value(target, form.fields.first { it.name == id }).isBlank() }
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
