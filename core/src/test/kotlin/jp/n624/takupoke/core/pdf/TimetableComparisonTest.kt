package jp.n624.takupoke.core.pdf

import java.io.File
import jp.n624.takupoke.core.materials.MaterialKind
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

class TimetableComparisonTest {
    private enum class Feature { SHIFT, JOINT_GAP, UNEVEN_BOTTOM, LOWER_BAND, LABEL_END, UPPER_BAND, NOTES, SECOND_TABLE }

    private data class Lesson(val group: String, val day: Int, val period: Int, val text: String)
    private data class Cell(val rows: IntRange, val columns: IntRange, val top: Double, val bottom: Double)

    private abstract class Drawing<F : Enum<F>>(val seed: Int) {
        protected val random = Random(seed)
        abstract val features: List<F>
        abstract fun layout(): PDFPageLayout
        protected abstract val edges: List<Double>
        protected abstract val labelEnd: Double
        protected open val origin = 100.0
        val buckets by lazy {
            listOf("ALL") + if (features.isEmpty()) listOf("PLAIN") else features.map { it.name }
        }
        val truth = linkedSetOf<Lesson>()
        private val cells = mutableMapOf<String, Cell>()
        protected val glyphs = mutableListOf<PDFGlyph>()
        protected val rules = mutableListOf<PDFRule>()
        protected fun x(column: Int) = origin + column * 20
        protected fun vertical(x: Double, top: Double, bottom: Double) {
            rules += PDFRule(x, top, x, bottom)
        }

        // Join touching runs to avoid scanning hundreds of redundant rules per grid lookup.
        private val lastRule = mutableMapOf<Double, Int>()
        protected fun horizontal(left: Double, right: Double, y: Double) {
            val index = lastRule[y]
            if (index != null && rules[index].x2 == left) {
                rules[index] = rules[index].copy(x2 = right)
            } else {
                lastRule[y] = rules.size
                rules += PDFRule(left, y, right, y)
            }
        }

        protected fun printCell(rows: IntRange, columns: IntRange, top: Double, bottom: Double) {
            val token = "L${cells.size}"
            cells[token] = Cell(rows, columns, top, bottom)
            for (row in rows) for (column in columns) {
                truth += Lesson("2_${row + 1}", column / 8 + 1, column % 8 + 1, token)
            }
            val height = minOf(6.0, (bottom - top) / 2)
            glyphs += PDFGlyph(token, (x(columns.first) + x(columns.last + 1)) / 2 - 6, (top + bottom - height) / 2, 12.0, height)
        }

        fun describe(kind: String, lesson: Lesson): String {
            val cell = cells[lesson.text]
            val center = x((lesson.day - 1) * 8 + lesson.period - 1) + 10
            val cuts = rules.filter { it.horizontal && center in it.x1..it.x2 }.map { it.y1 }.sorted()
            return "$kind seed=$seed $features ${lesson.group}/${lesson.day}/${lesson.period}/${lesson.text} " +
                "rows=$edges labelEnd=$labelEnd cuts=$cuts $cell"
        }
    }

