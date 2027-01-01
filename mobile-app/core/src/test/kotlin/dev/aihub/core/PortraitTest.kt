package dev.aihub.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Правила пробелов живут на сервере (tests/test_portrait.py), здесь - чтение и показ. */
class PortraitTest {
    private fun need(
        status: String = "gap", reason: String? = null, verifiedOn: String? = "2026-12-20", url: String = "https://uni.example/a",
        lacks: Double? = null, levelGap: Int? = null,
    ) = Requirement(
        "id", "manual", "Условие", status, if (reason == null) "verified" else "[UNVERIFIED]", reason, url, "2026-12-01", verifiedOn,
        lacks = lacks, level = "B2", courseLevel = "A1", levelGap = levelGap,
    )

    @Test
    fun `every gap kind has its own words and an unknown one is kept`() {
        assertEquals(listOf("fragile", "unverified_only", "stale_high", "unseen"), GapKind.entries.dropLast(1).map { it.id })
        assertEquals(GapKind.entries.size, GapKind.entries.map { it.label }.toSet().size)
        assertNull(GapKind.of(null))
        assertEquals(GapKind.OTHER, GapKind.of("later"))
    }

    @Test
    fun `evidence never invents a date`() {
        fun state(score: Double?, verified: Int, last: String?) = DimensionState("usage", score, verified, last, 0.85).evidence
        assertEquals("оценок нет", state(null, 0, null))
        assertEquals("подтверждённых ответов нет", state(0.9, 0, null))
        assertEquals("подтверждений: 2, дата неизвестна", state(0.9, 2, null))
        assertEquals("подтверждений: 2, последнее 2026-12-20", state(0.9, 2, "2026-12-20"))
    }

    @Test
    fun `provenance always shows when the requirement was written down and checked`() {
        for (reason in listOf(null, "not_checked", "outdated", "intake_passed", "later")) {
            val date = "2026-12-20".takeIf { reason != "not_checked" }
            val text = need(reason = reason, verifiedOn = date).provenance
            assertTrue(text, "2026-12-01" in text && (date == null || date in text))
        }
        assertTrue("не сверено" in need(reason = "not_checked", verifiedOn = null).provenance)
        assertTrue("null" !in need(reason = "intake_passed", verifiedOn = null).provenance)
        assertTrue("null" !in need(reason = "later", verifiedOn = null).provenance)
    }

    @Test
    fun `progress says what is missing`() {
        assertEquals("Не хватает: 1,5 из 20", need(lacks = 1.5).progress)
        assertEquals("Курс здесь A1, нужен B2", need(levelGap = 3).progress)
        assertEquals("Есть пробелы", need(levelGap = 0).progress)
        assertEquals("Данных пока нет", need("no_data").progress)
        assertEquals("По занятиям здесь выполнено", need("met").progress)
        assertEquals("Проверь сам", need("manual").progress)
    }

    @Test
    fun `only a plain https page opens in the browser`() {
        assertEquals("https://uni.example/a", need().page)
        for (url in listOf("http://uni.example", "javascript:alert(1)", "intent://x", "https://me@uni.example/", "https://", "не адрес")) {
            assertNull(url, need(url = url).page)
        }
    }

    @Test
    fun `summary lists only existing gaps, important first`() {
        assertEquals("держится слабо: 2, ещё не проверялось: 5", gapSummary(mapOf("unseen" to 5, "stale_high" to 0, "fragile" to 2)))
        assertEquals("", gapSummary(mapOf("fragile" to 0)))
    }
}
