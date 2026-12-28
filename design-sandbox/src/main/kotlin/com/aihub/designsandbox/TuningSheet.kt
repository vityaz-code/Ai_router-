package com.aihub.designsandbox

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aihub.designsandbox.ui.Backdrop
import com.aihub.designsandbox.ui.HapticLensTabs
import com.aihub.designsandbox.ui.LensItem
import com.aihub.designsandbox.ui.LocalEffects
import com.aihub.designsandbox.ui.Mono
import com.aihub.designsandbox.ui.Muted
import com.aihub.designsandbox.ui.Primary
import com.aihub.designsandbox.ui.Secondary
import com.aihub.designsandbox.ui.Signals
import com.aihub.designsandbox.ui.Strength
import com.aihub.designsandbox.ui.SurfaceLayer
import com.aihub.designsandbox.ui.TactileSlider
import com.aihub.designsandbox.ui.Tuning
import com.aihub.designsandbox.ui.rememberHaptics
import java.util.Locale
import kotlin.math.roundToInt

/** Панель над нижней навигацией. Страница остаётся видна, поэтому правка заметна сразу. */
@Composable
fun TuningSheet(tuning: Tuning, open: Boolean, tall: Dp, backdrop: Backdrop?, modifier: Modifier = Modifier, onOpen: (Boolean) -> Unit, onChange: (Tuning) -> Unit) {
    val haptics = rememberHaptics()
    SurfaceLayer(modifier.fillMaxWidth(), backdrop) {
        Column {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .clickable(role = Role.Button) { haptics.select(); onOpen(!open) }
                    .semantics { stateDescription = if (open) "открыта" else "свёрнута" }.padding(horizontal = 20.dp),
                Arrangement.SpaceBetween, Alignment.CenterVertically,
            ) {
                Text("Настройка стекла", style = MaterialTheme.typography.titleMedium)
                Muted(if (open) "Свернуть" else "Открыть")
            }
            if (open) Column(
                Modifier.heightIn(max = tall).verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
                Arrangement.spacedBy(12.dp),
            ) { Controls(tuning, onChange) }
        }
    }
}

@Composable
private fun Controls(tuning: Tuning, onChange: (Tuning) -> Unit) {
    Knob("Непрозрачность карточек", percent(tuning.surface), tuning.surface, 0.3f, 1f, 0.05f) { onChange(tuning.copy(surface = it)) }
    Contrast(tuning)
    Knob("Блик на кромке", percent(tuning.rim), tuning.rim, 0f, 1.5f, 0.1f) { onChange(tuning.copy(rim = it)) }
    Knob("Свет фона", percent(tuning.ambient), tuning.ambient, 0f, 2f, 0.1f) { onChange(tuning.copy(ambient = it)) }
    Knob("Время слияния", "${tuning.mergeMillis} мс", tuning.mergeMillis.toFloat(), 60f, 600f, 20f) { onChange(tuning.copy(mergeMillis = it.roundToInt())) }
    Knob("Жёсткость пружины", "${tuning.stiffness.roundToInt()}", tuning.stiffness, 100f, 1500f, 20f) { onChange(tuning.copy(stiffness = it)) }
    Text("Вибрация")
    HapticLensTabs(Strength.entries.map { LensItem(it, it.label) }, tuning.haptic, Modifier.fillMaxWidth(), fill = true) { onChange(tuning.copy(haptic = it)) }
    Toggle("Мало памяти", "Как на слабом телефоне: сплошные заливки", tuning.lowRam) { onChange(tuning.copy(lowRam = it)) }
    Toggle("Без анимаций", "Как при системном «Удалить анимации»", tuning.reducedMotion) { onChange(tuning.copy(reducedMotion = it)) }
    Device()
    Text(tuning.code(), style = MaterialTheme.typography.bodySmall, fontFamily = Mono)
    CopyTokens(tuning)
    Secondary("Вернуть как в ai-hub", enabled = tuning != Tuning()) { onChange(Tuning()) }
}

private fun percent(value: Float) = "${(value * 100).roundToInt()}%"

@Composable
private fun Knob(name: String, shown: String, value: Float, from: Float, to: Float, step: Float, onChange: (Float) -> Unit) = Column {
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
        Text(name, Modifier.alignByBaseline())
        Muted(shown, Modifier.alignByBaseline())
    }
    val count = ((to - from) / step).roundToInt() + 1
    // Округление убирает хвосты вроде 0.85000002.
    TactileSlider(((value - from) / step).roundToInt(), count, name, shown) { onChange(((from + it * step) * 100).roundToInt() / 100f) }
}

@Composable
private fun Contrast(tuning: Tuning) {
    val ratio = tuning.mutedContrast()
    val number = String.format(Locale.forLanguageTag("ru"), "%.1f", ratio)
    Text(
        if (ratio >= 4.5f) "Контраст серого текста $number : 1, читается" else "Контраст серого текста $number : 1, нужно не меньше 4,5",
        color = if (ratio >= 4.5f) MaterialTheme.colorScheme.onSurfaceVariant else Signals.warn, style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
private fun Toggle(name: String, hint: String, on: Boolean, onChange: (Boolean) -> Unit) {
    val haptics = rememberHaptics()
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(on, role = Role.Switch) { haptics.select(); onChange(it) },
        Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(name)
            Muted(hint)
        }
        Switch(on, null)
    }
}

/** Что из эффектов сейчас рисуется на самом деле: видно, если телефон что-то отключил сам. */
@Composable
private fun Device() {
    val effects = LocalEffects.current
    fun word(on: Boolean) = if (on) "да" else "нет"
    Muted("Сейчас на этом телефоне: объём ${word(effects.depth)}, живое стекло ${word(effects.merge)}, размытие ${word(effects.blur)}, преломление ${word(effects.refraction)}, анимации ${word(effects.motion)}.")
}

@Composable
private fun CopyTokens(tuning: Tuning) {
    val context = LocalContext.current
    var copied by remember(tuning) { mutableStateOf(false) }
    Primary(if (copied) "Скопировано" else "Copy tokens") {
        context.getSystemService(Context.CLIPBOARD_SERVICE).let { it as ClipboardManager }
            .setPrimaryClip(ClipData.newPlainText("ai-hub glass tokens", tuning.code()))
        copied = true
    }
}
