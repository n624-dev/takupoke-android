package jp.n624.takupoke.android.countdown

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import java.time.LocalDate
import java.util.UUID
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.FormScreen
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.LabeledContent
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.PickerRow
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.android.shell.ToggleRow
import jp.n624.takupoke.android.status.StatusLabel
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.addingDays
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.common.storageJson
import jp.n624.takupoke.core.countdown.CountdownAutomatic
import jp.n624.takupoke.core.countdown.CountdownAvailability
import jp.n624.takupoke.core.countdown.CountdownDates
import jp.n624.takupoke.core.countdown.CountdownExamMode
import jp.n624.takupoke.core.countdown.CountdownExamProgress
import jp.n624.takupoke.core.countdown.CountdownLibrary
import jp.n624.takupoke.core.countdown.CountdownLookahead
import jp.n624.takupoke.core.countdown.CountdownModel
import jp.n624.takupoke.core.countdown.CountdownOriginEdit
import jp.n624.takupoke.core.countdown.CountdownPreferences
import jp.n624.takupoke.core.countdown.CountdownProgressOrigin
import jp.n624.takupoke.core.countdown.CountdownPublicEvent
import jp.n624.takupoke.core.countdown.CountdownRange
import jp.n624.takupoke.core.countdown.CountdownRegistration
import jp.n624.takupoke.core.countdown.CountdownReminder
import jp.n624.takupoke.core.countdown.CountdownReminderDayEdits
import jp.n624.takupoke.core.events.selectedEventsYear
import jp.n624.takupoke.core.l10n.tr
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.nullable

/** Keeps a draft over a rotation. */
private fun <T> draftSaver(serializer: KSerializer<T>): Saver<T, String> = Saver(
    { storageJson.encodeToString(serializer, it) }, { storageJson.decodeFromString(serializer, it) },
)

