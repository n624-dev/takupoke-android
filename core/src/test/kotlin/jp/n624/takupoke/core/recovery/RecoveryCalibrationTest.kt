package jp.n624.takupoke.core.recovery

import jp.n624.takupoke.core.pdf.PDFBox
import jp.n624.takupoke.core.pdf.PDFGlyph
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.text
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class RecoveryCalibrationTest {
    private val cancelled = PDFParseError(PDFParseError.Code.cancelled)
    private val target = PDFBox(10.0, 10.0, 50.0, 70.0)
    private fun line(text: String, x: Double, y: Double) = text.mapIndexed { index, letter ->
        PDFGlyph(letter.toString(), x + index * 4, y - 3, 4.0, 6.0)
    }

    @Test
    fun densePageUsesOnlyTheRelevantTextForAll680Cells() {
        val references = mutableListOf<PDFBox>()
        val targets = mutableListOf<PDFBox>()
        val glyphs = buildList {
            for (row in 0 until 34) for (column in 0 until 20) {
                val x = 10.0 + column * 85
                val y = 10.0 + row * 60
                targets += PDFBox(x, y, x + 40, y + 60)
                references += PDFBox(x + 40, y, x + 80, y + 60)
                addAll(line("架空A", x + 4, y + 12))
                addAll(line("架空B", x + 44, y + 12))
                addAll(line("担当B", x + 44, y + 30))
                addAll(line("室B", x + 44, y + 48))
            }
            addAll(List(74000) { PDFGlyph("x", 1800.0, 2100.0, 1.0, 1.0) })
        }
        val grid = RecoveryGrid(PDFPageLayout(2200.0, 2200.0, glyphs, emptyList()), {})
        assertEquals(680, targets.size)
        for (box in targets) {
            assertEquals(listOf("架空A", "", ""), grid.lessonFields(box, listOf("架空A"), references))
            assertEquals("架空A", grid.glyphs(box).text())
        }
    }

    @Test
    fun cancelledSourceScanNeverCachesAPartialReference() {
        val glyphs = line("架空科目A", 14.0, 22.0) + line("架空科目B", 64.0, 22.0) +
            line("架空教員B", 64.0, 40.0) + line("架空室B", 64.0, 58.0) +
            List(99900) { PDFGlyph("x", 110.0, 100.0, 1.0, 1.0) }
        var checks = 0
        val grid = RecoveryGrid(PDFPageLayout(120.0, 120.0, glyphs, emptyList()), { if (++checks == 50) throw cancelled })
        fun read() = grid.lessonFields(target, listOf("架空科目A"), listOf(PDFBox(60.0, 10.0, 100.0, 70.0)))
        assertSame(cancelled, assertFailsWith<PDFParseError> { read() })
        assertEquals(50, checks)
        repeat(2) { assertEquals(listOf("架空科目A", "", ""), read()) }
    }

    private fun mismatched(check: () -> Unit) {
        val page = PDFPageLayout(100.0, 100.0, line("架空A", 14.0, 22.0), emptyList())
        val references = List(10001) { PDFBox(it.toDouble(), 0.0, it + 1.0, 1.0) }
        RecoveryGrid(page, check).lessonFields(target, listOf("架空A"), references)
    }

    @Test
    fun mismatchedHeightsStillCountTowardsTheReferenceLimit() {
        assertEquals(PDFParseError.Code.limit, assertFailsWith<PDFParseError> { mismatched {} }.code)
    }

    @Test
    fun repeatedReferencesCountOnceEvenAtTheLimit() {
        val glyphs = line("架空A", 14.0, 22.0) + line("架空B", 64.0, 22.0) +
            line("担当B", 64.0, 40.0) + line("室B", 64.0, 58.0)
        val grid = RecoveryGrid(PDFPageLayout(120.0, 120.0, glyphs, emptyList()), {})
        val reference = PDFBox(60.0, 10.0, 100.0, 70.0)
        val boxes = List(9999) { PDFBox(it.toDouble(), 0.0, it + 1.0, 1.0) } + listOf(reference, reference)
        fun read(input: List<PDFBox>) = grid.lessonFields(target, listOf("架空A"), input)
        assertEquals(listOf("架空A", "", ""), read(boxes))
        val error = assertFailsWith<PDFParseError> { read(boxes + target) }
        assertEquals(PDFParseError.Code.limit, error.code)
        assertEquals(PDFParseError.Stage.gridCell, error.stage)
    }

    @Test
    fun cancellationInterruptsBothReferenceInventoryAndDocumentConstruction() {
        var checks = 0
        assertSame(cancelled, assertFailsWith<PDFParseError> { mismatched { if (++checks == 3) throw cancelled } })
        assertEquals(3, checks)
        checks = 0
        assertEquals(PDFParseError.Code.cancelled, assertFailsWith<PDFParseError> {
            RecoveryDocumentBuilder.build(RecoveryFixtures.pages("week-plain"), RecoveryDocumentKind.timetable, "b".repeat(64)) {
                if (++checks == 8) throw cancelled
            }
        }.code)
        assertEquals(8, checks)
    }
}