    private class Sample(seed: Int) : Drawing<Feature>(seed) {
        // Alternate controls with all non-empty combinations of independent switches.
        private val mask = if (seed % 2 == 0) 0 else 1 + (seed / 2) % ((1 shl Feature.entries.size) - 1)
        override val features = Feature.entries.filter { mask and (1 shl it.ordinal) != 0 }
        private val count = random.nextInt(3, 9)
        private val start = 80.0 + if (Feature.UPPER_BAND in features) random.nextInt(5, 41) else 0
        override val edges = List(count) { random.nextInt(28, 71) }.runningFold(start) { y, height -> y + height }
        override val labelEnd = edges.last() + when {
            Feature.LABEL_END !in features -> 0
            random.nextBoolean() -> -random.nextInt(9, 14)
            else -> random.nextInt(1, 21)
        }
        // Shorter columns add up to eight points to the blank band.
        private val bandEnd = edges.last() + when {
            Feature.LOWER_BAND !in features -> 0
            Feature.UNEVEN_BOTTOM in features -> random.nextInt(5, 33)
            else -> random.nextInt(5, 41)
        }
        private fun drawRun(columns: IntRange, run: Int): Double {
            val left = x(columns.first)
            val right = x(columns.last + 1)
            val ys = edges.toMutableList()
            if (Feature.UNEVEN_BOTTOM in features && run != 0) {
                ys[count] -= random.nextInt(if (run == 1) 1 else 0, 9).toDouble()
            }
            // A joint spans the bottom part of one row and the top part of the next.
            val joint = if (Feature.JOINT_GAP in features && (run < 2 || random.nextInt(5) == 0)) {
                random.nextInt(1, count)
            } else -1
            if (Feature.SHIFT in features && (run == 0 || random.nextBoolean())) {
                val boundary = (1 until count).filter { it != joint }.random(random)
                val offset = random.nextInt(if (run == 0) 1 else 0, 13)
                ys[boundary] += if (random.nextBoolean()) offset.toDouble() else -offset.toDouble()
            }
            val parts = IntArray(count) { if (random.nextInt(7) == 0) random.nextInt(2, 4) else 1 }
            if (joint > 0) {
                parts[joint - 1] = 1
                parts[joint] = 1
                if (run == 1 || (run > 1 && random.nextBoolean())) {
                    parts[joint - random.nextInt(2)] = random.nextInt(2, 4)
                }
            }
            var top = ys.first()
            for (row in 0 until count) {
                for (part in 1..parts[row]) {
                    if (row + 1 == joint && part == parts[row]) continue
                    val bottom = if (part == parts[row]) {
                        ys[row + 1]
                    } else {
                        ys[row] + (ys[row + 1] - ys[row]) * part / parts[row]
                    }
                    horizontal(left, right, bottom)
                    val shared = row == joint && part == 1
                    if (shared || parts[row] > 1 || random.nextInt(4) != 0) {
                        printCell((if (shared) row - 1 else row)..row, columns, top, bottom)
                    }
                    top = bottom
                }
            }
            return if (Feature.LOWER_BAND in features) bandEnd else ys.last()
        }

        override fun layout(): PDFPageLayout {
            glyphs += PDFGlyph("令和14年度前期時間割", 200.0, 17.0, 60.0, 6.0)
            horizontal(20.0, x(40), 60.0)
            horizontal(20.0, x(40), 80.0)
            if (start > 80) horizontal(x(0), x(40), start)
            if (Feature.LOWER_BAND in features) horizontal(x(0), x(40), bandEnd)
            for (column in 0..40) {
                vertical(x(column), 60.0, 80.0)
                if (column < 40) glyphs += PDFGlyph("${column % 8 + 1}", x(column) + 8, 67.0, 4.0, 6.0)
            }
            vertical(20.0, 60.0, labelEnd)
            vertical(50.0, 60.0, labelEnd)
            vertical(x(0), 80.0, maxOf(labelEnd, bandEnd))
            for (row in 0 until count) {
                val bottom = if (row == count - 1) labelEnd else edges[row + 1]
                horizontal(20.0, x(0), bottom)
                val y = (edges[row] + bottom) / 2 - 3
                glyphs += PDFGlyph("2", 30.0, y, 4.0, 6.0)
                glyphs += PDFGlyph("${row + 1}", 70.0, y, 4.0, 6.0)
            }
            var column = 0
            var run = 0
            var previousEnd = start
            while (column < 40) {
                val width = minOf(8 - column % 8, random.nextInt(if (run == 0) 2 else 1, 4))
                val end = drawRun(column until column + width, run++)
                if (column > 0) vertical(x(column), start, maxOf(previousEnd, end))
                previousEnd = end
                column += width
            }
            vertical(x(40), start, previousEnd)
            val base = maxOf(labelEnd, bandEnd, edges.last())
            if (Feature.NOTES in features) {
                repeat(random.nextInt(1, 6)) {
                    glyphs += PDFGlyph("NOTE$it", x(random.nextInt(0, 38)), base + random.nextInt(3, 14), 30.0, 6.0)
                }
                // An open box around the notes continues the outer borders.
                if (random.nextBoolean()) {
                    vertical(x(0), base, base + 22)
                    vertical(x(40), base, base + 22)
                }
            }
            if (Feature.SECOND_TABLE in features) {
                val top = base + 24
                val rows = random.nextInt(1, 4)
                for (row in 0..rows) horizontal(20.0, x(40), top + row * 14)
                vertical(20.0, top, top + rows * 14)
                vertical(50.0, top, top + rows * 14)
                for (column in 0..40 step random.nextInt(1, 5)) vertical(x(column), top, top + rows * 14)
                vertical(x(40), top, top + rows * 14)
                for (row in 0 until rows) for (column in 0 until 40 step 4) {
                    glyphs += PDFGlyph("T$row", x(column) + 4, top + row * 14 + 4, 10.0, 6.0)
                }
            }
            return PDFPageLayout(1100.0, 800.0, glyphs, rules)
        }
    }

