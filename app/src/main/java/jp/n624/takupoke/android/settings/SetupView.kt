package jp.n624.takupoke.android.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import jp.n624.takupoke.android.account.AccountDataSettingsView
import jp.n624.takupoke.android.shell.FormScreen
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.NavigationHost
import jp.n624.takupoke.android.shell.Navigator
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.android.shell.VerticalFoldReader
import jp.n624.takupoke.core.l10n.tr
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private const val LAST_STEP = 3

/** The first setup: data, files, class, notifications. Leaving early keeps what was already set. */
@Composable
fun SetupView(destinations: SettingsDestinations, navigator: Navigator, finish: () -> Unit) {
    val preferences = LocalApplicationData.current.preferences
    val savedStep by preferences.setupStep.flow.collectAsState()
    val step = savedStep.takeIf { it in 0..LAST_STEP } ?: 0
    val completed by preferences.notificationsSetupCompleted.flow.collectAsState()
    var permission by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val busy = permission != null

    fun leave() {
        permission?.cancel()
        permission = null
        preferences.setupPresented.value = true
        preferences.setupStep.clear()
        finish()
    }
    fun changeStep(next: Int) {
        navigator.popToRoot()
        preferences.setupStep.value = next
    }
    fun next() {
        when {
            step < LAST_STEP -> changeStep(step + 1)
            completed -> leave()
            else -> permission = scope.launch {
                destinations.enableNotificationsFromSetup()
                permission = null
                leave()
            }
        }
    }

    BackHandler { if (step == 0) leave() else if (!busy) changeStep(step - 1) }
    Surface(Modifier.fillMaxSize()) {
        Column {
            Row(Modifier.fillMaxWidth().statusBarsPadding(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = ::leave) { Text(tr("あとで設定")) }
            }
            Box(Modifier.weight(1f).consumeWindowInsets(WindowInsets.statusBars).consumeWindowInsets(WindowInsets.navigationBars)) {
                // Each step has its own sub-screens.
                key(step) { NavigationHost(navigator) { SetupStep(step, destinations) } }
            }
            Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                SetupBar(
                    step,
                    nextTitle = when {
                        step != LAST_STEP -> tr("次へ")
                        completed -> tr("はじめる")
                        else -> tr("通知をオンにする")
                    },
                    enabled = !busy,
                    back = { changeStep(step - 1) },
                    next = ::next,
                )
            }
        }
    }
}

@Composable
private fun SetupStep(step: Int, destinations: SettingsDestinations) = when (step) {
    0 -> AccountDataSettingsView(setupMode = true)
    1 -> destinations.materials(true)
    2 -> ClassSelection(setupMode = true)
    else -> FormScreen(tr("通知")) {
        Section { ListRow { Text(tr("時間割変更や試験時間割の更新を通知します。通知の種類は設定で変更できます。")) } }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SetupBar(step: Int, nextTitle: String, enabled: Boolean, back: () -> Unit, next: () -> Unit) {
    val backButton = @Composable {
        if (step > 0) TextButton(onClick = back, enabled = enabled) { Text(tr("戻る")) }
    }
    val position = @Composable {
        Text("${step + 1} / ${LAST_STEP + 1}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    val nextButton = @Composable { Button(onClick = next, enabled = enabled) { Text(nextTitle) } }
    VerticalFoldReader(Modifier.fillMaxWidth().navigationBarsPadding()) { fold ->
        if (fold != null) {
            // Each control stays on one side of the fold.
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.width(fold.x.dp).padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    backButton()
                    position()
                }
                Spacer(Modifier.width(fold.width.dp))
                Row(Modifier.weight(1f).padding(12.dp), horizontalArrangement = Arrangement.End) { nextButton() }
            }
        } else {
            FlowRow(
                Modifier.fillMaxWidth().padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                backButton()
                position()
                nextButton()
            }
        }
    }
}
