package dev.aihub.core

/** Итог проверки Gemini, как его показывает интерфейс. Незнакомый статус не выдаётся за проверенный. */
enum class Verification(val label: String) {
    VERIFIED("Проверено Gemini"),
    UNVERIFIED("[UNVERIFIED] не проверено"),
    DISPUTED("Gemini нашёл ошибки"),
    SKIPPED("Без проверки");

    companion object {
        fun of(status: String?): Verification = when (status) {
            "verified", "checked" -> VERIFIED
            "disputed" -> DISPUTED
            "skipped", null -> SKIPPED
            else -> UNVERIFIED
        }
    }
}

private val FILE = Regex("""^<file path="[^"\n]+">[ \t]*\n.*?^</file>[ \t]*$""", setOf(RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL))
private val TITLES = mapOf("summary" to "Итог", "decisions" to "Решения", "next_step" to "Следующий шаг")

/** Ответ исполнителя без служебных тегов. Файлы показываются отдельно. */
fun TaskResult.toMarkdown(): String = buildString {
    appendLine("**${Verification.of(verification).label}**")
    if (dependencies.status == "unverified") appendLine("\n[UNVERIFIED] зависимости: ${dependencies.reason}")
    dependencies.facts?.let { appendLine("\n### Зависимости\n$it") }
    var text = answer.orEmpty().replace(FILE, "")
    for ((tag, title) in TITLES) {
        text = text.replace(Regex("(?m)^<$tag>[ \\t]*$"), "### $title").replace(Regex("(?m)^</$tag>[ \\t]*$"), "")
    }
    if (text.isNotBlank()) appendLine("\n${text.trim()}")
    if (changes.isNotEmpty()) {
        appendLine("\n### Файлы: ${if (applied) "записаны в проект" else "не записаны"}")
        applyNote?.let { appendLine("$it\n") }
        changes.forEach { appendLine("- `${it.path}`") }
    }
    append("\nДневник: `$taskId`")
}

const val NOT_IN_PROGRAM = "Gemini не нашёл эту тему в действующей программе класса. Упражнения не будет, и закрыть тему нельзя."

fun Step.toMarkdown(): String = buildString {
    appendLine("**${Verification.of(verification).label}**")
    if (status == "not_in_program") appendLine("\n$NOT_IN_PROGRAM")
    if (programCheck?.status == "unverified") appendLine("\n[UNVERIFIED] программа не сверена: ${programCheck.reason}")
    explanation?.let { appendLine("\n$it") }
    question?.let { appendLine("\n### Exercice\n$it") }
    if (status == "disputed") answerCheck?.notes?.let { appendLine("\n$it") }
}.trim()

fun Graded.toMarkdown(): String = buildString {
    appendLine("**${Verification.of(verification).label}**")
    scores?.forEach { (name, score) -> appendLine("- $name: ${percent(score)}") }
    feedback?.let { appendLine("\n$it") }
    if (status == "disputed") appendLine("\nОценка отклонена, мастерство не изменилось. На вопрос можно ответить ещё раз.")
    if (verification != "verified") answerCheck.notes?.let { appendLine("\n$it") }
    gap?.let { appendLine("\nПробел: `$it`") }
}.trim()

fun percent(value: Double) = "${(value * 100).toInt()}%"

/** "23 ч 05 мин", для последнего часа - "12 мин". */
fun duration(millis: Long): String {
    val minutes = (millis.coerceAtLeast(0) + 59_999) / 60_000
    if (minutes < 60) return "$minutes мин"
    if (minutes < 48 * 60) return "${minutes / 60} ч ${(minutes % 60).toString().padStart(2, '0')} мин"
    return "${minutes / (24 * 60)} дн"
}