    private enum class Change {
        LOWER_SHIFT, VERTICAL_BREAK, MERGE_BELOW, MERGE_ABOVE, JOINT_STEP, OFF_CENTER,
        LOW, HIGH, HEADING, NOTE_BOX, FRACTIONAL, SHORT_ENDS,
    }

    private class Extended(seed: Int, override val features: List<Change>) : Drawing<Change>(seed) {
        private val fractional = Change.FRACTIONAL in features
        override val origin = if (fractional) 100.35 else 100.0
        private val header = if (fractional) 80.2 else 80.0
        private val start = header + if (Change.HEADING in features) 20 else 0
        private val low = Change.LOW in features
        private val high = Change.HIGH in features
        private val compact = if (low) listOf(26, 32, 36, 40).random(random) else 60
        private val tall = if (high) listOf(90, 108, 120).random(random) else 60
        private val middle = if (high && !low && random.nextBoolean()) tall else compact
        private val last = if (high) tall else compact
        override val edges = listOf(start, start + 60, start + 60 + middle, start + 60 + middle + last)
        private val footer = Change.NOTE_BOX in features
        // A single school-wide activity above the note is also possible when no
        // switch requires separate lower columns.
        private val fullWidth = footer && features.none {
            it == Change.LOWER_SHIFT || it == Change.VERTICAL_BREAK || it == Change.MERGE_BELOW ||
                it == Change.MERGE_ABOVE || it == Change.SHORT_ENDS || it == Change.HIGH
        } && random.nextBoolean()
        override val labelEnd = edges.last() + if (fullWidth && !low) 20 else 0
        private val protrusion = if (footer) listOf(0.2, 0.4, 0.6).random(random) else 0.0
        private val jointDay = random.nextInt(5) * 8
        private val lastJoint = !fullWidth && Change.OFF_CENTER in features && random.nextBoolean()

        private fun headings() {
            glyphs += PDFGlyph("令和14年度前期時間割", 200.0, 17.0, 60.0, 6.0)
            horizontal(20.0, x(40), header - 20)
            horizontal(20.0, x(40), header)
            for (column in 0..40) {
                vertical(x(column), header - 20, header)
                if (column < 40) glyphs += PDFGlyph("${column % 8 + 1}", x(column) + 8, header - 13, 4.0, 6.0)
            }
            if (Change.HEADING !in features) return
            val split = random.nextInt(1, 5) * 8
            val gap = x(split) + if (random.nextBoolean()) 10 else 0
            val offset = listOf(0.5, 1.0, 1.25, 1.5).random(random) * if (random.nextBoolean()) 1 else -1
            horizontal(x(0), gap - 2, start)
            horizontal(gap + 2, x(40), start + offset)
            for (day in 0 until 40 step 8) {
                glyphs += PDFGlyph(if (day == 0) "1コマ" else "1コマ目", x(day) + 2, header + 7, 16.0, 6.0)
                for (column in day + 1 until day + 8) vertical(x(column), header, start)
            }
        }

