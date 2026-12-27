package dev.aihub.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportsTest {
    @Test
    fun `unknown status is never shown as verified`() {
        for (status in listOf("[UNVERIFIED]", "unverified", "something new")) {
            assertEquals(Verification.UNVERIFIED, Verification.of(status))
        }
        assertEquals(Verification.VERIFIED, Verification.of("verified"))
        assertEquals(Verification.DISPUTED, Verification.of("disputed"))
    }

    @Test
    fun `task result keeps the marker and hides service tags`() {
        val result = TaskResult(
            "t", "p", "done", Facts("unverified", "gemini_unavailable"), "[UNVERIFIED]",
            answer = "<summary>\nсделано\n</summary>\n<file path=\"a.py\">\nSECRET = 1\n</file>",
            changes = listOf(Change("a.py", "SECRET = 1\n")), usage = Usage(1),
        )
        val text = result.toMarkdown()
        for (part in listOf("[UNVERIFIED] не проверено", "gemini_unavailable", "### Итог\nсделано", "`a.py`", "не записаны")) {
            assertTrue(part, part in text)
        }
        assertFalse("<summary>" in text || "SECRET" in text)
    }

    @Test
    fun durations() {
        assertEquals("24 ч 00 мин", duration(DAY))
        assertEquals("1 мин", duration(1))
        assertEquals("0 мин", duration(-5))
        assertEquals("3 дн", duration(3 * DAY))
    }
}
