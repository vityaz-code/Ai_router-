package dev.aihub.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun `active time skips pauses and is never invented`() {
        var now = 0L
        val timer = ActiveTimer { now }
        timer.resume()
        assertNull(timer.elapsed) // шаг открыт до запуска, начало неизвестно
        timer.start()
        now = 1000
        timer.pause()
        timer.pause()
        now = 9000
        assertEquals(1000L, timer.elapsed)
        timer.resume()
        timer.resume()
        now = 9500
        assertEquals(1500L, timer.elapsed)
        timer.stop()
        timer.resume()
        assertNull(timer.elapsed)
    }

    @Test
    fun `language grade keeps the marker, corrections and registers`() {
        val graded = ApiJson.decodeFromString<LanguageGraded>(
            """{"status":"graded","language":"fr","item":"x","scores":{"usage":0.5},"feedback":"Ок","corrections":[{"wrong":"a","right":"b"}],
            "variants":[{"register":"familier","text":"T","nuance":"N"}],"answer_check":{"status":"unverified","notes":"норма не найдена"},
            "verification":"[UNVERIFIED]","mastery":0.5,"closed":false,"srs":null,
            "engine":{"tier":2,"attempts":1,"hints":0,"latency_ms":null,"error_tags":{}}}""",
        )
        val text = graded.toMarkdown()
        for (part in listOf("[UNVERIFIED] не проверено", "естественность: 50%", "a → **b**", "familier: **T**. N", "норма не найдена")) {
            assertTrue(part, part in text)
        }
    }

    @Test
    fun `boss result speaks of lateness and points`() {
        val late = BossResult("graded", "maths", mapOf("x" to 0.7), 14.5, null, onTime = false, defeated = false,
            answerCheck = FactCheck("verified"), verification = "verified")
        for (part in listOf("14,5 / 20", "x: 70%", "после срока")) assertTrue(part, part in late.toMarkdown())
        assertEquals("1:05", countdown(65))
        assertEquals("0:00", countdown(-3))
        assertEquals("unknown_tag", label("unknown_tag"))
    }

    @Test
    fun durations() {
        assertEquals("24 ч 00 мин", duration(DAY))
        assertEquals("1 мин", duration(1))
        assertEquals("0 мин", duration(-5))
        assertEquals("3 дн", duration(3 * DAY))
    }

    @Test
    fun `dates and points of the readiness screen`() {
        assertEquals(listOf("30.12", "x"), listOf("2026-12-30", "x").map(::shortDate))
        assertEquals(listOf("сегодня", "завтра", "через 5 дн"), listOf(0, 1, 5).map(::daysLeft))
        assertEquals(listOf(12.5, 7.0, null, null, null), listOf(" 12,5", "7", "", "-1", "1e3").map(::parsePoints))
    }
}
