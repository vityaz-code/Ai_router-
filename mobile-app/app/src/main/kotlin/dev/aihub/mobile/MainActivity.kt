package dev.aihub.mobile

import android.graphics.Color.TRANSPARENT
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.aihub.core.Department
import dev.aihub.mobile.ui.AccountsScreen
import dev.aihub.mobile.ui.CodingTab
import dev.aihub.mobile.ui.ConnectionScreen
import dev.aihub.mobile.ui.DailyTab
import dev.aihub.mobile.ui.HapticLensTabs
import dev.aihub.mobile.ui.HubTheme
import dev.aihub.mobile.ui.LensItem
import dev.aihub.mobile.ui.LocalDock
import dev.aihub.mobile.ui.LocalTopInset
import dev.aihub.mobile.ui.StudyTab
import dev.aihub.mobile.ui.SurfaceLayer
import dev.aihub.mobile.ui.ambient
import dev.aihub.mobile.ui.backdropSource
import dev.aihub.mobile.ui.platformOf
import dev.aihub.mobile.ui.rememberBackdrop

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Тема всегда тёмная, поэтому и значки системных полос всегда светлые.
        enableEdgeToEdge(SystemBarStyle.dark(TRANSPARENT), SystemBarStyle.dark(TRANSPARENT))
        // Снимок экрана для списка недавних система хранит на диске дольше, чем живёт Daily.
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        setContent { Hub(application as HubApp) }
    }

    override fun onStart() {
        super.onStart()
        (application as HubApp).daily.refresh() // чистит просроченное на любой вкладке
    }
}

@Composable
fun hubApp(): HubApp = LocalContext.current.applicationContext as HubApp

private val ICONS = mapOf(
    Department.CODING to R.drawable.ic_coding,
    Department.STUDY to R.drawable.ic_study,
    Department.DAILY to R.drawable.ic_daily,
)

private const val LINK = "connection"

/** До Android 13 снимок для списка недавних отключается только вместе со скриншотами экрана. */
@Composable
private fun Secure(enabled: Boolean) {
    val window = LocalActivity.current?.window
    DisposableEffect(window, enabled) {
        if (enabled) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Hub(app: HubApp) {
    var tab by rememberSaveable { mutableStateOf(Department.CODING) }
    var settings by rememberSaveable { mutableStateOf(!app.connection.ready) }
    var platform by rememberSaveable { mutableStateOf<String?>(null) } // открытая форма подключения
    val linked = settings || platform != null || !app.connection.ready
    BackHandler(settings && app.connection.ready) { settings = false }
    if (Build.VERSION.SDK_INT < 33) Secure(linked || tab == Department.DAILY)
    HubTheme {
        val backdrop = rememberBackdrop()
        val typing = WindowInsets.isImeVisible
        Scaffold(Modifier.ambient(), containerColor = Color.Transparent, contentColor = MaterialTheme.colorScheme.onBackground, bottomBar = {
            // При наборе панель всё равно закрыта клавиатурой.
            // Ниже середины панели страница обрывается, чтобы строки не торчали из-под края.
            val page = MaterialTheme.colorScheme.background
            if (!typing) SurfaceLayer(Modifier.drawBehind { drawRect(page, Offset(0f, center.y)) }.navigationBarsPadding().padding(horizontal = 12.dp).padding(bottom = 8.dp), backdrop) {
                val items = Department.entries.map { LensItem(it.id, it.title, ICONS.getValue(it), app.connection.ready) } +
                    LensItem(LINK, "Связь", R.drawable.ic_connection)
                HapticLensTabs(items, if (linked) LINK else tab.id, fill = true, plain = true) { id ->
                    platform = null
                    settings = id == LINK
                    Department.entries.find { it.id == id }?.let { tab = it }
                }
            }
        }) { padding ->
            // Страница проходит под панелью и под строкой состояния. Отступы сверху и снизу делает сама страница.
            CompositionLocalProvider(LocalDock provides if (typing) 0.dp else padding.calculateBottomPadding(), LocalTopInset provides padding.calculateTopPadding()) {
                Box(Modifier.fillMaxSize().imePadding().backdropSource(backdrop)) {
                    val target = platformOf(platform)
                    when {
                        target != null -> AccountsScreen(app.accounts, app.connection, target) { platform = null }
                        linked -> ConnectionScreen(app.connection, app.accounts, onPlatform = { settings = true; platform = it }) { settings = false }
                        tab == Department.CODING -> CodingTab(app.coding)
                        tab == Department.STUDY -> StudyTab(app.study, app.languages, app.feed, app.portrait)
                        else -> DailyTab(app.daily)
                    }
                }
            }
        }
    }
}
