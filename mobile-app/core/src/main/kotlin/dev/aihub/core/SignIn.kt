package dev.aihub.core

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** Что на самом деле даёт вход на сайте платформы. */
enum class SignInKind(val title: String) {
    /** Разрешение возвращается в приложение само. */
    OAUTH("Вход с возвратом (OAuth, PKCE)"),

    /** Браузер только открывает страницу: ключ создаёт и вставляет человек. */
    PASTE("Браузер и вставка ключа"),

    /** Сервер входит сам, по введённым здесь данным. Сеанс браузера ему не передать. */
    SERVER("Вход выполняет сервер"),
}

/** page - куда ведёт кнопка; null, если адрес даёт сам пользователь или открывать нечего. */
data class SignInWay(val kind: SignInKind, val action: String?, val note: String, val page: String? = null) {
    companion object {
        /** Здесь создают OAuth client. */
        const val GOOGLE_CLIENTS = "https://console.cloud.google.com/auth/clients"

        /** Что откроет кнопка «Подключить». null - адрес знает только человек: у каждой школы свой PRONOTE. */
        fun start(target: Any): String? = when (target) {
            School.PRONOTE -> null
            School.CLASSROOM -> GOOGLE_CLIENTS // без своего OAuth client войти нельзя
            School.IMAP -> of(target, Form.IMAP).page
            else -> of(target, Form.API_KEY).page
        }

        /** Что понадобится, одной строкой. Вход в чат API не заменяет, и это видно до нажатия. */
        fun brief(target: Any): String = when (target) {
            Provider.ANTHROPIC -> "Нужен API-ключ. Подписка Claude его не заменяет."
            Provider.OPENAI -> "Нужен API-ключ. Подписка ChatGPT его не заменяет."
            Provider.GEMINI -> "Нужен API-ключ из Google AI Studio."
            School.PRONOTE -> "Нужны адрес школы, логин и пароль."
            School.CLASSROOM -> "Вход через Google, нужен свой OAuth client."
            else -> "Для Gmail нужен пароль приложения."
        }

        fun of(target: Any, form: Form): SignInWay = when (form) {
            Form.API_KEY -> when (target) {
                Provider.ANTHROPIC -> SignInWay(
                    SignInKind.PASTE, "Войти в Claude Console",
                    "Войди или зарегистрируйся, создай ключ и вставь его сюда: его покажут один раз. Подписку Claude вместо ключа " +
                        "подключить нельзя: Anthropic не разрешает сторонним приложениям вход через Claude.ai.",
                    "https://platform.claude.com/keys/api-keys",
                )
                Provider.OPENAI -> SignInWay(
                    SignInKind.PASTE, "Войти на OpenAI Platform",
                    "Войди или зарегистрируйся, создай ключ и вставь его сюда: его покажут один раз. " +
                        "Подписка ChatGPT не заменяет ключ: API оплачивается отдельно.",
                    "https://platform.openai.com/api-keys",
                )
                else -> SignInWay(
                    SignInKind.PASTE, "Войти в Google AI Studio",
                    "Войди аккаунтом Google, создай ключ и вставь его сюда.",
                    "https://aistudio.google.com/apikey",
                )
            }
            Form.GOOGLE_OAUTH, Form.CLASSROOM -> SignInWay(
                SignInKind.OAUTH, "Войти через Google",
                "Нужен свой OAuth client типа Desktop app: впиши его ID и secret, refresh token придёт сам. " +
                    "Пока проект Google в статусе Testing, вход действует 7 дней.",
            )
            Form.PRONOTE_PASSWORD -> SignInWay(
                SignInKind.SERVER, "Открыть PRONOTE в браузере",
                "Аккаунт выдаёт школа. В браузере можно проверить адрес и пароль, но этот вход серверу не передаётся: " +
                    "логин и пароль нужны здесь. Не повторяй неверный пароль много раз: PRONOTE может заблокировать вход.",
            )
            Form.PRONOTE_TOKEN -> SignInWay(
                SignInKind.SERVER, null,
                "QR-код создаётся на сайте PRONOTE, а JSON из него - командой на сервере. Приложение QR не читает.",
            )
            Form.IMAP -> SignInWay(
                SignInKind.PASTE, "Создать пароль приложения Google",
                "Для Gmail нужен пароль приложения, а для него - двухэтапная проверка. В школьных и рабочих аккаунтах его может " +
                    "не быть. У другой почты возьми пароль на её сайте.",
                "https://myaccount.google.com/apppasswords",
            )
        }

        /** Адрес школы вводит человек, поэтому он проверяется: только https и без пароля внутри. */
        fun schoolPage(text: String): String? = text.trim().toHttpUrlOrNull()
            ?.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() }?.toString()
    }
}

