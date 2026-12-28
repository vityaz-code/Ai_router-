package com.aihub.designsandbox

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.aihub.designsandbox.ui.Choice
import com.aihub.designsandbox.ui.HapticLensTabs
import com.aihub.designsandbox.ui.LensItem
import com.aihub.designsandbox.ui.Muted
import com.aihub.designsandbox.ui.Notice
import com.aihub.designsandbox.ui.Page
import com.aihub.designsandbox.ui.Primary
import com.aihub.designsandbox.ui.Secondary
import com.aihub.designsandbox.ui.Section
import com.aihub.designsandbox.ui.SlideToConfirm
import com.aihub.designsandbox.ui.SurfaceLayer
import com.aihub.designsandbox.ui.TactileSlider
import com.aihub.designsandbox.ui.glass

private val TABS = listOf(
    LensItem("coding", "Coding", R.drawable.ic_coding), LensItem("study", "Study", R.drawable.ic_study),
    LensItem("daily", "Daily", R.drawable.ic_daily), LensItem("link", "Связь", R.drawable.ic_connection),
)

/** Каждый компонент отдельно, чтобы нажимать и вести пальцем. */
@Composable
fun Showcase() = Page("Детали", "Нажимай, держи и веди пальцем. Панель внизу меняет всё сразу.") {
    var pressed by rememberSaveable { mutableIntStateOf(0) }
    Section("Кнопки") {
        Primary("Подключить") { pressed++ }
        Secondary("Настройки") { pressed++ }
        Muted("Подержи «Настройки» у края: цвет растекается от пальца. Нажатий: $pressed")
    }
    Section("Переключатели") {
        var tab by rememberSaveable { mutableStateOf("study") }
        var mode by rememberSaveable { mutableStateOf("lesson") }
        var place by rememberSaveable { mutableStateOf("lycee") }
        HapticLensTabs(listOf(LensItem("lycee", "Лицей"), LensItem("languages", "Языки")), place, Modifier.fillMaxWidth(), fill = true) { place = it }
        Choice(listOf("lesson" to "Занятие", "ready" to "Готовность", "map" to "Карта", "school" to "Школа"), mode) { mode = it }
        Muted("Нижняя панель")
        SurfaceLayer(Modifier.fillMaxWidth()) { HapticLensTabs(TABS, tab, fill = true, plain = true) { tab = it } }
    }
    Section("Шкала") {
        var step by rememberSaveable { mutableIntStateOf(4) }
        TactileSlider(step, 11, "Проба шкалы", "${step + 1} из 11") { step = it }
        Muted("${step + 1} из 11")
    }
    Section("Подтверждение") {
        var done by rememberSaveable { mutableIntStateOf(0) }
        SlideToConfirm("Сдвинь, чтобы стереть") { done++ }
        SlideToConfirm("Недоступно", enabled = false) {}
        Muted("Подтверждено: $done")
    }
    Section("Карточка") {
        Muted("Свет сверху, яркая кромка слева, тихая справа внизу.")
        Box(Modifier.fillMaxWidth().glass(MaterialTheme.shapes.medium, MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Column(Modifier.padding(16.dp), Arrangement.spacedBy(4.dp)) {
                Text("Карточка в карточке")
                Text("Вложенная поверхность светлее, поэтому мелкий текст на ней белый.", style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
    Notice("Уведомление: та же поверхность с меньшим скруглением.")
}
