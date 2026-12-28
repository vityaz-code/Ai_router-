package dev.aihub.core

import java.util.UUID
import kotlinx.serialization.Serializable

enum class Author { USER, ASSISTANT }

@Serializable
data class DailyMessage(
    val author: Author,
    val text: String,
    val attachment: String? = null, // имя файла; содержимое лежит отдельной записью
    val factCheck: FactCheck? = null,
    val failed: Boolean = false, // ответа не было или он оборван: в контекст модели не идёт
)

/** Срок жизни виден из имени записи: чтобы удалить просроченное, ключ шифрования не нужен. */
data class Stored<T>(val id: String, val createdAt: Long, val value: T) {
    val expiresAt: Long get() = createdAt + DailyStore.TTL_MILLIS
}

/**
 * Сообщения, ответы и вложения Daily. Каждая запись живёт created_at + 86400 с.
 * Просроченное не возвращается никогда: любое чтение сначала удаляет его с диска.
 */
class DailyStore(private val vault: Vault, private val clock: () -> Long) {
    private var lastCreated = 0L

    /** Растёт при каждой очистке, см. WorkStore.generation. */
    @Volatile
    var generation = 0
        private set

    /** Вложение получает тот же срок, что и сообщение. null, если данные с тех пор стёрты. */
    @Synchronized
    fun add(message: DailyMessage, attachmentText: String? = null, since: Int): Stored<DailyMessage>? =
        if (since == generation) add(message, attachmentText) else null

    @Synchronized
    fun add(message: DailyMessage, attachmentText: String? = null): Stored<DailyMessage> {
        val now = maxOf(clock(), if (lastCreated - clock() in 0..999) lastCreated + 1 else 0)
        lastCreated = now
        val id = "$now-${UUID.randomUUID().toString().take(8)}"
        if (attachmentText != null) vault.put("$id$ATTACHMENT", attachmentText.toByteArray())
        vault.put("$id$MESSAGE", ApiJson.encodeToString(message).toByteArray())
        return Stored(id, now, message)
    }

    /** Меняет содержимое, но не срок. false, если записи уже нет. */
    @Synchronized
    fun update(id: String, message: DailyMessage): Boolean {
        purge()
        if ("$id$MESSAGE" !in vault.names()) return false
        vault.put("$id$MESSAGE", ApiJson.encodeToString(message).toByteArray())
        return true
    }

    @Synchronized
    fun delete(id: String) {
        vault.delete("$id$MESSAGE")
        vault.delete("$id$ATTACHMENT")
    }

    /** Старые сообщения первыми. Если Keystore не отвечает - KeyUnavailable, записи остаются. */
    @Synchronized
    fun messages(): List<Stored<DailyMessage>> {
        purge()
        return vault.names().filter { it.endsWith(MESSAGE) }.mapNotNull { name ->
            val message = vault.get(name)?.let { ApiJson.decodeFromString<DailyMessage>(it.decodeToString()) }
            if (message == null) vault.delete(name) // ключ утерян: читать это уже некому
            message?.let { Stored(name.removeSuffix(MESSAGE), createdAt(name)!!, it) }
        }
    }

    @Synchronized
    fun attachment(id: String): String? {
        purge()
        return vault.get("$id$ATTACHMENT")?.decodeToString()
    }

    /**
     * Удаляет просроченное и всё, срок чего неизвестен. Запись "из будущего" означает, что
     * часы перевели назад, и её настоящий возраст уже не узнать, поэтому она удаляется тоже.
     */
    @Synchronized
    fun purge(): Int {
        val now = clock()
        return vault.names().count { name ->
            val created = createdAt(name)
            val alive = created != null && now < created + TTL_MILLIS && created <= now + CLOCK_DRIFT_MILLIS
            !alive && vault.delete(name)
        }
    }

    @Synchronized
    fun clear() {
        generation++
        vault.clear()
    }

    companion object {
        const val TTL_MILLIS = 86_400_000L
        private const val CLOCK_DRIFT_MILLIS = 300_000L // обычная поправка времени из сети
        private const val MESSAGE = ".message"
        private const val ATTACHMENT = ".attachment"
        private val NAME = Regex("""(\d{13})-[0-9a-f]{8}\.(message|attachment)""")

        private fun createdAt(name: String): Long? = NAME.matchEntire(name)?.groupValues?.get(1)?.toLong()
    }
}
