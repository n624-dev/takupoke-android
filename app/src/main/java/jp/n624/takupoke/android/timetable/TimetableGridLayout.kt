package jp.n624.takupoke.android.timetable

import androidx.compose.ui.text.font.FontWeight
import java.time.LocalDate
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.changes.changeKind
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.personal.PersonalEventDay
import jp.n624.takupoke.core.personal.PersonalEventGrid
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.timetable.TimetableDaySchedule
import jp.n624.takupoke.core.timetable.TimetablePeriods
import jp.n624.takupoke.core.timetable.TimetableSchedule
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock

/** One line of texts on a card, as it is drawn and measured. */
data class CardLine(
    val text: String,
    val font: GridFont,
    /** Null when the text takes as many lines as it needs. */
    val maxLines: Int? = null,
    val role: Role = Role.names,
) {
    enum class Role { names, badge, stackedBadge, previous, time }
}

class DayGridColumn(
    val day: LocalDate,
    val layout: TimetableSchedule.DayLayout,
    val width: Float,
    val fullDayEventTitle: String?,
    val hasWarning: Boolean,
    val unconfirmedPeriods: Set<Int>,
    /** The day's personal events; empty while the link is off. */
    val personalItems: List<PersonalEventDay.Item>,
    /** What TalkBack says of the shown events over each card; empty without any. */
    val personalOverlaps: List<String>,
)

/** Where the rows of a week are, in dp. Personal events can open space between them. */
class GridRows(
    val heights: List<Float>,
    val origins: List<Float>,
    val total: Float,
    /** The boxes over each day's lessons, in the order of the columns; empty without any. */
    val boxes: List<List<PersonalEventGrid.Box>>,
) {
    /** From the first row's top to the last one's bottom, without the time around them. */
    val lessonsTop: Float get() = origins.firstOrNull() ?: 0f
    val lessonsBottom: Float get() = if (origins.isEmpty()) total else origins.last() + heights[origins.lastIndex]

    fun bottom(period: Int): Float = origins[period - 1] + heights[period - 1]
}

/** Everything a week page draws, computed once for its data, width and text size. */
class WeekGrid(
    val week: LocalDate,
    val days: List<LocalDate>,
    val columns: List<DayGridColumn>,
    val rows: GridRows,
    /** Only event cards: the period labels are hidden and the week is as low as its cards. */
    val eventsOnly: Boolean,
    val periodColumnWidth: Float,
    val rowHeight: Float,
)

