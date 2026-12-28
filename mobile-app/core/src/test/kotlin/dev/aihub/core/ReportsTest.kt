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
    fun `concept outside the program is a warning, not an exercise`() {
        val step = ApiJson.decodeFromString<Step>(
            """{"status":"not_in_program","subject":"maths","concept":"x","name":"X","step_id":null,
            "program_check":{"status":"none","reason":null,"facts":null},"verification":"skipped"}""",
        )
        assertTrue(NOT_IN_PROGRAM in step.toMarkdown())
        val cut = Step("step", "maths", question = "Q", programCheck = Facts("unverified", "incomplete"), verification = "[UNVERIFIED]")
        assertTrue("программа не сверена: incomplete" in cut.toMarkdown())
        assertFalse(NOT_IN_PROGRAM in cut.toMarkdown())
    }

    @Test
    fun durations() {
        assertEquals("24 ч 00 мин", duration(DAY))
        assertEquals("1 мин", duration(1))
        assertEquals("0 мин", duration(-5))
        assertEquals("3 дн", duration(3 * DAY))
    }
}
