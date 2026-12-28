package dev.aihub.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.serialization.Serializable

@Serializable
data class HistoryEntry(val at: Long, val title: String, val text: String)

/**
 * Локальная история Coding или Study: результаты, полученные на этом телефоне.
 * Daily сюда не допускается, поэтому и в экспорт попасть не может.
 */
class WorkStore(val department: Department, private val vault: Vault, private val clock: () -> Long) {
    /**
     * Растёт при каждой очистке. Долгая операция запоминает значение в начале и передаёт его при
     * записи: то, что началось до стирания данных, после него ничего не сохранит.
     */
    @Volatile
    var generation = 0
        private set

    init {
        require(department != Department.DAILY) { "Daily не хранит историю" }
    }

    @Synchronized
    fun remember(title: String, text: String, since: Int = generation) {
        if (since != generation) return
        val now = clock()
        val name = "$PREFIX${now.toString().padStart(15, '0')}-${UUID.randomUUID().toString().take(8)}"
        vault.put(name, ApiJson.encodeToString(HistoryEntry(now, title, text)).toByteArray())
        entries().dropLast(MAX_ENTRIES).forEach(vault::delete)
    }

    /** Новые записи первыми. */
    @Synchronized
    fun history(): List<HistoryEntry> = entries().reversed().mapNotNull { name ->
        vault.get(name)?.let { ApiJson.decodeFromString<HistoryEntry>(it.decodeToString()) }
    }

    fun export(title: String = department.title, zone: ZoneId = ZoneId.systemDefault()): String {
        val format = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(zone)
        return history().joinToString("\n\n---\n\n", prefix = "# ai-hub: $title\n\n") {
            "## ${it.title}\n\n${format.format(Instant.ofEpochMilli(it.at))}\n\n${it.text.trim()}"
        }
    }

    /** Одно значение, которое должно пережить перезапуск, например открытый вопрос Study. */
    @Synchronized
    fun put(name: String, value: String?, since: Int = generation) {
        if (since != generation) return
        if (value == null) vault.delete("$SLOT$name") else vault.put("$SLOT$name", value.toByteArray())
    }

    @Synchronized
    fun get(name: String): String? = vault.get("$SLOT$name")?.decodeToString()

    @Synchronized
    fun clear() {
        generation++
        vault.clear()
    }

    private fun entries() = vault.names().filter { it.startsWith(PREFIX) }

    private companion object {
        const val PREFIX = "h-"
        const val SLOT = "s-"
        const val MAX_ENTRIES = 100
    }
}
