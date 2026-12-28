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

    /**
     * Сохраняет вопрос, показывает ответ по мере прихода и сохраняет его.
     *
     * free - сколько токенов осталось у отдела, null - неизвестно. history = false отправляет только вопрос.
     * При 429 вопрос не сохраняется: он не обработан, и вызывающий может отправить его ещё раз.
     */
    suspend fun send(
        api: DailyApi,
        text: String,
        attachment: Attachment?,
        factCheck: Boolean,
        history: Boolean = true,
        free: suspend () -> Long? = { null },
        onProgress: (String) -> Unit,
    ) {
        val generation = store.generation
        val question = DailyMessage(Author.USER, text.trim(), attachment?.name)
        val stored = store.add(question, attachment?.text)
        onProgress("")
        val answer = StringBuilder()
        var check: FactCheck? = null
        var complete = false
        var rejected = false
        try {
            val left = if (history) free() else 0
            api.chat(context(stored, factCheck, left), factCheck).collect { event ->
                when (event) {
                    is ChatEvent.Text -> onProgress(answer.append(event.text).toString())
                    is ChatEvent.Checked -> check = event.factCheck
                }
            }
            if (answer.isBlank()) throw IncompleteAnswer("модель ничего не ответила")
            complete = true
        } catch (e: ApiException) {
            rejected = e.status == 429
            throw e
        } finally {
            // Сюда попадают и отмена, и обрыв: показанный текст остаётся, но помечен.
            if (rejected) store.delete(stored.id)
            else if (!complete) store.update(stored.id, question.copy(failed = true))
            if (answer.isNotBlank()) {
                val message = DailyMessage(Author.ASSISTANT, answer.toString(), factCheck = check, failed = !complete)
                store.add(message, since = generation)
            }
        }
    }

    /**
     * Вопрос с вложением и последние удачные сообщения, которые помещаются в запрос и в остаток квоты.
     * Текст прежних вложений не повторяется: иначе один файл оплачивался бы с каждым вопросом.
     */
    internal fun context(question: Stored<DailyMessage>, factCheck: Boolean = false, free: Long? = null): List<ChatMessage> {
        val last = withAttachment(question)
        val size = last.content.toByteArray().size
        require(size <= MAX_CONTEXT_BYTES) { "Сообщение слишком длинное" }
        var left = (MAX_CONTEXT_BYTES - size).toLong()
        if (free != null) left = minOf(left, historyBytes(free, size, factCheck))
        val history = store.messages().filterNot { it.value.failed || it.id == question.id }.map(::toApi).asReversed()
            .takeWhile {
                left -= it.content.toByteArray().size
                left >= 0
            }
            .asReversed().dropWhile { it.role != "user" }
        return history + last
    }

    /** Сколько истории пропустит квота. Router до ответа резервирует ещё и место под ответ и проверку. */
    private fun historyBytes(free: Long, question: Int, factCheck: Boolean): Long {
        val check = if (factCheck) question / BYTES_PER_TOKEN + ANSWER_TOKENS + CHECK_TOKENS else 0
        return (free - question / BYTES_PER_TOKEN - ANSWER_TOKENS - PROMPT_TOKENS - check) * BYTES_PER_TOKEN
    }

    private fun withAttachment(stored: Stored<DailyMessage>): ChatMessage {
        val message = stored.value
        val file = message.attachment?.let { store.attachment(stored.id) } ?: return ChatMessage("user", message.text)
        return ChatMessage("user", "${message.text}\n\n<file name=\"${message.attachment}\">\n$file\n</file>")
    }

    private fun toApi(stored: Stored<DailyMessage>): ChatMessage {
        val message = stored.value
        val file = message.attachment?.let { "\n\n[К этому сообщению был приложен файл \"$it\". Его текста здесь больше нет]" }
        return ChatMessage(if (message.author == Author.USER) "user" else "assistant", message.text + file.orEmpty())
    }

    private companion object {
        // Gateway принимает 1 МБ, а JSON-экранирование увеличивает текст.
        const val MAX_CONTEXT_BYTES = 400 * 1024

        // Как router/dispatch.py считает резерв, пределы - из config/routing_tiers.yaml.
        const val BYTES_PER_TOKEN = 3
        const val ANSWER_TOKENS = 4000
        const val CHECK_TOKENS = 9000 // ответ Gemini и инструкция к проверке
        const val PROMPT_TOKENS = 1000 // системный промпт отдела
    }
}
