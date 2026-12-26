package jp.n624.takupoke.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import jp.n624.takupoke.android.materials.MaterialDocumentPickerHost
import jp.n624.takupoke.android.notifications.NotificationPermissionHost
import jp.n624.takupoke.android.notifications.handle
import jp.n624.takupoke.android.shell.AppNavigation
import jp.n624.takupoke.android.shell.ApplicationData
import jp.n624.takupoke.android.shell.ContentView
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.TakupokeTheme
import jp.n624.takupoke.android.shell.applyAppLanguage
import jp.n624.takupoke.android.widget.WidgetDestination
import jp.n624.takupoke.core.common.MainColor

class MainActivity : ComponentActivity() {
    private val navigation by viewModels<AppNavigation>()
    private val data: ApplicationData get() = (application as TakupokeApplication).data

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyAppLanguage(this)
        enableEdgeToEdge()
        // A recreated activity keeps the intent it already handled.
        if (savedInstanceState == null) open(intent)
        val data = data
        setContent {
            val color by data.preferences.mainColor.flow.collectAsState()
            CompositionLocalProvider(LocalApplicationData provides data) {
                TakupokeTheme(MainColor.of(color)) {
                    NotificationPermissionHost(data.notificationCenter)
                    MaterialDocumentPickerHost(selected = data::selectDocument) { ContentView(navigation) }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        open(intent)
    }

    private fun open(intent: Intent?) {
        data.notifications.handle(intent)
        if (intent == null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        WidgetDestination.of(intent)?.let { navigation.open(it, data) }
    }

    override fun onStart() {
        super.onStart()
        data.enterForeground()
    }

    override fun onStop() {
        if (!isChangingConfigurations) data.enterBackground()
        super.onStop()
    }
}
