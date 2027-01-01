package dev.aihub.core

import java.net.URI
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Лента языков: router/language_feed.py. Поиск видео и ключи TikTok - только на сервере,
// сюда приходят готовые карточки. Лента живёт в памяти, на диск не пишется.

@Serializable
data class AnimationFrame(
    val motion: String, // appear | build | highlight
    val text: String,
    val highlight: String? = null, // отрывок text
    val caption: String,
    val ms: Long,
)

@Serializable
data class AnimationSpec(val version: Int, val frames: List<AnimationFrame>)

@Serializable
data class FeedReelItem(
    val type: String,
    val id: String,
    val language: String,
    val level: String, // CEFR
    /** course - уровень курса, author - назвал автор видео, query - уровень запроса, а не видео. */
    @SerialName("level_source") val levelSource: String,
    val title: String,
    val verification: String,
    @SerialName("ttl_seconds") val ttlSeconds: Long,
    // animation_spec
    val item: String? = null,
    val kind: String? = null, // due | error | new | started
    val provider: String? = null,
    @SerialName("animation_spec") val animation: AnimationSpec? = null,
    // tiktok_educational
    val query: String? = null,
    @SerialName("source_url") val sourceUrl: String? = null,
    val author: String? = null,
    // Навык карточки. У видео его нет: чему оно учит, никто не проверял.
    @SerialName("skill_id") val skillId: String? = null,
    @SerialName("target_tier") val targetTier: Int? = null,
    val skill: SkillNode? = null,
    val gap: String? = null, // вид пробела, см. GapKind
) {
    /** Неизвестный тип, новая версия кадров или ссылка не на видео TikTok - карточка не показывается. */
    val supported: Boolean
        get() = when (type) {
            ANIMATION -> animation?.version == SPEC_VERSION && animation.frames.isNotEmpty()
            TIKTOK -> sourceUrl != null && isTikTokVideo(sourceUrl)
            else -> false
        }

    companion object {
        const val ANIMATION = "animation_spec"
        const val TIKTOK = "tiktok_educational"
        const val SPEC_VERSION = 1
    }
}

/** Ссылка откроется в браузере со входами пользователя, поэтому годится только страница одного видео. */
fun isTikTokVideo(url: String): Boolean {
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    return uri.scheme == "https" && uri.rawAuthority == "www.tiktok.com" && uri.rawQuery == null &&
        uri.rawFragment == null && Regex("/@[A-Za-z0-9_.]{1,64}/video/[0-9]{1,24}").matches(uri.rawPath)
}

@Serializable
data class FeedNext(val item: String, val title: String)

@Serializable
data class VideoStatus(val status: String) {
    /** null - говорить не о чем. */
    val note: String?
        get() = when (status) {
            "ok" -> null
            "disabled" -> "Поиск видео TikTok на сервере выключен."
            "empty" -> "Подходящих видео TikTok не нашлось."
            "rate_limited" -> "Лимит поиска видео TikTok на сегодня исчерпан или TikTok просит подождать."
            "auth_error" -> "TikTok отклонил ключи сервера."
            else -> "Поиск видео TikTok сейчас недоступен."
        }
}

@Serializable
data class LanguageFeed(
    val language: String,
    val level: String,
    val items: List<FeedReelItem>,
    val next: FeedNext, // для чего сделать следующее объяснение
    val tiktok: VideoStatus,
) {
    /** Что можно показать через elapsedMillis после ответа. Часы телефона не важны: срок считается от ответа. */
    fun visible(elapsedMillis: Long): List<FeedReelItem> = items.filter { it.supported && it.ttlSeconds * 1000 > elapsedMillis }
}

@Serializable
data class AnimationResult(
    val status: String, // animation | disputed
    val card: FeedReelItem? = null,
    @SerialName("answer_check") val answerCheck: FactCheck,
    val verification: String,
)

/** Вместо конструкции: первыми идут карточки самых важных пробелов, какие - решает сервер. */
const val GAPS = "gaps"

class FeedApi(endpoint: Endpoint, token: Token) {
    private val gateway = Gateway(endpoint, Department.STUDY, token)

    @Serializable
    private data class AnimationRequest(val language: String, val item: String? = null)

    /** focus - конструкция навыка, карточки которого нужны первыми, или GAPS. */
    suspend fun feed(language: String, focus: String? = null): LanguageFeed =
        ApiJson.decodeFromString(gateway.get(*listOfNotNull("v1", "study", "languages", "feed", language, focus).toTypedArray()))

    /** Вызывает модель и тратит квоту языков. */
    suspend fun animate(language: String, item: String? = null): AnimationResult {
        val body = ApiJson.encodeToString(AnimationRequest(language, item))
        return ApiJson.decodeFromString(gateway.post(body, "v1", "study", "languages", "feed", "animation", timeout = MODEL_TIMEOUT))
    }
}