@Composable
internal fun CountdownEventPicker(replacing: CountdownRegistration? = null) {
    val data = LocalApplicationData.current
    val state by data.countdown.state.collectAsState()
    val events by data.schoolEvents.state.collectAsState()
    val navigator = LocalNavigator.current
    val pickerID = navigator.top?.id
    var year by rememberSaveable { mutableIntStateOf(replacing?.reference?.year ?: state.day.schoolYear) }
    var yearText by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    val current = state.day.schoolYear
    val years = (events.saved.keys + listOf(current - 1, current, current + 1, year)).filter { it in 1900..9998 }.sorted()
    val acquired = events.saved[year]?.payload?.identifiedEvents != null
    val listed = state.publicEvents.filter {
        it.reference.year == year && (query.isBlank() || it.dates.title.contains(query.trim(), ignoreCase = true))
    }
    FormScreen(tr("学校行事を選ぶ")) {
        OutlinedTextField(
            query, { query = it }, Modifier.fillMaxWidth(), label = { Text(tr("行事名を検索")) }, singleLine = true,
        )
        Section {
            PickerRow(tr("学校年度"), years, year, { JapaneseDateDisplay.schoolYear(it) }) { year = it }
            ListRow {
                OutlinedTextField(
                    yearText,
                    { text ->
                        yearText = text
                        selectedEventsYear(text, year)?.let { year = it }
                    },
                    Modifier.fillMaxWidth(), label = { Text(tr("別の学校年度を入力")) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            }
            if (!acquired) {
                ListRow { Note(tr("行事ID付きの学校行事は未取得です。")) }
                ButtonRow(tr("この年度の学校行事を取得"), enabled = !events.busy) { data.schoolEvents.fetch(year) }
                if (events.busy) LoadingRow(tr("学校行事を取得中"))
                events.messageFor(year)?.takeIf { events.failed }?.let { ListRow { InlineWarning(it) } }
            }
        }
        if (acquired && listed.isEmpty()) {
            Note(if (query.isBlank()) tr("この年度の学校行事はありません。") else tr("検索に一致する行事はありません。"))
        }
        if (listed.isNotEmpty()) {
            Section {
                listed.forEach { event ->
                    val existing = state.library.registrations
                        .firstOrNull { it.reference == event.reference && it.id != replacing?.id }
                    ListRow(Modifier.clickable {
                        if (existing != null) navigator.push("countdown/detail/${existing.id}") { CountdownDetail(existing.id) }
                        else {
                            val draft = registration(event, replacing)
                            navigator.push("countdown/edit") { CountdownEditor(draft, replacing, pickerID) }
                        }
                    }) {
                        Text(event.dates.title)
                        Note(CountdownDisplayText.ranges(event.dates.ranges))
                        if (existing != null) Note(tr("登録済み"))
                    }
                }
            }
        }
    }
}

private fun registration(event: CountdownPublicEvent, replacing: CountdownRegistration?) = CountdownRegistration(
    replacing?.id ?: UUID.randomUUID(),
    CountdownRegistration.Target.School(
        event.reference, event.dates, (replacing?.target as? CountdownRegistration.Target.School)?.alias,
    ),
    replacing?.preferences ?: CountdownPreferences(),
)

/** [original] is the saved registration before any replacement in the picker. */
@Composable
internal fun CountdownEditor(
    registration: CountdownRegistration? = null,
    original: CountdownRegistration? = registration,
    pickerID: String? = null,
) {
    val data = LocalApplicationData.current
    val model = data.countdown
    val state by model.state.collectAsState()
    val navigator = LocalNavigator.current
    val entryID = navigator.top?.id
    val school = registration?.target as? CountdownRegistration.Target.School
    val dates = (registration?.target as? CountdownRegistration.Target.Personal)?.dates
    val id = rememberSaveable { (registration?.id ?: UUID.randomUUID()).toString() }
    var title by rememberSaveable { mutableStateOf(school?.alias ?: dates?.title.orEmpty()) }
    var start by rememberSaveable { mutableStateOf(dates?.start ?: SchoolDate.today()) }
    var end by rememberSaveable { mutableStateOf(dates?.end ?: start) }
    var hasEnd by rememberSaveable { mutableStateOf(dates != null && dates.start != dates.end) }
    val saver = remember { draftSaver(CountdownPreferences.serializer()) }
    val preferences = rememberSaveable(stateSaver = saver) {
        mutableStateOf(registration?.preferences ?: CountdownPreferences())
    }
    val reminderDays = rememberReminderDays()
    var saving by remember { mutableStateOf(false) }

    val name = title.trim()
    val draft = CountdownRegistration(
        UUID.fromString(id),
        school?.copy(alias = name.ifEmpty { null })
            ?: CountdownRegistration.Target.Personal(CountdownDates(name, listOf(CountdownRange(start, if (hasEnd) end else start)))),
        preferences.value,
    )
    val canSave = !saving && draft.valid && (!preferences.value.notifications || !reminderDays.value.hasInvalidInput)
    fun save() {
        saving = true
        data.scope.launch {
            val saved = model.save(draft, original)
            saving = false
            if (!saved) return@launch
            navigator.popIfCurrent(entryID, pickerID)
            if (draft.preferences.notifications && original?.preferences?.notifications != true) model.notificationPermission()
        }
    }
    FormScreen(tr("カウントダウンを設定"), actions = { SaveButton(canSave, ::save) }) {
        Section(tr("予定")) {
            if (school != null) {
                LabeledContent(tr("学校公表の名称"), school.lastSaved.title)
                ListRow {
                    Text(CountdownDisplayText.ranges(school.lastSaved.ranges))
                    NameField(title, tr("自分用の名称（任意）")) { title = it }
                }
            } else {
                ListRow { NameField(title, tr("予定の名前")) { title = it } }
                DateRow(tr("開始日"), start, Modifier.testTag("countdown-start-date")) { start = it }
                ToggleRow(tr("終了日を設定"), hasEnd) { hasEnd = it }
                if (hasEnd) {
                    DateRow(tr("終了日"), end) { end = it }
                    if (end < start) ListRow { InlineWarning(tr("終了日は開始日以降にしてください。")) }
                }
            }
        }
        CountdownPreferencesFields(preferences, reminderDays, needsManualOrigin = true) {
            val origin = preferences.value.progressStart
            DateRow(tr("進捗の起点日"), origin ?: SchoolDate.today()) {
                preferences.value = preferences.value.copy(progressStart = it)
            }
            if (origin != null && origin >= (school?.lastSaved?.start ?: start)) {
                ListRow { InlineWarning(tr("進捗の起点日は、開始日より前に設定してください。")) }
            }
        }
        state.feedback?.let { StatusLabel(it) }
    }
}

@Composable
private fun NameField(value: String, label: String, change: (String) -> Unit) = OutlinedTextField(
    value, change, Modifier.fillMaxWidth().testTag("countdown-name"), label = { Text(label) }, singleLine = true,
)

@Composable
private fun SaveButton(enabled: Boolean, save: () -> Unit) =
    TextButton(save, Modifier.testTag("countdown-save"), enabled) { Text(tr("保存")) }

@Composable
internal fun CountdownAutomaticEditor(original: CountdownLibrary) {
    val data = LocalApplicationData.current
    val model = data.countdown
    val state by model.state.collectAsState()
    val navigator = LocalNavigator.current
    val entryID = navigator.top?.id
    val initial = original.automatic
    var enabled by rememberSaveable { mutableStateOf(initial.enabled) }
    var mode by rememberSaveable { mutableStateOf(initial.mode) }
    val saver = remember { draftSaver(CountdownPreferences.serializer()) }
    val preferences = rememberSaveable(stateSaver = saver) { mutableStateOf(initial.preferences) }
    val reminderDays = rememberReminderDays()
    val originSaver = remember { draftSaver(CountdownOriginEdit.serializer().nullable) }
    val originEdit = rememberSaveable(stateSaver = originSaver) { mutableStateOf<CountdownOriginEdit?>(null) }
    var changedTarget by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    // Null until the first calculation, so that a pending result does not discard the chosen date.
    val result = remember { mutableStateOf<CountdownModel.AutomaticDraftPreview?>(null) }

    val automatic = state.library.automatic.copy(enabled = enabled, mode = mode, preferences = preferences.value)
    LaunchedEffect(automatic, state) { result.value = model.previewAutomatic(automatic) }
    val preview = result.value
    val context = preview?.progress
    val edit = originEdit.value
    LaunchedEffect(preview, edit) {
        if (edit !is CountdownOriginEdit.Change || preview == null) return@LaunchedEffect
        if (preview.availability == CountdownAvailability.loading || preview.availability == CountdownAvailability.sourceChecking) {
            return@LaunchedEffect
        }
        if (edit.key == context?.key) {
            changedTarget = false
        } else {
            originEdit.value = null
            changedTarget = true
        }
    }
    val canSaveOrigin = edit !is CountdownOriginEdit.Change || context != null && context.key == edit.key &&
        !(context.key.isPrivate && preview?.classProgressUnavailable == true) && edit.date?.let { it < context.goal } != false
    val notifies = enabled && preferences.value.notifications
    val canSave = !saving && preferences.value.valid && canSaveOrigin && (!notifies || !reminderDays.value.hasInvalidInput)
    fun save() {
        saving = true
        data.scope.launch {
            val saved = model.save(automatic, original, edit)
            saving = false
            if (!saved) return@launch
            navigator.popIfCurrent(entryID)
            if (notifies && !(initial.enabled && initial.preferences.notifications)) model.notificationPermission()
        }
    }
    FormScreen(tr("countdown.automatic.navigationTitle"), actions = { SaveButton(canSave, ::save) }) {
        Section {
            ToggleRow(tr("自動表示を有効にする"), enabled) { enabled = it }
            if (enabled) {
                PickerRow(tr("試験を選ぶ方法"), CountdownExamMode.entries, mode, { it.label }) { mode = it }
            }
        }
        if (enabled) {
            CountdownPreferencesFields(preferences, reminderDays) {
                OriginFields(originEdit, context, preview?.classProgressUnavailable == true, state.day, automatic)
            }
        }
        if (edit != null && (!enabled || !preferences.value.showsProgress)) {
            Section(tr("起点日の変更")) { ButtonRow(tr("起点日の変更を取り消す")) { originEdit.value = null } }
        }
        if (changedTarget) {
            InlineWarning(tr("対象の試験が変わりました。起点日を選び直してください。他の編集中の設定は保持しています。"))
        }
        state.feedback?.let { StatusLabel(it) }
    }
}

/** The progress start of the one exam shown now. */
@Composable
private fun OriginFields(
    originEdit: MutableState<CountdownOriginEdit?>,
    context: CountdownExamProgress?,
    progressUnavailable: Boolean,
    today: LocalDate,
    automatic: CountdownAutomatic,
) {
    val edit = originEdit.value
    val unavailable = context?.key?.isPrivate == true && progressUnavailable
    if (edit is CountdownOriginEdit.Change) {
        val date = edit.date
        when {
            context?.key != edit.key ->
                ListRow { InlineWarning(tr("対象の試験が変わりました。起点日を選び直してください。")) }
            date == null -> LabeledContent(tr("進捗の起点日"), tr("自動に戻す"))
            else -> {
                LabeledContent(tr("進捗の起点日"), tr("カスタム"))
                DateRow(tr("この試験に適用する日"), date) { originEdit.value = edit.copy(date = it) }
                if (date >= context.goal) ListRow { InlineWarning(tr("進捗の起点日は、目標日より前に設定してください。")) }
            }
        }
        ButtonRow(tr("起点日の変更を取り消す")) { originEdit.value = null }
    } else if (context != null) {
        val origin = context.origin
        val date = origin.date
        CountdownOriginSummary(origin)
        if (date != null && date >= context.goal) {
            ListRow { InlineWarning(tr("進捗の起点日は、目標日より前に設定してください。")) }
        }
        if (unavailable) {
            ListRow { InlineWarning(tr("保存した起点日を読み込めないため、確認できる試験情報から自動で計算しています。")) }
        } else {
            ButtonRow(if (date == null) tr("起点日を設定") else tr("この試験だけ起点日を変更")) {
                val suggested = date ?: minOf(today, context.goal.addingDays(-1))
                originEdit.value = CountdownOriginEdit.Change(context.key, suggested, useUnlinked = false)
            }
            if (origin is CountdownProgressOrigin.Custom) {
                ButtonRow(tr("試験発表から自動に戻す")) {
                    originEdit.value = CountdownOriginEdit.Change(context.key, null, useUnlinked = false)
                }
            }
        }
    } else {
        ListRow { Note(tr("対象の試験を確認できると、この試験だけの起点日を設定できます。")) }
    }
    val legacy = automatic.unlinkedProgressStart
    if (legacy != null && edit == null) {
        LabeledContent(tr("以前の起点日（未紐付け）"), JapaneseDateDisplay.full(legacy))
        if (context != null && !unavailable) {
            ButtonRow(tr("以前の起点日をこの試験に適用")) {
                originEdit.value = CountdownOriginEdit.Change(context.key, legacy, useUnlinked = true)
            }
        }
        ButtonRow(tr("以前の起点日を解除して自動に戻す")) { originEdit.value = CountdownOriginEdit.DiscardUnlinked }
    } else if (edit == CountdownOriginEdit.DiscardUnlinked) {
        ButtonRow(tr("以前の起点日の変更を取り消す")) { originEdit.value = null }
    }
}

@Composable
private fun rememberReminderDays(): MutableState<CountdownReminderDayEdits> {
    val saver = remember { draftSaver(CountdownReminderDayEdits.serializer()) }
    return rememberSaveable(stateSaver = saver) { mutableStateOf(CountdownReminderDayEdits()) }
}

@Composable
private fun ColumnScope.CountdownPreferencesFields(
    preferences: MutableState<CountdownPreferences>,
    reminderDays: MutableState<CountdownReminderDayEdits>,
    needsManualOrigin: Boolean = false,
    originFields: @Composable () -> Unit,
) {
    var value by preferences
    Section(tr("ホーム・進捗")) {
        ToggleRow(tr("ホームに表示"), value.showsOnHome) { value = value.copy(showsOnHome = it) }
        PickerRow(tr("表示開始"), CountdownLookahead.entries, value.lookahead, CountdownDisplayText::lookahead) {
            value = value.copy(lookahead = it)
        }
        ToggleRow(tr("進捗を表示"), value.showsProgress) { shows ->
            val origin = value.progressStart ?: if (shows && needsManualOrigin) SchoolDate.today() else null
            value = value.copy(progressEnabled = shows, progressStart = origin)
        }
        if (value.showsProgress) {
            originFields()
            ListRow {
                OutlinedTextField(
                    value.progressLabel ?: CountdownPreferences.defaultProgressLabel, { value = value.copy(progressLabel = it) },
                    Modifier.fillMaxWidth().testTag("countdown-progress-label"), label = { Text(tr("進捗の表示名")) },
                )
                Note(tr("空欄にすると表示名を表示しません"))
            }
        }
    }
    Section(tr("通知（日本時間）")) {
        ToggleRow(tr("通知を予約"), value.notifications) { value = value.copy(notifications = it) }
        if (value.notifications) ReminderFields(preferences, reminderDays)
    }
}

@Composable
private fun ReminderFields(preferences: MutableState<CountdownPreferences>, reminderDays: MutableState<CountdownReminderDayEdits>) {
    var value by preferences
    var days by reminderDays
    fun change(index: Int, change: (CountdownReminder) -> CountdownReminder) {
        value = value.copy(reminders = value.reminders.mapIndexed { at, reminder -> if (at == index) change(reminder) else reminder })
    }
    value.reminders.forEachIndexed { index, reminder ->
        ListRow {
            OutlinedTextField(
                days.text(index) ?: reminder.daysBefore.toString(),
                { text ->
                    // The complete text stays while the user is typing.
                    val (edits, count) = days.enter(text, index)
                    days = edits
                    if (count != null) change(index) { it.copy(daysBefore = count) }
                },
                Modifier.fillMaxWidth().testTag("countdown-reminder-days-$index")
                    .onFocusChanged { if (!it.isFocused) days = days.endEditing(index) },
                label = { Text(tr("予定の何日前")) }, suffix = { Text(tr("日前")) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
        }
        TimeRow(tr("日本時間の通知時刻"), reminder.hour, reminder.minute) { hour, minute ->
            change(index) { it.copy(hour = hour, minute = minute) }
        }
        if (value.reminders.size > 1) {
            ButtonRow(tr("この通知条件を削除"), Modifier.testTag("countdown-delete-reminder-$index"), destructive = true) {
                value = value.copy(reminders = value.reminders.filterIndexed { at, _ -> at != index })
                days = days.remove(index)
            }
        }
    }
    ButtonRow(tr("通知条件を追加")) {
        val used = value.reminders.map { it.daysBefore }.toSet()
        (0..CountdownReminder.maximumDaysBefore).firstOrNull { it !in used }?.let {
            value = value.copy(reminders = value.reminders + CountdownReminder(it, 20, 0))
        }
    }
    if (days.hasInvalidInput || !value.valid) {
        ListRow { InlineWarning(tr("通知の日数・時刻を確認し、同じ条件は一つにしてください。")) }
    }
}
