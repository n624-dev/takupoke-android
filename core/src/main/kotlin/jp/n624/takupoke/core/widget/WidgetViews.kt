package jp.n624.takupoke.core.widget

import jp.n624.takupoke.core.personal.PersonalEventWidgetPriority
import jp.n624.takupoke.core.widget.WidgetSnapshot.TodayRow.Content
import java.time.Instant

/** The widgets, with their iOS kinds. */
enum class WidgetKind(
    /** Whether the widget changes at each lesson's start and end, not only at midnight. */
    val showsCurrentLesson: Boolean = false,
    /** Whether the widget also changes when a personal event ends (#264). */
    val showsPersonalEvents: Boolean = false,
) {
    nextLesson(showsCurrentLesson = true),
    todayTimetable(showsCurrentLesson = true, showsPersonalEvents = true),
    weekTimetable,
    timetableChanges,
    schoolEvents,
    countdown,
}

/**
 * The iOS size a widget's place corresponds to. Android widgets take any size; `strip` is a place one cell high, drawn
 * like the rectangle of the iOS Lock Screen.
 */
enum class WidgetFamily {
    strip, small, medium, large, extraLarge;

    companion object {
        fun of(width: Double, height: Double): WidgetFamily = when {
            height < 110 -> strip
            width < 250 -> small
            height < 250 -> medium
            width < 600 -> large
            else -> extraLarge
        }

        /** The space around the content. */
        fun padding(width: Double, height: Double): Double = if (of(width, height) == strip) 10.0 else 14.0
    }
}

/** The times after `after` at which any of the placed widgets changes. */
fun nextWidgetChange(snapshot: WidgetSnapshot?, after: Instant, kinds: Set<WidgetKind>): Instant? {
    if (kinds.isEmpty()) return null
    val dates = snapshot?.timelineDates(after, lessons = kinds.any { it.showsCurrentLesson }, events = kinds.any { it.showsPersonalEvents })
    return (dates.orEmpty() + WidgetSnapshot.reloadDate(after)).min()
}

