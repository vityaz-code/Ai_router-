package dev.aihub.core

import java.io.IOException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

val ApiJson = Json {
    ignoreUnknownKeys = true // новое поле на сервере не ломает старый клиент
    explicitNulls = false
}

/** Ответ gateway или router с кодом ошибки. */
class ApiException(val status: Int, val detail: String, val retryAfter: Int? = null) : IOException(detail) {
    override val message: String
        get() = when (status) {
            401 -> "Токен не принят. Проверь его в настройках подключения."
            403 -> "Доступ запрещён: $detail"
            429 -> "Запрос не помещается в остаток дневной квоты отдела. Она обновится в 00:00 UTC."
            502, 504 -> "Router отдела недоступен или не успел ответить ($detail)"
            503 -> "Провайдеры сейчас недоступны" + (retryAfter?.let { ", повтори через $it с" } ?: ", повтори позже")
            else -> "Ошибка $status: $detail"
        }
}

/** Понятный текст для любой ошибки запроса. Адреса и заголовки в него не попадают. */
fun describe(error: Throwable): String = when (error) {
    is ApiException, is SignInError, is InsecureEndpoint, is IncompleteAnswer, is KeyUnavailable -> error.message!!
    is SocketTimeoutException -> "Gateway не ответил вовремя"
    is IOException -> "Нет связи с gateway. Проверь VPN и адрес."
    is IllegalArgumentException -> error.message ?: "Неверные данные"
    else -> "Непредвиденная ошибка: ${error::class.simpleName}"
}

/** HTTP к одному gateway с токеном одного отдела или с ADMIN_TOKEN (тогда department нет). */
class Gateway(
    private val endpoint: Endpoint,
    private val department: Department? = null,
    private val token: Token? = null,
    dns: Dns = Dns.SYSTEM,
) {
    private val http = OkHttpClient.Builder()
        .dns(endpoint.dns(dns))
        .proxy(Proxy.NO_PROXY) // системный прокси увидел бы токен
        .followRedirects(false) // и адрес из Location - тоже
        .retryOnConnectionFailure(false) // повтор POST запустил бы задачу второй раз
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(DEFAULT_TIMEOUT, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    suspend fun get(vararg path: String): String = execute(request(*path).get().build(), DEFAULT_TIMEOUT)

    suspend fun post(json: String, vararg path: String, timeout: Long = DEFAULT_TIMEOUT): String =
        execute(request(*path).post(json.toRequestBody(JSON)).build(), timeout)

    /** Данные событий SSE до [DONE]. Поток без [DONE] завершается ошибкой: он оборван. */
    fun stream(json: String, headers: Map<String, String>, vararg path: String): Flow<String> = callbackFlow {
        val builder = request(*path).post(json.toRequestBody(JSON))
        headers.forEach(builder::header)
        val call = http.newBuilder().readTimeout(STREAM_TIMEOUT, TimeUnit.SECONDS).build().newCall(builder.build())
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                close(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val problem = runCatching { response.use { relay(it) { data -> trySendBlocking(data).isSuccess } } }
                close(problem.exceptionOrNull())
            }
        })
        awaitClose { call.cancel() }
    }.flowOn(Dispatchers.IO)

    /** Читает SSE до [DONE]. send возвращает false, если получатель ушёл. */
    private fun relay(response: Response, send: (String) -> Boolean) {
        if (!response.isSuccessful) throw failure(response)
        val source = response.body.source()
        while (true) {
            val line = source.readUtf8Line() ?: throw IncompleteAnswer("соединение закрыто")
            if (!line.startsWith("data:")) continue // пустые строки и ": keepalive"
            val data = line.removePrefix("data:").trim()
            if (data == "[DONE]" || !send(data)) return
        }
    }

    private fun request(vararg path: String): Request.Builder {
        val url = endpoint.url.newBuilder().apply { path.forEach(::addPathSegment) }.build()
        val builder = Request.Builder().url(url)
        if (token != null) builder.header("Authorization", "Bearer ${token.value}")
        // С X-Department gateway отклонит токен чужого отдела, а не выполнит запрос за него.
        if (department != null) builder.header("X-Department", department.id)
        return builder
    }

    private suspend fun execute(request: Request, timeout: Long): String = suspendCancellableCoroutine { waiting ->
        val call = http.newBuilder().readTimeout(timeout, TimeUnit.SECONDS).build().newCall(request)
        waiting.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = waiting.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use {
                        if (!it.isSuccessful) throw failure(it)
                        it.body.string()
                    }
                }
                waiting.resumeWith(result)
            }
        })
    }

    private fun failure(response: Response): ApiException {
        val body = response.body.string()
        return ApiException(response.code, detail(body), response.header("Retry-After")?.toIntOrNull())
    }

    /** FastAPI: detail - строка или список ошибок полей. */
    private fun detail(body: String): String {
        val detail = runCatching { ApiJson.parseToJsonElement(body).jsonObject["detail"] }.getOrNull()
        return when (detail) {
            is JsonPrimitive -> detail.content
            is JsonArray -> detail.joinToString("; ") {
                val error = it as? JsonObject
                val field = (error?.get("loc") as? JsonArray)?.lastOrNull()?.jsonPrimitive?.content
                "$field: ${error?.get("msg")?.jsonPrimitive?.content}"
            }
            else -> body.take(200)
        }
    }

    companion object {
        private val JSON = "application/json".toMediaType()
        private const val DEFAULT_TIMEOUT = 40L // gateway ждёт обычный запрос 30 с
        private const val STREAM_TIMEOUT = 60L // router шлёт keepalive каждые 15 с
    }
}

class IncompleteAnswer(reason: String) : IOException("Ответ неполный: $reason")
