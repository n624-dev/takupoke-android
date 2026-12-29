package jp.n624.takupoke.core.pdf

import java.time.Instant
import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDFParseError.Branch
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import jp.n624.takupoke.core.special.TimetableLessonNames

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
            legend = RoomLegend.read(pages, check),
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
        val classes = mutableSetOf<String>()
        var lessonCount = 0
        val (claims, slots) = PDF239WeeklyGeometry.read(grid, header, check, label = { classBox, glyphs, y ->
            val name = className(grid, classBox, glyphs, y)
            if (!classes.add(name)) throw PDFParseError(Code.ambiguous, page = 1, stage = Stage.duplicateClass, branch = Branch.b376)
            name
        }) { box, name, classIndex, column ->
            val slot = PDFParseError.Cell(classIndex + 1, column / 8 + 1, column % 8 + 1)
            val entries = lessons(grid, box, name, slot)
            lessonCount += entries.size
            if (lessonCount > maximumRecords) throw PDFParseError(Code.limit, branch = Branch.b371)
            entries.firstOrNull()?.let { PDF239WeeklyGeometry.Content(it.sourceText, entries) }
        }
        return claims.flatMap { it.content.value } to slots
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
