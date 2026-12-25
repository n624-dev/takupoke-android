package jp.n624.takupoke.android.personal

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.FormScreen
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.PickerRow
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.android.shell.ToggleRow
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.personal.PersonalCalendar
import jp.n624.takupoke.core.personal.PersonalEventColor
import jp.n624.takupoke.core.personal.PersonalEventDay
import jp.n624.takupoke.core.personal.PersonalEventExactStyle
import jp.n624.takupoke.core.personal.PersonalEventWidgetPriority
import jp.n624.takupoke.core.personal.PersonalEventsAccess
import jp.n624.takupoke.core.personal.PersonalEventsModel
import jp.n624.takupoke.core.personal.PersonalEventsState
import jp.n624.takupoke.core.personal.personalEventTime

/** The color and symbol that tell a personal event apart from lessons and changes. */
object PersonalEventStyle {
    val color = Color(0xFF30B0C7)
    val symbol: ImageVector = Icons.Default.AccountCircle

    fun color(value: PersonalEventColor?): Color =
        value?.let { Color(it.red.toFloat(), it.green.toFloat(), it.blue.toFloat()) } ?: color

    /** Opaque, so that nothing of a covered lesson shows through. */
    @Composable
    fun fill(value: PersonalEventColor?): Color =
        color(value).copy(alpha = if (isSystemInDarkTheme()) 0.42f else 0.22f).compositeOver(MaterialTheme.colorScheme.surface)
}

/** 設定 → 個人予定. */
@Composable
fun PersonalEventsSettingsView(model: PersonalEventsModel) {
    val state by model.state.collectAsState()
    (model.source as? CalendarPersonalEventSource)?.let { CalendarPermissionHost(it) }
    LaunchedEffect(model) { model.refresh() }
    FormScreen(tr("個人予定")) {
        Section(
            footer = tr("端末のカレンダーの予定を時間割に重ねて表示します。予定は読み取るだけで、変更や送信はしません。「ウィジェット」をオンにすると、表示する予定の名前、時刻、色を端末内に保存します。"),
        ) {
            ToggleRow(
                tr("カレンダーと連携"),
                checked = state.enabled || state.requesting,
                modifier = Modifier.testTag("personal-events-enabled"),
                onChange = model::setEnabled,
            )
            if (state.access == PersonalEventsAccess.denied) DeniedRows()
        }
        if (state.enabled && state.access == PersonalEventsAccess.allowed) {
            PlacesSection(model, state)
            CalendarSections(model, state)
            Section(
                footer = tr("授業の始まりから終わりまでと同じ時刻の予定の表示です。時間割と「今週の時間割」ウィジェットの両方に使います。"),
            ) {
                PickerRow(
                    tr("授業とぴったりの予定"),
                    options = PersonalEventExactStyle.entries,
                    selected = state.exactStyle,
                    label = {
                        when (it) {
                            PersonalEventExactStyle.frame -> tr("枠と名前")
                            PersonalEventExactStyle.filled -> tr("塗りつぶし")
                        }
                    },
                    modifier = Modifier.testTag("personal-events-exact-style"),
                ) { model.exactStyle = it }
            }
        }
    }
}

@Composable
private fun DeniedRows() {
    val context = LocalContext.current
    ListRow { InlineWarning(tr("カレンダーを読み取れません。設定アプリで、カレンダーの権限を許可してください。")) }
    ButtonRow(tr("設定アプリを開く")) {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        )
    }
}

@Composable
private fun PlacesSection(model: PersonalEventsModel, state: PersonalEventsState) = Section(tr("表示する場所")) {
    ToggleRow(tr("時間割"), state.showsInTimetable, Modifier.testTag("personal-events-timetable")) { model.showsInTimetable = it }
    ToggleRow(tr("ホームの「今日の予定」"), state.showsOnHome, Modifier.testTag("personal-events-home")) { model.showsOnHome = it }
    ToggleRow(tr("ウィジェット"), state.showsInWidgets, Modifier.testTag("personal-events-widgets")) { model.showsInWidgets = it }
    if (state.showsInWidgets) {
        PickerRow(
            tr("入りきらない日に残すもの"),
            options = PersonalEventWidgetPriority.entries,
            selected = state.widgetPriority,
            label = {
                when (it) {
                    PersonalEventWidgetPriority.upcoming -> tr("これからの分")
                    PersonalEventWidgetPriority.lessons -> tr("授業を優先")
                    PersonalEventWidgetPriority.earliest -> tr("朝から順")
                }
            },
            modifier = Modifier.testTag("personal-events-widget-priority"),
        ) { model.widgetPriority = it }
    }
}

@Composable
private fun CalendarSections(model: PersonalEventsModel, state: PersonalEventsState) {
    if (state.calendars.isEmpty()) {
        Section(tr("表示するカレンダー")) {
            ListRow { Text(tr("カレンダーがありません。"), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
    // The source sorts the calendars by account.
    for (calendars in state.calendars.groupBy { it.accountID }.values) {
        Section(calendars.first().account.ifEmpty { tr("表示するカレンダー") }) {
            for (calendar in calendars) {
                CalendarRow(calendar, calendar.id in state.chosen) { model.choose(calendar, it) }
            }
        }
    }
}

/** A filled circle in the calendar's color is shown, an empty one is not. */
@Composable
private fun CalendarRow(calendar: PersonalCalendar, chosen: Boolean, onChange: (Boolean) -> Unit) {
    val color = PersonalEventStyle.color(calendar.color)
    Row(
        Modifier.fillMaxWidth()
            .toggleable(chosen, role = Role.Checkbox, onValueChange = onChange)
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .testTag("personal-calendar-${calendar.id}"),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(24.dp).then(if (chosen) Modifier.background(color, CircleShape) else Modifier.border(2.dp, color, CircleShape)),
            contentAlignment = Alignment.Center,
        ) {
            if (chosen) Icon(Icons.Default.Check, contentDescription = null, Modifier.size(16.dp), tint = Color.White)
        }
        Text(calendar.title)
    }
}

/** [showsCalendar]: the day's list tells the calendars apart; Home only tells personal events from lessons. */
@Composable
fun PersonalEventRow(item: PersonalEventDay.Item, modifier: Modifier = Modifier, showsCalendar: Boolean = false) {
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.testTag("personal-event-row"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (showsCalendar) {
            Box(Modifier.padding(top = 7.dp).size(10.dp).background(PersonalEventStyle.color(item.event.color), CircleShape))
        } else {
            Icon(
                PersonalEventStyle.symbol,
                contentDescription = null,
                Modifier.padding(top = 2.dp).size(20.dp),
                tint = PersonalEventStyle.color,
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(item.event.title, style = MaterialTheme.typography.bodyLarge)
            Text(personalEventTime(item), style = MaterialTheme.typography.bodyMedium, color = secondary)
            item.event.location?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = secondary) }
            if (showsCalendar && item.event.calendarTitle.isNotEmpty()) {
                Text(item.event.calendarTitle, style = MaterialTheme.typography.bodySmall, color = secondary)
            }
        }
    }
}

/** Every personal event of one day, opened from the timetable's date. */
@Composable
fun PersonalEventDayView(day: LocalDate, model: PersonalEventsModel, close: () -> Unit) {
    val state by model.state.collectAsState()
    val items = state.items(day)
    FormScreen(tr("個人予定"), close = close) {
        Section(JapaneseDateDisplay.monthDayWithWeekday(day)) {
            if (items.isEmpty()) {
                ListRow { Text(tr("個人予定はありません。"), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            for (item in items) ListRow { PersonalEventRow(item, showsCalendar = true) }
        }
    }
}
