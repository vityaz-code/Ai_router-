package dev.aihub.core

/** Разметка, которая встречается в ответах и дневниках. Остальное показывается как есть. */
sealed interface Block {
    data class Heading(val level: Int, val text: String) : Block
    data class Paragraph(val text: String) : Block
    data class Item(val depth: Int, val marker: String, val text: String) : Block
    data class Quote(val text: String) : Block
    data class Code(val text: String) : Block
}

data class Span(val text: String, val bold: Boolean = false, val code: Boolean = false)

object Markdown {
    private val HEADING = Regex("""(#{1,6})\s+(.+)""")
    private val ITEM = Regex("""(\s*)([-*+]|\d+[.)])\s+(.+)""")
    private val FENCE = Regex("""\s*(`{3,}|~{3,}).*""")
    private val INLINE = Regex("""\*\*(.+?)\*\*|`([^`]+)`""")

    fun parse(text: String): List<Block> {
        val blocks = mutableListOf<Block>()
        val paragraph = mutableListOf<String>()
        fun flush() {
            if (paragraph.isNotEmpty()) blocks += Block.Paragraph(paragraph.joinToString("\n"))
            paragraph.clear()
        }
        val lines = text.lines().iterator()
        while (lines.hasNext()) {
            val line = lines.next()
            val fence = FENCE.matchEntire(line)?.groupValues?.get(1)
            val heading = HEADING.matchEntire(line)
            val item = ITEM.matchEntire(line)
            when {
                fence != null -> {
                    flush()
                    val code = mutableListOf<String>()
                    while (lines.hasNext()) {
                        val next = lines.next()
                        if (next.trim().startsWith(fence)) break
                        code += next
                    }
                    blocks += Block.Code(code.joinToString("\n"))
                }
                line.isBlank() -> flush()
                heading != null -> {
                    flush()
                    blocks += Block.Heading(heading.groupValues[1].length, heading.groupValues[2].trim())
                }
                item != null -> {
                    flush()
                    val (indent, marker, content) = item.destructured
                    blocks += Block.Item(indent.length / 2, if (marker[0].isDigit()) marker else "•", content)
                }
                line.trimStart().startsWith(">") -> {
                    flush()
                    val content = line.trimStart().removePrefix(">").trim()
                    val last = blocks.lastOrNull()
                    if (last is Block.Quote) blocks[blocks.lastIndex] = Block.Quote("${last.text}\n$content")
                    else blocks += Block.Quote(content)
                }
                else -> paragraph += line.trim()
            }
        }
        flush()
        return blocks
    }

    fun spans(text: String): List<Span> {
        val result = mutableListOf<Span>()
        var position = 0
        for (match in INLINE.findAll(text)) {
            if (match.range.first > position) result += Span(text.substring(position, match.range.first))
            val (bold, code) = match.destructured
            result += if (bold.isNotEmpty()) Span(bold, bold = true) else Span(code, code = true)
            position = match.range.last + 1
        }
        if (position < text.length) result += Span(text.substring(position))
        return result
    }
}
