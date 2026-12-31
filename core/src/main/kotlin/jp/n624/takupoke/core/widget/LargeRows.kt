package jp.n624.takupoke.core.widget

/** The rows of the large and extra-large sizes, which use the whole width. They follow the sizes and spellings of `rows`. */
internal class LargeRows(private val measure: WidgetTextMeasure, private val rows: LessonRows) {
    private val width = rows.width
    private val scale = rows.scale
    private val isEnlarged = rows.isEnlarged

    /** The periods stand above the time. */
    private fun leadingWidth(vararg texts: String) = maxOf(
        rows.leadingWidth("", LessonRows.widestPeriod), texts.maxOf { rows.leadingWidth(it, LessonRows.widestTime) })

    /** Whether a room beside the subject leaves it enough of the width. */
    val stacks: Boolean
        get() {
            val text = measure.fontScale * scale
            return text <= largestStacked && width - leadingWidth("") - gap >= leastBeside * text
        }

    // One dp more than measured, so that rounding does not cut the text.
    private fun detail(text: String, size: Double) =
        if (text.isEmpty()) 0.0 else measure.width(text, size * scale, WidgetTextWeight.regular) + 1

    private fun gray(
        text: String, size: Double, ended: Boolean = false, width: Double? = null, atEnd: Boolean = false, label: String? = null,
    ) = WidgetText(
        text, size * scale, color = WidgetTextColor.secondary, ended = ended, width = width, atEnd = atEnd, label = label)

    /** Several teachers end in 「…」 instead of keeping text from being enlarged. */
    private fun teacher(text: String, size: Double, available: Double, ended: Boolean = false, atEnd: Boolean = false): WidgetText {
        val shown = rows.shortened(text, size * scale, available - 1)
        return gray(shown, size, ended, available, atEnd, label = text.takeIf { it != shown })
    }

    private fun WidgetSnapshot.Lesson.teacherText() = cell?.teacher.orEmpty()

    /**
     * One lesson in two lines: the periods above the time, the subject, and the room above the teacher at the end.
     */
    fun stacked(lesson: WidgetSnapshot.Lesson, showsClass: Boolean, ended: Boolean = false): WidgetNode {
        val leading = leadingWidth(lesson.periodText, lesson.timeText)
        val whole = width - leading - gap
        val teacher = lesson.teacherText()
        val className = if (showsClass) lesson.className else ""
        // Several teachers do not take the subject's room.
        val others = maxOf(minOf(detail(teacher, 12.0), whole * 0.35), detail(className, 12.0))
        fun end(room: String) = maxOf(detail(room, 12.0), others)
        fun free(end: Double) = whole - (if (end > 0) end + gap else 0.0) - 1
        fun fits(subject: String, room: String) = rows.subjectWidth(subject) <= free(end(room))
        val shown = if (isEnlarged) {
            // Text is enlarged only while the full subject fits; a row that is too wide is refused.
            WidgetSnapshot.Spelling(lesson.subject, lesson.rooms.firstOrNull { fits(lesson.subject, it) } ?: lesson.rooms.last())
        } else {
            lesson.spellings(::fits) ?: WidgetSnapshot.Spelling(lesson.subjects.last(), lesson.rooms.last())
        }
        val end = if (isEnlarged || fits(shown.subject, shown.room)) end(shown.room) else minOf(end(shown.room), whole * 0.5)
        val available = free(end)
        val badge = rows.badge(ended)
        val badgeBeside = lesson.changed && rows.subjectWidth(shown.subject) + rows.badgeSpace <= available
        val name = rows.limited(rows.name(shown.subject, lesson.subject, ended), available - if (badgeBeside) rows.badgeSpace else 0.0)
        val names = WidgetColumn(listOfNotNull(
            if (badgeBeside) WidgetRow(listOf(name, badge), LessonRows.spacing) else name,
            if (lesson.changed && !badgeBeside) badge else null))
        val column = WidgetColumn(listOfNotNull(
            if (shown.room.isEmpty()) null else gray(shown.room, 12.0, ended, end, atEnd = true, label = lesson.room),
            if (teacher.isEmpty()) null else teacher(teacher, 12.0, end, ended, atEnd = true),
            if (className.isEmpty()) null else gray(className, 12.0, ended, end, atEnd = true)))
        val times = WidgetColumn(listOf(lesson.periodText, lesson.timeText).map { gray(it, 12.0, ended, leading) })
        return WidgetRow(listOfNotNull(times, names, if (end > 0) column else null), gap, fill = 1)
    }

