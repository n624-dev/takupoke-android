package jp.n624.takupoke.android.countdown

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import java.util.UUID
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.FormContent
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
import jp.n624.takupoke.android.shell.VerticalFoldReader
import jp.n624.takupoke.android.status.StatusLabel
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.countdown.CountdownAutomatic
import jp.n624.takupoke.core.countdown.CountdownAvailability
import jp.n624.takupoke.core.countdown.CountdownCard
import jp.n624.takupoke.core.countdown.CountdownExamMode
import jp.n624.takupoke.core.countdown.CountdownNoticeTarget
import jp.n624.takupoke.core.countdown.CountdownProgress
import jp.n624.takupoke.core.countdown.CountdownProgressOrigin
import jp.n624.takupoke.core.countdown.CountdownState
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.notifications.ScheduleNotifications
import kotlinx.coroutines.launch

/** The cards on Home. Draws nothing until a countdown is set up. */
@Composable
fun CountdownHomeSection() {
    val model = LocalApplicationData.current.countdown
    val state by model.state.collectAsState()
    val navigator = LocalNavigator.current
    LaunchedEffect(model) { model.load() }
    if (!state.isConfigured) return
    val cards = state.homeCards
    Section(tr("カウントダウン")) {
        cards.forEach { card ->
            CountdownRow(card, state.day, Modifier.testTag("countdown-home-card").clickable {
                navigator.push("countdown/detail/${card.id}") { CountdownDetail(card.id) }
            })
        }
        if (cards.isEmpty()) {
            state.cards.firstOrNull { it.availability != CountdownAvailability.available }?.availability?.label
                ?.let { ListRow { Note(it) } }
        }
        NavigationRow(tr("すべて見る"), Modifier.testTag("countdown-all")) {
            navigator.push("countdown") { CountdownManagementView() }
        }
    }
}

@Composable
fun CountdownManagementView() = ManagementScreen {}

@Composable
private fun ManagementScreen(bottomBar: @Composable () -> Unit) {
    val model = LocalApplicationData.current.countdown
    val state by model.state.collectAsState()
    LaunchedEffect(model) { model.load() }
    ScreenScaffold(
        tr("カウントダウン"),
        actions = { AddMenu(enabled = state.storageState == CountdownState.StorageState.ready) },
        bottomBar = bottomBar,
    ) { padding ->
        FormContent(Modifier.padding(padding)) {
            state.feedback?.let { StatusLabel(it) }
            when (state.storageState) {
                CountdownState.StorageState.ready -> Registrations(state)
                CountdownState.StorageState.unloaded -> Unit
                else -> StorageRecovery(state)
            }
        }
    }
}

@Composable
private fun AddMenu(enabled: Boolean) {
    val navigator = LocalNavigator.current
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }, Modifier.testTag("countdown-add"), enabled) {
            Icon(Icons.Default.Add, contentDescription = tr("予定を追加"))
        }
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem({ Text(tr("学校行事を選ぶ")) }, {
                open = false
                navigator.push("countdown/events") { CountdownEventPicker() }
            })
            DropdownMenuItem({ Text(tr("自分で入力")) }, {
                open = false
                navigator.push("countdown/edit") { CountdownEditor() }
            })
        }
    }
}

@Composable
private fun ColumnScope.Registrations(state: CountdownState) {
    val navigator = LocalNavigator.current
    val automatic = state.library.automatic
    Section {
        NavigationRow(
            tr("試験の自動表示"), Modifier.testTag("countdown-automatic"),
            if (automatic.enabled) automatic.mode.label else tr("オフ"),
        ) { navigator.push("countdown/automatic") { CountdownAutomaticEditor(state.library) } }
        if (automatic.enabled && state.cards.none { it.id == CountdownAutomatic.identity }) {
            ListRow { Note(tr("自動で選んだ試験は、同じ行事の固定登録にまとめています。")) }
        }
    }
    val (finished, active) = state.cards.partition { it.isFinished(state.day) }
    CardSection(tr("予定"), active, state)
    CardSection(tr("終了済み"), finished, state)
    if (!state.isConfigured) Section { ListRow { Note(tr("学校行事を選ぶか、日付を入力して予定を追加できます。")) } }
}

@Composable
private fun CardSection(title: String, cards: List<CountdownCard>, state: CountdownState) {
    val navigator = LocalNavigator.current
    if (cards.isEmpty()) return
    Section(title) {
        cards.forEach { card ->
            CountdownRow(card, state.day, Modifier.testTag("countdown-list-card").clickable {
                navigator.push("countdown/detail/${card.id}") { CountdownDetail(card.id) }
            }, state.notificationStatuses[card.noticeTarget])
        }
    }
}