        private fun labels() {
            vertical(20.0, header, labelEnd)
            vertical(50.0, header, labelEnd)
            for (row in 0..2) {
                val bottom = if (row == 2) labelEnd else edges[row + 1]
                horizontal(20.0, x(0), bottom)
                val center = when {
                    Change.OFF_CENTER !in features -> (edges[row] + bottom) / 2
                    random.nextBoolean() -> edges[row] + random.nextInt(6, 11)
                    else -> bottom - random.nextInt(5, 10)
                }
                glyphs += PDFGlyph("2", 30.0, center - 3, 4.0, 6.0)
                glyphs += PDFGlyph("${row + 1}", 70.0, center - 3, 4.0, 6.0)
            }
        }

        // The neighbouring periods show the same subdivisions, with a separate
        // lesson in each. Only the joint pair omits the class boundary. One
        // printed token spans both periods even when the lower edge has a step.
        private fun joint(day: Int) {
            val row = if (lastJoint) 2 else 1
            val height = if (lastJoint) last else middle
            val top = edges[row - 1]
            val boundary = edges[row]
            val bottom = edges[row + 1]
            val left = day + random.nextInt(1, 6)
            val right = left + 2
            val third = fractional && height == 60 && random.nextBoolean()
            val depth = when {
                third -> 12.6
                features.isEmpty() -> height / 2.0
                height <= 40 -> listOf(10.0, 11.0, 12.0).random(random)
                fractional || Change.JOINT_STEP in features -> listOf(16.0, 17.4, 18.0, 20.0).random(random)
                else -> listOf(16.0, 18.0, 20.0, 24.0).random(random)
            }
            val cut = boundary + depth
            val step = if (Change.JOINT_STEP in features) listOf(0.5, 1.0, 1.25, 1.5).random(random) else 0.0
            val seam = x(left + 1)
            val reversed = random.nextBoolean()
            val leftCut = if (reversed) cut + step else cut
            val rightCut = if (reversed) cut else cut + step
            val next = if (third) cut + 16.8 else bottom
            for (border in listOf(left, right)) vertical(x(border), top, bottom)
            horizontal(x(day), seam, leftCut)
            horizontal(seam, x(day + 8), rightCut)
            if (step > 0) vertical(seam, cut, cut + step)
            if (third) horizontal(x(day), x(day + 8), next)
            fun neighbour(columns: IntRange, divider: Double) {
                horizontal(x(columns.first), x(columns.last + 1), boundary)
                printCell(row - 1..row - 1, columns, top, boundary)
                printCell(row..row, columns, boundary, divider)
                printCell(row..row, columns, divider, next)
                if (third) printCell(row..row, columns, next, bottom)
            }
            neighbour(day until left, leftCut)
            neighbour(right until day + 8, rightCut)
            // Centre the text in the rectangle common to both halves.
            printCell(row - 1..row, left until right, top, cut)
            printCell(row..row, left until right, cut + step, next)
            if (third) printCell(row..row, left until right, next, bottom)
        }

