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

    private class Sample(val seed: Int) {
        private val random = Random(seed)
        // Alternate controls with all non-empty combinations of independent switches.
        private val mask = if (seed % 2 == 0) 0 else 1 + (seed / 2) % ((1 shl Feature.entries.size) - 1)
        val features = Feature.entries.filter { mask and (1 shl it.ordinal) != 0 }
        val buckets = listOf("ALL") + if (features.isEmpty()) listOf("PLAIN") else features.map { it.name }
        val truth = linkedSetOf<Lesson>()
        private val cells = mutableMapOf<String, Cell>()
        private val glyphs = mutableListOf<PDFGlyph>()
        private val rules = mutableListOf<PDFRule>()
        private val count = random.nextInt(3, 9)
        private val start = 80.0 + if (Feature.UPPER_BAND in features) random.nextInt(5, 41) else 0
        private val edges = List(count) { random.nextInt(28, 71) }.runningFold(start) { y, height -> y + height }
        private val labelEnd = edges.last() + when {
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
        private fun x(column: Int) = 100.0 + column * 20
        private fun vertical(x: Double, top: Double, bottom: Double) {
            rules += PDFRule(x, top, x, bottom)
        }

        // Join touching runs to avoid scanning hundreds of redundant rules per grid lookup.
        private val lastRule = mutableMapOf<Double, Int>()
        private fun horizontal(left: Double, right: Double, y: Double) {
            val index = lastRule[y]
            if (index != null && rules[index].x2 == left) {
                rules[index] = rules[index].copy(x2 = right)
            } else {
                lastRule[y] = rules.size
                rules += PDFRule(left, y, right, y)
            }
        }

        private fun printCell(rows: IntRange, columns: IntRange, top: Double, bottom: Double) {
            val token = "L${cells.size}"
            cells[token] = Cell(rows, columns, top, bottom)
            for (row in rows) for (column in columns) {
                truth += Lesson("2_${row + 1}", column / 8 + 1, column % 8 + 1, token)
            }
            val height = minOf(6.0, (bottom - top) / 2)
            glyphs += PDFGlyph(token, (x(columns.first) + x(columns.last + 1)) / 2 - 6, (top + bottom - height) / 2, 12.0, height)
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

        fun layout(): PDFPageLayout {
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

        fun describe(kind: String, lesson: Lesson): String {
            val cell = cells[lesson.text]
            val center = x((lesson.day - 1) * 8 + lesson.period - 1) + 10
            val cuts = rules.filter { it.horizontal && center in it.x1..it.x2 }.map { it.y1 }.sorted()
            return "$kind seed=$seed $features ${lesson.group}/${lesson.day}/${lesson.period}/${lesson.text} " +
                "rows=$edges labelEnd=$labelEnd cuts=$cuts $cell"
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

    @Test
    fun compare() {
        val parsers = linkedMapOf<String, (List<PDFPageLayout>) -> PDFAnalysis>(
            "present" to { pages: List<PDFPageLayout> -> PDF239SchoolParser.parse(pages, MaterialKind.timetable, "test", "test.pdf") },
            "v0.2.1" to { pages: List<PDFPageLayout> -> TimetableParser021.parse(pages, MaterialKind.timetable, "test", "test.pdf") },
            "v0.2.2" to { pages: List<PDFPageLayout> -> TimetableParser022.parse(pages, MaterialKind.timetable, "test", "test.pdf") },
            "narrow" to { pages: List<PDFPageLayout> -> TimetableParser023Narrow.parse(pages, MaterialKind.timetable, "test", "test.pdf") },
        )
        val totals = parsers.mapValues { linkedMapOf<String, Counts>() }
        val misses = mutableListOf<String>()
        val extras = mutableListOf<String>()
        val both = parsers.mapValues { Counts() }
        val rejections = mutableListOf<String>()
        var lostFrom021 = 0
        var firstPlainFailure: Int? = null
        repeat(4000) { seed ->
            val sample = Sample(seed)
            val pages = listOf(sample.layout())
            val results = parsers.mapValues { (version, parse) ->
                val lessons = try {
                    parse(pages).lessons
                } catch (error: PDFParseError) {
                    if (version == "present") rejections += "rejected seed=$seed ${sample.features} $error"
                    null
                }
                val result = Result(sample.truth, lessons)
                for (bucket in sample.buckets) {
                    totals.getValue(version).getOrPut(bucket) { Counts() }.add(result)
                }
                result
            }
            val current = results.getValue("present")
            val previous = results.getValue("v0.2.1")
            if (!previous.rejected) {
                for ((version, result) in results) both.getValue(version).add(result)
                lostFrom021 += current.missing.count { it !in previous.missing }
            }
            if (sample.features.isEmpty() && !current.exact && firstPlainFailure == null) firstPlainFailure = seed
            for (lesson in current.missing) {
                if (misses.size == 12) break
                if (lesson !in previous.missing) misses += sample.describe("missing", lesson)
            }
            if (extras.size < 12 && !previous.rejected) {
                val oldExtras = previous.extra.toMutableList()
                for (lesson in current.extra) {
                    if (extras.size == 12) break
                    if (!oldExtras.remove(lesson)) extras += sample.describe("extra", lesson)
                }
            }
        }
        val report = buildString {
            appendLine("COMPARE|version|feature|pages|rejected|missing|extra|exact")
            for ((version, buckets) in totals) {
                for ((bucket, counts) in buckets) appendLine("COMPARE|$version|$bucket|$counts")
            }
            for ((version, counts) in both) appendLine("COMPARE|$version|READ_BY_021|$counts")
            appendLine("COMPARE|lost from 0.2.1|$lostFrom021")
            for (example in rejections + misses + extras) appendLine("COMPARE|$example")
        }
        File("build/compare.txt").writeText(report)
        print(report)
        val current = totals.getValue("present").getValue("ALL")
        val previous = totals.getValue("v0.2.1").getValue("ALL")
        assertTrue(firstPlainFailure == null, "First inexact plain page seed=$firstPlainFailure")
        assertTrue(current.missing <= previous.missing, "Missing lessons increased from ${previous.missing} to ${current.missing}")
    }
}
