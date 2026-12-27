package dev.aihub.mobile

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import dev.aihub.core.Department
import dev.aihub.mobile.ui.AccountsScreen
import dev.aihub.mobile.ui.CodingTab
import dev.aihub.mobile.ui.ConnectionScreen
import dev.aihub.mobile.ui.DailyTab
import dev.aihub.mobile.ui.HubTheme
import dev.aihub.mobile.ui.StudyTab

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Снимок экрана для списка недавних система хранит на диске дольше, чем живёт Daily.
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        setContent { HubTheme { Hub(application as HubApp) } }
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

@Composable
fun Hub(app: HubApp) {
    var tab by rememberSaveable { mutableStateOf(Department.CODING) }
    var settings by rememberSaveable { mutableStateOf(!app.connection.ready) }
    var accounts by rememberSaveable { mutableStateOf(false) }
    BackHandler(settings && app.connection.ready) { settings = false }
    Scaffold(bottomBar = {
        NavigationBar {
            for (department in Department.entries) NavigationBarItem(
                selected = !settings && tab == department,
                onClick = { tab = department; settings = false; accounts = false },
                enabled = app.connection.ready,
                icon = { Icon(painterResource(ICONS.getValue(department)), null) },
                label = { Text(department.title) },
            )
            NavigationBarItem(
                selected = settings,
                onClick = { settings = true; accounts = false },
                icon = { Icon(painterResource(R.drawable.ic_connection), null) },
                label = { Text("Связь") },
            )
        }
    }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
            when {
                accounts -> AccountsScreen(app.accounts) { accounts = false }
                settings || !app.connection.ready ->
                    ConnectionScreen(app.connection, onAccounts = { settings = true; accounts = true }) { settings = false }
                tab == Department.CODING -> CodingTab(app.coding)
                tab == Department.STUDY -> StudyTab(app.study)
                else -> DailyTab(app.daily)
            }
        }
    }
}
