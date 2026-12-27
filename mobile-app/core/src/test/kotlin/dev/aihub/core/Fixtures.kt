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
    val keys: Map<Department, SecretKey> = Department.entries.associateWith {
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }
    var storage = open()

    fun open() = Storage(root, keys::getValue) { now }

    fun files(path: String): List<File> = File(root, path).walk().filter { it.isFile }.toList()
}

fun token(department: Department) = Token.parse("${department.id}-token-".padEnd(40, 'x'))
