package jp.n624.takupoke.android.shell

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import jp.n624.takupoke.android.countdown.CountdownHomeSection
import jp.n624.takupoke.android.countdown.CountdownManagementView
import jp.n624.takupoke.android.events.SchoolEventsSettingsView
import jp.n624.takupoke.android.home.HomeDocumentActions
import jp.n624.takupoke.android.home.HomeView
import jp.n624.takupoke.android.links.LinksView
import jp.n624.takupoke.android.settings.SettingsView
import jp.n624.takupoke.android.settings.SetupView
import jp.n624.takupoke.android.timetable.TimetableView
import jp.n624.takupoke.android.timetable.TimetableWeekNotice
import jp.n624.takupoke.android.timetable.rememberTimetableSources
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.MaterialKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** The whole app: the four tabs, or what stands in for them until the saved data is open. */
@Composable
fun ContentView(navigation: AppNavigation) {
    val data = LocalApplicationData.current
    val state by data.state.collectAsState()
    val generation = state.schoolDataGeneration
    val ready = state.readyForCurrentPeriod && navigation.schoolDataGeneration == generation
    val holder = key(SchoolDataPeriod.current()) { rememberSaveableStateHolder() }
    // A new activity can adopt the same generation. Its number alone can repeat in a new process.
    val revision = "${data.instanceID}/$generation"
    val savedRevision = rememberSaveable { mutableStateOf(revision) }

    LaunchedEffect(navigation, revision) {
        if (generation != 0 && savedRevision.value != revision) holder.removeState("tabs")
        savedRevision.value = revision
        navigation.useSchoolData(generation)
    }

    WatchPeriod(data)
    Surface {
        when {
            ready && navigation.showingSetup -> SetupView(remember(data) { settingsDestinations(data) }, navigation.setup) {
                navigation.setup.popToRoot()
                navigation.showingSetup = false
            }
            ready -> holder.SaveableStateProvider("tabs") { Tabs(navigation) }
            else -> NavigationHost(remember { Navigator() }) { Opening(data, state) }
        }
    }
    Setup(navigation, data, ready, state.retentionNotice)
    // A setup about to be restored holds the destinations too.
    val pendingSetup = !navigation.setupChecked && data.preferences.setupStep.isSet
    OpenedDestinations(navigation, data, ready && !state.retentionNotice && !pendingSetup)
    Alerts(data, state)
}

@Composable
private fun Tabs(navigation: AppNavigation) {
    val holder = rememberSaveableStateHolder()
    Column {
        // Only the shown tab is composed; a tab keeps its state and starts its checks when it is opened.
        Box(Modifier.weight(1f).consumeWindowInsets(NavigationBarDefaults.windowInsets.only(WindowInsetsSides.Bottom))) {
            val tab = navigation.selected
            holder.SaveableStateProvider(tab.name) {
                NavigationHost(navigation.navigator(tab)) { TabContent(tab, navigation) }
            }
        }
        NavigationBar {
            for (tab in AppTab.entries) {
                NavigationBarItem(
                    selected = navigation.selected == tab,
                    onClick = { navigation.select(tab) },
                    icon = { Icon(tab.icon, contentDescription = null) },
                    label = { Text(tab.title) },
                    modifier = Modifier.testTag("tab-${tab.name}"),
                )
            }
        }
    }
}

private val AppTab.title: String
    get() = when (this) {
        AppTab.home -> tr("ホーム")
        AppTab.links -> tr("一覧")
        AppTab.timetable -> tr("時間割")
        AppTab.settings -> tr("設定")
    }

private val AppTab.icon: ImageVector
    get() = when (this) {
        AppTab.home -> Icons.Default.Home
        AppTab.links -> Icons.AutoMirrored.Default.List
        AppTab.timetable -> Icons.Default.DateRange
        AppTab.settings -> Icons.Default.Settings
    }