/** Decides what one widget shows in its place. `width` and `height` are the content's, without the space around it. */
class WidgetViews(
    private val measure: WidgetTextMeasure,
    private val family: WidgetFamily,
    private val width: Double,
    private val height: Double,
) {
    fun view(kind: WidgetKind, snapshot: WidgetSnapshot?, at: Instant): WidgetNode = when (kind) {
        WidgetKind.nextLesson -> nextLesson(snapshot, at)
        WidgetKind.todayTimetable -> today(snapshot, at)
        WidgetKind.weekTimetable -> WeekWidgetView(measure, family, width, height).view(snapshot, at)
        WidgetKind.timetableChanges -> changes(snapshot, at)
        WidgetKind.schoolEvents -> events(snapshot, at)
        WidgetKind.countdown -> CountdownWidgetView(measure, family, width, height).view(snapshot, at)
    }

    private class Candidate(val node: WidgetNode, val mayCut: Boolean)

    /** The first one that fits; the last one when none does. */
    private fun fitting(candidates: Sequence<Candidate>): WidgetNode {
        var last: WidgetNode = WidgetSpace(0.0)
        for (candidate in candidates) {
            last = candidate.node
            val measured = measure.measure(candidate.node, width)
            if (measured.height <= height && (candidate.mayCut || !measured.cut)) return candidate.node
        }
        return last
    }

    /** Factors for larger text while everything still fits; never smaller than the user's text size. */
    private val enlargements: List<Double>
        get() = if (oneLine) emptyList()
        else enlargedScales.map { it / measure.fontScale }.filter { it > 1.0 }

    /** Places too low for two lines per lesson. */
    private val oneLine = family == WidgetFamily.medium || family == WidgetFamily.strip

    /** Sizes whose rows spread over the whole height. */
    private val spreads = family == WidgetFamily.large || family == WidgetFamily.extraLarge

    private fun heading(text: String, scale: Double = 1.0) = WidgetText(text, 12 * scale, WidgetTextWeight.semibold, WidgetTextColor.secondary)

    private fun more(count: Int, scale: Double = 1.0): WidgetText? =
        if (count > 0) WidgetText(NextLessonWidgetText.moreLessons(count), 11 * scale, color = WidgetTextColor.secondary) else null

    /** A heading and one sentence, enlarged as far as the height allows. */
    private fun message(name: String?, text: String): WidgetNode {
        fun sentence(scale: Double, lines: Int) = WidgetText(text, 15 * scale, color = WidgetTextColor.secondary, maxLines = lines)
        return fitting(sequence {
            for (scale in enlargements) {
                yield(Candidate(WidgetColumn(listOfNotNull(name?.let { heading(it, scale) }, sentence(scale, 9)), 6.0), false))
            }
            if (name != null) yield(Candidate(WidgetColumn(listOf(heading(name), sentence(1.0, 9)), 6.0), false))
            yield(Candidate(sentence(1.0, 9), false))
            for (lines in 3 downTo 1) yield(Candidate(sentence(0.8, lines), true))
        })
    }

    /**
     * A list under its headings: larger text only while every row fits, then as many rows as fit with the rest counted
     * below, at last without the headings.
     */
    private fun list(
        total: Int,
        spacing: Double,
        available: Int = total,
        wraps: Boolean = false,
        head: (LessonRows) -> List<WidgetNode>,
        /** What stays above the rows where the headings find no place. */
        kept: (LessonRows) -> List<WidgetNode> = { emptyList() },
        shown: (Int) -> List<Int> = { count -> (0 until minOf(count, total)).toList() },
        short: List<WidgetNode> = emptyList(),
        row: (Int, LessonRows) -> WidgetNode,
    ): WidgetNode {
        val most = minOf(maximumRows, available)
        fun rows(count: Int, style: LessonRows, headed: Boolean = true): WidgetNode {
            val content = shown(count).map { row(it, style) } + listOfNotNull(more(total - count, style.scale))
            val above = if (headed) head(style) else kept(style)
            return WidgetColumn(above + WidgetColumn(content, spacing), if (oneLine) 4.0 else 6.0)
        }
        fun style(scale: Double = 1.0) = LessonRows(measure, width, oneLine, scale, scale > 1.0)
        return fitting(sequence {
            for (scale in enlargements) yield(Candidate(rows(most, style(scale)), wraps))
            for (count in most downTo 1) yield(Candidate(rows(count, style()), true))
            for (node in short) yield(Candidate(WidgetColumn(head(style()) + node, 4.0), true))
            for (count in minOf(2, most) downTo 1) yield(Candidate(rows(count, style(), headed = false), true))
            for (node in short) yield(Candidate(node, true))
            val last = kept(style())
            more(total)?.let { yield(Candidate(WidgetColumn(last + it, 3.0), true)) }
            if (last.isNotEmpty()) yield(Candidate(WidgetColumn(last), true))
        })
    }

    /**
     * The list of the large sizes: the rows spread over the height with lines between them. Few rows stay together at
     * the top. `forms` are tried in their order at each text size; only the last one leaves rows out.
     */
    private fun spread(
        total: Int,
        available: Int = total,
        columns: Int = 1,
        width: Double = this.width,
        scales: List<Double> = enlargements,
        head: (LessonRows) -> List<WidgetNode>,
        /** What stays above the rows where the headings find no place. */
        kept: (LessonRows) -> List<WidgetNode> = { emptyList() },
        shown: (Int) -> List<Int> = { count -> (0 until count).toList() },
        short: List<WidgetNode> = emptyList(),
        /** Puts the list, which has the whole height, beside something else. */
        beside: (LessonRows, WidgetNode) -> WidgetNode = { _, list -> list },
        forms: List<(LessonRows) -> (Int) -> WidgetNode>,
    ): Sequence<Candidate> {
        val most = minOf(maximumRows, available)
        val column = (width - columnSpacing * (columns - 1)) / columns
        fun style(scale: Double = 1.0) = LessonRows(measure, column, false, scale, scale > 1.0)
        // The headings and the count of the others take the whole width.
        fun whole(style: LessonRows) = LessonRows(measure, width, false, style.scale, style.isEnlarged)
        fun list(count: Int, style: LessonRows, row: (Int) -> WidgetNode, headed: Boolean = true): WidgetNode {
            val above = if (headed) head(whole(style)) else kept(whole(style))
            val more = more(total - count, style.scale)
            fun high(node: WidgetNode) = measure.measure(node, width).height
            val left = height - above.sumOf { high(it) + 6 } - (more?.let { high(it) + 2 } ?: 0.0) - roundingSpace
            val rows = spreadRows(shown(count).map(row), columns, column, left, highestRow * style.scale * measure.fontScale)
            return beside(style, WidgetColumn(above + WidgetColumn(listOfNotNull(rows, more), 2.0), 6.0))
        }
        return sequence {
            for (scale in scales) for (form in forms) {
                val style = style(scale)
                yield(Candidate(list(most, style, form(style)), false))
            }
            val style = style()
            for (form in forms.dropLast(1)) yield(Candidate(list(most, style, form(style)), true))
            val row = forms.last()(style)
            // After the largest count, only full lines: one row fewer would not make the list lower.
            val counts = listOf(most) + ((most - 1) / columns * columns downTo 1 step columns)
            for (count in counts) yield(Candidate(list(count, style, row), true))
            for (node in short) yield(Candidate(WidgetColumn(head(whole(style)) + node, 4.0), true))
            for (count in minOf(2, most) downTo 1) yield(Candidate(list(count, style, row, headed = false), true))
            for (node in short) yield(Candidate(node, true))
            val last = kept(whole(style))
            more(total)?.let { yield(Candidate(WidgetColumn(last + it, 3.0), true)) }
            if (last.isNotEmpty()) yield(Candidate(WidgetColumn(last), true))
        }
    }

    /** Fills the columns from the top of the first one. The lines of both columns are at the same heights. */
    private fun spreadRows(rows: List<WidgetNode>, columns: Int, width: Double, left: Double, highest: Double): WidgetNode {
        val lines = (rows.size + columns - 1) / columns
        val parts = rows.chunked(lines)
        val least = List(lines) { line -> parts.mapNotNull { it.getOrNull(line) }.maxOf { measure.measure(it, width).height } + 2 }
        val heights = shared(least, left - WidgetLine.thickness * (lines - 1), highest)
        val nodes = parts.map { part ->
            WidgetColumn(part.flatMapIndexed { line, row ->
                listOfNotNull(if (line > 0) WidgetLine(width, WidgetLine.thickness) else null, WidgetPlace(row, width, heights[line]))
            })
        }
        if (nodes.size == 1) return nodes.single()
        // The middle of a row would move a shorter column down.
        val height = heights.sum() + WidgetLine.thickness * (lines - 1)
        val filled = parts.map { part -> heights.drop(part.size).sum() + WidgetLine.thickness * (lines - part.size) }
        return WidgetRow(nodes.mapIndexed { index, node ->
            WidgetPlace(if (filled[index] > 0) WidgetColumn(listOf(node, WidgetSpace(filled[index]))) else node, width, height)
        }, columnSpacing)
    }

    /** Equal heights, but none lower than its row needs. */
    private fun shared(least: List<Double>, height: Double, highest: Double): List<Double> {
        var higher = emptySet<Int>()
        while (true) {
            val rest = least.size - higher.size
            val share = if (rest == 0) 0.0 else (height - higher.sumOf { least[it] }) / rest
            val next = least.indices.filter { least[it] > share }.toSet()
            if (next.size == higher.size) return least.map { maxOf(it, minOf(share, highest)) }
            higher = next
        }
    }

    // Next lesson

    private fun nextLesson(snapshot: WidgetSnapshot?, at: Instant): WidgetNode {
        val today = snapshot?.upcoming(at) ?: WidgetSnapshot.Today.Stale
        val text = when (today) {
            is WidgetSnapshot.Today.Lessons -> return nextLesson(today)
            WidgetSnapshot.Today.Finished -> NextLessonWidgetText.finished
            is WidgetSnapshot.Today.NoLessons -> today.note ?: NextLessonWidgetText.noLessons
            is WidgetSnapshot.Today.Unavailable -> today.message
            WidgetSnapshot.Today.Stale -> NextLessonWidgetText.stale
        }
        return message(NextLessonWidgetText.name, text)
    }

    private fun nextLesson(today: WidgetSnapshot.Today.Lessons): WidgetNode {
        val title = if (today.inProgress) NextLessonWidgetText.inProgress else NextLessonWidgetText.upcoming
        val first = today.lessons.first()
        val later = today.lessons.drop(1)
        if (family == WidgetFamily.strip) return strip(first, title)
        if (family == WidgetFamily.small) return small(first, later, title, today.showsClass)
        if (spreads) return large(first, later, title, today.showsClass)
        if (later.isEmpty()) {
            return list(1, 5.0, head = { listOf(heading(title, it.scale)) }) { _, rows -> rows.compact(first, today.showsClass) }
        }
        return list(
            total = later.size, spacing = 3.0,
            head = {
                listOf(heading(title, it.scale), it.compact(first, today.showsClass), heading(NextLessonWidgetText.later, it.scale))
            },
            kept = { listOf(it.compact(first, today.showsClass)) },
        ) { index, rows -> rows.compact(later[index], today.showsClass) }
    }

    /** The first lesson large, above the later ones; in the extra-large size at their left. */
    private fun large(first: WidgetSnapshot.Lesson, later: List<WidgetSnapshot.Lesson>, title: String, showsClass: Boolean): WidgetNode {
        fun lead(style: LessonRows) = LargeRows(measure, style).first(first, showsClass)
        if (later.isEmpty()) {
            return fitting(sequence {
                for (scale in enlargements + 1.0) {
                    val style = LessonRows(measure, width, false, scale, scale > 1.0)
                    yield(Candidate(WidgetColumn(listOf(heading(title, scale), lead(style)), 6.0), scale == 1.0))
                }
                val style = LessonRows(measure, width, false)
                yield(Candidate(lead(style), true))
                yield(Candidate(style.lesson(first, showsClass, showsTeacher = true), true))
            })
        }
        fun row(style: LessonRows): (Int) -> WidgetNode {
            val large = LargeRows(measure, style)
            return { if (large.stacks) large.stacked(later[it], showsClass) else style.lesson(later[it], showsClass, showsTeacher = true) }
        }
        val below = spread(
            later.size, head = { listOf(heading(title, it.scale), lead(it), heading(NextLessonWidgetText.later, it.scale)) },
            kept = { listOf(lead(it)) }, forms = listOf(::row)) +
            Candidate(LessonRows(measure, width, false).lesson(first, showsClass, showsTeacher = true), true)
        if (family != WidgetFamily.extraLarge) return fitting(below)
        val left = width * 0.32
        val gap = 20.0
        val beside = spread(
            later.size, width = width - left - gap * 2 - WidgetLine.thickness,
            head = { listOf(heading(NextLessonWidgetText.later, it.scale)) },
            beside = { style, list ->
                // A long heading takes a second line rather than place from the list.
                val heading = heading(title, style.scale).copy(width = left, maxLines = if (style.isEnlarged) 1 else 2)
                val pane = LargeRows(measure, LessonRows(measure, left, false, style.scale, style.isEnlarged)).pane(first, showsClass)
                val rest = maxOf(0.0, height - roundingSpace - measure.measure(heading, left).height)
                WidgetRow(listOf(
                    WidgetColumn(listOf(heading, WidgetPlace(pane, left, rest))), WidgetLine(WidgetLine.thickness, height - roundingSpace),
                    WidgetPlace(list, width - left - gap * 2 - WidgetLine.thickness, height - roundingSpace, atTop = true)), gap)
            },
            forms = listOf(::row))
        // Where the first lesson has no place beside the others, it stands above them.
        val count = enlargements.size + minOf(maximumRows, later.size)
        return fitting(beside.take(count) + below)
    }

    /** One cell high: the subject with its periods, time and room, in as many lines as fit. */
    private fun strip(lesson: WidgetSnapshot.Lesson, title: String): WidgetNode {
        fun first(values: List<String>, size: Double, weight: WidgetTextWeight) =
            values.firstOrNull { measure.width(it, size, weight) <= width } ?: values.last()
        val subject = WidgetText(first(lesson.subjects, 17.0, WidgetTextWeight.semibold), 17.0, WidgetTextWeight.semibold, label = lesson.subject)
        val details = first(lesson.rooms.map { joined(lesson.timeText, it) }, 11.0, WidgetTextWeight.regular)
        val lines = listOf(
            WidgetText(joined(title, lesson.periodText), 11.0, WidgetTextWeight.semibold, WidgetTextColor.secondary), subject,
            WidgetText(details, 11.0, color = WidgetTextColor.secondary, label = joined(lesson.timeText, lesson.room)))
        val rows = LessonRows(measure, width, small = true)
        return fitting(sequenceOf(
            Candidate(WidgetColumn(lines), true),
            Candidate(WidgetColumn(listOf(WidgetText(joined(lesson.periodText, lesson.timeText), 11.0, color = WidgetTextColor.secondary), subject)), true),
            Candidate(rows.compact(lesson, showsClass = false), true),
            Candidate(subject, true)))
    }

    /** The first lesson takes the height it needs and is enlarged as if it were alone; the later ones share the rest. */
    private fun small(first: WidgetSnapshot.Lesson, later: List<WidgetSnapshot.Lesson>, title: String, showsClass: Boolean): WidgetNode {
        fun block(scale: Double, optional: Int): WidgetNode {
            val rows = LessonRows(measure, width, small = true, scale = scale, isEnlarged = scale > 1.0)
            val extra = listOfNotNull(
                if (first.changed) WidgetText(NextLessonWidgetText.changed, 11 * scale, WidgetTextWeight.semibold, WidgetTextColor.changed) else null,
                if (first.room.isEmpty()) null else WidgetText(first.room, 12 * scale, color = WidgetTextColor.secondary),
                if (showsClass) WidgetText(first.className, 11 * scale, color = WidgetTextColor.secondary) else null)
            val subject = measure.shrunk(WidgetText(first.subject, 17 * scale, WidgetTextWeight.semibold, maxLines = 2), width, 0.7)
            return WidgetColumn(listOf(heading(title, scale), rows.periodAndTime(first), subject) + extra.take(optional), 4.0)
        }
        val shown = fitting(sequence {
            for (scale in enlargements) yield(Candidate(block(scale, 3), false))
            for (optional in 3 downTo 0) yield(Candidate(block(1.0, optional), true))
            yield(Candidate(strip(first, title), true))
        })
        if (later.isEmpty()) return shown
        val left = height - measure.measure(shown, width).height
        val rows = LessonRows(measure, width, small = true)
        val below = (minOf(maximumRows, later.size) downTo 1).asSequence().map { rows.later(later, it) } +
            sequenceOf(WidgetColumn(listOfNotNull(WidgetSpace(4.0), more(later.size))))
        val rest = below.firstOrNull { measure.measure(it, width).height <= left } ?: return shown
        return WidgetColumn(listOf(shown, rest))
    }

    // Today

    private fun today(snapshot: WidgetSnapshot?, at: Instant): WidgetNode {
        // The larger sizes give the heading's place to the rows.
        val name = NextLessonWidgetText.todayName.takeIf { family == WidgetFamily.strip || family == WidgetFamily.small }
        val day = snapshot?.today(at) ?: return message(name, NextLessonWidgetText.stale)
        val rows = WidgetSnapshot.todayRows(day, at)
        fun head(style: LessonRows) = listOfNotNull(
            name?.let { heading(it, style.scale) },
            day.note?.let { WidgetText(it, 12 * style.scale, WidgetTextWeight.semibold) },
            day.lessonIssue?.takeIf { day.note == null && rows.isNotEmpty() }?.let { heading(it, style.scale) },
            if (spreads) style.allDayNames(day.allDayEvents) else style.allDay(day.allDayEvents))
        if (rows.isEmpty()) {
            val empty = day.lessonIssue ?: NextLessonWidgetText.noLessons
            if (day.note == null && day.allDayEvents.isEmpty()) return message(name, empty)
            val none = if (day.note == null) WidgetText(empty, 15.0, color = WidgetTextColor.secondary, maxLines = 3) else null
            val content = head(LessonRows(measure, width, small = false)) + listOfNotNull(none)
            val line = content.last().let { if (it is WidgetText) it.copy(maxLines = 1) else it }
            return fitting(content.indices.asSequence().map { Candidate(WidgetColumn(content.drop(it), 6.0), true) } + Candidate(line, true))
        }
        val showsClass = snapshot.showsClass(day)
        val priority = snapshot.personalPriority ?: PersonalEventWidgetPriority.earliest
        val kept = WidgetSnapshot.shownRows(rows, 1, priority).first()
        val short = LessonRows(measure, width, small = true).let { style ->
            listOf(true, false).map { style.short(rows[kept], rows.size - 1, showsTime = it) }
        }
        if (spreads) {
            val lessons = rows.mapNotNull { (it.content as? Content.Lesson)?.lesson }
            fun stacked(style: LessonRows): (Int) -> WidgetNode {
                val large = LargeRows(measure, style)
                return { index ->
                    when (val content = rows[index].content) {
                        is Content.Personal -> large.stacked(content.event, rows[index].ended)
                        is Content.Lesson -> large.stacked(content.lesson, showsClass, rows[index].ended)
                    }
                }
            }
            fun plain(style: LessonRows, columns: LargeRows.Columns?): (Int) -> WidgetNode = { index ->
                when (val content = rows[index].content) {
                    is Content.Personal -> style.personal(content.event, rows[index].ended)
                    is Content.Lesson ->
                        if (columns != null) LargeRows(measure, style).wide(content.lesson, columns, rows[index].ended)
                        else style.lesson(content.lesson, showsClass, rows[index].ended, showsTeacher = true)
                }
            }
            val shown = { count: Int -> WidgetSnapshot.shownRows(rows, count, priority) }
            return fitting(
                // Two lines in a row while every row fits, else one line with columns.
                if (family == WidgetFamily.extraLarge) spread(
                    rows.size, scales = listOf(largestScale / measure.fontScale).filter { it > 1.0 } + enlargements,
                    head = ::head, shown = shown, short = short,
                    forms = listOf(::stacked, { style -> plain(style, LargeRows(measure, style).columns(lessons, showsClass)) }))
                else spread(rows.size, head = ::head, shown = shown, short = short, forms = listOf({ style ->
                    if (LargeRows(measure, style).stacks) stacked(style) else plain(style, null)
                })))
        }
        return list(
            total = rows.size, spacing = 5.0, head = ::head,
            shown = { WidgetSnapshot.shownRows(rows, it, priority) }, short = short,
        ) { index, style ->
            val row = rows[index]
            when (val content = row.content) {
                is Content.Personal -> style.personal(content.event, row.ended)
                is Content.Lesson ->
                    if (oneLine) style.compact(content.lesson, showsClass, row.ended)
                    else style.lesson(content.lesson, showsClass, row.ended, showsTeacher = true)
            }
        }
    }

    // Changes and school events

    private val listColumns = if (family == WidgetFamily.extraLarge) 2 else 1

    private fun changes(snapshot: WidgetSnapshot?, at: Instant): WidgetNode {
        val name = NextLessonWidgetText.changesName
        val changes = snapshot?.upcomingChanges(at) ?: return message(name, NextLessonWidgetText.stale)
        val day = snapshot.entry(at)
        if (changes.isEmpty()) return message(name, day?.changesIssue ?: NextLessonWidgetText.noChanges)
        val lines = if (oneLine) 1 else 2
        fun head(style: LessonRows) = listOfNotNull(heading(name, style.scale), day?.changesIssue?.let { heading(it, style.scale) })
        fun row(index: Int, style: LessonRows): WidgetNode {
            val change = changes[index]
            return WidgetColumn(listOf(
                WidgetText(joined(change.dateText, change.period, change.classes), 11 * style.scale, color = WidgetTextColor.secondary, maxLines = lines),
                WidgetText(change.summary, 15 * style.scale, maxLines = lines)))
        }
        val total = day?.changeCount ?: changes.size
        if (spreads) return fitting(spread(total, changes.size, listColumns, head = ::head, forms = listOf({ style -> { row(it, style) } })))
        return list(total, 5.0, available = changes.size, wraps = true, head = ::head, row = ::row)
    }

    private fun events(snapshot: WidgetSnapshot?, at: Instant): WidgetNode {
        val name = NextLessonWidgetText.eventsName
        val events = snapshot?.upcomingEvents(at) ?: return message(name, NextLessonWidgetText.stale)
        val day = snapshot.entry(at)
        if (events.isEmpty()) return message(name, day?.eventsIssue ?: NextLessonWidgetText.noEvents)
        val beside = width >= 220 && oneLine
        val total = day?.eventCount ?: events.size
        fun head(style: LessonRows) = listOfNotNull(heading(name, style.scale), day?.eventsIssue?.let { heading(it, style.scale) })
        if (spreads) {
            return fitting(spread(total, events.size, listColumns, head = ::head, forms = listOf({ style ->
                { LargeRows(measure, style).event(events[it]) }
            })))
        }
        return list(total, 5.0, available = events.size, head = ::head) { index, style ->
            val event = events[index]
            val date = WidgetText(event.dateText, 11 * style.scale, color = WidgetTextColor.secondary)
            if (beside) WidgetRow(listOf(WidgetText(event.title, 15.0), date), 8.0, fill = 0)
            else WidgetColumn(listOf(date, WidgetText(event.title, 15 * style.scale, maxLines = if (family == WidgetFamily.small) 2 else 1)))
        }
    }

    private companion object {
        /** iOS text sizes accessibility1, xxxLarge and xLarge beside the standard one. */
        val enlargedScales = listOf(25.0 / 15, 21.0 / 15, 17.0 / 15)
        /** iOS text size accessibility2, for a day of few rows in the extra-large size. */
        const val largestScale = 30.0 / 15
        const val maximumRows = 14
        const val columnSpacing = 28.0

        /** The highest row at the standard text size. */
        const val highestRow = 84.0

        /** Each height is rounded to a pixel when it is drawn. */
        const val roundingSpace = 2.0
    }
}

internal val WidgetSnapshot.Lesson.timeText: String get() = time ?: NextLessonWidgetText.unconfirmedTime
internal val WidgetSnapshot.Lesson.periodText: String get() = NextLessonWidgetText.period(startPeriod, endPeriod)

internal fun joined(vararg parts: String): String = parts.filter { it.isNotEmpty() }.joinToString("  ")

/** The text in the largest size, down to `least` of its own, at which it is not cut. */
internal fun WidgetTextMeasure.shrunk(text: WidgetText, width: Double, least: Double): WidgetText {
    var factor = 1.0
    while (factor > least) {
        val tried = text.copy(size = text.size * factor)
        if (!measure(tried, width).cut) return tried
        factor -= 0.05
    }
    return text.copy(size = text.size * least)
}
