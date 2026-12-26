package jp.n624.takupoke.core.pdf

import java.time.Instant
import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDFParseError.Branch
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import jp.n624.takupoke.core.special.PDF239SpecialScheduleParser
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.special.periodAnnotationPattern
import kotlin.math.abs
import kotlin.math.floor

/** Parses the one-page weekly timetable. School events come from the API, not from a PDF. */
object PDF239SchoolParser {
    const val maximumRecords = PDFSchoolParser.maximumRecords
    private val schoolYear = Regex("令和([0-9]{1,2})年度")
    private val classLabel = Regex("[1-9]|[A-Z]{2,8}")
    private val gradeLabel = Regex("[1-9]|AI")

    fun key(value: String): String = PDFSchoolParser.key(value)

    fun parse(pages: List<PDFPageLayout>, kind: MaterialKind, digest: String, name: String, check: () -> Unit = {}): PDFAnalysis {
        if (kind != MaterialKind.timetable || pages.isEmpty() || pages.size > 12) {
            throw PDFParseError(Code.unsupported, branch = Branch.b369)
        }
        requireBounded(pages, check)
        val page = pages.first()
        val heading = key(PDF239Grid.rows(page.glyphs.filter { it.cy < page.height / 8 }).joinToString("") { it.text() })
        val era = schoolYear.find(heading)?.groupValues?.get(1)?.toInt() ?: 0
        if (era == 0) throw PDFParseError(Code.unsupported, page = 1, stage = Stage.yearHeading, branch = Branch.b367)
        val firstTerm = "前期" in heading
        if (pages.size != 1 || "時間割" !in heading || firstTerm == ("後期" in heading)) {
            throw PDFParseError(Code.unsupported, page = 1, stage = Stage.documentHeading, branch = Branch.b365)
        }
        val (lessons, provenSlots) = try {
            timetable(page, check)
        } catch (error: PDFParseError) {
            throw error.copy(page = 1)
        }
        check()
        return PDFAnalysis(
            version = PDFAnalysis.currentVersion(kind),
            kind = kind,
            sourceDigest = digest,
            sourceName = name,
            parsedAt = Instant.now(),
            schoolYear = 2018 + era,
            term = if (firstTerm) "前期" else "後期",
            lessons = lessons,
            events = emptyList(),
            notices = listOf(
                "PDFの記載名を解析結果として保存しています。正式名称の対応は表示時に適用します。",
                "適用開始日・終了日はPDFの学期名から推測していません。時間割変更は日付ごとの表示時に反映します。",
            ),
            strictTimetableSlots = provenSlots,
        )
    }

    private fun requireBounded(pages: List<PDFPageLayout>, check: () -> Unit) = pages.forEachIndexed { index, page ->
        check()
        fun finite(vararg values: Double) = values.all { it.isFinite() }
        val size = finite(page.width, page.height) && page.width > 0 && page.height > 0 && page.width <= 5000 && page.height <= 5000
        val glyphs = page.glyphs.size in 1..100_000 && page.glyphs.all {
            finite(it.x, it.y, it.width, it.height) && it.width >= 0 && it.height >= 0 && it.text.encodeToByteArray().size <= 64
        }
        val lines = page.lines.size <= 100_000 && page.lines.all { finite(it.x1, it.y1, it.x2, it.y2) }
        val arrows = page.arrows.orEmpty().let { list ->
            list.size <= 1000 && list.all { finite(it.x, it.top, it.bottom) && it.top < it.bottom }
        }
        if (!size || !glyphs || !lines || !arrows) throw PDFParseError(Code.limit, page = index + 1, branch = Branch.b368)
    }

