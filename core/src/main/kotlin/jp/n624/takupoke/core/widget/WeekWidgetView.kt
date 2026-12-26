package jp.n624.takupoke.core.widget

import jp.n624.takupoke.core.personal.PersonalEventExactStyle
import jp.n624.takupoke.core.personal.PersonalEventGrid
import java.time.Instant
import kotlin.math.abs

/**
 * The week as in the app's timetable: one row per period, and a card with the short names over the periods of each
 * lesson. Its text keeps its size, because the cards cannot grow with the user's text size.
 */
internal class WeekWidgetView(
    private val measure: WidgetTextMeasure,
    private val family: WidgetFamily,
    private val width: Double,
    private val height: Double,
) {
    private fun size(points: Double) = points / measure.fontScale
    private fun lineHeight(points: Double) = measure.lineHeight("架", size(points), WidgetTextWeight.semibold)

    fun view(snapshot: WidgetSnapshot?, at: Instant): WidgetNode {
        val heading = WidgetText(NextLessonWidgetText.weekName, 12.0, WidgetTextWeight.semibold, WidgetTextColor.secondary)
        val week = snapshot?.week(at)
        if (week == null) {
            val message = WidgetText(NextLessonWidgetText.stale, 15.0, color = WidgetTextColor.secondary, maxLines = 5)
            return WidgetColumn(listOf(heading, message), 4.0)
        }
        val top = measure.measure(heading, width).height + 4
        // A low place keeps the rows and leaves out the heading.
        val showsHeading = height - top >= 200
        val grid = grid(snapshot, week, WidgetSnapshot.dayString(at), if (showsHeading) height - top else height)
        return if (showsHeading) WidgetColumn(listOf(heading, grid), 4.0) else grid
    }

    private fun grid(snapshot: WidgetSnapshot, week: List<WidgetSnapshot.Day>, today: String, height: Double): WidgetGrid {
        val column = maxOf(1.0, (width - periodWidth) / week.size - gap)
        val allDayLines = minOf(maximumAllDayLines, week.maxOf { it.allDayEvents.size })
        val top = headerHeight + allDayLines * allDayHeight + gap
        val layout = WidgetSnapshot.weekLayout(week, height - top, gap, snapshot.personalStyle ?: PersonalEventExactStyle.frame)
        val numbers = layout.origins.mapIndexed { index, origin ->
            val text = WidgetText("${index + 1}", size(10.0), color = WidgetTextColor.secondary)
            WidgetBox(0.0, top + origin, periodWidth, layout.row, text)
        }
        val days = week.flatMapIndexed { index, day ->
            DayColumn(day, day.day == today, layout, layout.boxes[index], top, column).boxes()
                .map { it.copy(x = it.x + periodWidth + gap + index * (column + gap)) }
        }
        return WidgetGrid(width, height, numbers + days)
    }

    private inner class DayColumn(
        private val day: WidgetSnapshot.Day,
        private val isToday: Boolean,
        private val layout: WidgetSnapshot.WeekLayout,
        private val events: List<PersonalEventGrid.Box>,
        private val top: Double,
        private val column: Double,
    ) {
        fun boxes(): List<WidgetBox> {
            val date = WidgetText(
                day.shortDateText ?: day.dateText, size(11.0), if (isToday) WidgetTextWeight.bold else WidgetTextWeight.regular,
                if (isToday) WidgetTextColor.primary else WidgetTextColor.secondary, centered = true)
            return listOf(WidgetBox(0.0, 0.0, column, headerHeight, measure.shrunk(date, column, 0.6))) + allDay() + lessons() +
                events.flatMap(::event)
        }

        /** Below the date: at most two lines, the second one with how many more there are. */
        private fun allDay(): List<WidgetBox> {
            val events = day.allDayEvents
            if (events.isEmpty()) return emptyList()
            val named = if (events.size > maximumAllDayLines) maximumAllDayLines - 1 else events.size
            val label = (listOf(day.dateText, events[0].timeText) + events.map { it.title }).joinToString(" ")
            val names = events.take(named).mapIndexed { index, event ->
                val text = WidgetText(event.title, size(nameSize), WidgetTextWeight.semibold, centered = true)
                WidgetBox(0.0, headerHeight + index * allDayHeight, column, allDayHeight - 1, text, WidgetShape.Event(event.color),
                    label = if (index == 0) label else null)
            }
            if (events.size == named) return names
            val more = WidgetText(NextLessonWidgetText.moreLessons(events.size - named), size(nameSize), color = WidgetTextColor.secondary, centered = true)
            return names + WidgetBox(0.0, headerHeight + named * allDayHeight, column, allDayHeight - 1, more)
        }

        private fun lessons(): List<WidgetBox> {
            if (day.lessons.isEmpty()) {
                val note = day.note ?: day.lessonIssue ?: return emptyList()
                val text = WidgetText(note, size(11.0), color = WidgetTextColor.secondary, maxLines = 8, centered = true)
                return listOf(WidgetBox(0.0, top, column, layout.height, measure.shrunk(text, column - 4, 0.7), WidgetShape.Card(false)))
            }
            return WidgetSnapshot.weekCards(day).map { card ->
                val width = (column + gap) / card.laneCount - gap
                val place = layout.card(card.lesson.startPeriod, card.lesson.endPeriod)
                val names = frameNames(place.y)
                val content = cardContent(card, width, place.height, names)
                WidgetBox(card.lane * (width + gap), top + place.y, width, place.height, content, WidgetShape.Card(card.lesson.changed), label(card))
            }
        }

        private fun label(card: WidgetSnapshot.WeekCard): String {
            val lesson = card.lesson
            return listOf(day.dateText, lesson.periodText, lesson.subject, lesson.cell?.teacher.orEmpty(), lesson.cell?.room ?: lesson.room,
                if (lesson.changed) NextLessonWidgetText.changed else "", hidden(card)).filter { it.isNotEmpty() }.joinToString(" ")
        }

        private fun hidden(card: WidgetSnapshot.WeekCard) = if (card.hidden > 0) NextLessonWidgetText.moreLessons(card.hidden) else ""

        /** The subject first, then the count of hidden lessons, the room and the teacher, as far as whole lines fit. */
        private fun cardContent(card: WidgetSnapshot.WeekCard, cardWidth: Double, cardHeight: Double, names: WeekFrameNames?): WidgetNode {
            val lesson = card.lesson
            val above = names?.bottom ?: 0.0
            val inset = names?.inset ?: 0.0
            // Below the names of the events that frame the lesson.
            val free = cardHeight - above - inset - if (names == null) 2 else 0
            val inner = maxOf(1.0, cardWidth - 2 * maxOf(2.0, inset + 0.5))
            val large = family == WidgetFamily.extraLarge
            val subjectSize = if (large) 12.0 else 10.5
            val detailSize = if (large) 9.0 else 8.5
            val subjectLine = lineHeight(subjectSize)
            val detailLine = lineHeight(detailSize)
            // A framed lesson of one period keeps only its subject.
            val subjectOnly = names != null && lesson.startPeriod == lesson.endPeriod
            val teacher = if (subjectOnly) "" else lesson.cell?.teacher.orEmpty()
            val rooms = if (subjectOnly) listOf("") else lesson.cell?.rooms ?: listOf(lesson.room)
            // In reading order: teacher, room, hidden count; the count is kept first, then the room.
            val lines = listOf(listOf(teacher), rooms, listOf(hidden(card)))
            val wanted = listOf(2, 1, 0).filter { lines[it][0].isNotEmpty() }
            // Two subject lines only when every other line still fits.
            val subjectLines = if (free >= subjectLine * 2 + detailLine * wanted.size) 2 else 1
            val kept = wanted.take(maxOf(0, ((free - subjectLine * subjectLines) / detailLine).toInt()))
            val color = if (lesson.changed) WidgetTextColor.changed else WidgetTextColor.primary
            val subject = WidgetText("", size(subjectSize), WidgetTextWeight.semibold, color, subjectLines, centered = true)
            val content = listOf(spelling(lesson.cell?.subjects ?: listOf(lesson.subject), subject, inner, 0.75)) + listOf(0, 1, 2).filter { it in kept }.map {
                spelling(lines[it], WidgetText("", size(detailSize), color = WidgetTextColor.secondary, centered = true), inner, 0.8)
            }
            if (names == null) return WidgetColumn(content)
            val used = content.sumOf { measure.measure(it, inner).height }
            val before = above + maxOf(0.0, (free - used) / 2)
            return WidgetColumn(listOf(WidgetSpace(before)) + content + WidgetSpace(maxOf(0.0, cardHeight - before - used)))
        }

        /** The first spelling that fits one line at full size; the last one when none does, then wrapped or shrunk. */
        private fun spelling(values: List<String>, style: WidgetText, width: Double, least: Double): WidgetText {
            val fitting = values.firstOrNull { measure.width(it, style.size, style.weight) <= width }
            return measure.shrunk(style.copy(text = fitting ?: values.last()), width, least)
        }

        /** The names at the top of the frames that start at `y`, for the lowest lesson that starts there. */
        private fun frameNames(y: Double): WeekFrameNames? {
            val count = events.count { it.style is PersonalEventGrid.Style.Frame && abs(it.y - y) < 0.5 }
            if (count == 0) return null
            val heights = day.lessons.map { layout.card(it.startPeriod, it.endPeriod) }.filter { abs(it.y - y) < 0.5 }.map { it.height }
            return WeekFrameNames(count, heights.minOrNull() ?: layout.row)
        }

        /** A timed event, as in the app's timetable but without its time. */
        private fun event(box: PersonalEventGrid.Box): List<WidgetBox> {
            val event = box.item.event.id.toIntOrNull()?.let(day.timedEvents::getOrNull) ?: return emptyList()
            val label = listOf(day.dateText, event.timeText, event.title).joinToString(" ")
            return when (val style = box.style) {
                is PersonalEventGrid.Style.Filled -> listOf(filled(box, event, style, label))
                is PersonalEventGrid.Style.Frame -> frameNames(box.y)?.let { frame(box, event, style.index, it, label) }.orEmpty()
                is PersonalEventGrid.Style.Outline -> emptyList()
            }
        }

        private fun filled(box: PersonalEventGrid.Box, event: WidgetSnapshot.Personal, style: PersonalEventGrid.Style.Filled, label: String): WidgetBox {
            val width = column / maxOf(1, style.lanes)
            // A little larger where the height allows; without room for the smallest size only the color is left.
            val points = (box.height * 0.5).coerceIn(nameSize, 10.0)
            val lines = (box.height / lineHeight(points)).toInt()
            val text = if (box.height + 1 < lineHeight(points)) null
            else WidgetText(event.title, size(points), WidgetTextWeight.semibold, maxLines = maxOf(1, lines), centered = true)
            return WidgetBox(style.lane * width, top + box.y, width, box.height, text, WidgetShape.Event(event.color), label)
        }

        private fun frame(box: PersonalEventGrid.Box, event: WidgetSnapshot.Personal, place: Int, names: WeekFrameNames, label: String): List<WidgetBox> {
            val inset = place * names.step
            val frame = WidgetBox(inset, top + box.y + inset, maxOf(1.0, column - inset * 2), maxOf(1.0, box.height - inset * 2),
                shape = WidgetShape.Frame(event.color, names.line), label = label)
            if (place >= names.lines) return listOf(frame)
            val points = minOf(nameSize, nameSize * names.strip / lineHeight(nameSize))
            val named = place < names.named
            // The count stands beside a name only when there is a single line.
            val others = if (place == names.lines - 1 && names.count > names.named) NextLessonWidgetText.moreLessons(names.count - names.named) else null
            val inner = maxOf(1.0, column - names.inset * 2)
            val more = others?.let { WidgetText(it, size(points)) }
            val left = inner - 2 - (more?.let { measure.width(it.text, it.size, it.weight) + 2 } ?: 0.0)
            val title = if (!named) null else WidgetText(event.title, size(points), WidgetTextWeight.semibold)
                .let { if (measure.width(it.text, it.size, it.weight) > left) it.copy(width = maxOf(1.0, left)) else it }
            val strip = WidgetBox(names.inset, top + box.y + names.inset + place * names.strip, inner, names.strip,
                WidgetRow(listOfNotNull(title, more), 2.0), if (named) WidgetShape.Event(event.color, outlined = false) else WidgetShape.None, label = "")
            return listOf(frame, strip)
        }
    }

    private companion object {
        const val gap = 2.0
        const val periodWidth = 14.0
        const val headerHeight = 16.0
        const val maximumAllDayLines = 2
        const val allDayHeight = 13.0
        const val nameSize = 8.5
    }
}

/**
 * The names inside the frames of the events from exactly a lesson's start to a lesson's end: as many as leave room for
 * the subject between the frames, and at least one. The events without a name are counted in the last line.
 */
internal class WeekFrameNames(val count: Int, height: Double) {
    val line = if (count > 2) 1.0 else 1.5
    val step = if (count > 2) 1.5 else 2.0
    val strip = minOf(11.0, maxOf(1.0, height * 0.45))

    /** The inner edge of the innermost frame. */
    val inset = (count - 1) * step + line

    /** The lines at the top, of which the last one is only the count when there are several and a name is left out. */
    val lines = minOf(count, maxOf(1, ((height - subjectHeight - inset * 2) / strip).toInt()))

    /** The events with a name. */
    val named = if (lines < count && lines > 1) lines - 1 else lines
    val bottom = inset + lines * strip

    private companion object {
        const val subjectHeight = 14.0
    }
}
