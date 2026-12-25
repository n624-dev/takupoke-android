package jp.n624.takupoke.android.countdown

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import jp.n624.takupoke.android.shell.LabeledContent
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.NavigationRow
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.countdown.CountdownCard
import jp.n624.takupoke.core.countdown.CountdownLookahead
import jp.n624.takupoke.core.countdown.CountdownPhase
import jp.n624.takupoke.core.countdown.CountdownPreferences
import jp.n624.takupoke.core.countdown.CountdownProgress
import jp.n624.takupoke.core.countdown.CountdownProgressOrigin
import jp.n624.takupoke.core.countdown.CountdownRange
import jp.n624.takupoke.core.countdown.CountdownReminder
import jp.n624.takupoke.core.l10n.tr

internal object CountdownDisplayText {
    fun phase(phase: CountdownPhase): String = when (phase) {
        is CountdownPhase.Upcoming -> tr("まで あと%lld日", phase.days)
        CountdownPhase.Today -> tr("今日")
        CountdownPhase.FirstDay -> tr("今日から")
        CountdownPhase.InProgress -> tr("期間中")
        CountdownPhase.LastDay -> tr("最終日")
        CountdownPhase.Finished -> tr("終了")
    }

    fun range(range: CountdownRange): String = JapaneseDateDisplay.period(range.start, range.end)

    fun ranges(ranges: List<CountdownRange>): String =
        ranges.joinToString(if (JapaneseDateDisplay.isEnglish(JapaneseDateDisplay.locale)) ", " else "、", transform = ::range)

    fun lookahead(value: CountdownLookahead): String =
        if (value == CountdownLookahead.always) tr("常時") else tr("%lld日前", value.rawValue)

    fun reminder(reminder: CountdownReminder): String {
        val timing = if (reminder.daysBefore == 0) tr("当日") else tr("%lld日前", reminder.daysBefore)
        return tr("%@ %@（日本時間）", timing, JapaneseDateDisplay.clock(reminder.hour, reminder.minute))
    }

    fun onOff(value: Boolean): String = if (value) tr("オン") else tr("オフ")
}

@Composable
internal fun Note(text: String, modifier: Modifier = Modifier) = Text(
    text, modifier, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
)

@Composable
internal fun CountdownRow(card: CountdownCard, day: LocalDate, modifier: Modifier = Modifier, notice: String? = null) =
    ListRow(modifier.semantics(mergeDescendants = true) {}) {
        Text(card.title, style = MaterialTheme.typography.titleMedium)
        card.dates?.let { dates ->
            Text(CountdownDisplayText.phase(dates.phase(day)), style = MaterialTheme.typography.titleSmall)
            Note(CountdownDisplayText.ranges(dates.ranges))
            val progress = card.progress(day)
            if (progress is CountdownProgress.Value) {
                val label = card.preferences.displayedProgressLabel
                if (label.isNotEmpty()) Text(label, style = MaterialTheme.typography.bodySmall, maxLines = 3)
                val spoken = label.ifEmpty { CountdownPreferences.defaultProgressLabel }
                LinearProgressIndicator(
                    { progress.fraction.toFloat() },
                    Modifier.fillMaxWidth().testTag("countdown-progress").semantics { contentDescription = spoken },
                )
            }
        }
        card.availability.label?.let { Note(it) }
        notice?.let { Note(it) }
        if (!card.preferences.showsOnHome) Note(tr("ホームに表示しない"))
    }

@Composable
internal fun CountdownOriginSummary(origin: CountdownProgressOrigin) {
    val title = tr("進捗の起点日")
    @Composable
    fun summary(value: String, note: String? = null) {
        LabeledContent(title, value, Modifier.testTag("countdown-origin"))
        note?.let { ListRow { Note(it) } }
    }
    when (origin) {
        is CountdownProgressOrigin.Announcement -> {
            summary(tr("%@・自動", JapaneseDateDisplay.full(origin.date)))
            LabeledContent(tr("起点日の出典"), tr("試験発表"))
            ListRow { Note(tr("試験開始前1か月以内の「試験発表」を使用しています。")) }
        }
        is CountdownProgressOrigin.Custom ->
            summary(tr("%@・カスタム", JapaneseDateDisplay.full(origin.date)), tr("この試験に適用"))
        CountdownProgressOrigin.Pending ->
            summary(tr("未確定"), tr("必要な年度の学校行事を取得・確認すると、起点日が表示されます。"))
        CountdownProgressOrigin.Checking -> summary(tr("学校行事を確認中"))
        CountdownProgressOrigin.Unavailable ->
            summary(tr("未確定"), tr("必要な年度の学校行事を確認できませんでした。学校行事の設定から再試行できます。"))
        CountdownProgressOrigin.Unset ->
            summary(tr("未設定"), tr("試験開始前1か月以内に「試験発表」がありません。起点日を指定できます。"))
    }
}

private val LocalDate.pickerMillis: Long get() = atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
private val Long.pickerDate: LocalDate get() = Instant.ofEpochMilli(this).atZone(ZoneOffset.UTC).toLocalDate()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DateRow(title: String, day: LocalDate, modifier: Modifier = Modifier, change: (LocalDate) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    NavigationRow(title, modifier, JapaneseDateDisplay.full(day)) { open = true }
    if (!open) return
    val picker = rememberDatePickerState(day.pickerMillis, yearRange = minOf(day.year, 2000)..maxOf(day.year, 2100))
    DatePickerDialog(
        onDismissRequest = { open = false },
        confirmButton = {
            TextButton({
                picker.selectedDateMillis?.let { change(it.pickerDate) }
                open = false
            }) { Text(tr("完了")) }
        },
        dismissButton = { TextButton({ open = false }) { Text(tr("キャンセル")) } },
    ) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            DatePicker(picker, title = { Text(title, Modifier.padding(start = 24.dp, end = 12.dp, top = 16.dp)) })
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TimeRow(title: String, hour: Int, minute: Int, modifier: Modifier = Modifier, change: (Int, Int) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    NavigationRow(title, modifier, JapaneseDateDisplay.clock(hour, minute)) { open = true }
    if (!open) return
    val picker = rememberTimePickerState(hour, minute, is24Hour = true)
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(title) },
        text = {
            Column {
                Spacer(Modifier.height(8.dp))
                TimeInput(picker)
            }
        },
        confirmButton = {
            TextButton({
                change(picker.hour, picker.minute)
                open = false
            }) { Text(tr("完了")) }
        },
        dismissButton = { TextButton({ open = false }) { Text(tr("キャンセル")) } },
    )
}

@Composable
internal fun ConfirmDialog(title: String, message: String?, action: String, dismiss: () -> Unit, confirm: () -> Unit) = AlertDialog(
    onDismissRequest = dismiss,
    title = { Text(title) },
    text = message?.let { { Text(it) } },
    confirmButton = {
        TextButton({
            dismiss()
            confirm()
        }) { Text(action, color = MaterialTheme.colorScheme.error) }
    },
    dismissButton = { TextButton(dismiss) { Text(tr("キャンセル")) } },
)
