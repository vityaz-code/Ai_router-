package dev.aihub.core

/** Владелец отдельной папки и отдельного ключа шифрования на телефоне. */
sealed interface Owner {
    val id: String
}

enum class Department(override val id: String, val title: String) : Owner {
    CODING("coding", "Coding"),
    STUDY("study", "Study"),
    DAILY("daily", "Daily"),
}

/** Управление подключениями. Это не отдел: данных у него нет, только ADMIN_TOKEN. */
data object Admin : Owner {
    override val id = "admin"
}
