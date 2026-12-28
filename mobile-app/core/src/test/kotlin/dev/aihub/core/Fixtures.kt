package dev.aihub.core

import java.io.File
import java.nio.file.Files
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

const val START = 1_790_000_000_000L
const val DAY = 86_400_000L

/** Хранилище во временной папке, с программными ключами и управляемыми часами. */
class Phone {
    var now = START
    val root: File = Files.createTempDirectory("aihub").toFile()
    val keys: Map<Owner, SecretKey> = (Department.entries + Admin).associateWith {
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }
    var keystoreFailure: Exception? = null
    var storage = open()

    fun open() = Storage(root, { owner -> keystoreFailure?.let { throw it } ?: keys.getValue(owner) }) { now }

    fun files(path: String): List<File> = File(root, path).walk().filter { it.isFile }.toList()
}

fun token(owner: Owner) = Token.parse("${owner.id}-token-".padEnd(40, 'x'))