/** Текст для человека. Ни код, ни токен, ни ответ Google в него не попадают. */
class SignInError(message: String) : IOException(message)

/** Одноразовый state. Он же связывает ссылку возврата aihub://auth/return с начатым входом. */
class SignInState(private val clock: () -> Long) {
    private val started = clock()
    val value: String = random(32)
    val expired get() = clock() - started !in 0..<TTL_MILLIS

    fun matches(other: String?) =
        !expired && other != null && MessageDigest.isEqual(value.toByteArray(), other.toByteArray())

    /** Ссылка с последней страницы входа. Кода в ней нет: такую схему может перехватить любое приложение. */
    val link get() = "$RETURN?state=$value"

    /** Принимается только точная форма ссылки: ничего лишнего через неё не передать. */
    fun accepts(uri: String?) = uri != null && uri.startsWith("$RETURN?state=") && matches(uri.removePrefix("$RETURN?state="))

    override fun toString() = "SignInState(***)"

    companion object {
        const val TTL_MILLIS = 10 * 60_000L
        const val RETURN = "aihub://auth/return"
    }
}

private val RANDOM = SecureRandom()
private val BASE64 = Base64.getUrlEncoder().withoutPadding()
private fun random(bytes: Int): String = BASE64.encodeToString(ByteArray(bytes).also(RANDOM::nextBytes))

/** Refresh token и client, готовые к отправке на сервер. toString скрыт, как у Token. */
class GoogleGrant(val values: Map<String, String>) {
    override fun toString() = "GoogleGrant(***)"
}

/**
 * Вход Google для своего OAuth client типа Desktop app (RFC 8252): страница открывается в браузере,
 * код приходит на 127.0.0.1 этого телефона и сразу меняется на refresh token.
 * Код без verifier бесполезен, а verifier и client secret телефон отправляет только в Google.
 */