    /** The lessons, and every physical slot that was read; the slots are null when a part of a row was not read. */
    fun timetable(page: PDFPageLayout, check: () -> Unit = {}): Pair<List<PDFLesson>, List<PDFTimetableSlot>?> {
        val grid = PDF239Grid(page)
        val header = PDF239Grid.rows(page.glyphs.filter { it.cy < page.height / 5 })
            .filter { key(it.text()) == "12345678".repeat(5) }.singleOrNull()
        if (header == null || header.size != 40) {
            throw PDFParseError(Code.unsupported, page = 1, stage = Stage.periodHeading, branch = Branch.b380)
        }
        val first = grid.box(header[0].cx, header[0].cy)
        val rightEdge = try {
            grid.box(header.last().cx, header.last().cy).right
        } catch (_: PDFParseError) {
            null
        }
        val classBox = grid.box(first.left - 2, first.bottom + 20)
        // A lower table can reuse the right border without a grade and class column beside it.
        val verticals = page.lines.filter { it.vertical }
        val bodyBottom = minOf(
            verticals.filter { abs(it.x1 - classBox.right) < 0.3 }.maxOfOrNull { it.y2 }
                ?: throw PDFParseError(Code.unsupported, page = 1, stage = Stage.gridColumn, branch = Branch.b379),
            verticals.filter { classBox.left - 2 < it.x1 && it.x1 < classBox.right }.maxOf { it.y2 },
            verticals.filter { it.x1 < classBox.left - 2 }.maxOfOrNull { it.y2 } ?: page.height,
        )
        val classRows = PDF239Grid.rows(
            page.glyphs.filter { classBox.left < it.cx && it.cx < classBox.right && it.cy > first.bottom && it.cy < bodyBottom },
        )
        val output = mutableListOf<LessonCell>()
        var lessonCount = 0
        val classes = mutableSetOf<String>()
        val provenSlots = mutableListOf<PDFTimetableSlot>()
        var fullScopeProven = true
        for ((classIndex, glyphs) in classRows.withIndex()) {
            check()
            val y = glyphs.sumOf { it.cy } / glyphs.size
            val name = className(grid, classBox, glyphs, y)
            if (!classes.add(name)) throw PDFParseError(Code.ambiguous, page = 1, stage = Stage.duplicateClass, branch = Branch.b376)
            val classCell = grid.box((classBox.left + classBox.right) / 2, y)
            val row = if (classIndex == 0 && rightEdge != null) {
                val belowPeriods = if (classCell.top < header[0].cy) classCell.copy(top = first.bottom) else classCell
                firstLessonRow(grid, belowPeriods, header, rightEdge, glyphs.minOf { it.y })
            } else classCell
            val last = classIndex == classRows.lastIndex
            val lastRows = if (last) lastLessonRows(grid, row, header, y) else null
            val regions = mutableSetOf<PDFBox>()
            for ((column, heading) in header.withIndex()) {
                check()
                val slot = PDFParseError.Cell(classIndex + 1, column / 8 + 1, column % 8 + 1)
                val periodRow = lastRows?.get(column) ?: row
                val regionsInPeriod = cells(grid, periodRow, heading.cx)
                regions += regionsInPeriod
                // A blank band below the class label is not a part of the row.
                val boxes = if (last) {
                    regionsInPeriod.dropLastWhile { it.top >= row.bottom - 1 && grid.glyphs(it).isEmpty() }
                } else regionsInPeriod
                for (box in boxes) {
                    val entries = lessons(grid, box, name, slot)
                    if (entries.isEmpty()) continue
                    lessonCount += entries.size
                    if (lessonCount > maximumRecords) throw PDFParseError(Code.limit, branch = Branch.b371)
                    output += LessonCell(column, box, periodRow, boxes, entries)
                }
            }
            fullScopeProven = fullScopeProven && rightEdge != null && provenSlots.size <= maximumRecords - header.size &&
                coversFullRow(row, classBox.right, rightEdge, regions)
            provenSlots += header.indices.map { PDFTimetableSlot(name, it / 8 + 1, it % 8 + 1) }
        }
        if (classes.isEmpty() || output.isEmpty()) throw PDFParseError(Code.unsupported, page = 1, branch = Branch.b370)
        val claims = output.groupBy { it.column to it.box }
        val lessons = output.filterNot { it.isSpillover(claims.getValue(it.column to it.box)) }.flatMap { it.entries }
        return lessons to provenSlots.takeIf { fullScopeProven }
    }