@Composable
private fun TabContent(tab: AppTab, navigation: AppNavigation) {
    val data = LocalApplicationData.current
    val navigator = LocalNavigator.current
    when (tab) {
        AppTab.home -> HomeView(
            timetableSources(data),
            remember(data, navigator) {
                HomeDocumentActions(
                    data.materials::loadIfNeeded, data.specialSchedules::loadIfNeeded,
                    openSpecial = { navigator.openSpecial(it) },
                )
            },
            data.personalEvents, navigation::openTimetable,
        ) { CountdownHomeSection() }
        AppTab.links -> LinksView(data.links)
        AppTab.timetable -> TimetableView(
            timetableSources(data), data.personalEvents, data.materials::loadIfNeeded,
            open = { navigator.open(it, data) },
            todayRequest = navigation.todayRequest, onTodayRequestConsumed = { navigation.todayRequest = false },
            updateRequest = navigation.updateRequest, onUpdateRequestConsumed = { navigation.updateRequest = null },
        )
        AppTab.settings -> SettingsView(remember(data) { settingsDestinations(data) })
    }
}

@Composable
private fun timetableSources(data: ApplicationData) = run {
    val materials by data.materials.state.collectAsState()
    val specials by data.specialSchedules.state.collectAsState()
    val state by data.state.collectAsState()
    rememberTimetableSources(materials.library, materials.operation, specials.availability, state.readyForCurrentPeriod)
}

private fun Navigator.open(action: TimetableWeekNotice.Action, data: ApplicationData) {
    when (action) {
        TimetableWeekNotice.Action.Timetable -> openMaterial(MaterialKind.timetable)
        TimetableWeekNotice.Action.Changes -> openMaterial(MaterialKind.changes)
        TimetableWeekNotice.Action.WeekdayOverride, TimetableWeekNotice.Action.Events ->
            push("timetable/events") { SchoolEventsSettingsView(data.schoolEvents) }
        is TimetableWeekNotice.Action.Special -> openSpecial(action.kind)
        TimetableWeekNotice.Action.ReloadEvents -> data.schoolEvents.loadIfNeeded()
        TimetableWeekNotice.Action.ReloadSpecials -> data.specialSchedules.loadIfNeeded()
    }
}

/** While the data is opened, and when that failed. The public data stays available then. */
@Composable
private fun Opening(data: ApplicationData, state: ApplicationState) {
    val navigator = LocalNavigator.current
    ScreenScaffold(tr("たくポケ")) { padding ->
        Column(Modifier.padding(padding).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            val failure = state.retentionFailureMessage
            if (failure == null) {
                LoadingRow(tr("読み込み中⋯"))
                return@Column
            }
            InlineWarning(failure)
            ButtonRow(tr("再試行")) { data.scope.launch { data.activate() } }
            NavigationRow(tr("公開の学校行事")) {
                navigator.push("public/events") { SchoolEventsSettingsView(data.schoolEvents) }
            }
            NavigationRow(tr("カウントダウン")) {
                navigator.push("public/countdown") {
                    LaunchedEffect(data) {
                        data.schoolEvents.loadIfNeeded()
                        data.updateCountdown()
                    }
                    CountdownManagementView()
                }
            }
        }
    }
}

/** The half year can end, and the clock can be changed, while the app is open. */
@Composable
private fun WatchPeriod(data: ApplicationData) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(data, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(30_000)
                // Not in this scope: closing the screen must not stop a switch of the period.
                if (!data.state.value.readyForCurrentPeriod) data.scope.launch { data.activate() }
            }
        }
    }
    val context = LocalContext.current
    LifecycleStartEffect(data, context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                data.schoolEvents.reevaluate()
                data.homeClock.refresh()
                data.scope.launch { data.updateCountdown() }
            }
        }
        context.registerReceiver(
            receiver,
            IntentFilter(Intent.ACTION_TIME_CHANGED).apply {
                addAction(Intent.ACTION_DATE_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            },
        )
        onStopOrDispose { context.unregisterReceiver(receiver) }
    }
}

