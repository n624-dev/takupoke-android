package jp.n624.takupoke.core.widget

import jp.n624.takupoke.core.widget.WidgetSnapshot.TodayRow.Content

/** The rows of the lists, each laid out once by measuring its text. */
internal class LessonRows(
    private val measure: WidgetTextMeasure,
    val width: Double,
    /** The medium size, with one line per lesson, sets the periods and times as small as a room. */
    private val small: Boolean,
    val scale: Double = 1.0,
    /** Larger text is tried: full names only, and nothing may be cut. */
    val isEnlarged: Boolean = false,
) {
    private val leadingSize = (if (small) 11 else 12) * scale
    private val subjectSize = 15 * scale
    private val detailSize = 11 * scale
    private val isAccessibilitySize = measure.fontScale * scale >= 1.5

    /** The least room for a name beside other text. */
    private val leastName = cutWidth * measure.fontScale

    private fun detail(text: String) = measure.width(text, detailSize, WidgetTextWeight.regular)
    fun subjectWidth(text: String, size: Double = subjectSize) = measure.width(text, size, WidgetTextWeight.medium)

    fun leadingWidth(text: String, widest: String) = maxOf(
        measure.width(text, leadingSize, WidgetTextWeight.regular), measure.width(widest, leadingSize, WidgetTextWeight.regular))

    /** The small gray text before a subject, as wide as its widest usual text, so the subjects line up. */
    private fun leading(text: String, widest: String, ended: Boolean) =
        WidgetText(text, leadingSize, color = WidgetTextColor.secondary, ended = ended, width = leadingWidth(text, widest))

    fun period(lesson: WidgetSnapshot.Lesson, ended: Boolean = false) = leading(lesson.periodText, widestPeriod, ended)
    fun time(text: String, ended: Boolean = false) = leading(text, widestTime, ended)

    private fun symbolWidth(lesson: WidgetSnapshot.Lesson) =
        if (lesson.changed) spacing + detailSize * measure.fontScale * WidgetChangedSymbolScale else 0.0

    private fun symbol(lesson: WidgetSnapshot.Lesson, ended: Boolean = false) =
        if (lesson.changed) WidgetChangedSymbol(detailSize, ended) else null

    private fun subjectLabel(lesson: WidgetSnapshot.Lesson) =
        if (lesson.changed) joined(lesson.subject, NextLessonWidgetText.changed) else lesson.subject

    /** Takes a fixed width only where the text would be cut. */
    fun limited(text: WidgetText, available: Double): WidgetText =
        if (measure.width(text.text, text.size, text.weight) <= available) text else text.copy(width = maxOf(1.0, available))

    fun name(text: String, label: String?, ended: Boolean) = WidgetText(text, subjectSize, WidgetTextWeight.medium, ended = ended, label = label)

    fun badge(ended: Boolean) =
        WidgetText(NextLessonWidgetText.changed, detailSize, WidgetTextWeight.semibold, WidgetTextColor.changed, ended = ended)

    val badgeSpace: Double get() = badge(false).let { spacing + measure.width(it.text, it.size, it.weight) }

    /** The text, or its beginning with 「…」 where it is wider than its place. */
    fun shortened(text: String, size: Double, available: Double): String {
        fun fits(text: String) = measure.width(text, size, WidgetTextWeight.regular) <= available
        if (fits(text)) return text
        return text.take((text.length downTo 1).firstOrNull { fits(text.take(it) + "…") } ?: 1) + "…"
    }

    /** One lesson as a row of the today's and next-lesson lists. */
    fun lesson(lesson: WidgetSnapshot.Lesson, showsClass: Boolean, ended: Boolean = false, showsTeacher: Boolean = false): WidgetNode {
        val beforeName = leadingWidth(lesson.periodText, widestPeriod) + spacing
        // Where large text leaves hardly a character beside the periods, they move below too.
        val narrow = width - beforeName < leastName
        val below = if (narrow) width else width - beforeName
        val beside = below - leadingWidth(lesson.timeText, widestTime) - spacing
        val badge = badge(ended)
        val badgeBeside = lesson.changed && below - badgeSpace >= leastName
        val badgeWidth = if (badgeBeside) badgeSpace else 0.0
        fun subject(available: Double) = lesson.subjects.firstOrNull { subjectWidth(it) + badgeWidth <= available }
        // The time moves below only when even the shortest subject would be cut.
        val short = if (isEnlarged) lesson.subject else subject(beside)
        val timeBeside = short != null && !narrow
        val free = if (timeBeside) beside else below
        val className = if (showsClass) lesson.className else ""
        fun details(room: String, teacher: String = "") = joined(
            if (narrow) lesson.periodText else "", if (timeBeside) "" else lesson.timeText, room, teacher, className,
        )
        val room = if (isEnlarged) lesson.room else lesson.rooms.firstOrNull { detail(details(it)) <= free } ?: lesson.rooms.last()
        // The teacher comes last: it never adds a line, shortens another name or keeps the text from being enlarged.
        val teacher = if (showsTeacher) lesson.cell?.teacher.orEmpty() else ""
        val plain = details(room)
        val teacherBeside = teacher.isNotEmpty() && plain.isNotEmpty() && detail(details(room, teacher)) + slack <= free
        val indent = width - free
        val name = WidgetText(short ?: subject(below) ?: lesson.subjects.last(), subjectSize, WidgetTextWeight.medium, ended = ended, label = lesson.subject)
        val first = WidgetRow(listOfNotNull(
            if (narrow) null else period(lesson, ended), if (timeBeside) time(lesson.timeText, ended) else null,
            limited(name, free - badgeWidth), if (badgeBeside) badge else null), spacing)
        val second = if (plain.isEmpty()) null else WidgetText(
            if (teacherBeside) details(room, teacher) else plain, detailSize, color = WidgetTextColor.secondary,
            maxLines = if (isAccessibilitySize && !small) 2 else 1, ended = ended, indent = indent,
            label = details(lesson.room, if (teacherBeside) teacher else ""))
        val badgeBelow = if (lesson.changed && !badgeBeside) badge.copy(indent = indent) else null
        return WidgetColumn(listOfNotNull(first, badgeBelow, second))
    }

    /** One lesson in one line, for the medium size: the periods, time and subject, with the room at the end. */
    fun compact(lesson: WidgetSnapshot.Lesson, showsClass: Boolean, ended: Boolean = false): WidgetNode {
        val free = width - leadingWidth(lesson.periodText, widestPeriod) - leadingWidth(lesson.timeText, widestTime) - spacing * 2 - symbolWidth(lesson)
        val classWidth = if (showsClass) spacing + detail(lesson.className) else 0.0
        fun roomWidth(room: String) = if (room.isEmpty()) 0.0 else spacing + detail(room)
        val shown = lesson.spellings { subject, room -> subjectWidth(subject) + classWidth + roomWidth(room) <= free }
            // Otherwise the shortest ones, when only the class and room are cut.
            ?: WidgetSnapshot.Spelling(lesson.subjects.last(), lesson.rooms.last()).takeIf {
                (showsClass || it.room.isNotEmpty()) && subjectWidth(it.subject) + spacing + cutWidth <= free
            }
            // Large text takes a second line instead of losing the subject.
            ?: return this.lesson(lesson, showsClass, ended)
        val end = free - subjectWidth(shown.subject)
        fun gray(text: String, label: String? = null) = WidgetText(text, detailSize, color = WidgetTextColor.secondary, ended = ended, label = label)
        // The class is cut before the room.
        val names = when {
            showsClass && shown.room.isNotEmpty() -> {
                val left = end - roomWidth(shown.room) - spacing
                listOfNotNull(if (left >= cutWidth) limited(gray(lesson.className), left) else null, gray(shown.room, lesson.room))
            }
            showsClass -> listOf(gray(lesson.className))
            shown.room.isNotEmpty() -> listOf(gray(shown.room, lesson.room))
            else -> emptyList()
        }
        val children = listOfNotNull(
            period(lesson, ended), time(lesson.timeText, ended),
            WidgetText(shown.subject, subjectSize, WidgetTextWeight.medium, ended = ended, label = subjectLabel(lesson)), symbol(lesson, ended)) + names
        // With a class and a room, the class fills the space, so both stand at the end.
        return WidgetRow(children, spacing, fill = if (names.isEmpty()) null else children.size - names.size, fillAtEnd = true)
    }

    /** The periods and time of the first lesson in the small size. English leaves out the word where the time would be cut. */
    fun periodAndTime(lesson: WidgetSnapshot.Lesson): WidgetNode {
        val full = joined(lesson.periodText, lesson.timeText)
        val numbers = joined(NextLessonWidgetText.periodNumbers(lesson.startPeriod, lesson.endPeriod), lesson.timeText)
        val text = measure.shrunk(WidgetText(full, subjectSize), width, smallestScale)
        if (numbers == full || isEnlarged || !measure.measure(text, width).cut) return text
        return measure.shrunk(WidgetText(numbers, subjectSize * shortScale, label = full), width, smallestScale / shortScale)
    }

    /** The lessons after the first one, in the small size: the periods and the subject; the rest has no room. */
    fun later(lessons: List<WidgetSnapshot.Lesson>, count: Int): WidgetNode {
        val heading = WidgetText(NextLessonWidgetText.later, 12.0, WidgetTextWeight.semibold, WidgetTextColor.secondary)
        // The count stands beside the heading, because a line of its own would cost a lesson.
        val others = if (count < lessons.size) moreText(lessons.size - count) else null
        val rows = lessons.take(count).map { lesson ->
            val whole = width - symbolWidth(lesson)
            val besidePeriod = whole - leadingWidth(lesson.periodText, widestPeriod) - spacing
            // The largest text sizes leave out the periods, as in `short`.
            val showsPeriod = besidePeriod >= leastName
            val free = if (showsPeriod) besidePeriod else whole
            val subject = lesson.subjects.firstOrNull { subjectWidth(it, 13.0) <= free } ?: lesson.subjects.last()
            val name = WidgetText(subject, 13.0, WidgetTextWeight.medium, label = subjectLabel(lesson))
            WidgetRow(listOfNotNull(if (showsPeriod) period(lesson) else null, limited(name, free), symbol(lesson)), spacing)
        }
        return WidgetColumn(listOf(WidgetSpace(2.0), WidgetRow(listOfNotNull(heading, others), spacing, fill = 0)) + rows, 2.0)
    }

    private fun moreText(count: Int) = WidgetText(NextLessonWidgetText.moreLessons(count), 11.0, color = WidgetTextColor.secondary)

    /** A personal event between the lessons: a dot in place of the periods, then its time and name (#264). */
    fun personal(event: WidgetSnapshot.Personal, ended: Boolean): WidgetNode {
        val dotWidth = leadingWidth("", widestPeriod).takeIf { width - it - spacing >= leastName } ?: 8.0
        val below = width - dotWidth - spacing
        val beside = below - leadingWidth(event.timeText, widestTime) - spacing
        // As in a lesson's row, the time moves below where too little of a name would be left beside it.
        val timeBeside = beside >= minOf(subjectWidth(event.title), subjectSize * measure.fontScale * 5)
        val dot = WidgetDot(event.color, 8.0, dotWidth, ended)
        val title = WidgetText(event.title, subjectSize, WidgetTextWeight.medium, ended = ended)
        if (timeBeside) return WidgetRow(listOf(dot, time(event.timeText, ended), limited(title, beside)), spacing)
        return WidgetColumn(listOf(
            WidgetRow(listOf(dot, limited(title, below)), spacing),
            WidgetText(event.timeText, detailSize, color = WidgetTextColor.secondary, ended = ended, indent = width - below)))
    }

    /** The day's all-day events in one line: the first name and how many more. */
    fun allDay(events: List<WidgetSnapshot.Personal>): WidgetNode? {
        val first = events.firstOrNull() ?: return null
        val others = if (events.size > 1) moreText(events.size - 1).copy(size = 12 * scale, weight = WidgetTextWeight.semibold) else null
        val title = WidgetText(first.title, 12 * scale, WidgetTextWeight.semibold)
        val othersWidth = others?.let { measure.width(it.text, it.size, it.weight) + badgeSpacing } ?: 0.0
        val children = listOfNotNull(WidgetDot(first.color, 8.0, 8.0), limited(title, width - 8 - badgeSpacing - othersWidth), others)
        return WidgetRow(children, badgeSpacing, label = allDayLabel(events))
    }

    private fun allDayLabel(events: List<WidgetSnapshot.Personal>) =
        (listOf(events.first().timeText) + events.map { it.title }).joinToString(" ")

    /** The same line for the large sizes, with as many names side by side as fit. */
    fun allDayNames(events: List<WidgetSnapshot.Personal>): WidgetNode? {
        fun more(count: Int) = if (count > 0) moreText(count).copy(size = 12 * scale, weight = WidgetTextWeight.semibold) else null
        fun names(count: Int): WidgetNode {
            val shown = events.take(count).map { event ->
                WidgetRow(listOf(WidgetDot(event.color, 8.0, 8.0), WidgetText(event.title, 12 * scale, WidgetTextWeight.semibold)), badgeSpacing)
            }
            return WidgetRow(shown + listOfNotNull(more(events.size - count)), 12.0, label = allDayLabel(events))
        }
        return (events.size downTo 1).asSequence().map(::names).firstOrNull { !measure.measure(it, width).cut } ?: allDay(events)
    }

    /** The only row when large text leaves no height for a whole one, with the number of the other rows at its end. */
    fun short(row: WidgetSnapshot.TodayRow, others: Int, showsTime: Boolean): WidgetNode {
        // On a single line the name needs the space more than the count does.
        val count = if (others > 0) moreText(others).takeIf { showsTime || detail(it.text) + spacing * 2 <= width / 2 } else null
        val countWidth = if (count == null || showsTime) 0.0 else spacing * 2 + detail(count.text)
        val names: List<WidgetNode>
        val timeText: String
        val label: List<String>
        when (val content = row.content) {
            is Content.Lesson -> {
                val lesson = content.lesson
                timeText = lesson.timeText
                label = listOf(lesson.periodText, timeText, lesson.subject, if (lesson.changed) NextLessonWidgetText.changed else "")
                val whole = width - symbolWidth(lesson) - countWidth
                val periodWidth = measure.width(lesson.periodText, leadingSize, WidgetTextWeight.regular) + spacing
                // The largest text sizes leave out the periods, which would leave hardly a character of the subject.
                val showsPeriod = whole - periodWidth >= minOf(lesson.subjects.minOf { subjectWidth(it) }, subjectSize * measure.fontScale * 4)
                val free = if (showsPeriod) whole - periodWidth else whole
                val subject = lesson.subjects.firstOrNull { subjectWidth(it) <= free } ?: lesson.subjects.last()
                val period = WidgetText(lesson.periodText, leadingSize, color = WidgetTextColor.secondary, ended = row.ended)
                val name = WidgetText(subject, subjectSize, WidgetTextWeight.medium, ended = row.ended)
                names = listOfNotNull(if (showsPeriod) period else null, limited(name, free), symbol(lesson, row.ended))
            }
            is Content.Personal -> {
                val event = content.event
                timeText = event.timeText
                label = listOf(timeText, event.title)
                val title = WidgetText(event.title, subjectSize, WidgetTextWeight.medium, ended = row.ended)
                names = listOf(WidgetDot(event.color, 8.0, 8.0, row.ended), limited(title, width - 8 - spacing - countWidth))
            }
        }
        val spoken = (label + if (others > 0) moreText(others).text else "").filter { it.isNotEmpty() }.joinToString(" ")
        val end = listOfNotNull(count)
        if (!showsTime) return WidgetRow(names + end, spacing, label = spoken)
        val time = WidgetText(timeText, detailSize, color = WidgetTextColor.secondary, ended = row.ended)
        return WidgetColumn(listOf(WidgetRow(names, spacing), WidgetRow(listOf(time) + end, spacing, fill = 0)), label = spoken)
    }

    companion object {
        const val spacing = 6.0
        const val badgeSpacing = 4.0
        const val slack = 4.0

        /** The least room for a name that ends in 「…」. */
        const val cutWidth = 32.0
        const val widestTime = "00:00〜00:00"
        const val smallestScale = 0.7

        /** The short text would fit at the full size, but the higher line would leave no height for a later lesson. */
        const val shortScale = 0.8
        val widestPeriod: String get() = NextLessonWidgetText.period(7, 8)
    }
}
