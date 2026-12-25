package jp.n624.takupoke.android.status

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import java.time.Instant
import jp.n624.takupoke.android.account.AccountDataSettingsView
import jp.n624.takupoke.android.account.LinksDataDetailView
import jp.n624.takupoke.android.account.MappingSettingsView
import jp.n624.takupoke.android.account.SyllabusDetailView
import jp.n624.takupoke.android.account.TimetableTimesDetailView
import jp.n624.takupoke.android.events.SchoolEventsStatusDetailView
import jp.n624.takupoke.android.notifications.BackgroundRefresh
import jp.n624.takupoke.android.shell.ApplicationData
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.FormContent
import jp.n624.takupoke.android.shell.FormScreen
import jp.n624.takupoke.android.shell.LabeledContent
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.NavigationRow
import jp.n624.takupoke.android.shell.ScreenScaffold
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.notifications.BackgroundRefreshDiagnostics
import jp.n624.takupoke.core.notifications.BackgroundRefreshDiagnostics.Execution
import jp.n624.takupoke.core.notifications.BackgroundRefreshDiagnostics.Reservation
import jp.n624.takupoke.core.status.AppStatusEvidence
import jp.n624.takupoke.core.status.MonitoredService
import jp.n624.takupoke.core.status.StatusPresentation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The settings screen's summary. It starts no network work. */
@Composable
fun AppStatusSummaryRow(modifier: Modifier = Modifier) {
    val evidence = LocalApplicationData.current.appStatus.evidence()
    ListRow(modifier.semantics(mergeDescendants = true) {}) {
        StatusLabel(evidence.summary)
        SecondaryText(tr("利用中のデータ"))
        ServiceWarnings(evidence)
    }
}

@Composable
private fun ServiceWarnings(evidence: AppStatusEvidence) {
    for (service in evidence.serviceWarnings) SecondaryText(tr("%@の稼働状況を確認してください。", service.title))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppStatusView() {
    val application = LocalApplicationData.current
    val evidence = application.appStatus.evidence()
    val scope = rememberCoroutineScope()
    var pulled by remember { mutableStateOf(false) }
    ObserveServiceStatus(application.serviceStatus)
    RefreshDistributedData(application)

    ScreenScaffold(tr("ステータス")) { padding ->
        // The same check as the button; its progress stays in the first section.
        PullToRefreshBox(
            isRefreshing = pulled,
            onRefresh = {
                application.appStatus.check.start(evidence.year)
                pulled = true
                scope.launch {
                    delay(300)
                    pulled = false
                }
            },
            modifier = Modifier.padding(padding),
        ) {
            FormContent {
                Section {
                    StatusRow(tr("利用中のデータの確認状況"), evidence.summary, Modifier.testTag("status-data-summary"))
                    if (evidence.serviceWarnings.isNotEmpty()) ListRow { ServiceWarnings(evidence) }
                    StatusCheckRows(application, evidence.year)
                }
                DistributedDataSection(application, evidence)
                FileSection(application, evidence)
                ServiceSection(application)
                DeviceSection(evidence)
            }
        }
    }
}

/** Checks the published versions when the screen appears and when the app returns to it. */
@Composable
private fun RefreshDistributedData(application: ApplicationData) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val device by application.appStatus.device.collectAsStateWithLifecycle()
    val busy by application.account.busy.collectAsStateWithLifecycle()
    val allowed = device.readyForCurrentPeriod && !busy
    LaunchedEffect(allowed, lifecycle) {
        if (!allowed) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            application.schoolEvents.reevaluate()
            launch { application.links.refresh(force = true) }
            launch { application.mappings.check() }
            launch { application.times.check() }
            launch { application.syllabus.check() }
        }
    }
}

/** 「更新状況を確認」: the data in use and the services in one operation. */
@Composable
private fun StatusCheckRows(application: ApplicationData, year: Int?) {
    val center = application.appStatus.check
    val state by center.state.collectAsStateWithLifecycle()
    val busy by application.account.busy.collectAsStateWithLifecycle()
    ButtonRow(tr("更新状況を確認"), Modifier.testTag("status-check"), enabled = !state.running && !busy) { center.start(year) }
    val finished = state.finishedAt
    if (state.running) {
        LoadingRow(tr("更新状況を確認中⋯"))
        state.files?.let { application.appStatus.files.Progress(it) }
        ButtonRow(tr("中止"), Modifier.testTag("status-check-cancel"), enabled = !state.cancelled) { center.cancel() }
    } else if (finished != null) {
        ListRow(Modifier.testTag("status-check-result").semantics(mergeDescendants = true) {}) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                StatusLabel(StatusPresentation(state.headline, state.tone))
                state.details.forEach { SecondaryText(it) }
                SecondaryText(tr("%@に完了", JapaneseDateDisplay.dateTime(finished)))
            }
        }
    }
}

