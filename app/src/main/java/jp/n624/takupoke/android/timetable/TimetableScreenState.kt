package jp.n624.takupoke.android.timetable

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import java.time.LocalDate
import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.changes.matches
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.displayWeekStart
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.common.monday
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.notifications.ScheduleUpdateNotice
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.timetable.TimetableSchedule

/** The shown week and what is open over it. */
class TimetableScreenState(today: LocalDate) {
    var today by mutableStateOf(today)
        private set

    /** The half of the school year around this day can be reached. */
    var anchor by mutableStateOf(today)
        private set
    private var shownWeek by mutableStateOf(today.displayWeekStart)

    /** The day and the remark of the notification that opened the week. */
    var focus by mutableStateOf<LocalDate?>(null)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var detail by mutableStateOf<TimetableDetail?>(null)
        private set

    /** The day whose personal events are open. */
    var personalDay by mutableStateOf<LocalDate?>(null)
        private set
    var pickingWeek by mutableStateOf(false)

    /** Whether the warnings of the shown week are open. */
    var noticesExpanded by mutableStateOf(false)

    var week: LocalDate
        get() = shownWeek
        set(value) {
            if (value == shownWeek) return
            shownWeek = value
            focus = null
            message = null
            noticesExpanded = false
            closeDetails()
        }

    /** One detail at a time. */
    fun open(detail: TimetableDetail) {
        closeDetails()
        this.detail = detail
    }

    fun openPersonalEvents(day: LocalDate) {
        closeDetails()
        personalDay = day
    }

    fun closeDetails() {
        detail = null
        personalDay = null
    }

    fun refreshToday(day: LocalDate) {
        today = day
        if (!TimetableSchedule.isSameAcademicHalf(anchor, day)) {
            anchor = day
            week = day.displayWeekStart
            pickingWeek = false
            focus = null
            message = null
            closeDetails()
        }
    }

    /** Opens the week containing today, including weekends. */
    fun showToday(day: LocalDate) {
        today = day
        anchor = day
        week = day.monday
        pickingWeek = false
        focus = null
        message = null
    }

    /** Opens the week of a notification, or this week with a remark when its day cannot be confirmed. */
    fun showUpdate(update: ScheduleUpdateNotice, day: LocalDate, sources: TimetableSources, content: TimetableContent, schoolYear: String) {
        today = day
        anchor = day
        closeDetails()
        pickingWeek = false
        val edition = update.edition(currentRevision(update, sources, schoolYear, day))
        val selected = content.classes.toSet()
        val target = update.date(
            today = day,
            upcoming = upcomingDays(update, sources, content),
            edition = edition,
            selectedClasses = selected,
            allowsRememberedDates = content.includesChanges && update.kind == ScheduleUpdateNotice.Kind.changes && selected.isNotEmpty(),
            international = content.international,
            mappingRevision = sources.mapping?.archiveSHA256 ?: "no-mapping",
        )?.takeIf { it.monday in content.reachableWeeks(day) }
        week = (target ?: day).monday
        focus = target
        message = when {
            target == null -> tr("通知の対象を現在の時間割で確認できません。")
            edition != ScheduleUpdateNotice.Edition.same -> tr("現在保存している時間割を表示しています。")
            else -> null
        }
    }

    private fun currentRevision(update: ScheduleUpdateNotice, sources: TimetableSources, schoolYear: String, day: LocalDate): String? {
        if (update.kind != ScheduleUpdateNotice.Kind.changes) return sources.specials.records[specialKind(update)]?.digest
        val record = sources.materials.record(MaterialKind.changes) ?: return null
        val year = ChangeNormalizer.effectiveSchoolYear(schoolYear, day)
        if (sources.changes?.matches(record, year) != true) return null
        return ScheduleUpdateNotice.digest(record.selectionIdentity + "/" + record.digest)
    }

    private fun upcomingDays(update: ScheduleUpdateNotice, sources: TimetableSources, content: TimetableContent): Set<LocalDate> {
        val dates = if (update.kind == ScheduleUpdateNotice.Kind.changes) {
            if (!content.includesChanges) return emptySet()
            sources.changes?.records.orEmpty().filter {
                it.displayClassName in content.classes && it.detailPeriods != null &&
                    TimetableSchedule.shouldDisplay(it, content.international, content.matchedByRule)
            }.map { it.changeDate }
        } else {
            sources.specials.records[specialKind(update)]?.analysis?.lessons.orEmpty().filter {
                it.className in content.classes && TimetableSchedule.shouldDisplay(it, content.international, content.matchedByRule)
            }.map { it.date }
        }
        return dates.mapNotNull { SchoolDate(iso8601 = it) }.toSet()
    }

    private fun specialKind(update: ScheduleUpdateNotice) =
        if (update.kind == ScheduleUpdateNotice.Kind.exam) SpecialScheduleKind.exam else SpecialScheduleKind.examReturn

    companion object {
        /** The week stays while another screen or tab is shown. Open details are closed. */
        private fun saver(today: () -> LocalDate) = Saver<TimetableScreenState, List<String>>(
            save = { state -> listOf(state.anchor, state.shownWeek, state.focus).map { it?.iso8601.orEmpty() } + state.message.orEmpty() },
            restore = { saved ->
                TimetableScreenState(today()).apply {
                    val previous = SchoolDate(iso8601 = saved[0]) ?: return@apply
                    if (!TimetableSchedule.isSameAcademicHalf(previous, anchor)) return@apply
                    anchor = previous
                    SchoolDate(iso8601 = saved[1])?.let { shownWeek = it }
                    focus = SchoolDate(iso8601 = saved[2])
                    message = saved[3].ifEmpty { null }
                }
            },
        )

        @Composable
        fun remembered(today: () -> LocalDate): TimetableScreenState =
            rememberSaveable(saver = saver(today)) { TimetableScreenState(today()) }
    }
}
