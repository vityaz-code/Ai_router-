package dev.aihub.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Правила XP живут на сервере (tests/test_skills.py), здесь - чтение и показ. */
class SkillsTest {
    private fun node(item: String = "querer", tier: Int = 2, xp: Int = 30, from: Int = 20, next: Int? = 45, due: Boolean = false) =
        SkillNode("es.$item", "es", item, item, tier > 0, tier, 5, xp, from, next, 3, 1, "verified", due)

    private fun event(kind: String, xp: Int, verification: String = "verified") = SkillUnlockEvent("a", kind, xp, verification, null, node())

    @Test
    fun `event is read as the server sends it`() {
        val event = ApiJson.decodeFromString<SkillUnlockEvent>(
            """{"id":"feedfeedfeed","kind":"unlocked","xp":10,"verification":"verified","reel":"aaaaaaaaaaaa","skill":{"id":"es.querer",
            "language":"es","item":"querer","title":"Quiero","unlocked":true,"tier":1,"max_tier":5,"xp":10,"tier_xp":0,"next_xp":20,
            "evidence":1,"unverified":0,"verification":"verified","due":false}}""",
        )
        assertTrue(event.achievement)
        assertEquals("aaaaaaaaaaaa", event.reel)
        assertEquals("Навык открыт: Quiero. +10 XP", event.message)
        assertEquals(0.5f, event.skill.progress)
        assertEquals("ступень 1 из 5", event.skill.rank)
    }

    @Test
    fun `only confirmed answers are announced as achievements`() {
        assertEquals("querer: ступень 2 из 5. +10 XP", event("level_up", 10).message)
        assertTrue(event("level_up", 10).achievement)
        assertEquals("Навык открыт: querer", event("unlocked", 0).message)
        for (kind in listOf("xp", "repeat", "unverified", "later")) assertFalse(kind, event(kind, 0).achievement)
        val guess = event("unverified", 0, "[UNVERIFIED]")
        assertTrue("не проверен" in guess.message && "+" !in guess.message)
        assertEquals(Verification.UNVERIFIED, Verification.of(guess.verification))
    }

    @Test
    fun `progress stays inside the bar`() {
        assertEquals(0.4f, node().progress)
        assertEquals(1f, node(tier = 5, xp = 200, from = 120, next = null).progress)
        assertEquals(0f, node(tier = 0, xp = 5, from = 0, next = 20).progress) // закрытый
        assertEquals(1f, node(xp = 99).progress)
        assertEquals(1f, node(from = 45, next = 45).progress)
    }

    @Test
    fun `list shows unlocked skills, due ones first`() {
        val engine = Engine(1, 0, 0, null, emptyMap())
        val nodes = listOf(node("a", tier = 1), node("b", tier = 3), node("c", tier = 0), node("d", tier = 1, due = true), null)
        val items = nodes.mapIndexed { i, skill -> LanguageItem("i$i", "", "", null, 0.0, false, null, engine, skill) }
        val language = Language("es", "Español", "", emptyMap(), 0, 0, 0, 0, items)
        assertEquals(listOf("d", "b", "a"), language.unlockedSkills().map { it.item })
    }

    @Test
    fun `skills with important gaps come first`() {
        val engine = Engine(1, 0, 0, null, emptyMap())
        val kinds = listOf("a" to null, "b" to "stale_high", "c" to "unseen", "d" to "fragile", "e" to "later")
        val items = kinds.map { (id, gap) -> LanguageItem(id, "", "", null, 0.0, false, null, engine, node(id, due = id == "a"), gap) }
        val language = Language("es", "Español", "", emptyMap(), 0, 0, 0, 0, items)
        assertEquals(listOf("d", "b", "c", "e", "a"), language.unlockedSkills().map { it.item })
    }

    @Test
    fun `older server without skills is still understood`() {
        val item = ApiJson.decodeFromString<LanguageItem>(
            """{"id":"querer","title":"","about":"","mastery":0.6,"closed":false,"engine":{"tier":1,"attempts":0,"hints":0,"latency_ms":null,"error_tags":{}}}""",
        )
        assertNull(item.skill)
    }
}
