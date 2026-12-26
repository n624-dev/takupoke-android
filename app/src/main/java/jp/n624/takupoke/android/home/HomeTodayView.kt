package jp.n624.takupoke.android.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.time.Instant
import jp.n624.takupoke.android.changes.ChangePendingWarning
import jp.n624.takupoke.android.personal.PersonalEventRow
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.shell.NavigationRow
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.core.changes.changePeriod
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.home.HomeSchedule
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.personal.PersonalEventDay
import jp.n624.takupoke.core.special.ScheduleLoadState
import jp.n624.takupoke.core.special.SpecialScheduleAvailability
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.status.ReferenceTimetableNotice

/** Everything 「今日の予定」 shows. */
data class HomeTodayState(
    val home: HomeSchedule,
    val now: Instant,
    /** The regular timetable and the changes. Other stores that cannot be read only add a warning. */
    val materials: ScheduleLoadState,
    val specials: SpecialScheduleAvailability,
    val eventsReady: Boolean,
    /** The events of today's school year are saved. */
    val eventsAvailable: Boolean,
    val materialWarnings: List<String> = emptyList(),
    /** The saved name data could not be read, so the printed names are shown. */
    val namesUnavailable: Boolean = false,
    val personalEvents: List<PersonalEventDay.Item> = emptyList(),
)

class HomeTodayActions(
    val openTimetable: () -> Unit,
    val retryLoading: () -> Unit,
    val retrySpecials: () -> Unit,
    val openSpecial: (SpecialScheduleKind) -> Unit,
    val selectClass: () -> Unit,
    val select: (HomeSchedule.Selection) -> Unit,
)

@Composable
fun HomeTodayView(state: HomeTodayState, actions: HomeTodayActions, eventWarnings: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        TodayHeading(actions.openTimetable)
        Section(modifier = Modifier.testTag("home-today")) {
            DayHeading(state.home)
            state.materialWarnings.forEach { Warning(it) }
            SpecialScheduleWarnings(state.specials, actions.retrySpecials, actions.openSpecial)
            eventWarnings()
            if (state.eventsReady && !state.eventsAvailable) Status(tr("学校行事は未取得です。"))
            when {
                state.materials == ScheduleLoadState.failed -> {
                    Warning(tr("データを読み込めませんでした。"))
                    ButtonRow(tr("再試行"), onClick = actions.retryLoading)
                }
                state.materials == ScheduleLoadState.loading -> LoadingRow(tr("読み込み中⋯"))
                state.home.classes.isEmpty() -> NavigationRow(tr("クラスを選択"), onClick = actions.selectClass)
                else -> {
                    if (state.home.schedule.changes == null) Status(tr("時間割変更の解析結果がありません。"))
                    state.home.groups.forEach { ClassRows(it, state, actions.select) }
                }
            }
            PersonalEventRows(state.personalEvents)
        }
    }
}

@Composable
private fun TodayHeading(openTimetable: () -> Unit) = Row(
    Modifier.fillMaxWidth().padding(start = 16.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Text(
        tr("今日の予定"),
        Modifier.weight(1f).semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    TextButton(openTimetable, Modifier.testTag("home-open-timetable")) {
        Text(tr("時間割を見る"))
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
    }
}

@Composable
private fun DayHeading(home: HomeSchedule) = ListRow {
    Text(JapaneseDateDisplay.monthDayWithWeekday(home.day), style = MaterialTheme.typography.titleMedium)
    val titles = home.eventTitles
    if (titles.isNotEmpty()) SecondaryText(TimetableDisplayText.kana(titles.joinToString("・")))
}

@Composable
private fun ClassRows(group: HomeSchedule.ClassGroup, state: HomeTodayState, select: (HomeSchedule.Selection) -> Unit) {
    val home = state.home
    GroupTitle(TimetableDisplayText.className(group.name))
    group.missing.forEach { Warning(it) }
    if (state.namesUnavailable) Warning(tr("名称データを読み込めません。資料に記載された名称で表示しています。"))
    if (group.pending.isNotEmpty()) ListRow { ChangePendingWarning(group.pending, "home-change-pending-targets") }
    group.sharedChanges.forEach { change ->
        val period = TimetableDisplayText.changePeriod(change)
        val title = if (change.retainedFrom == null) tr("%@の共通の変更", period) else tr("%@の共通の変更（前回結果）", period)
        ButtonRow(title) { select(home.selection(change)) }
    }
    // The event titles are already shown once above all classes.
    val confirmedEmpty = group.isEmpty && !state.namesUnavailable && home.schedule.changes != null && state.eventsAvailable
    if (confirmedEmpty) {
        val plan = home.schedule.sourceIndex.plan(home.day)
        Status(if (plan.isSupplementary && !plan.isNoClass) tr("補講の登録はありません。") else tr("授業はありません。"))
    }
    group.blocks.forEach { block ->
        HomeLessonRow(
            block = block,
            time = home.schedule.cardTime(block, home.day, group.name),
            names = home.names(block),
            inProgress = home.schedule.isInProgress(block, home.day, group.name, state.now),
        ) { select(home.selection(block, group.name)) }
    }
}

/** Shown only when the user turned Home on; it does not depend on the school's documents (#254). */
@Composable
private fun PersonalEventRows(items: List<PersonalEventDay.Item>) {
    if (items.isEmpty()) return
    GroupTitle(tr("個人予定"))
    items.forEach { ListRow { PersonalEventRow(it) } }
}

/** What is wrong with the exam and exam return documents. The week view uses it without [showLoadState]. */
@Composable
fun SpecialScheduleWarnings(
    availability: SpecialScheduleAvailability,
    retry: () -> Unit,
    open: (SpecialScheduleKind) -> Unit,
    showLoadState: Boolean = true,
) {
    if (!availability.ready && showLoadState) {
        if (availability.loadFailed) {
            Warning(ReferenceTimetableNotice.unavailable(ReferenceTimetableNotice.Source.specialSchedules))
            ButtonRow(tr("試験・返却資料を再読み込み"), onClick = retry)
        } else {
            LoadingRow(tr("試験・返却資料を読み込み中⋯"))
            Status(ReferenceTimetableNotice.checking(ReferenceTimetableNotice.Source.specialSchedules))
        }
    }
    SpecialScheduleKind.entries.forEach { kind ->
        val message = availability.message(kind)
        if (message != null) {
            Warning(message)
            NavigationRow(tr("%@の資料を確認", kind.title)) { open(kind) }
        }
    }
}

@Composable
private fun GroupTitle(title: String) = ListRow(Modifier.semantics { heading() }) {
    Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Warning(message: String) = ListRow { InlineWarning(message) }

@Composable
private fun Status(message: String) = ListRow { SecondaryText(message) }

@Composable
private fun SecondaryText(text: String) =
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
