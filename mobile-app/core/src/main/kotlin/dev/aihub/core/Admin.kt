package dev.aihub.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Повторяет /v1/admin/* из gateway/app.py и router/admin.py. Сервер не возвращает секреты,
// поэтому и полей для них здесь нет: только статус и маска.

enum class Provider(val id: String, val title: String) {
    ANTHROPIC("anthropic", "Claude"),
    OPENAI("openai", "ChatGPT / OpenAI"),
    GEMINI("gemini", "Gemini"),
}

enum class School(val id: String, val title: String) {
    PRONOTE("pronote", "PRONOTE"),
    CLASSROOM("classroom", "Google Classroom"),
    IMAP("imap", "Gmail и другая почта"),
}

@Serializable
data class ProviderAccount(
    val name: String,
    val source: String, // app - введён с телефона, env - из .env на сервере
    val kind: String, // api_key | oauth
    val hint: String,
    val status: String,
    val detail: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
)

@Serializable
data class ProviderPart(val status: String, val accounts: List<ProviderAccount>)

@Serializable
data class ProviderStatus(val configured: Boolean, val status: String, val departments: Map<String, ProviderPart>) {
    /** Аккаунт, его отделы и худший из статусов: один ключ обычно работает во всех трёх. */
    data class Row(val account: ProviderAccount, val departments: List<String>)

    val rows: List<Row>
        get() = departments.flatMap { (department, part) -> part.accounts.map { department to it } }
            .groupBy { (_, it) -> listOf(it.name, it.source, it.kind, it.hint) }.values
            .map { same -> Row(same.maxBy { rank(it.second.status) }.second, same.map { it.first }) }

    /** Отделы, чей router не ответил: про них ничего не известно. */
    val unreachable: List<String> get() = departments.filterValues { it.status == "router_unavailable" }.keys.toList()

    private fun rank(status: String) = if (status == "ok") 0 else if (status == "unchecked") 1 else 2
}

@Serializable
data class SchoolStatus(
    val status: String,
    val configured: Boolean? = null, // null - router-study не ответил
    val detail: String? = null,
    val source: String? = null,
    val hint: String? = null,
    @SerialName("checked_at") val checkedAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
)

@Serializable
data class Connections(val providers: Map<String, ProviderStatus>, val study: Map<String, SchoolStatus>)

/** Поле формы. secret - ввод скрыт точками. */
data class Field(val name: String, val label: String, val secret: Boolean = false, val required: Boolean = true)

/** Один способ подключения. Сервер заменяет данные целиком, поэтому пароль вводится каждый раз заново. */
enum class Form(val title: String, val fields: List<Field>) {
    API_KEY("API-ключ", listOf(Field("api_key", "API-ключ", secret = true))),
    GOOGLE_OAUTH(
        "OAuth",
        listOf(
            Field("client_id", "Client ID"),
            Field("client_secret", "Client secret", secret = true),
            Field("refresh_token", "Refresh token", secret = true),
            Field("quota_project_id", "ID проекта Google Cloud (необязательно)", required = false),
        ),
    ),
    PRONOTE_PASSWORD(
        "Логин и пароль",
        listOf(
            Field("url", "Адрес: https://…/eleve.html"),
            Field("username", "Логин"),
            Field("password", "Пароль", secret = true),
            Field("ent", "ENT региона (необязательно)", required = false),
            Field("child", "Имя ребёнка (только для входа родителя)", required = false),
            Field("pin", "PIN двухфакторной защиты (необязательно)", secret = true, required = false),
        ),
    ),
    PRONOTE_TOKEN(
        "Токен из QR",
        listOf(
            Field("token", "JSON из pronotepy.create_login", secret = true),
            Field("child", "Имя ребёнка (только для входа родителя)", required = false),
            Field("pin", "PIN двухфакторной защиты (необязательно)", secret = true, required = false),
        ),
    ),
    CLASSROOM(
        "OAuth",
        listOf(
            Field("client_id", "Client ID"),
            Field("client_secret", "Client secret", secret = true),
            Field("refresh_token", "Refresh token", secret = true),
        ),
    ),
    IMAP(
        "Почта",
        listOf(
            Field("host", "Сервер: imap.gmail.com"),
            Field("port", "Порт (обычно 993)", required = false),
            Field("user", "Логин"),
            Field("password", "Пароль приложения", secret = true),
            Field("senders", "Кого читать: адреса или @домены через запятую"),
            Field("folder", "Папка (обычно INBOX)", required = false),
        ),
    );

    fun complete(values: Map<String, String>) = fields.all { !it.required || !values[it.name].isNullOrBlank() }

    /** Тело запроса. Пустые необязательные поля не отправляются: значения по умолчанию знает сервер. */
    fun body(values: Map<String, String>): JsonObject {
        val filled = fields.mapNotNull { field ->
            values[field.name]?.trim()?.takeIf(String::isNotEmpty)?.let { field.name to JsonPrimitive(it) }
        }.toMap().toMutableMap()
        filled["port"]?.let {
            filled["port"] = JsonPrimitive(requireNotNull(it.content.toIntOrNull()) { "Порт - это число" })
        }
        if ("child" in filled) filled["account"] = JsonPrimitive("parent")
        return JsonObject(if (this == GOOGLE_OAUTH) mapOf("oauth" to JsonObject(filled)) else filled)
    }

    companion object {
        fun of(provider: Provider) = if (provider == Provider.GEMINI) listOf(API_KEY, GOOGLE_OAUTH) else listOf(API_KEY)

        fun of(school: School) = when (school) {
            School.PRONOTE -> listOf(PRONOTE_PASSWORD, PRONOTE_TOKEN)
            School.CLASSROOM -> listOf(CLASSROOM)
            School.IMAP -> listOf(IMAP)
        }
    }
}

/** Управление подключениями. Принимает только ADMIN_TOKEN: токены отделов сервер отклонит с 403. */
class AdminApi(endpoint: Endpoint, token: Token) {
    private val gateway = Gateway(endpoint, token = token)

    suspend fun connections(): Connections = ApiJson.decodeFromString(gateway.get("v1", "admin", "connections"))

    suspend fun save(provider: Provider, body: JsonObject): ProviderStatus = ApiJson.decodeFromString(
        gateway.post(body.toString(), "v1", "admin", "providers", provider.id, timeout = CHECK_TIMEOUT),
    )

    suspend fun test(provider: Provider): ProviderStatus = ApiJson.decodeFromString(
        gateway.post("{}", "v1", "admin", "providers", provider.id, "test", timeout = CHECK_TIMEOUT),
    )

    suspend fun save(school: School, body: JsonObject): SchoolStatus = ApiJson.decodeFromString(
        gateway.post(body.toString(), "v1", "admin", "study", school.id, timeout = SCHOOL_TIMEOUT),
    )

    suspend fun test(school: School): SchoolStatus = ApiJson.decodeFromString(
        gateway.post("{}", "v1", "admin", "study", school.id, "test", timeout = SCHOOL_TIMEOUT),
    )

    private companion object {
        const val CHECK_TIMEOUT = 120L // gateway ждёт 100 с
        const val SCHOOL_TIMEOUT = 330L // и до 300 с, если идёт синхронизация
    }
}