        private fun lowerDay(day: Int, below: Boolean, above: Boolean, common: Double) {
            val top = edges[2]
            val end = edges.last()
            val divider = top + (last * 2 / 3) + if (fractional) 0.35 else 0.0
            val left = day + random.nextInt(1, 4)
            val right = left + random.nextInt(2, 5)
            val columns = left until right
            val blank = high && !below && !above && random.nextBoolean()
            val lowerTop = if (blank) divider + last / 6 else divider
            val shifted = Change.LOWER_SHIFT in features
            val broken = Change.VERTICAL_BREAK in features
            val short = Change.SHORT_ENDS in features
            // PDFRule retains only the centreline. These ends meet the inside
            // edge of a thick stroke, independently in each direction.
            fun inset() = listOf(0.6, 0.95, 1.0, 1.05).random(random)
            val shortenX = short && random.nextBoolean()
            val shortenY = short && (!shortenX || random.nextBoolean())
            fun side(column: Int): Double {
                val x = x(column)
                val dx = if (shifted) listOf(-0.8, -0.6, 0.4, 0.6, 0.8).random(random) else 0.0
                val gap = if (broken) listOf(0.2, 0.8, 1.0, 1.6, 2.0, 3.0).random(random) else 0.0
                val stop = end - if (shortenY) inset() else 0.0
                if (shifted || broken) {
                    vertical(x, top, divider)
                    vertical(x + dx, divider + gap, stop)
                } else {
                    vertical(x, top, stop)
                }
                return x + dx
            }
            val a = side(left)
            val b = side(right)
            horizontal(x(day), a, common)
            horizontal(b, x(day + 8), common)
            printCell(2..2, day until left, top, common)
            printCell(2..2, right until day + 8, top, common)
            horizontal(minOf(a, x(left)), maxOf(b, x(right)), divider)
            if (blank) horizontal(a, b, lowerTop)
            val trim = if (shortenX) inset() else 0.0
            horizontal(a + trim, b - trim, end)
            fun part(from: Double, to: Double, separate: Boolean) {
                if (separate) {
                    for (column in columns) {
                        if (column > left) vertical(x(column), from, to)
                        printCell(2..2, column..column, from, to)
                    }
                } else {
                    printCell(2..2, columns, from, to)
                }
            }
            part(top, divider, below)
            part(lowerTop, end, above)
        }

        private fun bottom() {
            val end = edges.last()
            val below = Change.MERGE_BELOW in features
            val above = Change.MERGE_ABOVE in features
            val focus = if (lastJoint) (jointDay + 8) % 40 else random.nextInt(5) * 8
            val second = (focus + 8) % 40
            val common = when {
                features.isEmpty() || footer || lastJoint || random.nextBoolean() -> end
                else -> end - random.nextInt(3, if (last == 26) 6 else 9)
            }
            for (day in 0..40 step 8) {
                val outside = day == 0 || day == 40
                val stop = when {
                    outside && footer -> maxOf(if (day == 0) labelEnd else end, end + protrusion)
                    day == 0 -> labelEnd
                    fullWidth -> edges[2]
                    else -> common
                }
                vertical(x(day), header, stop)
            }
            if (fullWidth) {
                horizontal(x(0), x(40), end)
                printCell(2..2, 0..39, edges[2], end)
            } else {
                for (day in 0 until 40 step 8) {
                    when {
                        lastJoint && day == jointDay -> horizontal(x(day), x(day + 8), end)
                        day == focus -> lowerDay(day, below, above && !below, common)
                        below && above && day == second -> lowerDay(day, false, true, common)
                        else -> {
                            horizontal(x(day), x(day + 8), common)
                            printCell(2..2, day until day + 8, edges[2], common)
                        }
                    }
                }
            }
            if (footer) note(end)
        }

        private fun note(end: Double) {
            val top = end + listOf(0.8, 1.5, 2.0, 6.0, 14.0).random(random)
            val bottom = top + 18
            val center = x(random.nextInt(40)) + 10
            // A small hole leaves a visible double rule on either side of the
            // note. Sometimes the table's closing stroke is clipped there too.
            if (random.nextBoolean()) {
                val index = rules.indexOfLast { it.horizontal && it.y1 == end && center in it.x1..it.x2 }
                val line = rules[index]
                rules[index] = line.copy(x2 = center - 2)
                rules += line.copy(x1 = center + 2)
            }
            horizontal(x(0), center - 2, top)
            horizontal(center + 2, x(40), top)
            horizontal(x(0), x(40), bottom)
            for (column in listOf(0, 40)) vertical(x(column), top, bottom + protrusion)
            glyphs += PDFGlyph("NOTE", center - 8, top + 6, 16.0, 6.0)
        }