@Composable
private fun StorageRecovery(state: CountdownState) {
    val data = LocalApplicationData.current
    val model = data.countdown
    var confirmingStop by remember { mutableStateOf(false) }
    var confirmingReset by remember { mutableStateOf(false) }
    val enabled = !state.storageActionInProgress
    Section {
        if (state.storageActionInProgress) LoadingRow(tr("カウントダウンを読み込み中⋯"))
        ButtonRow(tr("読み込みを再試行"), enabled = enabled) { data.scope.launch { model.retryStorageLoad() } }
        ButtonRow(tr("予約済み通知を取り消す"), enabled = enabled) { confirmingStop = true }
        if (state.storageState == CountdownState.StorageState.corrupt) {
            ButtonRow(tr("元のファイルを保全して初期化"), enabled = enabled, destructive = true) { confirmingReset = true }
        }
    }
    if (confirmingStop) {
        ConfirmDialog(
            tr("予約済み通知を取り消しますか？"), tr("カウントダウンの予約済み通知を取り消します。元のファイルは保持します。"),
            tr("通知を取り消す"), { confirmingStop = false },
        ) { data.scope.launch { model.stopNoticesWhileStorageIsUnavailable() } }
    }
    if (confirmingReset) {
        ConfirmDialog(
            tr("カウントダウンを初期化しますか？"),
            tr("元のファイルを端末内に保全し、空の一覧から再開します。予約済みのカウントダウン通知を確認し、確認できた予約を取り消します。"),
            tr("初期化"), { confirmingReset = false },
        ) { data.scope.launch { model.recoverCorruptStorage() } }
    }
}

/** The screen for a tapped reminder. */
@Composable
fun CountdownNotificationDestination(destination: ScheduleNotifications.CountdownDestination) {
    val model = LocalApplicationData.current.countdown
    val state by model.state.collectAsState()
    val target = destination.target
    when {
        state.notificationCard(target) != null -> CountdownDetail(target.id, target)
        state.isWaitingForNotificationTarget(target) -> FormScreen(tr("カウントダウン")) {
            LoadingRow(tr("カウントダウンを読み込み中⋯"))
            LaunchedEffect(model) { model.retryStorageLoad() }
        }
        else -> ManagementScreen {
            if (state.storageState == CountdownState.StorageState.ready) {
                Surface(tonalElevation = 3.dp) {
                    VerticalFoldReader(Modifier.fillMaxWidth()) { fold ->
                        // On an open book fold the notice stays before the hinge.
                        val width = if (fold == null) Modifier.fillMaxWidth() else Modifier.width(fold.minX.dp)
                        Note(tr("通知の対象は変更または削除されています。現在の予定を表示しています。"), width.padding(16.dp))
                    }
                }
            }
        }
    }
}

@Composable
internal fun CountdownDetail(id: UUID, notificationTarget: CountdownNoticeTarget? = null) {
    val data = LocalApplicationData.current
    val state by data.countdown.state.collectAsState()
    val events by data.schoolEvents.state.collectAsState()
    val card = if (notificationTarget != null) state.notificationCard(notificationTarget)
    else state.cards.firstOrNull { it.id == id }
    FormScreen(tr("予定の詳細")) {
        if (card == null) {
            Note(tr("この予定は削除または変更されました。"))
            return@FormScreen
        }
        Schedule(card, state)
        Origin(card)
        DisplaySettings(card, state)
        val registration = state.library.registrations.any { it.id == id }
        if (registration) RegistrationActions(card)
        else if (id == CountdownAutomatic.identity) AutomaticActions(card, state)
        val year = card.reference?.year ?: state.day.schoolYear.takeIf {
            id == CountdownAutomatic.identity && state.library.automatic.mode == CountdownExamMode.school
        }
        if (year != null && events.failed) events.messageFor(year)?.let { InlineWarning(it) }
    }
}

@Composable
private fun Schedule(card: CountdownCard, state: CountdownState) = Section(tr("予定")) {
    CountdownRow(card, state.day)
    card.dates?.let { dates ->
        LabeledContent(tr("開始日"), JapaneseDateDisplay.full(dates.start))
        LabeledContent(tr("終了日"), JapaneseDateDisplay.full(dates.end))
        if (dates.ranges.size > 1) {
            dates.ranges.forEachIndexed { index, range ->
                LabeledContent(tr("実施区間 %lld", index + 1), CountdownDisplayText.range(range))
            }
        }
        if (card.progress(state.day) == CountdownProgress.Invalid) {
            ListRow { InlineWarning(tr("進捗の起点日は、開始日より前に設定してください。")) }
        }
    }
    if (card.preferences.showsProgress && card.id == CountdownAutomatic.identity) {
        CountdownOriginSummary(card.examProgress?.origin ?: CountdownProgressOrigin.Pending)
    }
}

