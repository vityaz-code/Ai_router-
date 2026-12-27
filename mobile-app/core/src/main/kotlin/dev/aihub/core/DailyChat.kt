package dev.aihub.core

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

class Attachment(val name: String, val text: String) {
    companion object {
        const val MAX_BYTES = 200 * 1024

        /** API принимает только текст, поэтому файл уходит внутри сообщения. */
        fun parse(name: String, bytes: ByteArray): Attachment {
            require(bytes.size <= MAX_BYTES) { "Файл больше ${MAX_BYTES / 1024} КБ" }
            val text = try {
                Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
            } catch (_: CharacterCodingException) {
                null
            }
            require(!text.isNullOrBlank() && '\u0000' !in text) { "Поддерживаются только текстовые файлы в UTF-8" }
            return Attachment(name.replace(Regex("[\\p{Cntrl}\"<>]"), "_").take(100), text)
        }
    }
}

/** Диалог Daily. Сервер историю не хранит, поэтому контекст собирается из записей телефона. */
class DailyChat(private val store: DailyStore) {

    /** Сохраняет вопрос, показывает ответ по мере прихода и сохраняет его. */
    suspend fun send(
        api: DailyApi,
        text: String,
        attachment: Attachment?,
        factCheck: Boolean,
        onProgress: (String) -> Unit,
    ) {
        val question = DailyMessage(Author.USER, text.trim(), attachment?.name)
        val stored = store.add(question, attachment?.text)
        onProgress("")
        val answer = StringBuilder()
        var check: FactCheck? = null
        var complete = false
        try {
            api.chat(context(), factCheck).collect { event ->
                when (event) {
                    is ChatEvent.Text -> onProgress(answer.append(event.text).toString())
                    is ChatEvent.Checked -> check = event.factCheck
                }
            }
            if (answer.isBlank()) throw IncompleteAnswer("модель ничего не ответила")
            complete = true
        } finally {
            // Сюда попадают и отмена, и обрыв: показанный текст остаётся, но помечен.
            if (!complete) store.update(stored.id, question.copy(failed = true))
            if (answer.isNotBlank()) {
                store.add(DailyMessage(Author.ASSISTANT, answer.toString(), factCheck = check, failed = !complete))
            }
        }
    }

    /** Последние удачные сообщения, которые помещаются в запрос. Начинается с вопроса. */
    internal fun context(): List<ChatMessage> {
        var left = MAX_CONTEXT_BYTES
        return store.messages().filterNot { it.value.failed }.map(::toApi).asReversed()
            .takeWhile {
                left -= it.content.toByteArray().size
                left >= 0
            }
            .asReversed().dropWhile { it.role != "user" }
            .ifEmpty { throw IllegalArgumentException("Сообщение слишком длинное") }
    }

    private fun toApi(stored: Stored<DailyMessage>): ChatMessage {
        val message = stored.value
        if (message.author == Author.ASSISTANT) return ChatMessage("assistant", message.text)
        val file = message.attachment?.let { store.attachment(stored.id) } ?: return ChatMessage("user", message.text)
        return ChatMessage("user", "${message.text}\n\n<file name=\"${message.attachment}\">\n$file\n</file>")
    }

    private companion object {
        // Gateway принимает 1 МБ, а JSON-экранирование увеличивает текст.
        const val MAX_CONTEXT_BYTES = 400 * 1024
    }
}
