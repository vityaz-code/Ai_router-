package dev.aihub.core

import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keystore сейчас не отвечает. Это не потеря ключа: данные целы и могут прочитаться позже,
 * поэтому удалять их по такой ошибке нельзя.
 */
class KeyUnavailable(cause: Throwable) : IOException(TEXT, cause) {
    companion object {
        const val TEXT = "Хранилище ключей телефона сейчас не отвечает. Данные не удалены, повтори позже."
    }
}

/**
 * Папка зашифрованных файлов одного отдела или Admin (AES-256-GCM).
 *
 * У каждого отдела своя папка и свой ключ. Отдел, раздел и имя входят в подпись, поэтому
 * файл, скопированный в хранилище другого отдела или переименованный, не прочитается.
 */
class Vault(private val dir: File, private val owner: Owner, private val key: () -> SecretKey) {

    fun put(name: String, data: ByteArray) {
        val sealed = keystore {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key()) // IV выбирает Keystore
            cipher.updateAAD(binding(name))
            cipher.iv + cipher.doFinal(data)
        }
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("cannot create $dir")
        val temporary = File(dir, "${UUID.randomUUID()}$TEMPORARY")
        try {
            temporary.writeBytes(sealed)
            if (!temporary.renameTo(file(name))) throw IOException("cannot write $name")
        } finally {
            temporary.delete()
        }
    }

    /**
     * null, если записи нет или её уже не расшифровать: чужая, повреждена, ключ утерян и создан заново.
     * Если не отвечает сам Keystore - KeyUnavailable.
     */
    fun get(name: String): ByteArray? {
        val sealed = try {
            file(name).readBytes()
        } catch (_: IOException) {
            return null
        }
        if (sealed.size <= IV_BYTES) return null
        return keystore {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
            cipher.updateAAD(binding(name))
            try {
                cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
            } catch (_: AEADBadTagException) {
                null // единственный признак, что ключ не от этой записи
            }
        }
    }

    /** Android сообщает о сбое Keystore и проверяемыми исключениями, и ProviderException. */
    private fun <T> keystore(block: () -> T): T = try {
        block()
    } catch (e: GeneralSecurityException) {
        throw KeyUnavailable(e)
    } catch (e: ProviderException) {
        throw KeyUnavailable(e)
    }

    fun delete(name: String): Boolean = file(name).delete()

    /** Все файлы папки, включая недописанные: их тоже нужно уметь удалить. */
    fun names(): List<String> = dir.list()?.sorted().orEmpty()

    fun clear() {
        dir.deleteRecursively()
    }

    private fun file(name: String): File {
        require(NAME.matches(name)) { "bad record name" }
        return File(dir, name)
    }

    private fun binding(name: String) = "v1/${owner.id}/${dir.name}/$name".toByteArray()

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
        const val TEMPORARY = ".tmp"
        val NAME = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,99}")
    }
}