@Composable
private fun Origin(card: CountdownCard) = Section(tr("出典")) {
    val model = LocalApplicationData.current.schoolEvents
    val events by model.state.collectAsState()
    val reference = card.reference
    when {
        reference != null -> {
            LabeledContent(tr("学校行事"), JapaneseDateDisplay.schoolYear(reference.year))
            card.dates?.title?.let { LabeledContent(tr("学校公表の名称"), it) }
            if (card.dates?.title != card.title) LabeledContent(tr("自分用の名称"), card.title)
            events.saved[reference.year]?.let { saved ->
                saved.fetchedAt?.let { LabeledContent(tr("行事データの最終更新"), JapaneseDateDisplay.dateTime(it)) }
                saved.lastEventsCheckedAt?.let { LabeledContent(tr("行事データの更新確認"), JapaneseDateDisplay.dateTime(it)) }
                model.sourcePresentation(reference.year)?.let { source ->
                    ListRow { Note(source.message) }
                    source.lastSuccessAt?.let { LabeledContent(tr("元資料の最終確認"), JapaneseDateDisplay.dateTime(it)) }
                }
            }
        }
        card.id == CountdownAutomatic.identity -> ListRow {
            Text(tr("端末内で受理した試験時間割と適用済みの変更"))
            card.classSubjects.forEach { Text(it) }
        }
        else -> ListRow { Text(tr("自分で設定した予定")) }
    }
}

@Composable
private fun DisplaySettings(card: CountdownCard, state: CountdownState) = Section(tr("表示・通知")) {
    val center = LocalApplicationData.current.notificationCenter
    val context = LocalContext.current
    val preferences = card.preferences
    LabeledContent(tr("ホーム表示"), CountdownDisplayText.onOff(preferences.showsOnHome))
    LabeledContent(tr("表示開始"), CountdownDisplayText.lookahead(preferences.lookahead))
    LabeledContent(tr("通知設定"), CountdownDisplayText.onOff(preferences.notifications))
    state.notificationStatuses[card.noticeTarget]?.let { ListRow { Note(it) } }
    if (preferences.notifications) {
        ListRow { preferences.reminders.forEach { Text(CountdownDisplayText.reminder(it)) } }
        ButtonRow(tr("端末の通知設定を開く")) { context.startActivity(center.settingsIntent()) }
    }
}

@Composable
private fun RegistrationActions(card: CountdownCard) {
    val data = LocalApplicationData.current
    val state by data.countdown.state.collectAsState()
    val events by data.schoolEvents.state.collectAsState()
    val navigator = LocalNavigator.current
    val entryID = navigator.top?.id
    val registration = state.library.registrations.firstOrNull { it.id == card.id } ?: return
    var confirming by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    Section {
        NavigationRow(tr("編集")) { navigator.push("countdown/edit") { CountdownEditor(registration) } }
        card.reference?.takeIf { card.dates != null }?.let { reference ->
            NavigationRow(tr("学校行事を選び直す")) {
                navigator.push("countdown/events") { CountdownEventPicker(registration) }
            }
            if (events.saved[reference.year]?.payload?.identifiedEvents == null) {
                ButtonRow(tr("学校行事を取得"), enabled = !events.busy) { data.schoolEvents.fetch(reference.year) }
            }
        }
        if (failed) ListRow { InlineWarning(tr("予定を削除できませんでした。前の設定を保持しています。")) }
        ButtonRow(tr("削除"), Modifier.testTag("countdown-delete"), destructive = true) { confirming = true }
    }
    if (confirming) {
        ConfirmDialog(tr("この予定を削除しますか？"), null, tr("削除"), { confirming = false }) {
            data.scope.launch {
                if (data.countdown.delete(card.id)) navigator.popIfCurrent(entryID) else failed = true
            }
        }
    }
}

@Composable
private fun AutomaticActions(card: CountdownCard, state: CountdownState) {
    val data = LocalApplicationData.current
    val events by data.schoolEvents.state.collectAsState()
    val navigator = LocalNavigator.current
    Section {
        NavigationRow(tr("自動表示を設定")) {
            navigator.push("countdown/automatic") { CountdownAutomaticEditor(state.library) }
        }
        if (card.availability == CountdownAvailability.missingYear) {
            ButtonRow(tr("学校行事を取得"), enabled = !events.busy) { data.schoolEvents.fetch(state.day.schoolYear) }
        }
    }
    val others = state.automaticSchoolExams.filter { it.reference != card.reference }
    if (state.library.automatic.mode == CountdownExamMode.school && others.isNotEmpty()) {
        Section(tr("ほかの試験期間")) {
            others.forEach { event ->
                ListRow {
                    Text(event.dates.title)
                    Note(CountdownDisplayText.ranges(event.dates.ranges))
                }
            }
        }
    }
}
