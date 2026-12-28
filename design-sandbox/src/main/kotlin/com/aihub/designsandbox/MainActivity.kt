package com.aihub.designsandbox

import android.graphics.Color.TRANSPARENT
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.aihub.designsandbox.ui.HapticLensTabs
import com.aihub.designsandbox.ui.HubTheme
import com.aihub.designsandbox.ui.LensItem
import com.aihub.designsandbox.ui.LocalDock
import com.aihub.designsandbox.ui.LocalTopInset
import com.aihub.designsandbox.ui.SurfaceLayer
import com.aihub.designsandbox.ui.Tuning
import com.aihub.designsandbox.ui.ambient
import com.aihub.designsandbox.ui.backdropSource
import com.aihub.designsandbox.ui.rememberBackdrop
import com.aihub.designsandbox.ui.rememberEffects

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(TRANSPARENT), SystemBarStyle.dark(TRANSPARENT))
        setContent { Sandbox() }
    }
}

@Composable
fun Sandbox() {
    var tuning by rememberSaveable(stateSaver = Tuning.saver) { mutableStateOf(Tuning()) }
    var mocks by rememberSaveable { mutableStateOf(false) }
    var open by rememberSaveable { mutableStateOf(false) }
    val pages = rememberSaveableStateHolder()
    HubTheme(rememberEffects(tuning)) {
        val backdrop = rememberBackdrop()
        val page = MaterialTheme.colorScheme.background
        BoxWithConstraints(Modifier.fillMaxSize().ambient()) {
            val tall = maxHeight * 0.4f // остальное занимает страница, на ней и видно правки
            Scaffold(containerColor = Color.Transparent, contentColor = MaterialTheme.colorScheme.onBackground, bottomBar = {
                Column(
                    // Ниже верхней панели страница закончена: в щели между панелями её строки не торчат.
                    Modifier.drawBehind { drawRect(Brush.verticalGradient(listOf(page.copy(alpha = 0f), page), 0f, 28.dp.toPx())) }
                        .navigationBarsPadding().padding(horizontal = 12.dp).padding(bottom = 8.dp),
                    Arrangement.spacedBy(8.dp),
                ) {
                    TuningSheet(tuning, open, tall, backdrop, onOpen = { open = it }) { tuning = it }
                    SurfaceLayer(backdrop = backdrop) {
                        HapticLensTabs(listOf(LensItem(false, "Детали"), LensItem(true, "Экраны")), mocks, fill = true, plain = true) { mocks = it }
                    }
                }
            }) { padding ->
                CompositionLocalProvider(LocalDock provides padding.calculateBottomPadding(), LocalTopInset provides padding.calculateTopPadding()) {
                    Box(Modifier.fillMaxSize().backdropSource(backdrop)) {
                        pages.SaveableStateProvider(mocks) { if (mocks) Mocks() else Showcase() }
                    }
                }
            }
        }
    }
}
