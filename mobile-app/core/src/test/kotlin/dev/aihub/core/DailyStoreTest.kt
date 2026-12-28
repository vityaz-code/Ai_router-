package dev.aihub.core

import java.io.File
import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.ProviderException
import javax.crypto.KeyGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DailyStoreTest {
    private val phone = Phone()
    private val store get() = phone.storage.daily

    private fun add(text: String, file: String? = null) =
        store.add(DailyMessage(Author.USER, text, file?.let { "file.txt" }), file)

    private fun texts() = store.messages().map { it.value.text }

    @Test
    fun `record lives exactly 86400 seconds`() {
        val stored = add("x", "file")
        assertEquals(START + 86_400_000, stored.expiresAt)

        phone.now = START + DAY - 1
        assertEquals(0, store.purge())
        assertEquals(listOf("x"), texts())
        assertEquals("file", store.attachment(stored.id))

        phone.now = START + DAY
        assertEquals(2, store.purge()) // сообщение и вложение
        assertEquals(emptyList<File>(), phone.files("daily/data"))
    }

    @Test
    fun `reading never returns expired data and deletes it from disk`() {
        val stored = add("old", "file")
        phone.now += DAY / 2
        add("new")
        phone.now = START + DAY
        assertNull(store.attachment(stored.id))
        assertEquals(listOf("new"), texts())
        assertEquals(1, phone.files("daily/data").size)
        assertFalse(store.update(stored.id, stored.value)) // правка не воскрешает запись
        assertEquals(listOf("new"), texts())
    }

    @Test
    fun `update keeps the expiry`() {
        val stored = add("x")
        phone.now += DAY - 1
        assertTrue(store.update(stored.id, stored.value.copy(failed = true)))
        assertTrue(store.messages().single().value.failed)
        assertEquals(stored.expiresAt, store.messages().single().expiresAt)
        phone.now += 1
        assertEquals(emptyList<String>(), texts())
    }

    @Test
    fun `cleanup works after restart and without the key`() {
        add("x", "file")
        phone.now += DAY
        val blind = Vault(File(phone.root, "daily/data"), Department.DAILY) { error("key must not be used") }
        assertEquals(2, DailyStore(blind) { phone.now }.purge())
        assertEquals(emptyList<File>(), phone.files("daily/data"))
    }

    @Test
    fun `keystore failure deletes nothing, a lost key does`() {
        add("x", "file")
        for (failure in listOf(ProviderException("busy"), KeyStoreException("down"), InvalidKeyException("later"))) {
            phone.keystoreFailure = failure
            val error = assertThrows(KeyUnavailable::class.java) { store.messages() }
            assertEquals(KeyUnavailable.TEXT, describe(error))
            assertThrows(KeyUnavailable::class.java) { add("y") }
            assertEquals(2, phone.files("daily/data").size)
        }
        phone.now += DAY // срок действует и без ключа
        assertEquals(2, store.purge())
        phone.keystoreFailure = null
        add("z")
        assertEquals(listOf("z"), texts())

        val fresh = KeyGenerator.getInstance("AES").generateKey()
        val other = DailyStore(Vault(File(phone.root, "daily/data"), Department.DAILY) { fresh }) { phone.now }
        assertEquals(emptyList<Stored<DailyMessage>>(), other.messages())
        assertEquals(emptyList<File>(), phone.files("daily/data"))
    }

    @Test
    fun `renaming a file does not extend its life`() {
        add("x")
        val file = phone.files("daily/data").single()
        file.renameTo(File(file.parentFile, file.name.replace("$START", "${START + DAY}")))
        phone.now += DAY
        assertEquals(emptyList<String>(), texts())
        assertEquals(emptyList<File>(), phone.files("daily/data"))
    }

    @Test
    fun `files without a known expiry are removed`() {
        add("x")
        File(phone.root, "daily/data/leftover.tmp").writeText("x")
        assertEquals(1, store.purge())
        assertEquals(listOf("x"), texts())
    }

    @Test
    fun `clock moved back does not prolong life`() {
        add("x")
        phone.now -= 60_000 // обычная поправка
        assertEquals(listOf("x"), texts())
        phone.now -= DAY
        assertEquals(emptyList<String>(), texts())
    }

    @Test
    fun `cleanup touches only daily`() {
        add("x")
        phone.storage.coding.remember("t", "coding")
        phone.storage.study.remember("t", "study")
        phone.storage.setToken(Department.DAILY, token(Department.DAILY))
        phone.now += 30 * DAY
        store.purge()
        assertEquals(1, phone.storage.coding.history().size)
        assertEquals(1, phone.storage.study.history().size)
        assertEquals(token(Department.DAILY).value, phone.storage.token(Department.DAILY)?.value)
    }

    @Test
    fun `order is kept within one millisecond`() {
        repeat(20) { add("$it") }
        assertEquals(List(20) { "$it" }, texts())
    }
}