@Composable
private fun DistributedDataSection(application: ApplicationData, evidence: AppStatusEvidence) = Section(tr("配信データ")) {
    val navigator = LocalNavigator.current
    StatusRow(tr("学校行事"), evidence.eventsStatus, Modifier.testTag("status-events"), showsDetail = false) {
        navigator.push("status/events") {
            val current = application.appStatus.evidence()
            SchoolEventsStatusDetailView(
                application.schoolEvents, current.year, current.eventsStatus, current.eventsReview, current.eventsLastReviewedAt,
                current.eventsRevision,
            )
        }
    }
    val links by application.links.state.collectAsStateWithLifecycle()
    StatusRow(tr("リンク一覧"), links.acquisitionStatus, Modifier.testTag("status-links"), showsDetail = false) {
        navigator.push("status/links") { LinksDataDetailView() }
    }
    val mappings by application.mappings.state.collectAsStateWithLifecycle()
    StatusRow(tr("名称データ"), mappings.acquisitionStatus, Modifier.testTag("status-mappings"), showsDetail = false) {
        navigator.push("status/mappings") { MappingSettingsView() }
    }
    val times by application.times.state.collectAsStateWithLifecycle()
    StatusRow(tr("授業時刻"), times.acquisitionStatus, Modifier.testTag("status-times"), showsDetail = false) {
        navigator.push("status/times") { TimetableTimesDetailView() }
    }
    val syllabus by application.syllabus.state.collectAsStateWithLifecycle()
    StatusRow(tr("シラバス"), syllabus.acquisitionStatus, Modifier.testTag("status-syllabus"), showsDetail = false) {
        navigator.push("status/syllabus") { SyllabusDetailView() }
    }
    NavigationRow(tr("学校アカウントで更新")) { navigator.push("status/account") { AccountDataSettingsView() } }
}

/** One row; each file's state and the check of selected files are on the Timetable Files screen. */
@Composable
private fun FileSection(application: ApplicationData, evidence: AppStatusEvidence) = Section {
    val navigator = LocalNavigator.current
    val screen = application.appStatus.files.screen
    StatusRow(
        tr("時間割ファイル"), evidence.fileSummary, Modifier.testTag("status-files"), showsDetail = false,
        onClick = screen?.let { { navigator.push("status/files", it) } },
    )
}

@Composable
private fun ServiceSection(application: ApplicationData) = Section(tr("サービス稼働状況")) {
    val navigator = LocalNavigator.current
    val state by application.serviceStatus.state.collectAsStateWithLifecycle()
    for (service in MonitoredService.entries) {
        StatusRow(
            service.title, state.cache.presentation(service, Instant.now()), Modifier.testTag("status-service-${service.id}"),
        ) { navigator.push("status/service-${service.id}") { ServiceStatusView(service, application.serviceStatus) } }
    }
    StatusPageLink()
    state.cache.checkedAt?.let { LabeledContent(tr("稼働情報の取得"), JapaneseDateDisplay.dateTime(it)) }
    if (state.checking) LoadingRow(tr("稼働状況を確認中⋯"))
    if (state.cache.failed) {
        ListRow { SecondaryText(tr("稼働情報を取得できませんでした。サービスの停止を示すものではありません。")) }
    }
}

/** The network and the saved data appear here only when they stop a check; otherwise they are under Diagnostics. */
@Composable
private fun DeviceSection(evidence: AppStatusEvidence) = Section(tr("この端末")) {
    val navigator = LocalNavigator.current
    if (evidence.networkStatus.needsAttention) {
        StatusRow(tr("ネットワーク"), evidence.networkStatus, Modifier.testTag("status-device-network"))
    }
    if (evidence.storageStatus.needsAttention) {
        StatusRow(tr("ローカル保存データ"), evidence.storageStatus, Modifier.testTag("status-device-storage"))
    }
    val refresh = rememberBackgroundRefresh()
    StatusRow(
        tr("バックグラウンド更新"), StatusPresentation.backgroundRefresh(refresh.first.state(refresh.second)),
        Modifier.testTag("status-background-refresh"), showsDetail = false,
    ) { navigator.push("status/background-refresh") { BackgroundRefreshDetailView() } }
    NavigationRow(tr("診断"), Modifier.testTag("status-diagnostics")) {
        navigator.push("status/diagnostics") { StatusDiagnosticsView() }
    }
}

