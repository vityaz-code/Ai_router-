package dev.aihub.core

import java.io.File
import java.io.IOException
import javax.crypto.SecretKey

/** Токен отдела или ADMIN_TOKEN. toString скрыт, чтобы значение не попало в лог или текст ошибки. */
class Token private constructor(val value: String) {
    override fun toString() = "Token(***)"

    companion object {
        const val MIN_LENGTH = 32 // столько же требует gateway

        fun parse(text: String): Token {
            val value = text.trim()
            require(value.length >= MIN_LENGTH) { "Токен короче $MIN_LENGTH символов" }
            require(value.all { it in '!'..'~' }) { "В токене недопустимые символы" }
            return Token(value)
        }
    }
}

/**
 * Всё, что приложение хранит на телефоне:
 *
 *     <root>/endpoint                 адрес gateway
 *     <root>/<отдел>/secrets/token    токен отдела
 *     <root>/admin/secrets/token      ADMIN_TOKEN
 *     <root>/<отдел>/data/            история (coding, study) или записи с TTL (daily)
 *     <root>/study/languages/         история языков
 *
 * keys отдаёт отдельный ключ шифрования на каждый отдел и на Admin.
 */
class Storage(private val root: File, keys: (Owner) -> SecretKey, clock: () -> Long) {
    private val secrets = (Department.entries + Admin).associateWith { vault(it, "secrets", keys) }

    val coding = WorkStore(Department.CODING, vault(Department.CODING, "data", keys), clock)
    val study = WorkStore(Department.STUDY, vault(Department.STUDY, "data", keys), clock)
    /** Языки: свой раздел, поэтому в историю и экспорт школы не попадают, и наоборот. */
    val languages = WorkStore(Department.STUDY, vault(Department.STUDY, "languages", keys), clock)
    val daily = DailyStore(vault(Department.DAILY, "data", keys), clock)

    var endpoint: Endpoint?
        get() = try {
            Endpoint.parse(File(root, "endpoint").readText())
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        set(value) {
            val file = File(root, "endpoint")
            if (value == null) file.delete() else {
                root.mkdirs()
                file.writeText(value.toString())
            }
        }

    /** Если Keystore не отвечает - KeyUnavailable: токен есть, но сейчас его не прочитать. */
    fun token(owner: Owner): Token? =
        secrets.getValue(owner).get("token")?.let { Token.parse(it.decodeToString()) }

    fun setToken(owner: Owner, token: Token?) {
        val vault = secrets.getValue(owner)
        if (token == null) vault.delete("token") else vault.put("token", token.value.toByteArray())
    }

    /** Стирает адрес, токены и данные всех отделов. */
    fun wipe() {
        endpoint = null
        secrets.values.forEach(Vault::clear)
        coding.clear()
        study.clear()
        languages.clear()
        daily.clear()
    }

    private fun vault(owner: Owner, area: String, keys: (Owner) -> SecretKey) =
        Vault(File(root, "${owner.id}/$area"), owner) { keys(owner) }
}