class GoogleSignIn(
    form: Form, private val input: Map<String, String>, private val clock: () -> Long, private val tokenUrl: String = TOKEN_URL,
) : Closeable {
    private val scopes = requireNotNull(SCOPES[form]) { "Эта форма не поддерживает вход через Google" }
    private val clientId = input["client_id"]?.trim().orEmpty()
    private val clientSecret = input["client_secret"]?.trim().orEmpty()
    private val verifier = random(48)
    private val socket: ServerSocket
    val state = SignInState(clock)

    init {
        require(clientId.endsWith(".apps.googleusercontent.com")) { "Client ID должен заканчиваться на .apps.googleusercontent.com" }
        require(clientSecret.isNotEmpty()) { "Впиши Client secret" }
        socket = ServerSocket(0, 8, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))) // только этот телефон
        socket.soTimeout = POLL_MILLIS
    }

    private val redirect = "http://127.0.0.1:${socket.localPort}"

    val page: HttpUrl = AUTHORIZE_URL.toHttpUrl().newBuilder()
        .addQueryParameter("client_id", clientId)
        .addQueryParameter("redirect_uri", redirect)
        .addQueryParameter("response_type", "code")
        .addQueryParameter("scope", scopes.joinToString(" "))
        .addQueryParameter("code_challenge", BASE64.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())))
        .addQueryParameter("code_challenge_method", "S256")
        .addQueryParameter("state", state.value)
        .addQueryParameter("access_type", "offline")
        .addQueryParameter("prompt", "consent") // иначе при повторном входе refresh token не придёт
        .build()

    /** Ждёт ответа браузера. Чужие запросы к порту отклоняются и ожидание не прерывают. */
    suspend fun awaitCode(): String = withContext(Dispatchers.IO) {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (state.expired) throw SignInError("Время входа вышло. Начни заново.")
            val connection = try {
                socket.accept()
            } catch (_: SocketTimeoutException) {
                continue
            }
            val query = connection.use(::serve) ?: continue
            query["code"]?.let { return@withContext it }
            throw SignInError(if (query["error"] == "access_denied") "Доступ в Google не разрешён." else "Google отклонил вход${reason(query["error"])}.")
        }
        @Suppress("UNREACHABLE_CODE") error("unreachable")
    }

    /** Параметры ответа Google или null, если это не он. */
    private fun serve(connection: Socket): Map<String, String>? {
        val query = try {
            connection.soTimeout = READ_MILLIS
            parse(requestLine(connection))
        } catch (_: IOException) {
            null
        }
        val valid = query != null && state.matches(query["state"]) && ("code" in query || "error" in query)
        // Браузер мог уже закрыть вкладку: ответ получен, а страница больше не нужна.
        runCatching { connection.getOutputStream().apply { write(answer(valid).toByteArray()); flush() } }
        return query.takeIf { valid }
    }

    private fun requestLine(connection: Socket): String {
        val input = connection.getInputStream()
        val line = StringBuilder()
        while (line.length < MAX_LINE) {
            val next = input.read()
            if (next < 0 || next == '\n'.code) break
            line.append(next.toChar())
        }
        return line.toString()
    }

    private fun parse(line: String): Map<String, String>? {
        val parts = line.trim().split(' ')
        if (parts.size != 3 || parts[0] != "GET" || !parts[1].startsWith("/?")) return null
        val pairs = parts[1].removePrefix("/?").split('&').map { it.substringBefore('=') to it.substringAfter('=', "") }
        if (pairs.map { it.first }.toSet().size != pairs.size) return null // повтор параметра - не ответ Google
        return try {
            pairs.associate { (name, value) -> name to URLDecoder.decode(value, "UTF-8") }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun answer(valid: Boolean): String {
        val body = if (!valid) "" else """<!doctype html><html lang="ru"><meta charset="utf-8"><meta name="viewport" content="width=device-width">
<title>ai-hub</title><style>body{font:18px sans-serif;margin:15vh 24px}a{display:inline-block;padding:14px 20px;background:#1a4fc4;color:#fff;border-radius:12px;text-decoration:none}</style>
<script>history.replaceState(null,"","/")</script>
<p>Ответ Google получен. Вернись в приложение: там видно, чем закончился вход.</p><p><a href="${state.link}">Вернуться в ai-hub</a></p></html>"""
        val status = if (valid) "200 OK" else "404 Not Found"
        return "HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${body.toByteArray().size}\r\n" +
            "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n$body"
    }

    /** Меняет код на refresh token. Запрос идёт с телефона прямо в Google. */
    suspend fun exchange(code: String): GoogleGrant {
        val body = FormBody.Builder().add("client_id", clientId).add("client_secret", clientSecret).add("code", code)
            .add("code_verifier", verifier).add("grant_type", "authorization_code").add("redirect_uri", redirect).build()
        val (status, text) = try {
            runInterruptible(Dispatchers.IO) {
                HTTP.newCall(Request.Builder().url(tokenUrl).post(body).build()).execute().use { it.code to it.body.string() }
            }
        } catch (_: IOException) {
            throw SignInError("Нет связи с Google. Начни вход заново.")
        }
        val answer = runCatching { ApiJson.decodeFromString<TokenAnswer>(text) }.getOrNull()
        if (status != 200 || answer == null) throw SignInError(
            when (answer?.error) {
                "invalid_client" -> "Google не принял Client ID или Client secret."
                "invalid_grant" -> "Google не принял код входа. Начни заново."
                else -> "Google не выдал токен${reason(answer?.error)}."
            },
        )
        val granted = answer.scope.orEmpty().split(' ')
        if (!granted.containsAll(scopes - OPTIONAL)) throw SignInError("Разрешены не все доступы. Начни заново и отметь все пункты.")
        val refresh = answer.refreshToken ?: throw SignInError("Google не выдал refresh token. Начни вход заново.")
        return GoogleGrant(input + mapOf("client_id" to clientId, "client_secret" to clientSecret, "refresh_token" to refresh))
    }

    override fun close() = socket.close()

    override fun toString() = "GoogleSignIn(***)"

    @Serializable
    private data class TokenAnswer(
        val scope: String? = null, val error: String? = null, @SerialName("refresh_token") val refreshToken: String? = null,
    )

    companion object {
        const val TOKEN_URL = "https://oauth2.googleapis.com/token"
        private const val AUTHORIZE_URL = "https://accounts.google.com/o/oauth2/v2/auth"
        private const val POLL_MILLIS = 500 // как часто проверять отмену и срок
        private const val READ_MILLIS = 3000
        private const val MAX_LINE = 8192
        private const val MATERIALS = "https://www.googleapis.com/auth/classroom.courseworkmaterials.readonly"
        /** Без материалов уроков задания всё равно читаются, а сервер скажет, чего не хватает. */
        private val OPTIONAL = setOf(MATERIALS)
        private val SCOPES = mapOf(
            Form.CLASSROOM to listOf(
                "https://www.googleapis.com/auth/classroom.courses.readonly",
                "https://www.googleapis.com/auth/classroom.coursework.me.readonly",
                MATERIALS,
            ),
            Form.GOOGLE_OAUTH to listOf(
                "https://www.googleapis.com/auth/cloud-platform",
                "https://www.googleapis.com/auth/generative-language.retriever",
            ),
        )
        private val HTTP by lazy {
            OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false).callTimeout(30, TimeUnit.SECONDS).build()
        }

        fun supports(form: Form) = form in SCOPES

        /** Код ошибки OAuth, если он похож на код. Остальное - чужой текст, его не показываем. */
        private fun reason(error: String?) = error?.takeIf { Regex("[a-z_]{1,40}").matches(it) }?.let { " ($it)" }.orEmpty()
    }
}
