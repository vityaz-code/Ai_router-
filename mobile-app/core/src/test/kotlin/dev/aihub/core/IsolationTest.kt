package dev.aihub.core

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class IsolationTest {
    private val phone = Phone()

    private fun fill() {
        phone.storage.coding.remember("Задача", "CODING-SECRET")
        phone.storage.study.remember("Занятие", "STUDY-SECRET")
        phone.storage.languages.remember("Урок", "LANGUAGES-SECRET")
        phone.storage.daily.add(DailyMessage(Author.USER, "DAILY-SECRET", "note.txt"), "DAILY-FILE")
        Department.entries.forEach { phone.storage.setToken(it, token(it)) }
    }

    @Test
    fun `daily never reaches history or export of other departments`() {
        fill()
        for ((store, own) in listOf(
            phone.storage.coding to "CODING-SECRET", phone.storage.study to "STUDY-SECRET", phone.storage.languages to "LANGUAGES-SECRET",
        )) {
            assertEquals(listOf(own), store.history().map { it.text })
            val export = store.export()
            assertTrue(own in export)
            for (foreign in listOf("DAILY", "CODING-SECRET", "STUDY-SECRET", "LANGUAGES-SECRET") - own) assertFalse(foreign in export)
        }
        val vault = Vault(File(phone.root, "daily/data"), Department.DAILY) { phone.keys.getValue(Department.DAILY) }
        assertThrows(IllegalArgumentException::class.java) { WorkStore(Department.DAILY, vault) { phone.now } }
    }

    @Test
    fun `file copied into another department is unreadable`() {
        fill()
        val source = phone.files("daily/data").first { it.name.endsWith(".message") }
        val copy = "h-${START.toString().padStart(15, '0')}-00000000"
        source.copyTo(File(phone.root, "coding/data/$copy"))
        phone.files("coding/data").first { it.name != copy }.copyTo(File(phone.root, "study/data/$copy"))
        assertEquals(listOf("CODING-SECRET"), phone.storage.coding.history().map { it.text })
        assertEquals(listOf("STUDY-SECRET"), phone.storage.study.history().map { it.text })
        // Токен чужого отдела так же не подставить
        File(phone.root, "coding/secrets/token").copyTo(File(phone.root, "daily/secrets/token"), overwrite = true)
        assertNull(phone.storage.token(Department.DAILY))
    }

    @Test
    fun `binding holds even if two departments shared a key`() {
        val key = phone.keys.getValue(Department.DAILY)
        val daily = Vault(File(phone.root, "a/data"), Department.DAILY) { key }
        val study = Vault(File(phone.root, "b/data"), Department.STUDY) { key }
        daily.put("x", "secret".toByteArray())
        File(phone.root, "a/data/x").copyTo(File(phone.root, "b/data/x"))
        File(phone.root, "a/data/x").copyTo(File(phone.root, "a/data/y"))
        assertNotNull(daily.get("x"))
        assertNull(study.get("x"))
        assertNull(daily.get("y"))
    }

    @Test
    fun `nothing readable is left on disk`() {
        fill()
        val content = phone.files("").joinToString { it.name + it.readBytes().toString(Charsets.ISO_8859_1) }
        for (secret in listOf("SECRET", "DAILY-FILE", "note.txt", "-token-")) assertFalse(secret, secret in content)
    }

    @Test
    fun `tokens survive restart and stay out of strings`() {
        fill()
        val reopened = phone.open()
        Department.entries.forEach { assertEquals(token(it).value, reopened.token(it)?.value) }
        assertFalse("coding" in token(Department.CODING).toString())
        reopened.setToken(Department.STUDY, null)
        assertNull(reopened.token(Department.STUDY))
        assertNotNull(reopened.token(Department.CODING))
        for (bad in listOf("short", "x".repeat(31), "я".repeat(40), "x".repeat(20) + "\n" + "x".repeat(20))) {
            val error = assertThrows(IllegalArgumentException::class.java) { Token.parse(bad) }
            assertFalse(bad in error.message!!)
        }
    }

    @Test
    fun `wipe removes everything`() {
        fill()
        phone.storage.endpoint = Endpoint.parse("http://100.64.0.1:8080")
        assertEquals("http://100.64.0.1:8080", phone.open().endpoint.toString())
        phone.storage.wipe()
        assertEquals(emptyList<File>(), phone.files(""))
    }

    @Test
    fun `work started before a wipe saves nothing after it`() {
        val storage = phone.storage
        val (coding, study, daily) = listOf(storage.coding.generation, storage.study.generation, storage.daily.generation)
        val languages = storage.languages.generation
        fill()
        storage.wipe()
        storage.coding.remember("t", "late", coding)
        storage.study.put("step", "late", study)
        storage.languages.put("step", "late", languages)
        assertNull(storage.daily.add(DailyMessage(Author.USER, "late"), "file", daily))
        assertEquals(emptyList<File>(), phone.files(""))
        storage.coding.remember("t", "new") // новая работа сохраняется
        assertEquals(1, storage.coding.history().size)
    }

    @Test
    fun `history is limited and slots are separate`() {
        repeat(105) {
            phone.now += 1000
            phone.storage.coding.remember("$it", "text")
        }
        assertEquals(100, phone.storage.coding.history().size)
        assertEquals("104", phone.storage.coding.history().first().title)
        phone.storage.study.put("step", "value")
        assertEquals("value", phone.open().study.get("step"))
        assertNull(phone.storage.coding.get("step"))
        assertNull(phone.storage.languages.get("step"))
        assertThrows(IllegalArgumentException::class.java) { phone.storage.study.put("/../../x", "value") }
    }
}