        override fun layout(): PDFPageLayout {
            headings()
            labels()
            for (day in 0 until 40 step 8) {
                if (day == jointDay && lastJoint) {
                    horizontal(x(day), x(day + 8), edges[1])
                    printCell(0..0, day until day + 8, start, edges[1])
                } else {
                    horizontal(x(day), x(day + 8), edges[2])
                }
                if (day == jointDay) {
                    joint(day)
                } else {
                    horizontal(x(day), x(day + 8), edges[1])
                    for (row in 0..1) printCell(row..row, day until day + 8, edges[row], edges[row + 1])
                }
            }
            bottom()
            return PDFPageLayout(1100.0, 800.0, glyphs, rules)
        }
    }

    private class Result(expected: Set<Lesson>, actual: List<PDFLesson>?) {
        val rejected = actual == null
        val missing = expected.toMutableSet()
        val extra = mutableListOf<Lesson>()
        init {
            for (entry in actual.orEmpty()) {
                val lesson = Lesson(entry.className, entry.weekday, entry.period, entry.sourceText)
                if (!missing.remove(lesson)) extra += lesson
            }
        }
        val exact = !rejected && missing.isEmpty() && extra.isEmpty()
    }

    private class Counts {
        var pages = 0
        var rejected = 0
        var missing = 0
        var extra = 0
        var exact = 0

        fun add(result: Result) {
            pages++
            if (result.rejected) rejected++
            missing += result.missing.size
            extra += result.extra.size
            if (result.exact) exact++
        }

        override fun toString() = "$pages|$rejected|$missing|$extra|$exact"
    }

    private val parsers = linkedMapOf<String, (List<PDFPageLayout>) -> PDFAnalysis>(
        "present" to { pages: List<PDFPageLayout> -> PDF239SchoolParser.parse(pages, MaterialKind.timetable, "test", "test.pdf") },
        "v0.2.1" to { pages: List<PDFPageLayout> -> TimetableParser021.parse(pages, MaterialKind.timetable, "test", "test.pdf") },
        "v0.2.2" to { pages: List<PDFPageLayout> -> TimetableParser022.parse(pages, MaterialKind.timetable, "test", "test.pdf") },
        "v0.2.3" to { pages: List<PDFPageLayout> -> TimetableParser023.parse(pages, MaterialKind.timetable, "test", "test.pdf") },
    )

    private data class Summary(val current: Counts, val oldest: Counts, val firstPlainFailure: Int?)