/** Resume an interrupted setup before deciding whether to make a first offer. */
@Composable
private fun Setup(navigation: AppNavigation, data: ApplicationData, ready: Boolean, retentionNotice: Boolean) {
    val materials by data.materials.state.collectAsState()
    val specials by data.specialSchedules.state.collectAsState()
    val links by data.links.state.collectAsState()
    val names by data.mappings.state.collectAsState()
    val presented by data.preferences.setupPresented.flow.collectAsState()
    val loaded = ready && materials.ready && specials.ready && links.ready && names.ready
    LaunchedEffect(ready) {
        if (!ready) {
            navigation.setup.popToRoot()
            // The same data can become ready again.
            if (navigation.showingSetup) navigation.setupChecked = false
            navigation.showingSetup = false
        }
    }
    // Needs none of the saved files: one that cannot be read must not hold the setup back.
    LaunchedEffect(ready, retentionNotice) {
        if (!ready || retentionNotice || navigation.setupChecked) return@LaunchedEffect
        navigation.setupChecked = true
        if (data.preferences.setupStep.isSet) navigation.showingSetup = true
    }
    LaunchedEffect(loaded, retentionNotice, presented) {
        // A saved step here belongs to a setup that is already open, in Settings or above the tabs.
        if (!loaded || retentionNotice || presented || data.preferences.setupStep.isSet) return@LaunchedEffect
        val hasFiles = materials.record(MaterialKind.timetable) != null || materials.record(MaterialKind.changes) != null ||
            specials.sources.isNotEmpty() || data.importsDocuments
        if (!hasFiles && links.current == null && names.current == null) {
            data.preferences.setupStep.value = 0
            navigation.showingSetup = true
        } else data.preferences.setupPresented.value = true
    }
}

@Composable
private fun OpenedDestinations(navigation: AppNavigation, data: ApplicationData, ready: Boolean) {
    val update by data.notifications.openedUpdate.collectAsState()
    val countdown by data.notifications.openedCountdown.collectAsState()
    val canOpen = ready && !navigation.showingSetup
    val widget = navigation.pendingWidget
    val generation = navigation.schoolDataGeneration
    LaunchedEffect(widget, canOpen, generation) {
        val opened = widget?.takeIf { canOpen } ?: return@LaunchedEffect
        // An existing activity can still show the previous foreground state when the intent arrives.
        data.state.first {
            it.foregroundPeriodVerified && it.readyForCurrentPeriod && it.schoolDataGeneration == generation &&
                !it.retentionNotice && it.recoveredRetention == null
        }
        if (navigation.pendingWidget != opened || navigation.showingSetup) return@LaunchedEffect
        navigation.open(opened, data)
        navigation.pendingWidget = null
    }
    LaunchedEffect(update, canOpen) {
        val opened = update?.takeIf { canOpen } ?: return@LaunchedEffect
        navigation.open(opened)
        data.notifications.openedUpdate.value = null
    }
    LaunchedEffect(countdown, canOpen) {
        val opened = countdown?.takeIf { canOpen } ?: return@LaunchedEffect
        navigation.open(opened)
        data.notifications.openedCountdown.value = null
    }
}

@Composable
private fun Alerts(data: ApplicationData, state: ApplicationState) {
    val recovered = state.recoveredRetention
    if (recovered != null) {
        AlertDialog(
            onDismissRequest = data::dismissRecoveredRetention,
            title = { Text(tr("保存期間の復旧")) },
            text = { Text(recovered) },
            confirmButton = { TextButton(data::dismissRecoveredRetention) { Text(tr("閉じる")) } },
        )
    } else if (state.retentionNotice && state.readyForCurrentPeriod) {
        val later = {
            data.preferences.setupPresented.value = true
            data.preferences.setupStep.clear()
            data.dismissRetentionNotice()
        }
        AlertDialog(
            onDismissRequest = later,
            title = { Text(tr("保存データを削除しました")) },
            text = { Text(tr("保存期間が切り替わりました。ファイルの再選択とリンク一覧・名称データ・授業時刻の再取得が必要です。")) },
            confirmButton = {
                TextButton({
                    data.preferences.setupStep.value = 0
                    data.dismissRetentionNotice()
                }) { Text(tr("設定する")) }
            },
            dismissButton = { TextButton(later) { Text(tr("あとで")) } },
        )
    }
}
