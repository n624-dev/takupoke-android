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
        val glyphs = page.glyphs.size in 1..100_000 && page.glyphs.withIndex().all { (i, glyph) ->
            if (i % 256 == 0) check()
            finite(glyph.x, glyph.y, glyph.width, glyph.height) && glyph.width >= 0 && glyph.height >= 0 &&
                glyph.text.encodeToByteArray().size <= 64
        }
        val lines = page.lines.size <= 100_000 && page.lines.withIndex().all { (index, line) ->
            if (index % 256 == 0) check()
            finite(line.x1, line.y1, line.x2, line.y2)
        }
        val arrows = page.arrows.orEmpty().let { list ->
            list.size <= 1000 && list.all { finite(it.x, it.top, it.bottom) && it.top < it.bottom }
        }
        if (!size || !glyphs || !lines || !arrows) throw PDFParseError(Code.limit, page = index + 1, branch = Branch.b368)
    }

    /** The lessons, and every physical slot that was read; the slots are null when a part of a row was not read. */
    fun timetable(page: PDFPageLayout, check: () -> Unit = {}): Pair<List<PDFLesson>, List<PDFTimetableSlot>?> {
        val grid = PDF239Grid(page, check)
        val header = PDF239Grid.rows(page.glyphs.filter { it.cy < page.height / 5 })
            .filter { key(it.text()) == "12345678".repeat(5) }.singleOrNull()
        if (header == null || header.size != 40) {
            throw PDFParseError(Code.unsupported, page = 1, stage = Stage.periodHeading, branch = Branch.b380)
        }
        val first = grid.box(header[0].cx, header[0].cy)
        val rightEdge = try {
            grid.box(header.last().cx, header.last().cy).right
        } catch (error: PDFParseError) {
            if (error.code != Code.unsupported) throw error
            null
        }
        val classBox = grid.box(first.left - 2, first.bottom + 20)
        // A lower table can reuse the right border without a grade and class column beside it.
        val verticals = page.lines.filter {
            grid.inspect()
            it.vertical
        }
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
            val band = if (classIndex == 0 && rightEdge != null) {
                val belowPeriods = if (classCell.top < header[0].cy) classCell.copy(top = first.bottom) else classCell
                headingBand(grid, belowPeriods, header, rightEdge, glyphs.minOf { it.y }) ?: Band(belowPeriods)
            } else Band(classCell)
            val row = band.row
            val last = classIndex == classRows.lastIndex
            val regions = mutableSetOf<PDFBox>()
            val periods = header.mapIndexed { column, heading ->
                check()
                val top = band.tops?.get(column)
                val local = row.copy(top = top ?: row.top)
                val boxes = if (last) lastCells(grid, local, heading.cx, header, check)
                    else cells(grid, local, heading.cx)
                // A clipped heading rule can leave the annotations inside the first physical box.
                if (top == null) boxes else boxes.map { it.copy(top = maxOf(top, it.top)) }
            }
            // A blank strip shared by the whole table is outside the period rows. A blank
            // subdivision in just one column still contributes to its class height.
            val closing = periods.first().lastOrNull()?.bottom
            val blankBand = last && closing != null && periods.all {
                it.size > 1 && abs(it.last().bottom - closing) <= halfStroke && grid.glyphs(it.last()).isEmpty()
            }
            for ((column, physical) in periods.withIndex()) {
                check()
                val slot = PDFParseError.Cell(classIndex + 1, column / 8 + 1, column % 8 + 1)
                val boxes = if (blankBand) physical.dropLast(1) else physical
                regions += boxes
                // Measure the share against this period's connected cells. Coverage
                // still uses the label, so an uneven end cannot prove a blank.
                // An empty box below the label is no part of the class height.
                val occupied = boxes.lastOrNull { grid.glyphs(it).isNotEmpty() }?.bottom ?: row.bottom
                val periodRow = if (last && boxes.isNotEmpty()) {
                    row.copy(bottom = minOf(boxes.last().bottom, maxOf(row.bottom, occupied)))
                } else row
                for (box in boxes) {
                    val entries = lessons(grid, box, name, slot)
                    if (entries.isEmpty()) continue
                    lessonCount += entries.size
                    if (lessonCount > maximumRecords) throw PDFParseError(Code.limit, branch = Branch.b371)
                    output += LessonCell(lessonBounds(grid, box), box, header[column].cx, periodRow, boxes, entries)
                }
            }
            fullScopeProven = fullScopeProven && !band.inferred && rightEdge != null && provenSlots.size <= maximumRecords - header.size &&
                coversFullRow(row, classBox.right, rightEdge, regions)
            provenSlots += header.indices.map { PDFTimetableSlot(name, it / 8 + 1, it % 8 + 1) }
        }
        if (classes.isEmpty() || output.isEmpty()) throw PDFParseError(Code.unsupported, page = 1, branch = Branch.b370)
        // Only claims with the same outside borders, divider and printed content can
        // describe the same lesson. A vertical separator makes two independent groups.
        val claims = output.groupBy { it.bounds to it.entries.first().sourceText }
        val rejected = mutableSetOf<LessonCell>()
        for (group in claims.values) {
            check()
            for (members in group.groupBy { it.row.top }.values) {
                if (members.all { it.isSpillover(group, grid, header) }) rejected += members
            }
        }
        return output.filterNot { it in rejected }.flatMap { it.entries } to provenSlots.takeIf { fullScopeProven }
    }

    private const val epsilon = 1e-7
    private const val displacement = 1.5

    /** Follow adjacent pieces of the same divider, including pieces between period centres. */
    private fun lessonBounds(grid: PDF239Grid, box: PDFBox): PDFBox {
        fun boundary(y: Double, upper: Boolean): Double {
            val parts = grid.rules(y - displacement, y + displacement).filter {
                grid.inspect()
                it.x1 < box.right - 0.8 && it.x2 > box.left + 0.8
            }
            if (parts.size < 2) return y
            // Walk along the divider, including steps that lie entirely between
            // the period centres. Parallel strokes are not adjoining fragments.
            var end = Double.NEGATIVE_INFINITY
            var extent = y
            var includesBoundary = false
            for (part in parts.sortedWith { a, b ->
                grid.inspect()
                a.x1.compareTo(b.x1)
            }) {
                grid.inspect()
                if (abs(part.x1 - end) > 0.8) {
                    if (includesBoundary) return extent
                    extent = y
                }
                includesBoundary = includesBoundary || part.y1 == y
                extent = if (upper) minOf(extent, part.y1) else maxOf(extent, part.y1)
                end = part.x2
            }
            return if (includesBoundary) extent else y
        }
        return box.copy(top = boundary(box.top, true), bottom = boundary(box.bottom, false))
    }

    private class LessonCell(
        val bounds: PDFBox, private val box: PDFBox, private val x: Double,
        val row: PDFBox, boxes: List<PDFBox>, val entries: List<PDFLesson>,
    ) {
        private val height = row.bottom - row.top
        private val overlap = minOf(row.bottom, bounds.bottom) - maxOf(row.top, bounds.top)
        private val coversHalf = overlap * 2 + epsilon >= minOf(height, bounds.bottom - bounds.top)
        private val isPart = boxes.size > 2 && boxes.any {
            it != box && it.top >= row.top - 1 && it.bottom <= row.bottom + 1 &&
                overlap * 4 + epsilon >= (it.bottom - it.top) * 3
        }

        fun isSpillover(claims: List<LessonCell>, grid: PDF239Grid, header: List<PDFGlyph>): Boolean {
            // Equal parts of a divided row are drawn on purpose, also beside other joint lessons.
            if (coversHalf || isPart) return false
            val neighbour = claims.firstOrNull {
                it.coversHalf && (abs(row.bottom - it.row.top) < epsilon || abs(row.top - it.row.bottom) < epsilon)
            } ?: return false
            val fromAbove = neighbour.row.top < row.top
            val boundary = if (fromAbove) row.top else row.bottom
            val divider = if (fromAbove) box.bottom else box.top
            // A divider beside a period that also draws the class boundary splits
            // that class. Without the boundary, separate cells sharing one line
            // instead show that the class line itself has moved.
            val run = grid.dividerRun(divider, x)
            if (run != null) {
                var displaced = false
                for (heading in header) {
                    if (heading.cx in box.left..box.right || heading.cx !in run) continue
                    if (grid.hasRule(heading.cx, boundary)) return false
                    displaced = true
                }
                if (displaced) return true
            }
            return (overlap + 0.3) * 10 + epsilon < height * 3
        }
    }

    private class Band(val row: PDFBox, val tops: List<Double>? = null, val inferred: Boolean = false)

    /** Use the first boundary under the annotations in each column. Later lesson
     * dividers must never fill a missing section of the heading rule. */
    private fun headingBand(grid: PDF239Grid, row: PDFBox, header: List<PDFGlyph>, right: Double, labelTop: Double): Band? {
        val rules = grid.rules(row.top + 0.3, labelTop).filter {
            grid.inspect()
            it.x2 > row.right && it.x1 < right
        }
        val first = rules.firstOrNull()?.y1 ?: return null
        val glyphs = grid.glyphs(PDFBox(row.right, row.top, right, first))
        if (glyphs.isEmpty()) {
            var reached = row.right
            for (rule in rules.filter { it.y1 <= first + 0.5 }.sortedBy { it.x1 }) {
                if (rule.x1 <= reached + 3) reached = maxOf(reached, rule.x2)
            }
            if (reached < right - 3) return null
            val divided = grid.page.lines.any {
                grid.inspect()
                it.vertical && row.right + 0.8 < it.x1 && it.x1 < right - 0.8 && it.y1 < first - 0.8 && it.y2 > row.top + 0.8
            }
            if (divided) return null
            return Band(row.copy(top = first))
        }
        val labels = PDF239SpecialScheduleParser.runs(glyphs)
        if (labels.any { !periodAnnotationPattern.matches(it.text) }) return null
        val days = labels.map { label -> header.indices.minBy { abs(header[it].cx - label.cx) } / 8 }
        if (days.distinct().size < 2) return null
        val local = header.map { heading ->
            rules.firstOrNull {
                grid.inspect()
                it.y1 <= first + displacement && heading.cx in it.x1..it.x2
            }?.y1
        }
        if (local.indices.filter { local[it] != null }.map { it / 8 }.distinct().size < 2) return null
        val last = local.filterNotNull().maxOrNull() ?: return null
        // Text between displaced strokes can be the first lesson. Never move
        // its top below that text just to match a neighbouring segment.
        if (grid.glyphs(PDFBox(row.right, first, right, last)).isNotEmpty()) return null
        return Band(row.copy(top = first), local.map { it ?: first }, inferred = null in local)
    }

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

    private fun cuts(grid: PDF239Grid, x: Double, top: Double, bottom: Double) = sequence {
        var previous = top + 1
        for (rule in grid.rules(top, bottom)) {
            grid.inspect()
            if (rule.y1 > previous && rule.x1 - 0.5 <= x && x <= rule.x2 + 0.5) {
                previous = rule.y1
                yield(previous)
            }
        }
    }

    private fun cells(grid: PDF239Grid, row: PDFBox, x: Double): List<PDFBox> {
        val edges = cuts(grid, x, row.top, row.bottom).filter { it < row.bottom - 1 }
        return (sequenceOf(row.top) + edges + sequenceOf(row.bottom)).zipWithNext()
            .filter { (top, bottom) -> bottom - top + epsilon >= 2 }
            .map { (top, bottom) -> grid.box(x, (top + bottom) / 2) }.distinct().toList()
    }

    // Thin painted rectangles are represented by their centre lines (up to 2.1 pt wide).
    private const val halfStroke = 1.05

    private fun continuesBeside(grid: PDF239Grid, box: PDFBox, y: Double): Boolean =
        grid.rules(y - 0.8, y + 0.8).any {
            grid.inspect()
            box.left - 1 in it.x1..it.x2 || box.right + 1 in it.x1..it.x2
        }

    /** Walk from the class top. At a merge the outside edges of the *lower* region
     * continue from above, even though an interior period separator ends there. */
    private fun lastCells(
        grid: PDF239Grid, row: PDFBox, x: Double, header: List<PDFGlyph>, check: () -> Unit,
    ): List<PDFBox> {
        val result = mutableListOf<PDFBox>()
        var top = row.top
        for (bottom in cuts(grid, x, row.top, grid.page.height)) {
            grid.inspect()
            if (bottom - top + epsilon < 2) {
                top = bottom
                continue
            }
            check()
            val inside = minOf(bottom, row.bottom) - top
            val y = if (inside >= 2) top + inside / 2 else (top + bottom) / 2
            val previous = result.lastOrNull()
            val box = if (previous == null) grid.box(x, y) else {
                val column = grid.columnOrNull(x, y) ?: break
                column.copy(top = top, bottom = bottom)
            }
            val sides = listOf(box.left, box.right)
            val spansTable = box.left < header.first().cx && box.right > header.last().cx
            if (previous != null) {
                if (spansTable) break
                // A split after a merged strip has a matching divider beside the
                // new cell. An isolated restart with its own top is a separate box.
                val beside = continuesBeside(grid, box, top)
                val connected = sides.all { edge ->
                    val above = grid.border(edge, top - halfStroke, top - halfStroke)
                    val end = minOf(bottom, row.bottom).coerceAtLeast(y)
                    val below = grid.connectedBorder(edge, top, end - halfStroke - epsilon)
                    below && (above || beside)
                }
                if (!connected || top > previous.bottom + epsilon && !beside) break
            }
            if (bottom > row.bottom + epsilon) {
                // A missing cut at the period centre cannot join a spanning footer
                // to a row whose neighbouring rules and period borders end together.
                val crossing = sides.all {
                    grid.border(it, row.bottom - halfStroke, row.bottom + halfStroke) &&
                        grid.connectedBorder(it, row.bottom, bottom - halfStroke - epsilon)
                }
                val shared = continuesBeside(grid, box, bottom)
                // An isolated subdivision below a short label needs both sides
                // continuing through its top, not a new box starting there.
                if (top >= row.bottom - epsilon) {
                    if (!crossing) break
                    if (!shared && !sides.all { grid.border(it, top - halfStroke, top + halfStroke) }) break
                }
                if (!crossing) {
                    // A later table can supply a shared horizontal rule across
                    // the notes, long after these period borders have stopped.
                    val detached = previous != null && sides.any {
                        !grid.connectedBorder(it, top, bottom - halfStroke - epsilon)
                    }
                    val ends = grid.rules(row.bottom - 0.8, row.bottom + 0.8)
                    val left = ends.any {
                        grid.inspect()
                        it.x1 < x && it.x2 >= box.left
                    }
                    val right = ends.any {
                        grid.inspect()
                        it.x2 > x && it.x1 <= box.right
                    }
                    if (detached || !shared || left && right) {
                        val clipped = box.copy(bottom = row.bottom)
                        if (row.bottom - top >= 2 && (!detached || grid.glyphs(clipped).isNotEmpty())) result += clipped
                        break
                    }
                }
            }
            result += box
            top = bottom
        }
        if (result.isEmpty()) return cells(grid, row, x)
        return result.distinct()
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