    /** A personal event beside `stacked` lessons: the dot above the time, and the name up to the edge. */
    fun stacked(event: WidgetSnapshot.Personal, ended: Boolean): WidgetNode {
        val leading = leadingWidth(event.timeText)
        val time = gray(event.timeText, 12.0, ended, leading)
        val above = WidgetSpace(maxOf(0.0, (measure.lineHeight(time.text, time.size, time.weight) - dot) / 2))
        val times = WidgetColumn(listOf(above, WidgetDot(event.color, dot, dot, ended), above, time))
        return WidgetRow(listOf(times, rows.limited(rows.name(event.title, null, ended), width - leading - gap)), gap, fill = 1)
    }

    /** The columns at the end of `wide` rows, the same for every lesson of the day. */
    class Columns(val subject: Double, /** 0 where no lesson has one. */ val room: Double, val teacher: Double, val className: Double)

    /** Null where even the shortest spellings do not stand beside each other; the room then goes below the subject. */
    fun columns(lessons: List<WidgetSnapshot.Lesson>, showsClass: Boolean): Columns? {
        if (lessons.isEmpty()) return Columns(width, 0.0, 0.0, 0.0)
        fun column(text: (WidgetSnapshot.Lesson) -> String) = lessons.maxOf { detail(text(it), 15.0) }
        fun taken(column: Double) = if (column > 0) column + columnSpacing else 0.0
        fun subjects(text: (WidgetSnapshot.Lesson) -> String) =
            lessons.maxOf { rows.subjectWidth(text(it)) + if (it.changed) rows.badgeSpace else 0.0 } + 1
        val whole = width - lessons.maxOf { rows.leadingWidth(it.periodText, LessonRows.widestPeriod) } -
            lessons.maxOf { rows.leadingWidth(it.timeText, LessonRows.widestTime) } - LessonRows.spacing * 2
        val classes = if (showsClass) column { it.className } else 0.0
        val free = whole - taken(classes)
        val teachers = minOf(column { it.teacherText() }, whole * 0.3)
        val rooms = column { it.room }
        val fullSubjects = subjects { it.subject }
        // Text is enlarged only while the full names fit; a row that is too wide is refused.
        if (isEnlarged) return Columns(maxOf(fullSubjects, free - taken(rooms) - taken(teachers)), rooms, teachers, classes)
        val shortSubjects = subjects { it.subjects.last() }
        val room = listOf(rooms, column { it.rooms.last() }).firstOrNull { shortSubjects + taken(it) <= free } ?: return null
        val left = free - taken(room)
        // The teacher takes what the subjects leave, and nothing where hardly a name would be seen.
        val beside = minOf(teachers, left - minOf(fullSubjects, left) - columnSpacing)
        val teacher = if (beside >= minOf(teachers, LessonRows.cutWidth * 2)) maxOf(0.0, beside) else 0.0
        return Columns(left - taken(teacher), room, teacher, classes)
    }

    /** One lesson in one line, with the room, the teacher and the class in columns at the end. */
    fun wide(lesson: WidgetSnapshot.Lesson, columns: Columns, ended: Boolean): WidgetNode {
        val free = columns.subject - if (lesson.changed) rows.badgeSpace else 0.0
        val subject = if (isEnlarged) lesson.subject
        else lesson.subjects.firstOrNull { rows.subjectWidth(it) <= free } ?: lesson.subjects.last()
        val room = if (isEnlarged) lesson.room
        else lesson.rooms.firstOrNull { detail(it, 15.0) <= columns.room } ?: lesson.rooms.last()
        val first = WidgetRow(listOfNotNull(
            rows.period(lesson, ended), rows.time(lesson.timeText, ended), rows.limited(rows.name(subject, lesson.subject, ended), free),
            if (lesson.changed) rows.badge(ended) else null), LessonRows.spacing)
        return WidgetRow(listOfNotNull(
            first, if (columns.room > 0) gray(room, 15.0, ended, columns.room, label = lesson.room) else null,
            if (columns.teacher > 0) teacher(lesson.teacherText(), 15.0, columns.teacher, ended) else null,
            if (columns.className > 0) gray(lesson.className, 15.0, ended, columns.className) else null), columnSpacing, fill = 0)
    }