/** The background updates and whether the system holds the work now, read again when the app returns. */
@Composable
private fun rememberBackgroundRefresh(): Pair<BackgroundRefresh, Boolean?> {
    val context = LocalContext.current
    val refresh = remember(context) { BackgroundRefresh(context) }
    var pending by remember { mutableStateOf<Boolean?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(refresh, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { pending = refresh.pendingRequestExists() }
    }
    return refresh to pending
}

/** Fixed kinds and times only. */
@Composable
fun BackgroundRefreshDetailView() {
    val (refresh, pending) = rememberBackgroundRefresh()
    val record = refresh.diagnostics()
    FormScreen(tr("バックグラウンド更新"), Modifier.testTag("status-background-refresh-detail")) {
        Section(footer = tr("最短で1時間後に予約します。実行する時刻はAndroidが決め、毎時の実行は保証されません。")) {
            StatusRow(tr("バックグラウンド更新"), StatusPresentation.backgroundRefresh(refresh.state(pending)))
        }
        Section(tr("予約")) {
            DateRow(tr("最後に依頼"), record.lastAttemptAt)
            DateRow(tr("最後に受付"), record.lastScheduledAt)
            LabeledContent(
                tr("現在の予約"),
                when (pending) {
                    true -> tr("あり")
                    false -> tr("なし")
                    null -> tr("未確認")
                },
            )
            record.reservation?.takeIf { it != Reservation.scheduled }?.let { LabeledContent(tr("エラー"), errorText(it)) }
        }
        Section(tr("実行")) {
            DateRow(tr("最後に実行"), record.lastExecutionAt)
            DateRow(tr("最後に完了"), record.lastExecutionFinishedAt)
            LabeledContent(tr("実行結果"), executionTitle(record))
        }
    }
}

@Composable
private fun DateRow(label: String, date: Instant?) =
    LabeledContent(label, date?.let { JapaneseDateDisplay.dateTime(it) } ?: tr("記録なし"))

private fun errorText(reservation: Reservation): String = when (reservation) {
    Reservation.unavailable -> tr("利用できません")
    Reservation.notPermitted -> tr("許可されていません")
    Reservation.pendingLimit -> tr("予約数の上限")
    Reservation.otherFailure, Reservation.scheduled -> tr("その他")
}

private fun executionTitle(record: BackgroundRefreshDiagnostics): String {
    if (record.lastExecutionAt == null) return tr("記録なし")
    return when (record.lastExecutionResult) {
        Execution.completed -> tr("完了")
        Execution.cancelled -> tr("時間切れで中断")
        Execution.skipped -> tr("実行できる状態でないため省略")
        null -> tr("実行中または終了を記録できませんでした")
    }
}

/** Device details for investigating a problem. They are not part of whether the data is up to date. */
@Composable
fun StatusDiagnosticsView() {
    val sources = LocalApplicationData.current.appStatus
    val evidence = sources.evidence()
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }
    FormScreen(tr("診断")) {
        Section {
            StatusRow(tr("ネットワーク"), evidence.networkStatus, Modifier.testTag("status-diagnostics-network"))
            StatusRow(tr("ローカル保存データ"), evidence.storageStatus, Modifier.testTag("status-diagnostics-storage"))
        }
        Section(
            footer = tr("ファイル更新の処理記録だけをコピーします。ファイル名・本文・認証情報は含めず、自動送信もしません。"),
        ) {
            val title = tr("ファイル更新の記録をコピー")
            // Nothing to copy while the timetable files are not connected.
            ButtonRow(title, enabled = sources.files.screen != null) {
                copyPrivately(context, title, sources.files.diagnosticsReport())
                copied = true
            }
            if (copied) ListRow { SecondaryText(tr("ファイル更新の記録をコピーしました。")) }
        }
    }
}

/** Marked as sensitive, so that the system does not show the text in its preview. */
private fun copyPrivately(context: Context, label: String, text: String) {
    val clip = ClipData.newPlainText(label, text)
    // ClipDescription.EXTRA_IS_SENSITIVE, which has a constant only from API 33.
    clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
}