    private class LessonCell(
        val column: Int, val box: PDFBox, val row: PDFBox, boxes: List<PDFBox>, val entries: List<PDFLesson>,
    ) {
        private val height = row.bottom - row.top
        private val overlap = minOf(row.bottom, box.bottom) - maxOf(row.top, box.top)
        private val coversHalf = overlap * 2 >= height || overlap * 2 >= box.bottom - box.top

        /** Whether this is about as high as the other parts of a divided row, so that a joint lesson can belong here. */
        private val isPart: Boolean = boxes.size > 2 &&
            boxes.filter { it != box && it.top >= row.top - 1 && it.bottom <= row.bottom + 1 }
                .any { overlap * 4 >= (it.bottom - it.top) * 3 }

        /**
         * Reaches in only because the class and lesson lines differ, while the adjacent class keeps the lesson.
         * The limit stays below a third, which a joint lesson can fill in a row with one other lesson,
         * and allows for lines that are drawn slightly apart.
         */
        fun isSpillover(claims: List<LessonCell>): Boolean = !coversHalf && !isPart && (overlap + 0.3) * 10 < height * 3 && claims.any {
            it.coversHalf && (row.bottom == it.row.top || row.top == it.row.bottom)
        }
    }

    /** A supplementary band can be blank or contain period headings across multiple days. */
    private fun firstLessonRow(grid: PDF239Grid, row: PDFBox, header: List<PDFGlyph>, right: Double, labelTop: Double): PDFBox {
        val rules = grid.page.lines.filter { it.horizontal && row.top + 0.3 < it.y1 && it.y1 < labelTop }
        val bottom = rules.filter {
            it.x1 <= row.right + 3 && it.x2 > row.right
        }.minOfOrNull { it.y1 } ?: return row
        var reached = row.right
        for (rule in rules.filter { abs(it.y1 - bottom) <= 0.5 }.sortedBy { it.x1 }) {
            // Clipped strokes can leave small gaps in the rule.
            if (rule.x1 <= reached + 3) reached = maxOf(reached, rule.x2)
        }
        if (reached < right - 3) return row
        // Some exports start the lesson columns below an empty band shared with the class label.
        if (grid.page.glyphs.none { it.cx in row.right..right && it.cy in row.top..bottom }) {
            val divided = grid.page.lines.any {
                it.vertical && row.right + 0.8 < it.x1 && it.x1 < right - 0.8 && it.y1 < bottom - 0.8 && it.y2 > row.top + 0.8
            }
            return if (divided) row else row.copy(top = bottom)
        }
        val labels = PDF239SpecialScheduleParser.runs(grid.glyphs(PDFBox(row.right, row.top, right, bottom)))
        if (labels.any { !periodAnnotationPattern.matches(it.text) }) return row
        val days = labels.map { label -> header.indices.minBy { abs(header[it].cx - label.cx) } / 8 }
        return if (days.distinct().size > 1) row.copy(top = bottom) else row
    }

