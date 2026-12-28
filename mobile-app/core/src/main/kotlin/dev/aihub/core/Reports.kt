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
    flaw?.let { appendLine("\n" + if (it.found) "Тип ошибки назван верно: ${label(it.planted)}." else "В решении была другая ошибка: ${label(it.planted)}.") }
}.trim()

/** names - названия тем: сервер присылает только их id. */
fun BossResult.toMarkdown(names: Map<String, String> = emptyMap()): String = buildString {
    appendLine("**${Verification.of(verification).label}**")
    points?.let { appendLine("\n**${number(it)} / 20**") }
    scores?.forEach { (name, score) -> appendLine("- ${names[name] ?: name}: ${percent(score)}") }
    feedback?.let { appendLine("\n$it") }
    if (!onTime) appendLine("\nРабота сдана после срока: она оценена, но победой не считается.")
    if (status == "disputed") appendLine("\nОценка отклонена, мастерство не изменилось. Работу можно сдать ещё раз.")
    if (verification != "verified") answerCheck.notes?.let { appendLine("\n$it") }
}.trim()

private val LABELS = mapOf(
    // форматы школы
    "proof_first" to "сначала доказательство", "counterexample" to "контрпример",
    "code_analogy" to "аналогия с кодом", "drill" to "серия коротких",
    // форматы языков
    "pattern" to "конструкция", "micro_dialogue" to "мини-диалог", "assembly" to "собрать фразу",
    "upgrade" to "сказать живее", "nuance_diff" to "разница оттенков", "register_switch" to "сменить регистр",
    "output_loop" to "ответить самому", "constraint" to "с условием", "shadowing" to "повтор вслух",
    "error_review" to "своя ошибка",
    // занятия
    "standard" to "шаг", "flaw_hunt" to "поиск ошибки", "raid" to "рейд", "boss" to "контрольная",
    "step" to "шаг", "error" to "своя ошибка",
    // ошибки
    "hypothese" to "условие применения", "methode" to "метод", "definition" to "определение", "logique" to "логика",
    "calcul" to "вычисление", "lecture" to "прочтение задания", "redaction" to "оформление",
    "accord" to "согласование", "temps" to "время глагола", "ordre" to "порядок слов", "article" to "артикль или предлог",
    "lexique" to "слово", "faux_ami" to "ложный друг", "registre" to "регистр", "orthographe" to "орфография",
    // измерения школьной оценки, остальные два названы среди ошибок
    "terminologie" to "термины", "transfert" to "перенос на новую задачу",
    // оценки языков
    "exactitude" to "правильность", "usage" to "естественность", "production" to "самостоятельность",
)

/** Название по-русски. Незнакомое показывается как есть: сервер может быть новее приложения. */
fun label(id: String): String = LABELS[id] ?: id

/** 14.0 -> "14", 14.5 -> "14,5". */
fun number(value: Double): String =
    if (value % 1.0 == 0.0) value.toInt().toString() else value.toString().replace('.', ',')

/** Остаток времени "23:59". */
fun countdown(seconds: Long): String = seconds.coerceAtLeast(0).let { "${it / 60}:${(it % 60).toString().padStart(2, '0')}" }

fun percent(value: Double) = "${(value * 100).toInt()}%"

/** "23 ч 05 мин", для последнего часа - "12 мин". */
fun duration(millis: Long): String {
    val minutes = (millis.coerceAtLeast(0) + 59_999) / 60_000
    if (minutes < 60) return "$minutes мин"
    if (minutes < 48 * 60) return "${minutes / 60} ч ${(minutes % 60).toString().padStart(2, '0')} мин"
    return "${minutes / (24 * 60)} дн"
}
