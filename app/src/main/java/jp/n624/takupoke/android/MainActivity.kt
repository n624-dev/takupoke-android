package jp.n624.takupoke.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import jp.n624.takupoke.android.materials.MaterialDocumentPickerHost
import jp.n624.takupoke.android.notifications.NotificationPermissionHost
import jp.n624.takupoke.android.notifications.handle
import jp.n624.takupoke.android.shell.AppNavigation
import jp.n624.takupoke.android.shell.AppPreferences
import jp.n624.takupoke.android.shell.ApplicationData
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.ContentView
import jp.n624.takupoke.android.shell.FormScreen
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.NavigationHost
import jp.n624.takupoke.android.shell.Navigator
import jp.n624.takupoke.android.shell.TakupokeTheme
import jp.n624.takupoke.android.shell.applyAppLanguage
import jp.n624.takupoke.android.widget.WidgetDestination
import jp.n624.takupoke.core.common.MainColor
import jp.n624.takupoke.core.l10n.tr
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val navigation by viewModels<AppNavigation>()
    private val startup get() = (application as TakupokeApplication).startup
    private var starting: Job? = null
    private var pendingIntent = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyAppLanguage(this)
        enableEdgeToEdge()
        pendingIntent = savedInstanceState?.getBoolean("pendingIntent") ?: true
        savedInstanceState?.getString("pendingWidget")?.let { name ->
            navigation.pendingWidget = WidgetDestination.entries.firstOrNull { it.name == name }
        }
        setContent {
            val state by startup.state.collectAsState()
            val data = state.data
            if (data == null) {
                TakupokeTheme {
                    NavigationHost(remember { Navigator() }) {
                        FormScreen(tr("たくポケ")) {
                            if (state.failed) {
                                InlineWarning(tr("設定の読み込みまたは保存に失敗しました。端末の空き容量を確認して再試行してください。"))
                                ButtonRow(tr("再試行"), onClick = startup::retry)
                            } else {
                                LoadingRow(tr("読み込み中⋯"))
                            }
                        }
                    }
                }
            } else {
                val color by data.preferences.mainColor.flow.collectAsState()
                CompositionLocalProvider(LocalApplicationData provides data) {
                    TakupokeTheme(MainColor.of(color)) {
                        NotificationPermissionHost(data.notificationCenter)
                        Column {
                            SaveWarning(data.preferences)
                            MaterialDocumentPickerHost(selected = data::selectDocument) { ContentView(navigation) }
                        }
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("pendingIntent", pendingIntent)
        outState.putString("pendingWidget", navigation.pendingWidget?.name)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingIntent = true
        startup.state.value.data?.let { open(it) }
    }

    private fun open(data: ApplicationData) {
        if (!pendingIntent) return
        pendingIntent = false
        val intent = intent ?: return
        data.notifications.handle(intent)
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        navigation.pendingWidget = WidgetDestination.of(intent)
    }

    override fun onStart() {
        super.onStart()
        starting = lifecycleScope.launch {
            val data = startup.state.value.data ?: run {
                val loaded = startup.state.first { it.data != null }.data ?: return@launch
                // The calendar permission observer missed this activity's start.
                loaded.personalEvents.refresh()
                loaded
            }
            open(data)
            data.enterForeground()
        }
    }

    override fun onStop() {
        starting?.cancel()
        if (!isChangingConfigurations) startup.state.value.data?.enterBackground()
        super.onStop()
    }
}

@Composable
private fun SaveWarning(preferences: AppPreferences) {
    val failed by preferences.saveFailed.collectAsState()
    if (failed) {
        Surface {
            Row(Modifier.statusBarsPadding().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                InlineWarning(tr("設定の変更を保存できませんでした。アプリを終了する前に再試行してください。"), Modifier.weight(1f))
                TextButton(onClick = preferences::save) { Text(tr("再試行")) }
            }
        }
    }
}
