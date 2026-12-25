package jp.n624.takupoke.core.personal

/**
 * Where the timed events of a shown week are drawn over its lesson rows.
 *
 * The rows keep their heights and the lessons their places. Time outside the lessons has no labels: it opens only
 * where an event starts or ends, at [hourHeight] per hour, and time without an event is folded. Every day shares
 * these openings, so events of different days stay in the order of their times. All lengths are in dp.
 */
class PersonalEventGrid(
    days: List<Day>,
    /** Empty for a week without lessons, where the whole day is one opening. */
    rowHeights: List<Double>,
    spacing: Double,
    scale: Double,
    /** Whether an event from exactly a lesson's start to a lesson's end is a frame or a box like the others. */
    style: PersonalEventExactStyle = PersonalEventExactStyle.FRAME,
) {
    data class Lesson(
        /** The rows its card covers, from 0. */
        val rows: IntRange,
        /** The time its card shows, which on exam days can differ from the rows'; null when it is not confirmed. */
        val minutes: IntRange?,
    )

    data class Day(
        val items: List<PersonalEventDay.Item>,
        /** The minutes of each row on this day; null when the row has no known time. */
        val periods: List<IntRange?>,
        val lessons: List<Lesson>,
    ) {
        fun minutes(row: Int): IntRange? = periods.getOrNull(row)

        /**
         * The place of the lessons that start and end at exactly this time, from the top of the first one's rows to
         * the bottom of the last one's. What lies between them does not matter, but a parallel lesson that goes on
         * beyond several lessons would be cut by the frame.
         */
        internal fun card(time: IntRange, origins: List<Double>, heights: List<Double>): Place? {
            val first = lessons.filter { it.minutes?.first == time.first }.minOfOrNull { it.rows.first } ?: return null
            val last = lessons.filter { it.minutes?.last == time.last }.maxOfOrNull { it.rows.last } ?: return null
            val single = lessons.any { it.minutes?.isSameTime(time) == true }
            val cutsLesson = lessons.any { lesson ->
                val minutes = lesson.minutes
                minutes != null && minutes.overlaps(time) && (minutes.first < time.first || minutes.last > time.last)
            }
            if (cutsLesson && !single) return null
            if (first > last || first !in heights.indices || last !in heights.indices) return null
            return Place(origins[first], origins[last] + heights[last])
        }
    }

    internal data class Place(val y: Double, val bottom: Double)

    sealed interface Style {
        /** Drawn on top. Events that would cover each other share the width. */
        data class Filled(val lane: Int, val lanes: Int) : Style

        /**
         * From exactly the start of a lesson to the end of the same or a later one: a frame, so that the lessons
         * stay readable. Events with the same time are nested.
         */
        data class Frame(val index: Int, val count: Int) : Style

        /** While the layer is off: a thin line around the lessons that a frame takes, without its name. */
        data class Outline(val index: Int) : Style
    }

    data class Box(val item: PersonalEventDay.Item, val y: Double, val height: Double, val style: Style) {
        val bottom: Double get() = y + height
    }

    val rowOrigins: List<Double>
    val height: Double

    /** The boxes of each day, in the order of the given days. */
    val days: List<List<Box>>

    private data class Point(val minute: Int, val y: Double)

    /** The minutes between two rows of one day. */
    private data class Interval(val after: Int, val before: Int)

    /** A stretch of time outside the lessons, shared by all days. */
    private class Opening(val points: List<Point>, val end: Double) {
        /** The part between two minutes of one day, whose lessons can end or start at other times than on other days. */
        fun part(from: Int, to: Int): List<Point> =
            listOf(Point(from, y(from, points, startsEvent = true))) +
                points.filter { it.minute in (from + 1) until to } +
                Point(to, y(to, points, startsEvent = true))
    }

    private data class Placed(val item: PersonalEventDay.Item, val minutes: IntRange, val y: Double, val bottom: Double)

    init {
        val timed = days.map { day -> day.items.filter { it.minutes != null } }
        val rows = rowHeights.indices
        val hasRows = rowHeights.isNotEmpty()
        val origins = mutableListOf<Double>()
        val openings = mutableMapOf<Int, Opening>() // By the row they follow; -1 before the first row.
        val endOfDay = PersonalEventDay.dayMinutes + 1
        val clocked = days.map { day -> rows.filter { day.minutes(it) != null } }
        val before = days.indices.map { day ->
            Interval(-1, clocked[day].firstOrNull()?.let { days[day].minutes(it)?.first } ?: endOfDay)
        }
        var top = 0.0
        opening(timed, before, top, scale, afterRow = false, beforeRow = hasRows)?.let {
            openings[-1] = it
            top = it.end + if (hasRows) spacing else 0.0
        }
        for (row in rows) {
            origins += top
            top += rowHeights[row] + spacing
            val isLast = row == rows.last
            val intervals = days.indices.map { day ->
                if (isLast) {
                    clocked[day].lastOrNull()?.let { days[day].minutes(it) }?.let { Interval(it.upperBound, endOfDay) }
                } else {
                    openedBreak(days[day], row)
                }
            }
            opening(timed, intervals, top, scale, afterRow = true, beforeRow = !isLast)?.let {
                openings[row] = it
                top = it.end + spacing
            }
        }
        if (hasRows) top -= spacing

        val boxes = days.indices.map { day ->
            val points = points(days[day], clocked[day], before[day], openings, origins, rowHeights)
            if (points.isEmpty()) emptyList() else boxes(days[day], timed[day], points, origins, rowHeights, scale, style)
        }
        this.days = boxes
        rowOrigins = origins
        height = maxOf(top, boxes.flatten().maxOfOrNull { it.bottom } ?: 0.0)
    }

    companion object {
        const val hourHeight = 28.0

        /** An event is as high as its time; only one of a few minutes grows to this, to be seen and touched. */
        const val minimumHeight = 6.0

        /** The least of it that is left between two other events. */
        private const val leastHeight = 3.0
        private const val foldHeight = 6.0

        /** A break shorter than this keeps the ordinary space between two rows. */
        private const val openedBreakMinutes = 30

        /**
         * What stays while the layer is off: a thin outline where the layer shows frames. The rows keep their places.
         * Every event has its own.
         */
        fun outlines(
            days: List<Day>,
            rowHeights: List<Double>,
            spacing: Double,
            scale: Double,
            style: PersonalEventExactStyle = PersonalEventExactStyle.FRAME,
        ): List<List<Box>> {
            val origins = rowHeights.runningFold(0.0) { y, height -> y + height + spacing }
            val shown = PersonalEventGrid(days, rowHeights, spacing, scale, style).days
            return days.zip(shown) { day, boxes ->
                boxes.mapNotNull { box ->
                    val frame = box.style as? Style.Frame ?: return@mapNotNull null
                    val card = box.item.minutes?.let { day.card(it, origins, rowHeights) } ?: return@mapNotNull null
                    Box(box.item, card.y, card.bottom - card.y, Style.Outline(frame.index))
                }
            }
        }

        private fun openedBreak(day: Day, row: Int): Interval? {
            val end = day.minutes(row)?.upperBound ?: return null
            val start = day.minutes(row + 1)?.first ?: return null
            return if (start - end >= openedBreakMinutes) Interval(end, start) else null
        }

        /** [intervals]: each day's interval between two rows, or null when the day has no such interval. */
        private fun opening(
            timed: List<List<PersonalEventDay.Item>>,
            intervals: List<Interval?>,
            top: Double,
            scale: Double,
            afterRow: Boolean,
            beforeRow: Boolean,
        ): Opening? {
            val eventsByInterval = timed.zip(intervals).mapNotNull { (items, interval) ->
                interval?.let { it to items.mapNotNull { item -> item.minutes } }
            }
            val inner = mutableSetOf<Int>()
            for ((interval, events) in eventsByInterval) {
                for (event in events) {
                    val ends = listOf(event.first, event.upperBound)
                    inner.addAll(ends.filter { interval.after < it && it < interval.before })
                    // An event that takes the whole break needs it open, too.
                    if (!event.isEmpty() && interval.after <= event.first && event.upperBound <= interval.before) {
                        inner.addAll(ends)
                    }
                }
            }
            if (inner.isEmpty()) return null
            val known = intervals.filterNotNull()
            val lower = if (afterRow) minOf(inner.min(), known.minOf { it.after }) else inner.min()
            val upper = if (beforeRow) maxOf(inner.max(), known.maxOf { it.before }) else inner.max()
            val all = timed.flatten().mapNotNull { it.minutes }
            val points = mutableListOf(Point(lower, top))
            for ((start, end) in (inner + setOf(lower, upper)).sorted().zipWithNext()) {
                var length = (end - start) / 60.0 * hourHeight
                if (all.none { it.first <= start && end <= it.upperBound }) {
                    // The space beside a row is part of the fold.
                    val besideRow = (afterRow && start == lower) || (beforeRow && end == upper)
                    length = minOf(length, if (besideRow) foldHeight - 2 else foldHeight)
                }
                points.add(Point(end, points.last().y + length * scale))
            }
            // An event of a few minutes is taller than its time. Only the space after the opening grows, not the time itself.
            var end = points.last().y
            for ((interval, events) in eventsByInterval) {
                for (event in events) {
                    val inside = interval.after <= event.first && event.upperBound <= upper && (event.first < upper || !beforeRow)
                    if (!inside) continue
                    val bottom = y(event.first, points, startsEvent = true) + minimumHeight * scale
                    end = maxOf(end, bottom + if (beforeRow) (foldHeight - 2) * scale else 0.0)
                }
            }
            return Opening(points, end)
        }

        /** The heights of one day's minutes, from its rows and the shared openings. */
        private fun points(
            day: Day,
            clocked: List<Int>,
            before: Interval,
            openings: Map<Int, Opening>,
            origins: List<Double>,
            rowHeights: List<Double>,
        ): List<Point> {
            val points = mutableListOf<Point>()
            openings[-1]?.let { opening ->
                val first = opening.points.first().minute
                val last = opening.points.last().minute
                points.addAll(
                    if (rowHeights.isEmpty() || first >= before.before) opening.points.filter { it.minute < before.before }
                    else opening.part(first, minOf(last, before.before))
                )
            }
            for (row in clocked) {
                val time = day.minutes(row) ?: continue
                if (time.first < (points.lastOrNull()?.minute ?: 0)) continue
                points.add(Point(time.first, origins[row]))
                points.add(Point(time.upperBound, origins[row] + rowHeights[row]))
                if (row == rowHeights.lastIndex) continue
                val opening = openings[row] ?: continue
                openedBreak(day, row)?.let { points.addAll(opening.part(it.after, it.before)) }
            }
            val opening = if (rowHeights.isEmpty()) null else openings[rowHeights.lastIndex]
            val end = points.lastOrNull()?.minute
            if (opening != null && end != null) points.addAll(opening.part(end, maxOf(end, opening.points.last().minute)))
            return points
        }

        private fun boxes(
            day: Day,
            timed: List<PersonalEventDay.Item>,
            points: List<Point>,
            origins: List<Double>,
            rowHeights: List<Double>,
            scale: Double,
            exactStyle: PersonalEventExactStyle,
        ): List<Box> {
            val placed = timed.mapNotNull { item ->
                val minutes = item.minutes ?: return@mapNotNull null
                val top = y(minutes.first, points, startsEvent = true)
                val end = if (minutes.isEmpty()) top else maxOf(top, y(minutes.upperBound, points, startsEvent = false))
                Placed(item, minutes, top, maxOf(end, top + minimumHeight * scale))
            }.map { fitBetweenNeighbors(it, timed, points, scale) }

            val styles = arrayOfNulls<Style>(placed.size)
            // Events from exactly the start of a lesson to the end of the same or a later one, with nothing else
            // beside them. One that starts or ends at another time is an ordinary box.
            if (exactStyle == PersonalEventExactStyle.FRAME) {
                for (group in placed.indices.groupBy { placed[it].minutes.first to placed[it].minutes.last }.values) {
                    val time = placed[group[0]].minutes
                    if (day.card(time, origins, rowHeights) == null) continue
                    if (placed.any { !it.minutes.isSameTime(time) && it.minutes.overlaps(time) }) continue
                    group.forEachIndexed { index, member -> styles[member] = Style.Frame(index, group.size) }
                }
            }
            shareWidth(placed, styles)
            return placed.mapIndexed { index, box ->
                val style = styles[index] ?: Style.Filled(0, 1)
                val card = if (style is Style.Frame) day.card(box.minutes, origins, rowHeights) else null
                if (card != null) Box(box.item, card.y, card.bottom - card.y, style)
                else Box(box.item, box.y, box.bottom - box.y, style)
            }
        }

        /**
         * What a short event grows by ends at the next event and goes on above its start instead, down to the event
         * before it, so that only events at the same time share the width.
         */
        private fun fitBetweenNeighbors(
            box: Placed,
            timed: List<PersonalEventDay.Item>,
            points: List<Point>,
            scale: Double,
        ): Placed {
            val minutes = box.minutes
            val own = if (minutes.isEmpty()) box.y else y(minutes.upperBound, points, startsEvent = false)
            if (own - box.y >= minimumHeight * scale) return box
            val others = timed.mapNotNull { it.minutes }.filterNot { it.isSameTime(minutes) }
            val next = others.filter { it.first > minutes.first && it.first >= minutes.upperBound }
                .minOfOrNull { y(it.first, points, startsEvent = true) }
            if (next == null || next >= box.bottom) return box
            val bottom = maxOf(own, next)
            val previous = others.filter { it.first < minutes.first && it.upperBound <= minutes.first }.maxOfOrNull {
                maxOf(
                    y(it.upperBound, points, startsEvent = false),
                    minOf(box.y, y(it.first, points, startsEvent = true) + minimumHeight * scale),
                )
            } ?: 0.0
            val top = minOf(box.y, maxOf(previous, bottom - minimumHeight * scale))
            return box.copy(y = top, bottom = maxOf(bottom, top + leastHeight * scale))
        }

        /** The events without a frame share the width while their boxes touch the same height. */
        private fun shareWidth(placed: List<Placed>, styles: Array<Style?>) {
            val filled = placed.indices.filter { styles[it] == null }
                .sortedWith(compareBy<Int>({ placed[it].y }, { placed[it].bottom }, { it }))
            val group = mutableListOf<Pair<Int, Int>>()
            val ends = mutableListOf<Double>()
            fun close() {
                for ((index, lane) in group) styles[index] = Style.Filled(lane, ends.size)
                group.clear()
                ends.clear()
            }
            for (index in filled) {
                val box = placed[index]
                if (ends.isNotEmpty() && box.y >= ends.max() - 0.1) close()
                var lane = ends.indexOfFirst { it <= box.y + 0.1 }
                if (lane < 0) {
                    lane = ends.size
                    ends.add(box.bottom)
                } else {
                    ends[lane] = box.bottom
                }
                group.add(index to lane)
            }
            close()
        }

        /** Two rows can meet at one minute: an event starts at the lower row and ends at the upper one. */
        private fun y(minute: Int, points: List<Point>, startsEvent: Boolean): Double {
            val exact = points.filter { it.minute == minute }.map { it.y }
            if (exact.isNotEmpty()) return if (startsEvent) exact.max() else exact.min()
            val next = points.indexOfFirst { it.minute > minute }
            if (next < 0) return points.lastOrNull()?.y ?: 0.0
            if (next == 0) return points[0].y
            val from = points[next - 1]
            val to = points[next]
            return from.y + (to.y - from.y) * (minute - from.minute) / (to.minute - from.minute)
        }
    }
}