/** Builds the week pages for one width and text size. */
class WeekGridBuilder(
    val content: TimetableContent,
    val texts: TimetableTextMeasurements,
    viewportWidth: Float,
    private val personal: TimetablePersonalEvents = TimetablePersonalEvents(),
) {
    val scale = texts.scale
    private val schedule = content.schedule
    private val rowHeight = 72 * scale
    private val standardPeriodWidth = periodColumnWidth(standard = true)
    private val periodWidth = if (scale > 1) maxOf(standardPeriodWidth, periodColumnWidth(standard = false)) else standardPeriodWidth

    /** Five days fill the screen at the standard text size, with a gap after each column. */
    private val dayWidth = maxOf(1f, (viewportWidth - standardPeriodWidth - 6 * SPACING) / 5) * scale

    val english = JapaneseDateDisplay.isEnglish(JapaneseDateDisplay.locale)
    val nameFont = texts.font(11f, FontWeight.SemiBold)
    val detailFont = texts.font(9f)
    val periodNumberFont = texts.font(15f, FontWeight.SemiBold)
    val eventFont = texts.font(14f, FontWeight.Bold)

    fun build(week: LocalDate): WeekGrid {
        val days = content.displayedDays(week)
        val columns = days.map(::column)
        val eventsOnly = columns.isNotEmpty() && columns.all { it.fullDayEventTitle != null }
        return WeekGrid(week, days, columns, rows(columns, days, eventsOnly), eventsOnly, periodWidth, rowHeight)
    }

    fun laneWidth(lanes: Double): Float = lanes.toFloat() * (dayWidth + SPACING) - SPACING

    fun laneOffset(lane: Double): Float = lane.toFloat() * (dayWidth + SPACING)

    /** Includes the times of every source, so that the day columns keep their place from week to week. */
    private fun periodColumnWidth(standard: Boolean): Float {
        val factor = if (standard) 1f else scale
        val number = GridFont(15 * factor, FontWeight.SemiBold)
        val clock = GridFont(9 * factor)
        val custom = schedule.customTimes?.days.orEmpty().flatMap { day -> day.periods.map { "${it.start}〜${it.end}" } }
        val special = schedule.specials.flatMap { source -> source.periodTimes.values + source.lessons.mapNotNull { it.timeRange } }
        val times = (TimetableSchedule.normalPeriodTimes + custom + special)
            .flatMap { TimetableDisplayText.periodTime(it).split("\n") }.toSet()
        val widths = times.map { texts.width(it, clock) } +
            TimetablePeriods.all.map { texts.width(it.toString(), number) } +
            texts.width(tr("時限"), GridFont(12 * factor, FontWeight.Bold))
        return kotlin.math.ceil(widths.max()) + 2
    }

    private fun column(day: LocalDate): DayGridColumn {
        val layout = content.dayLayout(day)
        val issues = schedule.dayIssues(day, content.classes).map { it.issue }
        val pending = schedule.pendingChangePeriods(day, content.classes)
        val title = if (pending.isNotEmpty() || issues.any { it.document != null }) null
        else TimetableSchedule.fullDayEventTitle(schedule.sourceIndex.plan(day), layout.placements.isNotEmpty())
        val items = personal.items(day)
        val overlaps = if (!personal.showsInTimetable || items.none { it.minutes != null }) emptyList()
        else layout.placements.map { placement ->
            val lesson = placement.card.blocks.zip(placement.card.classNames).flatMap { (block, className) ->
                schedule.activityMinuteRanges(block, day, className)
            }
            PersonalEventDay.overlapValue(items, lesson)
        }
        return DayGridColumn(
            day = day,
            layout = layout,
            width = laneWidth(layout.laneCount.toDouble()),
            fullDayEventTitle = title,
            hasWarning = issues.isNotEmpty() || pending.isNotEmpty(),
            unconfirmedPeriods = if (issues.isEmpty()) pending else TimetablePeriods.all.toSet(),
            personalItems = items,
            personalOverlaps = overlaps,
        )
    }

    private fun rows(columns: List<DayGridColumn>, days: List<LocalDate>, eventsOnly: Boolean): GridRows {
        val heights = rowHeights(columns, days)
        val origins = heights.runningFold(0f) { offset, height -> offset + height + SPACING }
        fun plain(boxes: List<List<PersonalEventGrid.Box>> = emptyList()) =
            GridRows(heights, origins.dropLast(1), origins.last() - SPACING, boxes)

        val shows = personal.showsInTimetable
        val hasTimed = columns.any { column -> column.personalItems.any { it.minutes != null } }
        if (!hasTimed || (!shows && eventsOnly)) return plain()

        val rows = if (eventsOnly) emptyList() else heights
        val eventDays = columns.map { column ->
            PersonalEventGrid.Day(
                items = column.personalItems,
                // Boxes follow the day's own clock where it differs from the week's.
                periods = rows.indices.map { row ->
                    TimetableDaySchedule.minuteRange(
                        content.commonPeriodTime(row + 1, listOf(column.day))
                            ?: schedule.customTimes?.time(column.day, row + 1)
                            ?: content.commonPeriodTime(row + 1, days)
                            ?: TimetableSchedule.normalPeriodTime(row + 1),
                    )
                },
                lessons = column.layout.placements.map {
                    PersonalEventGrid.Lesson(
                        rows = (it.card.block.startPeriod - 1)..(it.card.block.endPeriod - 1),
                        minutes = TimetableDaySchedule.minuteRange(content.cardTime(it.card, column.day)),
                    )
                },
            )
        }
        val rowHeights = rows.map { it.toDouble() }
        val spacing = SPACING.toDouble()
        if (!shows) {
            return plain(PersonalEventGrid.outlines(eventDays, rowHeights, spacing, scale.toDouble(), personal.exactStyle))
        }
        val grid = PersonalEventGrid(eventDays, rowHeights, spacing, scale.toDouble(), personal.exactStyle)
        // The week's holiday cards need room for their titles.
        val least = if (eventsOnly) columns.maxOf(::eventCardHeight).coerceAtLeast(rowHeight) else 0f
        return GridRows(rows, grid.rowOrigins.map { it.toFloat() }, maxOf(least, grid.height.toFloat()), grid.days)
    }

    /** At least 8 rows; more when a day of the shown week has later periods. */
    private fun rowHeights(columns: List<DayGridColumn>, days: List<LocalDate>): List<Float> {
        val count = columns.maxOfOrNull { it.layout.periodCount } ?: TimetablePeriods.minimum
        val heights = MutableList(count) { index ->
            val clock = content.commonPeriodTime(index + 1, days)?.let(TimetableDisplayText::periodTime)
            val clockHeight = clock?.let { texts.height(it, detailFont, periodWidth) + 2 } ?: 0f
            maxOf(rowHeight, periodNumberFont.lineHeight + clockHeight + 6)
        }
        fun grow(range: IntRange, required: Float) {
            val available = range.sumOf { heights[it].toDouble() }.toFloat() + (range.last - range.first) * SPACING
            if (required > available) heights[range.last] += required - available
        }
        columns.flatMap { column -> column.layout.placements.map { column.day to it } }
            .sortedBy { (_, placement) -> placement.card.block.span }
            .forEach { (day, placement) ->
                val block = placement.card.block
                grow((block.startPeriod - 1)..(block.endPeriod - 1), cardHeight(placement.card, day, days, laneWidth(placement.laneSpan)))
            }
        columns.filter { it.fullDayEventTitle != null }.forEach { grow(heights.indices, eventCardHeight(it)) }
        return heights
    }

    private fun eventCardHeight(column: DayGridColumn): Float =
        texts.height(TimetableDisplayText.kana(column.fullDayEventTitle.orEmpty()), eventFont, column.width - 6) + 6

    private fun cardHeight(card: TimetableSchedule.DayCard, day: LocalDate, days: List<LocalDate>, width: Float): Float {
        val lines = cardLines(card, day, days, width)
        val text = lines.sumOf { line ->
            val measured = texts.height(line.text, line.font, width - 10)
            val icon = if (line.role == CardLine.Role.stackedBadge) texts.font(8f).lineHeight + 1 else 0f
            (minOf(measured, line.maxLines?.let { line.font.lineHeight * it } ?: measured) + icon).toDouble()
        }.toFloat()
        return text + maxOf(0, lines.size - 1) + 10
    }

    /** The texts of a card from top to bottom. The same lines are measured and drawn. */
    fun cardLines(card: TimetableSchedule.DayCard, day: LocalDate, days: List<LocalDate>, width: Float): List<CardLine> {
        val block = card.block
        val cancelled = (block.content as? GridBlock.Content.Change)?.change?.isCancellation == true
        // The time is on the card only when the period column does not already say it.
        val showsTime = cancelled || block.startPeriod != block.endPeriod || content.commonPeriodTime(block.startPeriod, days) == null
        val time = if (showsTime) content.cardTime(card, day)?.let { timeLine(it, width) } else null
        return when (val shown = block.content) {
            is GridBlock.Content.Normal -> {
                val names = shown.lesson.names
                listOfNotNull(
                    subjectLine(TimetableDisplayText.continuous(names.cellSubject), width),
                    time,
                    detailLine(TimetableDisplayText.continuous(names.cellTeacher), width),
                    roomLine(names.cellRoom, width),
                )
            }
            is GridBlock.Content.Special -> {
                val lesson = shown.item.lesson
                listOfNotNull(
                    subjectLine(TimetableDisplayText.kana(lesson.subject), width),
                    time,
                    detailLine(TimetableDisplayText.kana(lesson.teacher), width),
                    roomLine(lesson.room, width),
                )
            }
            is GridBlock.Content.Change -> changeLines(shown.change, cancelled, time, width)
        }
    }

    private fun changeLines(change: ScheduleChange, cancelled: Boolean, time: CardLine?, width: Float): List<CardLine> {
        val names = content.changeNames(change).after
        // A 「-」 row has no kind name; the card's color still marks it.
        val kind = TimetableDisplayText.changeKind(change).takeIf { it.isNotEmpty() }?.let {
            val stacked = english && !texts.fits(it, nameFont, width - 7 - 12 * scale, 1)
            CardLine(it, nameFont, role = if (stacked) CardLine.Role.stackedBadge else CardLine.Role.badge)
        }
        return listOfNotNull(
            kind,
            if (change.retainedFrom != null) CardLine(tr("前回結果"), detailFont, role = CardLine.Role.previous) else null,
            if (cancelled) null else CardLine(changeSubject(change, names, width), nameFont),
            time,
            detailLine(TimetableDisplayText.kana(names.cellTeacher), width),
            roomLine(names.cellRoom, width),
        )
    }

    private fun fit(text: String, font: GridFont, width: Float, lines: Int, alternatives: List<String> = emptyList()): String =
        texts.fit(TimetableDisplayText.cardLine(text), alternatives.map(TimetableDisplayText::cardLine), font, width - 10, lines)

    private fun subjectLine(text: String, width: Float) =
        CardLine(fit(TimetableDisplayText.cellSubject(text), nameFont, width, 2), nameFont, 2)

    private fun detailLine(text: String, width: Float) =
        if (text.isEmpty()) null else CardLine(fit(text, detailFont, width, 1), detailFont, 1)

    private fun roomLine(source: String, width: Float): CardLine? {
        if (source.isEmpty()) return null
        val spellings = TimetableDisplayText.roomSpellings(source)
        return CardLine(fit(spellings.first(), detailFont, width, 1, spellings.drop(1)), detailFont, 1)
    }

    /** One line, made a little smaller where it does not fit. */
    private fun timeLine(time: String, width: Float): CardLine {
        val text = TimetableDisplayText.clockRange(time)
        val font = texts.font(8.5f)
        val factor = minOf(1f, maxOf(1f, width - 10) / maxOf(1f, texts.width(text, font)))
        return CardLine(text, font.copy(size = font.size * factor), 1, CardLine.Role.time)
    }

    private fun changeSubject(change: ScheduleChange, names: TimetableLessonNames, width: Float): String {
        val source = TimetableDisplayText.cellSubject(TimetableDisplayText.continuous(names.cellSubject))
        if (source.isEmpty()) return fit(tr("変更を確認"), nameFont, width, 2)
        val lessons = schedule.timetable?.lessons
        val short = if (lessons == null) null else content.rules?.shortSubject(change, lessons)
        return TimetableDisplayText.changeCardSubject(
            source,
            short?.let { TimetableDisplayText.cellSubject(TimetableDisplayText.kana(it)) },
        ) { texts.fits(it, nameFont, width - 10, 1) }
    }

    companion object {
        const val SPACING = 2f
    }
}
