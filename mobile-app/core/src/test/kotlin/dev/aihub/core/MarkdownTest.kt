package dev.aihub.core

import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownTest {
    @Test
    fun blocks() {
        val text = "# Titre\nligne\nsuite\n\n- un\n  - deux\n1. trois\n> cité\n> encore\n```py\n# code\n```\n```\nhors"
        val expected = listOf(
            Block.Heading(1, "Titre"),
            Block.Paragraph("ligne\nsuite"),
            Block.Item(0, "•", "un"),
            Block.Item(1, "•", "deux"),
            Block.Item(0, "1.", "trois"),
            Block.Quote("cité\nencore"),
            Block.Code("# code"),
            Block.Code("hors"), // незакрытый блок не теряется
        )
        assertEquals(expected, Markdown.parse(text))
    }

    @Test
    fun spans() {
        assertEquals(
            listOf(Span("a "), Span("b", bold = true), Span(" "), Span("c*", code = true), Span(" 2 * 3")),
            Markdown.spans("a **b** `c*` 2 * 3"),
        )
    }
}