    private fun compareSet(
        name: String,
        samples: Sequence<Drawing<*>>,
        report: StringBuilder,
    ): Summary {
        val totals = parsers.mapValues { linkedMapOf<String, Counts>() }
        val misses = mutableListOf<String>()
        val extras = mutableListOf<String>()
        val rejections = mutableListOf<String>()
        val open = mutableListOf<Pair<Int, String>>()
        val lost = linkedMapOf<String, Int>()
        var lostFrom021 = 0
        var firstPlainFailure: Int? = null
        for (sample in samples) {
            val pages = listOf(sample.layout())
            var rejection: PDFParseError? = null
            val results = parsers.mapValues { (version, parse) ->
                val lessons = try {
                    parse(pages).lessons
                } catch (error: PDFParseError) {
                    if (version == "present") rejection = error
                    null
                }
                Result(sample.truth, lessons)
            }
            val current = results.getValue("present")
            if (!current.exact) {
                // One example per page, the simplest combinations first.
                current.missing.firstOrNull()?.let { open += sample.features.size to sample.describe("open-missing", it) }
                current.extra.firstOrNull()?.let { open += sample.features.size to sample.describe("open-extra", it) }
            }
            val previous = results.getValue("v0.2.3")
            val oldest = results.getValue("v0.2.1")
            for ((version, result) in results) {
                val buckets = totals.getValue(version)
                for (bucket in sample.buckets) {
                    buckets.getOrPut(bucket) { Counts() }.add(result)
                    val key = if (bucket == "ALL") "READ_BY_023" else "READ_BY_023/$bucket"
                    val read = buckets.getOrPut(key) { Counts() }
                    if (!previous.rejected) read.add(result)
                }
                if (!oldest.rejected) buckets.getOrPut("READ_BY_021") { Counts() }.add(result)
            }
            if (sample.features.isEmpty() && !current.exact && firstPlainFailure == null) firstPlainFailure = sample.seed
            if (!oldest.rejected) lostFrom021 += current.missing.count { it !in oldest.missing }
            // A rejection loses all true lessons previously read. False positives
            // and duplicates never offset a loss in another class or period.
            val count = if (previous.rejected) 0 else current.missing.count { it !in previous.missing }
            for (bucket in sample.buckets) lost[bucket] = lost.getOrDefault(bucket, 0) + count
            if (previous.rejected) continue
            if (current.rejected && rejections.size < 12) {
                rejections += "rejected seed=${sample.seed} ${sample.features} $rejection"
            }
            for (lesson in current.missing) {
                if (misses.size == 40) break
                if (lesson !in previous.missing) misses += sample.describe("missing", lesson)
            }
            if (extras.size < 40 && current.extra.isNotEmpty()) {
                val oldExtras = previous.extra.toMutableList()
                for (lesson in current.extra) {
                    if (extras.size == 40) break
                    if (!oldExtras.remove(lesson)) extras += sample.describe("extra", lesson)
                }
            }
        }
        with(report) {
            appendLine("COMPARE|set|$name")
            appendLine("COMPARE|version|feature|pages|rejected|missing|extra|exact")
            for ((version, buckets) in totals) {
                for ((bucket, counts) in buckets) appendLine("COMPARE|$version|$bucket|$counts")
            }
            appendLine("COMPARE|lost from 0.2.1|$lostFrom021")
            for ((bucket, count) in lost) appendLine("COMPARE|lost from 0.2.3|$bucket|$count")
            for (example in rejections + misses + extras + open.sortedBy { it.first }.take(60).map { it.second }) appendLine("COMPARE|$example")
        }
        return Summary(
            totals.getValue("present").getValue("ALL"),
            totals.getValue("v0.2.1").getValue("ALL"),
            firstPlainFailure,
        )
    }

    private fun extendedSamples() = sequence {
        val switches = Change.entries
        // Equal numbers of individual and combined changes, plus independent controls.
        val half = 170 * switches.size
        repeat(half) { i -> yield(Extended(4000 + i, listOf(switches[i % switches.size]))) }
        repeat(half) { i ->
            val seed = 4000 + half + i
            val changes = switches.shuffled(Random(seed)).take(2 + i % (switches.size - 1))
            yield(Extended(seed, changes))
        }
        repeat(40) { yield(Extended(4000 + 2 * half + it, emptyList())) }
    }

    @Test
    fun compare() {
        val report = StringBuilder()
        val original = compareSet("original", (0 until 4000).asSequence().map { Sample(it) }, report)
        val extended = compareSet("extended", extendedSamples(), report)
        File("build/compare.txt").writeText(report.toString())
        print(report)
        assertTrue(original.firstPlainFailure == null, "First inexact original plain page seed=${original.firstPlainFailure}")
        assertTrue(extended.firstPlainFailure == null, "First inexact extended plain page seed=${extended.firstPlainFailure}")
        assertTrue(
            original.current.missing <= original.oldest.missing,
            "Missing lessons increased from ${original.oldest.missing} to ${original.current.missing}",
        )
    }
}