    private fun lastLessonRows(grid: PDF239Grid, row: PDFBox, header: List<PDFGlyph>, labelY: Double): List<PDFBox> {
        fun rules(x: Double) = grid.page.lines.asSequence()
            .filter { it.horizontal && it.x1 - 0.5 <= x && x <= it.x2 + 0.5 && it.y1 > labelY }
            .map { it.y1 }
        val bottoms = header.map { rules(it.cx).minOrNull() ?: row.bottom }
        val common = bottoms.sorted()[bottoms.size / 2]
        return bottoms.mapIndexed { column, first ->
            // Below the common rule, only a lesson beside the class label still belongs to the row.
            val beyond = first >= common
            if (first == row.bottom || beyond && first > row.bottom - 2) return@mapIndexed row.copy(bottom = first)
            val x = header[column].cx
            detachedBelow(grid, x, rules(x).filter { it <= maxOf(common, row.bottom) + 0.8 }.sorted().toList())
                ?.let { return@mapIndexed row.copy(bottom = it) }
            // Keep blank subdivisions down to the shared rule, even with separately drawn cell borders.
            val shared = rules(x).any { abs(it - common) <= 0.8 }
            // The class label ends there too, so a merged subdivision still belongs to the row.
            if (shared && abs(common - row.bottom) <= 0.8) return@mapIndexed row.copy(bottom = common)
            val period = try {
                grid.column(x, labelY)
            } catch (_: PDFParseError) {
                return@mapIndexed row.copy(bottom = first)
            }
            // A separate box may start exactly where this period ends.
            fun continues(edge: Double) = grid.page.lines.any {
                it.vertical && it.x1 == edge && (it.y1 < first || shared && it.y1 <= first + 0.8) && it.y2 > first
            }
            if (!continues(period.left) || !continues(period.right)) return@mapIndexed row.copy(bottom = first)
            fun reaches(bottom: Double) = listOf(period.left, period.right).all { edge ->
                grid.page.lines.any { it.vertical && it.x1 == edge && it.y1 < bottom && it.y2 >= bottom - 1 }
            }
            // Neighbouring columns can end higher, but anything clearly below them and the class label is a separate box.
            val limit = if (shared || beyond) row.bottom + 0.8 else maxOf(common + 10, row.bottom + 0.8)
            val candidates = rules(x).filter { it > first && it <= limit && reaches(it) }.sorted().toList()
            val lowest = candidates.lastOrNull()
                ?.let { end -> grid.glyphs(period.copy(top = first, bottom = end)).maxOfOrNull { it.cy } }
            val bottom = candidates.firstOrNull { lowest != null && it > lowest }
            if (shared && reaches(common)) return@mapIndexed row.copy(bottom = maxOf(common, bottom ?: first))
            if (bottom != null) return@mapIndexed row.copy(bottom = bottom)
            if (beyond) return@mapIndexed row.copy(bottom = first)
            // A lesson cell can start above the end of the class label and close below it.
            val straddling = if (row.bottom - first < 2) null else try {
                grid.box(x, (first + row.bottom) / 2).takeIf { grid.glyphs(it).isNotEmpty() }
            } catch (_: PDFParseError) {
                null
            }
            row.copy(bottom = straddling?.let { minOf(it.bottom, row.bottom) } ?: first)
        }
    }

    /**
     * The rule above a blank strip that separates another box from the lessons. Both side borders stop there,
     * and nothing beside the box starts at the same height, as the cells below a merged blank part would.
     */
    private fun detachedBelow(grid: PDF239Grid, x: Double, cuts: List<Double>): Double? =
        cuts.zipWithNext().firstOrNull { (top, bottom) ->
            // The grid lets each border reach 0.8 points further than it is drawn.
            if (bottom - top <= 1.6) return@firstOrNull false
            try {
                val strip = grid.box(x, (top + bottom) / 2)
                val lower = grid.box(x, bottom + 1)
                val besides = listOf(lower.left - 1, lower.right + 1)
                strip.left < lower.left - 0.5 && lower.right + 0.5 < strip.right &&
                    grid.glyphs(strip.copy(left = lower.left, right = lower.right)).isEmpty() &&
                    grid.page.lines.none { rule ->
                        rule.horizontal && abs(rule.y1 - bottom) <= 0.8 && besides.any { rule.x1 <= it && it <= rule.x2 }
                    }
            } catch (_: PDFParseError) {
                false
            }
        }?.first

    private fun className(grid: PDF239Grid, classBox: PDFBox, glyphs: List<PDFGlyph>, y: Double): String {
        val label = key(glyphs.text())
        if (!classLabel.matches(label)) {
            throw PDFParseError(Code.ambiguous, page = 1, stage = Stage.classLabel, branch = Branch.b378)
        }
        val grade = key(grid.text(grid.box(classBox.left - 2, y)).joinToString(""))
        if (!gradeLabel.matches(grade)) {
            throw PDFParseError(Code.ambiguous, page = 1, stage = Stage.gradeLabel, branch = Branch.b377)
        }
        return ChangeNormalizer.canonicalClassName(grade + "_" + label)
    }

    /** The cells of one period column inside a class row, split at every horizontal rule. */
    private fun cells(grid: PDF239Grid, row: PDFBox, x: Double): List<PDFBox> {
        val cuts = grid.page.lines
            .filter { it.horizontal && it.x1 - 0.5 <= x && x <= it.x2 + 0.5 && row.top + 1 < it.y1 && it.y1 < row.bottom - 1 }
            .map { floor(it.y1 * 100 + 0.5) / 100 }.toSortedSet()
        return (listOf(row.top) + cuts + listOf(row.bottom)).zipWithNext()
            .filter { (top, bottom) -> bottom - top >= 2 }
            .map { (top, bottom) -> grid.box(x, (top + bottom) / 2) }.distinct()
    }

