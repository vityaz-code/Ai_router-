package dev.aihub.mobile.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.aihub.core.GAPS
import dev.aihub.core.GapKind
import dev.aihub.core.Language
import dev.aihub.core.SkillNode
import dev.aihub.core.SkillUnlockEvent
import dev.aihub.core.Verification
import dev.aihub.core.unlockedSkills
import kotlinx.coroutines.delay

private const val NEWS_MILLIS = 5_000L

/** Открытые навыки всех языков. */
@Composable
fun SkillsView(languages: List<Language>, onPractice: (language: String, item: String) -> Unit) {
    val unlocked = languages.map { it to it.unlockedSkills() }
    if (unlocked.all { it.second.isEmpty() }) Section("Навыки") {
        Text("Пока ни одного.")
        Muted("Навык открывается, когда Gemini подтвердил удачный ответ. Просмотр ленты и непроверенные ответы XP не дают.")
    }
    for ((language, skills) in unlocked) if (skills.isNotEmpty()) Section("${language.name} · ${language.id}, навыков: ${skills.size}") {
        val gaps = language.items.associate { it.id to GapKind.of(it.gap) }
        if (gaps.values.any { it != null }) {
            Secondary("Пробелы в ленте", description = "Тренировать пробелы в ленте: ${language.name}") { onPractice(language.id, GAPS) }
        }
        skills.forEach { skill -> SkillRow(skill, gaps[skill.item]) { onPractice(skill.language, skill.item) } }
    }
}

@Composable
private fun SkillRow(skill: SkillNode, gap: GapKind?, onPractice: () -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
        Text(skill.title, Modifier.weight(1f).alignByBaseline())
        Muted(skill.rank, Modifier.alignByBaseline())
    }
    ScaleBar(skill.progress)
    Muted(experience(skill) + ", подтверждений: ${skill.evidence}")
    skill.verification?.let { Verdict(Verification.of(it)) }
    if (skill.unverified > 0) Muted("Ответов без проверки: ${skill.unverified}, XP за них нет.")
    gap?.let { Muted("Пробел: ${it.label}") }
    if (skill.due) Text("Пора повторить", color = Signals.warn, style = MaterialTheme.typography.bodyMedium)
    Action("Тренировать в ленте", description = "Тренировать в ленте: ${skill.title}", onClick = onPractice)
}

private fun experience(skill: SkillNode) = skill.nextXp?.let { "${skill.xp} из $it XP" } ?: "${skill.xp} XP, последняя ступень"

/** Навык на карточке ленты: где он сейчас и к какой ступени ведёт занятие. */
@Composable
fun SkillBadge(skill: SkillNode, target: Int?) =
    Column(
        Modifier.fillMaxWidth().glass(MaterialTheme.shapes.medium, MaterialTheme.colorScheme.surfaceContainerHigh)
            .semantics(mergeDescendants = true) {}.padding(horizontal = 12.dp, vertical = 8.dp),
        Arrangement.spacedBy(4.dp),
    ) {
        val goal = when {
            !skill.unlocked -> "ответь верно, чтобы открыть"
            skill.nextXp == null -> "последняя ступень"
            else -> "${skill.xp} из ${skill.nextXp} XP до ступени ${target ?: (skill.tier + 1)}"
        }
        Text("Навык: ${skill.rank}", style = MaterialTheme.typography.labelMedium)
        ScaleBar(skill.progress)
        Muted(if (skill.due) "$goal · пора повторить" else goal)
    }

/**
 * Плашка о навыке поверх страницы. Ничего не блокирует, исчезает сама; TalkBack её прочитает.
 * То же самое остаётся в оценке ответа, поэтому пропустить её не страшно.
 */
@Composable
fun SkillNews(event: SkillUnlockEvent?, modifier: Modifier = Modifier, onDone: () -> Unit) {
    if (event == null) return
    val done by rememberUpdatedState(onDone)
    val haptics = rememberHaptics()
    val effects = LocalEffects.current
    val accessibility = LocalAccessibilityManager.current
    val shown = remember(event.id) { Animatable(if (effects.motion) 0f else 1f) }
    LaunchedEffect(event.id) {
        if (event.achievement) haptics.confirm()
        shown.animateTo(1f, effects.settle())
        delay(accessibility?.calculateRecommendedTimeoutMillis(NEWS_MILLIS, containsText = true, containsControls = true) ?: NEWS_MILLIS)
        done()
    }
    Box(modifier.graphicsLayer { alpha = shown.value.coerceIn(0f, 1f); translationY = (1f - shown.value) * 24.dp.toPx() }) {
        SurfaceLayer(shape = MaterialTheme.shapes.large) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }, Arrangement.spacedBy(2.dp)) {
                    Text(event.message)
                    Verdict(Verification.of(event.verification))
                }
                Action("Скрыть", description = "Скрыть новость о навыке", onClick = done)
            }
        }
    }
}
