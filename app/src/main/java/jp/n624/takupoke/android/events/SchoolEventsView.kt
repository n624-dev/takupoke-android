package jp.n624.takupoke.android.events

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.FormScreen
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.LabeledContent
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.NavigationRow
import jp.n624.takupoke.android.shell.ScreenScaffold
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.android.status.StatusLabel
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.events.SavedSchoolEvents
import jp.n624.takupoke.core.events.SchoolEventsModel
import jp.n624.takupoke.core.events.SchoolEventsPayload
import jp.n624.takupoke.core.events.SchoolEventsSourcePresentation
import jp.n624.takupoke.core.events.eventSourceWarnings
import jp.n624.takupoke.core.events.eventsCheckResult
import jp.n624.takupoke.core.events.eventsPresentation
import jp.n624.takupoke.core.events.selectedEventsYear
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.status.ReferenceTimetableNotice
import jp.n624.takupoke.core.status.StatusPresentation

@Composable
fun SchoolEventsSettingsView(model: SchoolEventsModel) {
    LaunchedEffect(model) { model.loadIfNeeded() }
    FormScreen(tr("学校行事")) { SchoolEventsSettingsSection(model) }
}

@Composable
fun SchoolEventsSettingsSection(model: SchoolEventsModel) {
    val application = LocalApplicationData.current
    val state by model.state.collectAsStateWithLifecycle()
    val preference = application.preferences.eventsSelectedSchoolYear
    var yearText by rememberSaveable { mutableStateOf(preference.value) }
    val year = selectedEventsYear(yearText, SchoolDate.today().schoolYear)
    LaunchedEffect(year, state.ready) {
        model.loadIfNeeded()
        if (year != null) model.checkSource(year)
    }
    Section(tr("学校行事")) {
        ListRow {
            OutlinedTextField(
                yearText,
                onValueChange = {
                    yearText = it
                    preference.value = it
                },
                Modifier.fillMaxWidth().testTag("events-year"),
                enabled = !state.busy,
                label = { Text(tr("学校年度（空欄なら現在の学校年度）")) },
                isError = year == null,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
        }
        if (year == null) {
            ListRow { InlineWarning(tr("西暦1900〜9998の学校年度を入力してください。")) }
        } else {
            SelectedYear(model, year)
        }
        OperationResult(model, year)
    }
}

@Composable
private fun ColumnScope.SelectedYear(model: SchoolEventsModel, year: Int) {
    val state by model.state.collectAsStateWithLifecycle()
    val saved = state.saved[year]
    val unreadable = year in state.failedCacheYears
    when {
        saved != null -> SavedYear(model, year, saved)
        unreadable -> ListRow { InlineWarning(tr("再取得が必要")) }
        else -> ListRow { Text(tr("未取得"), color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
    val action = when {
        unreadable -> tr("学校行事を再取得")
        saved == null -> tr("学校行事を取得")
        else -> tr("学校行事の更新を確認")
    }
    ButtonRow(action, Modifier.testTag("events-fetch"), enabled = state.ready && !state.busy) { model.fetch(year) }
}

/** Only the state and the last check; the comparison and review results are on the status screen. */
@Composable
private fun ColumnScope.SavedYear(model: SchoolEventsModel, year: Int, saved: SavedSchoolEvents) {
    val navigator = LocalNavigator.current
    val source = sourcePresentation(model, year)
    LabeledContent(
        tr("更新状況"),
        when {
            model.isChecking(year) -> tr("確認中")
            source?.updateWaiting == true -> tr("更新待ち")
            else -> tr("取得済み")
        },
    )
    saved.lastEventsCheckedAt?.let { LabeledContent(tr("最終確認"), JapaneseDateDisplay.dateTime(it)) }
    if (!model.isAutomaticRefreshEnabled(year)) {
        ListRow { Caption(tr("この年度の自動確認は終了しました。必要なときは手動で更新できます。")) }
    }
    if (source != null && (source.updateWaiting || source.comparisonEnded)) {
        ListRow { Caption(source.message) }
        SchoolEventsSourceLink(source)
    }
    val description = tr("%@年度の学校行事の詳細を見る", year.toString())
    NavigationRow(tr("詳細を見る"), Modifier.semantics { contentDescription = description }) {
        navigator.push("events/result") { SchoolEventsResultView(model, year, saved) }
    }
}

@Composable
private fun ColumnScope.OperationResult(model: SchoolEventsModel, year: Int?) {
    val state by model.state.collectAsStateWithLifecycle()
    if (state.busy) LoadingRow(tr("学校行事を取得中⋯"), cancel = model::cancel)
    state.message?.let { message ->
        when {
            state.lastOperationWasCancelled ->
                ListRow { StatusLabel(StatusPresentation(message, StatusPresentation.Tone.neutral)) }
            state.failed -> ListRow { InlineWarning(message) }
            // The manual check's answer, also when nothing changed.
            !state.busy -> ListRow(Modifier.testTag("events-check-result")) {
                StatusLabel(eventsCheckResult(message, year?.let { sourcePresentation(model, it) }))
            }
        }
    }
    model.cacheWarning?.let { ListRow { InlineWarning(it) } }
}

/** Recomposed with the events and the service status, which together decide the state of the original PDF. */
@Composable
internal fun sourcePresentation(model: SchoolEventsModel, year: Int): SchoolEventsSourcePresentation? {
    val events by model.state.collectAsStateWithLifecycle()
    val services by LocalApplicationData.current.serviceStatus.state.collectAsStateWithLifecycle()
    return if (year in events.saved) services.eventsPresentation(model, year) else null
}

/** The year's own PDF on the school's site, or a line that says there is none. Never another year's PDF. */
@Composable
internal fun ColumnScope.SchoolEventsSourceLink(source: SchoolEventsSourcePresentation) {
    val browser = LocalUriHandler.current
    val url = source.officialSourceURL
    if (url == null) {
        ListRow(Modifier.testTag("events-no-source-link")) { Caption(tr("この年度の元PDFへのリンクはありません。")) }
        return
    }
    ButtonRow(tr("学校の元PDFを見る")) {
        try {
            browser.openUri(url)
        } catch (_: IllegalArgumentException) {
            // No browser is installed.
        }
    }
}

@Composable
internal fun Caption(text: String) =
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun SchoolEventsResultView(model: SchoolEventsModel, year: Int, original: SavedSchoolEvents) {
    val state by model.state.collectAsStateWithLifecycle()
    val saved = state.saved[year] ?: original
    ScreenScaffold(tr("学校行事")) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp).testTag("events-result")) {
            item { Column(Modifier.padding(vertical = 12.dp)) { ResultSummary(model, year, saved) } }
            items(saved.payload.events) { event ->
                EventRow(event)
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun ResultSummary(model: SchoolEventsModel, year: Int, saved: SavedSchoolEvents) = Section(tr("取得結果")) {
    val payload = saved.payload
    val start = SchoolDate(payload.schoolYear, 4, 1)
    val end = SchoolDate(payload.schoolYear + 1, 3, 31)
    LabeledContent(tr("学校年度"), JapaneseDateDisplay.schoolYear(payload.schoolYear))
    if (start != null && end != null) {
        LabeledContent(tr("年度の期間"), JapaneseDateDisplay.period(start, end), Modifier.testTag("events-school-year-range"))
    }
    LabeledContent(tr("件数"), tr("%lld件", payload.identifiedEvents?.size ?: payload.events.size))
    LabeledContent(tr("行事データの最終更新"), JapaneseDateDisplay.dateTime(saved.fetchedAt))
    saved.lastEventsCheckedAt?.let { LabeledContent(tr("行事データの更新確認"), JapaneseDateDisplay.dateTime(it)) }
    sourcePresentation(model, year)?.let { status ->
        ListRow { Caption(status.message) }
        status.lastSuccessAt?.let { LabeledContent(tr("元資料の最終確認"), JapaneseDateDisplay.dateTime(it)) }
        status.receivedAt?.let { LabeledContent(tr("状態の取得"), JapaneseDateDisplay.dateTime(it)) }
    }
}

@Composable
private fun EventRow(event: SchoolEventsPayload.Event) = ListRow(Modifier.semantics(mergeDescendants = true) {}) {
    Text(event.title, style = MaterialTheme.typography.titleMedium)
    Caption(JapaneseDateDisplay.period(event.startDate, event.endDate))
    Caption(event.tag)
}

/** Warnings above the timetable. A failed read of saved data is independent from a year that was never fetched. */
@Composable
fun SchoolEventsWarnings(model: SchoolEventsModel, modifier: Modifier = Modifier) {
    val state by model.state.collectAsStateWithLifecycle()
    val services by LocalApplicationData.current.serviceStatus.state.collectAsStateWithLifecycle()
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!state.ready) {
            if (state.failed && !state.busy) {
                InlineWarning(ReferenceTimetableNotice.unavailable(ReferenceTimetableNotice.Source.schoolEvents))
                ButtonRow(tr("学校行事を再読み込み")) { model.loadIfNeeded() }
            } else {
                LoadingRow(tr("学校行事を読み込み中⋯"))
                Caption(ReferenceTimetableNotice.checking(ReferenceTimetableNotice.Source.schoolEvents))
            }
            return@Column
        }
        model.cacheWarning?.let { InlineWarning(it) }
        val warnings = services.eventSourceWarnings(model, Instant.now())
        if (warnings.isNotEmpty()) {
            InlineWarning(warnings.joinToString("\n") { tr("%@年度：%@", it.year.toString(), it.message) })
        }
    }
}
