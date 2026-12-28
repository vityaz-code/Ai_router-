package dev.aihub.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedTest {
    private fun animation(id: String, ttl: Long = 1000, version: Int = 1, frames: String = FRAME) =
        """{"type":"animation_spec","id":"$id","language":"es","level":"A1","level_source":"course","item":"querer","kind":"due",
        "title":"Quiero","verification":"verified","provider":"claude","created_at":"x","expires_at":"x","ttl_seconds":$ttl,
        "animation_spec":{"version":$version,"frames":[$frames]}}"""

    private fun video(id: String, ttl: Long = 1000, url: String = "https://www.tiktok.com/@prof/video/$id") =
        """{"type":"tiktok_educational","id":"$id","language":"es","level":"A2","level_source":"author","title":"Hola","query":"#es",
        "source_url":"$url","author":"prof","verification":"[UNVERIFIED]","created_at":"x","expires_at":"x","ttl_seconds":$ttl}"""

    private fun feed(vararg items: String, status: String = "ok") = ApiJson.decodeFromString<LanguageFeed>(
        """{"language":"es","level":"A1","items":[${items.joinToString()}],"next":{"item":"hay","title":"Hay"},"tiktok":{"status":"$status"}}""",
    )

    private fun LanguageFeed.ids(elapsed: Long = 0) = visible(elapsed).map { it.id }

    @Test
    fun `both formats are read and keep the order of the server`() {
        val feed = feed(animation("a"), animation("b"), video("1"))
        assertEquals(listOf("a", "b", "1"), feed.ids())
        val (first, _, last) = feed.items
        assertEquals("Quiero agua", first.animation!!.frames.single().text)
        assertEquals("Quiero", first.animation.frames.single().highlight)
        assertEquals(Verification.VERIFIED, Verification.of(first.verification))
        assertEquals(Verification.UNVERIFIED, Verification.of(last.verification))
        assertEquals(listOf("#es", "A2", "author"), listOf(last.query, last.level, last.levelSource))
        assertNull(last.animation)
    }

    @Test
    fun `cards disappear when their time is over`() {
        val feed = feed(animation("a", ttl = 100), video("1", ttl = 10), video("2", ttl = 0))
        assertEquals(listOf("a", "1"), feed.ids())
        assertEquals(listOf("a"), feed.ids(10_000))
        assertTrue(feed.ids(100_000).isEmpty())
    }

    @Test
    fun `unknown cards are skipped, the rest of the feed works`() {
        val future = animation("c").replace("animation_spec\",\"id", "hologram\",\"id")
        val feed = feed(future, animation("d", version = 2), animation("e", frames = ""), animation("a"))
        assertEquals(listOf("a"), feed.ids())
    }

    @Test
    fun `only a page of one tiktok video can be opened`() {
        assertTrue(isTikTokVideo("https://www.tiktok.com/@prof.ana_1/video/7386111312293610270"))
        for (url in listOf(
            "http://www.tiktok.com/@prof/video/1", "https://www.tiktok.com.evil.example/@prof/video/1",
            "https://evil@www.tiktok.com/@prof/video/1", "https://www.tiktok.com:444/@prof/video/1",
            "https://www.tiktok.com/login?next=/@prof/video/1", "https://www.tiktok.com/@prof/video/1?x=1",
            "https://www.tiktok.com/@prof/video/1#x", "https://vm.tiktok.com/abc", "javascript:alert(1)", "intent://x", "%",
        )) {
            assertFalse(url, isTikTokVideo(url))
            assertTrue(url, feed(video("1", url = url)).ids().isEmpty())
        }
    }

    @Test
    fun `without videos the animations stay and the reason is known`() {
        for (status in listOf("disabled", "empty", "rate_limited", "auth_error", "unavailable", "invalid_response", "later")) {
            val feed = feed(animation("a"), status = status)
            assertEquals(listOf("a"), feed.ids())
            assertNotNull(status, feed.tiktok.note)
        }
        assertNull(feed(video("1")).tiktok.note)
        assertEquals("hay", feed().next.item) // пустая лента предлагает объяснение
    }

    private companion object {
        const val FRAME = """{"motion":"build","text":"Quiero agua","highlight":"Quiero","caption":"Я хочу воды","ms":2000}"""
    }
}