    /** The current or next lesson over the whole width. */
    fun first(lesson: WidgetSnapshot.Lesson, showsClass: Boolean): WidgetNode {
        fun subjectWidth(text: String) = measure.width(text, 22 * scale, WidgetTextWeight.semibold) + 1
        fun fits(subject: String, room: String) =
            subjectWidth(subject) + (if (room.isEmpty()) 0.0 else detail(room, 17.0) + gap) <= width
        val spelling = if (isEnlarged) null else lesson.spellings(::fits)
        val subject = spelling?.subject ?: if (isEnlarged) lesson.subject else lesson.subjects.last()
        val room = spelling?.room ?: if (isEnlarged) lesson.room else lesson.rooms.last()
        val title = WidgetText(subject, 22 * scale, WidgetTextWeight.semibold, label = lesson.subject)
        val roomText = if (room.isEmpty()) null else rows.limited(
            WidgetText(room, 17 * scale, label = lesson.room), if (isEnlarged) Double.MAX_VALUE else width)
        val names = when {
            roomText == null -> listOf(title)
            isEnlarged || spelling != null -> listOf(WidgetRow(listOf(title, roomText), gap, fill = 0))
            else -> listOf(title, roomText)
        }
        val className = if (showsClass) lesson.className else ""
        val classWidth = if (className.isEmpty()) 0.0 else detail(className, 15.0) + gap
        val both = joined(lesson.periodText, lesson.timeText)
        // The time moves below the periods where its end would be cut. A line that is too wide is refused as enlarged text.
        val timeBeside = isEnlarged || detail(both, 15.0) + classWidth <= width
        val details = if (timeBeside) listOf(line(both, lesson.teacherText(), className, classWidth))
        else listOf(line(lesson.periodText, lesson.teacherText(), "", 0.0)) +
            if (detail(lesson.timeText, 15.0) + classWidth <= width) listOf(line(lesson.timeText, "", className, classWidth))
            else listOf(gray(lesson.timeText, 15.0), gray(className, 15.0))
        return WidgetColumn(names + details + listOfNotNull(if (lesson.changed) rows.badge(false) else null), 2.0)
    }

    /** The teacher is left out where hardly a name would be seen, and never takes the place of the class. */
    private fun line(text: String, teacher: String, className: String, classWidth: Double): WidgetNode {
        val free = width - detail(text, 15.0) - classWidth - gap
        val whole = detail(teacher, 15.0)
        val names = listOfNotNull(
            if (teacher.isNotEmpty() && free >= minOf(whole, LessonRows.cutWidth * 2)) teacher(teacher, 15.0, minOf(whole, free)) else null,
            if (className.isEmpty()) null else gray(className, 15.0))
        if (names.isEmpty()) return gray(text, 15.0)
        return WidgetRow(listOf(gray(text, 15.0)) + names, gap, fill = 1, fillAtEnd = true)
    }

    /** The current or next lesson at the left of the extra-large size. */
    fun pane(lesson: WidgetSnapshot.Lesson, showsClass: Boolean): WidgetNode {
        fun fitted(text: WidgetText) = if (isEnlarged) text else measure.shrunk(text, width, LessonRows.smallestScale)
        val names = listOf(lesson.teacherText(), if (showsClass) lesson.className else "").filter { it.isNotEmpty() }
        return WidgetColumn(listOfNotNull(
            fitted(WidgetText(lesson.subject, 22 * scale, WidgetTextWeight.semibold, maxLines = 2)),
            if (lesson.changed) rows.badge(false) else null,
            fitted(gray(lesson.periodText, 15.0)), fitted(gray(lesson.timeText, 15.0)),
            if (lesson.room.isEmpty()) null else fitted(WidgetText(lesson.room, 17 * scale))) +
            names.map { teacher(it, 15.0, minOf(width, detail(it, 15.0))) }, 4.0)
    }

    /** A school event: the name with the date at the end, or below it where the name would be cut. */
    fun event(event: WidgetSnapshot.Event): WidgetNode {
        val title = rows.name(event.title, null, ended = false)
        val date = gray(event.dateText, 12.0)
        val beside = rows.subjectWidth(event.title) + eventSpacing + detail(event.dateText, 12.0) <= width
        return if (beside) WidgetRow(listOf(title, date), eventSpacing, fill = 0) else WidgetColumn(listOf(title, date))
    }

    private companion object {
        const val gap = 10.0
        const val columnSpacing = 14.0
        const val eventSpacing = 8.0
        const val dot = 8.0

        /** iOS text size accessibility1. */
        const val largestStacked = 1.67

        /** The least width for a subject and a room beside each other at the standard text size. */
        const val leastBeside = 100.0
    }
}
