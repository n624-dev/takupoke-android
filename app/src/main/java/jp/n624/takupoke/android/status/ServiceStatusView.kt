package jp.n624.takupoke.android.status

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import java.time.Instant
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.FormContent
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.LabeledContent
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.shell.ScreenScaffold
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.status.FunctionalStatusSnapshot
import jp.n624.takupoke.core.status.MonitoredService
import jp.n624.takupoke.core.status.ServiceStatusModel
import jp.n624.takupoke.core.status.ServiceStatusSnapshot
import jp.n624.takupoke.core.status.StatusPresentation
import jp.n624.takupoke.core.status.StatusPresentation.Tone
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Checks the services now and every three minutes while this screen is shown and the app is in the foreground. */
@Composable
internal fun ObserveServiceStatus(model: ServiceStatusModel) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(model, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val owner = Any()
            model.beginObserving(owner)
            try {
                while (true) {
                    model.refresh()
                    delay(ServiceStatusModel.REFRESH_MILLISECONDS)
                }
            } finally {
                model.endObserving(owner)
            }
        }
    }
}

@Composable
internal fun StatusPageLink() {
    val browser = LocalUriHandler.current
    ButtonRow(tr("公開ステータスページ")) {
        try {
            browser.openUri(ServiceStatusModel.PAGE_URL)
        } catch (_: IllegalArgumentException) {
            // No browser is installed.
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServiceStatusView(service: MonitoredService, model: ServiceStatusModel) {
    val state by model.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var pulled by remember { mutableStateOf(false) }
    val selection = remember { HistorySelection() }
    val now = Instant.now()
    ObserveServiceStatus(model)

    val retained = state.cache.retained[service]
    val history = retained?.value?.history.orEmpty()
    LaunchedEffect(history) { selection.keepOnly(history) }
    BackHandler(enabled = selection.day != null) { selection.close() }

    ScreenScaffold(
        title = service.title,
        // Touching anything closes the details. A tap on a day then decides what opens.
        modifier = Modifier.pointerInput(selection) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.any { it.changedToDownIgnoreConsumed() }) selection.touchDown()
                }
            }
        },
        actions = {
            IconButton(onClick = { scope.launch { model.refresh() } }, enabled = !state.checking) {
                Icon(Icons.Default.Refresh, tr("稼働状況を更新"))
            }
        },
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = pulled,
            onRefresh = {
                pulled = true
                scope.launch { try { model.refresh() } finally { pulled = false } }
            },
            modifier = Modifier.padding(padding),
        ) {
            FormContent {
                Section {
                    StatusRow(
                        service.title, state.cache.presentation(service, now), Modifier.testTag("status-monitor-current"),
                        date = retained?.checkedAt, dateLabel = tr("このサービスの取得・確認"),
                    )
                    if (state.checking) LoadingRow(tr("稼働状況を確認中⋯"))
                    if (state.cache.failed) {
                        ListRow { InlineWarning(tr("情報を更新できませんでした。現在の状況は未確認です。")) }
                    }
                    StatusPageLink()
                }
                Section(tr("機能別の状態")) {
                    for (id in service.featureIDs) {
                        StatusRow(
                            FunctionalStatusSnapshot.Feature.title(id), state.featureStatus(id, service, now),
                            Modifier.testTag("status-functional-$id"), date = state.functional[service]?.feature(id)?.checkedAt,
                        )
                    }
                }
                if (retained == null) {
                    Section { ListRow { SecondaryText(tr("このサービスの監視結果はまだ確認できていません。")) } }
                } else {
                    MonitorResult(retained.value, state.cache.hasCurrentResource(service, now))
                    if (history.isNotEmpty()) {
                        Section(tr("日別の稼働履歴")) {
                            ListRow {
                                ServiceHistoryGrid(history, selection)
                                SecondaryText(
                                    tr("古い日付から順に表示しています。日付を押すと、その日の状態を確認できます。灰色は監視対象外または未確認です。"),
                                )
                            }
                        }
                    }
                    Incidents(retained.value.incidents)
                }
            }
        }
    }
}

@Composable
private fun MonitorResult(resource: ServiceStatusSnapshot.Resource, current: Boolean) = Section(tr("取得した監視結果")) {
    ListRow {
        if (!current) SecondaryText(tr("以下は前回取得した情報です。現在の状態とは異なる場合があります。"))
        StatusLabel(resource.state.presentation)
    }
    resource.availability?.let {
        LabeledContent(tr("公開ページの稼働率"), "%.3f%%".format(JapaneseDateDisplay.locale, it * 100))
    }
    if (resource.history.isNotEmpty()) {
        LabeledContent(
            tr("履歴の対象期間"), JapaneseDateDisplay.period(resource.history.first().date, resource.history.last().date),
        )
    }
}

@Composable
private fun Incidents(incidents: List<ServiceStatusSnapshot.Incident>) = Section(tr("障害情報")) {
    if (incidents.isEmpty()) ListRow { SecondaryText(tr("取得した情報に、このサービスの障害報告はありません。")) }
    for (incident in incidents) IncidentRow(incident)
}

@Composable
private fun IncidentRow(incident: ServiceStatusSnapshot.Incident) {
    var expanded by rememberSaveable(incident.id) { mutableStateOf(false) }
    val expansion = if (expanded) tr("展開済み") else tr("折りたたみ済み")
    val status = when {
        incident.resolved -> StatusPresentation(tr("解決済み"), Tone.good)
        incident.state == "downtime" -> StatusPresentation(tr("停止中"), Tone.unavailable)
        else -> StatusPresentation(tr("詳細を確認"), Tone.unknown)
    }
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().testTag("status-incident-${incident.id}")
                .semantics { stateDescription = expansion }
                .clickable(role = Role.Button) { expanded = !expanded }
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(ServiceStatusSnapshot.incidentText(incident.title))
                StatusLabel(status, style = MaterialTheme.typography.bodySmall)
            }
            Icon(
                if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, contentDescription = null,
            )
        }
        AnimatedVisibility(expanded) {
            Column(Modifier.fillMaxWidth()) {
                incident.startsAt?.let { LabeledContent(tr("開始"), JapaneseDateDisplay.dateTime(it)) }
                for (update in incident.updates) {
                    ListRow(Modifier.semantics(mergeDescendants = true) {}) {
                        SecondaryText(JapaneseDateDisplay.dateTime(update.publishedAt))
                        Text(ServiceStatusSnapshot.incidentText(update.message), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}
