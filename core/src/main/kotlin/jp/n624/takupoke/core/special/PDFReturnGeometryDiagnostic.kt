package jp.n624.takupoke.core.special

import jp.n624.takupoke.core.pdf.PDFBox
import jp.n624.takupoke.core.pdf.PDFGlyph
import jp.n624.takupoke.core.pdf.PDFPageLayout
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Manually requested, text-free positions for ONE lesson of a return PDF.
 * Only numbers and booleans are serializable; the target strings never leave
 * this recorder. No file names, hashes, text, images or persisted data.
 */
class PDFReturnGeometryRecorder(lesson: SpecialScheduleLesson) {
    @Serializable
    data class Rect(val left: Double, val top: Double, val right: Double, val bottom: Double) {
        constructor(box: PDFBox) : this(box.left, box.top, box.right, box.bottom)
    }

    @Serializable
    data class Glyph(val id: Int, val line: Int?, val order: Int?, val rect: Rect)

    @Serializable
    data class Rule(val id: Int, val x1: Double, val y1: Double, val x2: Double, val y2: Double)

    @Serializable
    data class Cell(
        val id: Int,
        val day: Int,
        val period: Int,
        val original: Rect,
        val content: Rect,
        val adoptedRows: List<List<Int>>,
    )

    @Serializable
    data class Snapshot(
        val formatVersion: Int,
        val parserVersion: Int,
        val page: Int,
        val width: Double,
        val height: Double,
        val contentTop: Double,
        val firstClass: Rect,
        val firstClassCell: Rect,
        val classLabel: Rect,
        val classCell: Rect,
        val gradeLabel: Rect,
        val classRow: Int,
        val classLabelIDs: List<Int>,
        val gradeLabelIDs: List<Int>,
        val firstClassIDs: List<Int>,
        val periodHeadingIDs: List<Int>,
        val contextGlyphs: List<Glyph>,
        val rules: List<Rule>,
        val cells: List<Cell>,
        val limited: Boolean,
    )

    val className: String = lesson.sourceClassName ?: lesson.className
    val date: String = lesson.date
    val period: Int = lesson.period
    var snapshot: Snapshot? = null
        private set
    private var glyphIDs: Map<PDFGlyph, List<Int>> = emptyMap()
    private var selectedIDs: Set<Int> = emptySet()

    fun begin(
        page: PDFPageLayout,
        firstClass: PDFBox,
        firstClassCell: PDFBox,
        label: PDFBox,
        grade: PDFBox,
        row: PDFBox,
        original: PDFBox,
        classRow: Int,
        contentTop: Double,
        headings: List<PDFGlyph>,
        periodXs: List<Double>,
    ) {
        if (snapshot != null) return
        glyphIDs = page.glyphs.indices.groupBy { page.glyphs[it] }
        // Includes the header band and nearby rules, even if the current
        // contentTop incorrectly includes a heading. Never classifies text.
        val x = periodXs[period - 1]
        val step = periodXs[1] - periodXs[0]
        val left = maxOf(0.0, minOf(original.left, x - step * 2))
        val right = minOf(page.width, maxOf(original.right, x + step * 2))
        val top = maxOf(0.0, minOf(row.top, headings.minOfOrNull { it.y } ?: row.top) - step)
        val nearbyGlyphs = page.glyphs.indices.filter {
            val glyph = page.glyphs[it]
            glyph.x <= right && glyph.x + glyph.width >= left && glyph.y <= row.bottom && glyph.y + glyph.height >= top
        }
        fun labelIDs(box: PDFBox): List<Int> = page.glyphs.indices.filter {
            val glyph = page.glyphs[it]
            glyph.cx in box.left..box.right && glyph.cy in box.top..box.bottom
        }
        val headingIDs = headings.mapNotNull { glyphIDs[it]?.first() }
        val classIDs = labelIDs(label)
        val gradeIDs = labelIDs(grade)
        val firstIDs = labelIDs(firstClass)
        val candidates = (headingIDs + classIDs + gradeIDs + firstIDs + nearbyGlyphs).distinct()
        selectedIDs = candidates.take(MAXIMUM_ITEMS).toSet()
        val context = selectedIDs.sorted().map {
            val glyph = page.glyphs[it]
            val rect = Rect(glyph.x, glyph.y, glyph.x + glyph.width, glyph.y + glyph.height)
            Glyph(id = it, line = glyph.sourceLine, order = glyph.sourceOrder, rect = rect)
        }
        val nearbyRules = page.lines.indices.filter {
            val rule = page.lines[it]
            maxOf(rule.x1, rule.x2) >= 0 && minOf(rule.x1, rule.x2) <= right &&
                maxOf(rule.y1, rule.y2) >= top && minOf(rule.y1, rule.y2) <= row.bottom
        }
        snapshot = Snapshot(
            formatVersion = 1, parserVersion = SpecialScheduleAnalysis.parserVersion, page = 1,
            width = page.width, height = page.height, contentTop = contentTop,
            firstClass = Rect(firstClass), firstClassCell = Rect(firstClassCell),
            classLabel = Rect(label), classCell = Rect(row), gradeLabel = Rect(grade), classRow = classRow,
            classLabelIDs = classIDs.filter { it in selectedIDs },
            gradeLabelIDs = gradeIDs.filter { it in selectedIDs },
            firstClassIDs = firstIDs.filter { it in selectedIDs },
            periodHeadingIDs = headingIDs, contextGlyphs = context,
            rules = nearbyRules.take(MAXIMUM_ITEMS).map {
                val rule = page.lines[it]
                Rule(it, rule.x1, rule.y1, rule.x2, rule.y2)
            },
            cells = emptyList(),
            limited = candidates.size > MAXIMUM_ITEMS || nearbyRules.size > MAXIMUM_ITEMS,
        )
    }

    fun record(box: PDFBox, content: PDFBox, rows: List<List<PDFGlyph>>, day: Int, period: Int) {
        val current = snapshot ?: return
        if (current.cells.size >= MAXIMUM_CELLS) {
            snapshot = current.copy(limited = true)
            return
        }
        var limited = current.limited || rows.size > MAXIMUM_ROWS || rows.sumOf { it.size } > MAXIMUM_ITEMS
        val used = mutableMapOf<PDFGlyph, Int>()
        var total = 0
        val ids = rows.take(MAXIMUM_ROWS).map { row ->
            row.take(maxOf(0, MAXIMUM_ITEMS - total)).mapNotNull { glyph ->
                total += 1
                // Identical glyphs keep separate IDs in the order they are used.
                val occurrence = used[glyph] ?: 0
                used[glyph] = occurrence + 1
                glyphIDs[glyph]?.getOrNull(occurrence).also { if (it == null) limited = true }
            }
        }
        if (!selectedIDs.containsAll(ids.flatten())) limited = true
        val cell = Cell(current.cells.size, day, period, Rect(box), Rect(content), ids)
        snapshot = current.copy(cells = current.cells + cell, limited = limited)
    }

    fun report(): String? {
        val recorded = snapshot?.takeIf { it.cells.isNotEmpty() } ?: return null
        val body = json.encodeToString(recorded)
        return if (body.toByteArray().size <= MAXIMUM_BYTES) "$marker\n$body" else null
    }

    companion object {
        const val marker = "TAKUPOKE-RETURN-POSITIONS-1"
        private const val MAXIMUM_ITEMS = 4096
        private const val MAXIMUM_ROWS = 64
        private const val MAXIMUM_CELLS = 32
        private const val MAXIMUM_BYTES = 2 * 1024 * 1024
        private val json = Json { explicitNulls = false }
    }
}
