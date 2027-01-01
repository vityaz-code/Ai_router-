package dev.aihub.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Навыки языков: router/skills.py. Открывает и растит их только сервер, телефон показывает готовое
// и сам XP не считает: иначе его можно было бы накрутить повтором запроса.

@Serializable
data class SkillNode(
    val id: String, // es.querer
    val language: String,
    val item: String,
    val title: String,
    val unlocked: Boolean,
    val tier: Int, // 0 - ещё не открыт
    @SerialName("max_tier") val maxTier: Int,
    val xp: Int,
    @SerialName("tier_xp") val tierXp: Int,
    @SerialName("next_xp") val nextXp: Int? = null, // null - ступень последняя
    val evidence: Int, // засчитанные ответы, подтверждённые Gemini
    val unverified: Int, // удачные, но не проверенные: XP не дают
    val verification: String? = null, // null - подтверждать пока нечего
    val due: Boolean,
) {
    /** Доля пути до следующей ступени. */
    val progress: Float
        get() = when {
            !unlocked -> 0f
            nextXp == null || nextXp <= tierXp -> 1f
            else -> ((xp - tierXp).toFloat() / (nextXp - tierXp)).coerceIn(0f, 1f)
        }

    val rank: String get() = if (unlocked) "ступень $tier из $maxTier" else "ещё не открыт"
}

@Serializable
data class SkillUnlockEvent(
    val id: String, // один на ответ: повторно не показывается
    val kind: String,
    val xp: Int,
    val verification: String,
    val reel: String? = null, // карточка ленты, с которой начали
    val skill: SkillNode,
) {
    /** Новость, ради которой стоит вибрировать. */
    val achievement: Boolean get() = kind == UNLOCKED || kind == LEVEL_UP

    val message: String
        get() = when (kind) {
            UNLOCKED -> "Навык открыт: ${skill.title}" + gain(". ")
            LEVEL_UP -> "${skill.title}: ${skill.rank}" + gain(". ")
            "xp" -> "${skill.title}" + gain(": ")
            "repeat" -> "${skill.title}: этот формат сегодня уже засчитан"
            "unverified" -> "${skill.title}: ответ принят, но не проверен, XP не начислен"
            else -> skill.title
        }

    private fun gain(separator: String) = if (xp > 0) "$separator+$xp XP" else ""

    companion object {
        const val UNLOCKED = "unlocked"
        const val LEVEL_UP = "level_up"
    }
}

/** Открытые навыки: сначала с важными пробелами, затем те, что пора повторить, затем высокие ступени. */
fun Language.unlockedSkills(): List<SkillNode> =
    items.mapNotNull { item -> item.skill?.takeIf { it.unlocked }?.let { item.gap to it } }
        .sortedWith(compareBy({ GapKind.of(it.first)?.ordinal ?: GapKind.entries.size }, { !it.second.due }, { -it.second.tier }, { -it.second.xp }))
        .map { it.second }
