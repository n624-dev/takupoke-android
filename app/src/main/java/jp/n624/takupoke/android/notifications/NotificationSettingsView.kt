package jp.n624.takupoke.android.notifications

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.FormScreen
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.android.shell.ToggleRow
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.notifications.ScheduleNotifications
import kotlinx.coroutines.launch

@Composable
fun NotificationSettingsView(notifications: ScheduleNotifications, center: NotificationCenter) {
    val changesEnabled by notifications.changesEnabled.collectAsState()
    val specialsEnabled by notifications.specialsEnabled.collectAsState()
    val state by notifications.state.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // Also covers returning from the device settings.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { notifications.checkPermission() }

    FormScreen(tr("通知")) {
        Section {
            ToggleRow(tr("時間割変更"), changesEnabled, enabled = !state.requestingPermission) {
                scope.launch { notifications.setEnabled(changes = true, value = it) }
            }
            ToggleRow(tr("試験・返却"), specialsEnabled, enabled = !state.requestingPermission) {
                scope.launch { notifications.setEnabled(changes = false, value = it) }
            }
        }
        state.permissionMessage?.let { message ->
            Section {
                ListRow { InlineWarning(message) }
                ButtonRow(tr("端末の通知設定を開く")) {
                    try {
                        context.startActivity(center.settingsIntent())
                    } catch (_: ActivityNotFoundException) {
                        // Every certified device has this screen; the message above still says what to change.
                    }
                }
            }
        }
        state.message?.let { message -> Section { ListRow { InlineWarning(message) } } }
    }
}

/**
 * Opens what a tapped notification points to. Call it with the activity's first intent (only when
 * savedInstanceState is null) and with every new intent.
 */
fun ScheduleNotifications.handle(intent: Intent?) {
    if (intent?.action != NotificationCenter.ACTION_OPEN) return
    // Android repeats the old intent when the app is reopened from the recent apps.
    if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
    open(
        intent.getStringExtra(NotificationCenter.IDENTIFIER),
        intent.getStringArrayExtra(NotificationCenter.DAYS).orEmpty().toList(),
    ) { intent.getStringExtra(it) }
}