    private fun lessons(grid: PDF239Grid, box: PDFBox, className: String, slot: PDFParseError.Cell): List<PDFLesson> {
        val lines = try {
            grid.timetableText(box)
        } catch (error: PDFParseError) {
            val located = error.stage == Stage.fragmentOverlap || error.stage == Stage.fragmentAlignment
            throw error.copy(cell = slot, geometry = if (located) PDFCellGeometryDiagnostic.of(grid.glyphs(box), box) else null)
        }
        if (lines.isEmpty()) return emptyList()
        fun ambiguous(stage: Stage, branch: Branch): Nothing =
            throw PDFParseError(Code.ambiguous, page = 1, stage = stage, cell = slot.copy(detectedLines = lines.size), branch = branch)
        if (lines.sumOf { it.encodeToByteArray().size } > 4096) throw PDFParseError(Code.limit, page = 1, branch = Branch.b375)
        if (lines.size > 3 || lines[0].isEmpty()) ambiguous(Stage.lessonLines, Branch.b374)
        val fields = lines + List(3 - lines.size) { "" }
        val parts = fields.map { it.replace('･', '・').split('・') }
        val parallel = lines.size == 3 && parts.all { it.size == 2 }
        if (parts[0].size > 1 && parts[1].size > 1 && !parallel) ambiguous(Stage.parallelLessons, Branch.b373)
        if (parallel && parts[0].any { it.isEmpty() }) ambiguous(Stage.emptySubject, Branch.b372)
        val variants = if (parallel) (0..1).map { index -> parts.map { it[index] } } else listOf(fields)
        return variants.map { (subject, teacher, room) ->
            PDFLesson(
                className = className,
                weekday = slot.weekday,
                period = slot.period,
                names = TimetableLessonNames(subject, teacher, PDF239TimetableRoomText.collapsingRepeatedVoicingMarks(room)),
                sourceText = lines.joinToString("\n"),
                page = 1,
            )
        }
    }

    /** True when the cells cover the whole row: a gap that was not read cannot prove an empty slot. */
    fun coversFullRow(row: PDFBox, left: Double, right: Double, regions: Set<PDFBox>): Boolean {
        val tolerance = 0.3
        val valid = left < right && row.top < row.bottom && regions.size in 1..512 && regions.all {
            it.top < it.bottom && it.left < it.right && it.top >= row.top - tolerance && it.bottom <= row.bottom + tolerance &&
                it.left >= left && it.right <= right
        }
        if (!valid) return false
        val inside = regions.flatMap { listOf(it.top, it.bottom) }.filter { row.top < it && it < row.bottom }
        val edges = (listOf(row.top, row.bottom) + inside).toSortedSet().toList()
        val ordered = regions.sortedWith(compareBy({ it.left }, { it.right }))
        return edges.zipWithNext().all { (top, bottom) ->
            val columns = ordered.filter { it.top <= top && it.bottom >= bottom }
            columns.isNotEmpty() && columns.first().left == left && columns.last().right == right &&
                columns.zipWithNext().all { (a, b) -> a.right == b.left }
        }
    }

    fun rightTableEdge(page: PDFPageLayout, row: PDFBox, lastHeading: Double): Double? = page.lines
        .filter { it.vertical && it.x1 > lastHeading && it.y1 <= row.top + 0.3 && it.y2 >= row.bottom - 0.3 }
        .maxOfOrNull { it.x1 }
}

object PDF239TimetableRoomText {
    /** Some PDFs draw a halfwidth voicing mark twice ("ｶﾞﾞ"). Only the repetition after a kana is dropped. */
    fun collapsingRepeatedVoicingMarks(room: String): String {
        val output = StringBuilder()
        var afterKana = false
        var repeatedMark: Char? = null
        for (character in room) {
            if (character == '\uFF9E' || character == '\uFF9F') {
                if (!afterKana && repeatedMark == character) continue
                repeatedMark = character.takeIf { afterKana }
                afterKana = false
            } else {
                afterKana = character in '\uFF66'..'\uFF9D'
                repeatedMark = null
            }
            output.append(character)
        }
        return output.toString()
    }
}
