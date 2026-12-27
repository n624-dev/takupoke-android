package jp.n624.takupoke.core.pdf

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PDFDrawingContractTest {
    private val stop = PDFParseError(PDFParseError.Code.cancelled)
    private val display = PDF239DisplayTransform(0.0, 0.0, 300.0, 400.0, 0)
    private fun font(bytes: Int = 1) = PDF239TextFont(
        mapOf(32 to " ", 65 to "A", 66 to "B"), bytes, mapOf(32 to 250.0, 65 to 500.0, 66 to 600.0), 0.0, 800.0, -200.0,
    )

    @Test
    fun fullTwoByteDomainIsCancellableDuringTokenization() {
        val codes = (0..65535).map { "<${it.toString(16).padStart(4, '0')}>" }
        val data = buildString {
            append("65536 begincodespacerange ")
            codes.forEach { append(it).append(it) }
            append(" endcodespacerange 65536 beginbfchar ")
            codes.forEach { append(it).append("<0041>") }
            append(" endbfchar")
        }.encodeToByteArray()
        assertTrue(data.size < 2_000_000)
        val map = PDF239UnicodeMap.read(data)
        assertEquals(2, map.bytes)
        assertEquals((0..65535).associateWith { "A" }, map.values)
        for (at in listOf(1, 3)) {
            var checks = 0
            assertSame(stop, assertFailsWith<PDFParseError> {
                PDF239UnicodeMap.read(data) { if (++checks == at) throw stop }
            })
            assertEquals(at, checks)
        }
    }

    @Test
    fun strictCodeSpacesCannotOverlapOrMapOutsideTheirRangeOrContainControls() {
        for (source in listOf(
            "2 begincodespacerange <0000><00FF><00FF><01FF> endcodespacerange 1 beginbfchar <0000><0041> endbfchar",
            "1 begincodespacerange <0000><00FF> endcodespacerange 1 beginbfchar <0100><0041> endbfchar",
        )) assertFailsWith<PDFParseError> { PDF239UnicodeMap.read(source.encodeToByteArray()) }
        val controls = "1 begincodespacerange <00> <FF> endcodespacerange 3 beginbfchar <00> <0000> <41> <0041> <42> <000A> endbfchar"
        assertEquals(PDFParseError.Branch.b331, assertFailsWith<PDFParseError> {
            PDF239UnicodeMap.read(controls.encodeToByteArray())
        }.branch)
    }

    @Test
    fun compositeSpaceAdvancesByItsOwnWidthOnly() {
        for (keep in listOf(true, false)) {
            val engine = PDF239TextGeometry(keep)
            engine.font(font(2), 10.0)
            engine.operation("Tw", listOf(100.0))
            engine.operation("BT")
            engine.show(byteArrayOf(0, 65, 0, 32, 0, 66))
            engine.operation("ET")
            val glyphs = engine.finish()
            assertEquals(if (keep) "A B" else "AB", glyphs.text())
            assertEquals(if (keep) listOf(0, 1, 2) else listOf(0, 2), glyphs.map { it.sourceOrder })
            assertEquals(if (keep) listOf(5.0, 2.5, 6.0) else listOf(5.0, 6.0), glyphs.map { it.width })
            assertEquals(if (keep) listOf(0.0, 5.0, 7.5) else listOf(0.0, 7.5), glyphs.map { it.x })
        }
    }

    @Test
    fun rotatedTextUsesRiseAndScaleUntilGraphicsRestore() {
        for (mode in 0..2) {
            val engine = PDF239TextGeometry()
            engine.font(font(), 10.0)
            engine.operation("q")
            engine.operation("Tr", listOf(mode.toDouble()))
            engine.operation("cm", listOf(2.0, 0.0, 0.0, 3.0, 100.0, 200.0))
            engine.operation("Tz", listOf(50.0))
            engine.operation("Ts", listOf(2.0))
            engine.operation("BT")
            engine.operation("Tm", listOf(0.0, 1.0, -1.0, 0.0, 10.0, 20.0))
            engine.show(byteArrayOf(65))
            engine.operation("ET")
            engine.operation("Q")
            engine.operation("BT")
            engine.show(byteArrayOf(66))
            engine.operation("ET")
            val glyphs = engine.finish()
            assertEquals("AB", glyphs.text())
            assertEquals(listOf(PDFBox(100.0, 260.0, 120.0, 267.5), PDFBox(0.0, -2.0, 6.0, 8.0)), glyphs.map { listOf(it).bounds() })
        }
    }

    @Test
    fun invalidTextStateAndTruncatedCodesStopTheRead() {
        val engine = PDF239TextGeometry()
        assertFailsWith<PDFParseError> { engine.show(byteArrayOf(65)) }
        assertFailsWith<PDFParseError> { engine.operation("cm", listOf(1.0, 0.0, 0.0, 1.0, Double.POSITIVE_INFINITY, 0.0)) }
        for (size in listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertFailsWith<PDFParseError> { engine.font(font(), size) }
        }
        engine.font(font(2), 10.0)
        assertFailsWith<PDFParseError> { engine.show(byteArrayOf()) }
        engine.operation("BT")
        engine.show(byteArrayOf())
        assertFailsWith<PDFParseError> { engine.show(byteArrayOf(0)) }
        assertFailsWith<PDFParseError> { engine.show(byteArrayOf(0, 99)) }
        engine.show(byteArrayOf(0, 65))
        assertFailsWith<PDFParseError> { engine.finish() }
    }

    @Test
    fun emptyShowStillChecksForCancellation() {
        val engine = PDF239TextGeometry(check = { throw stop })
        engine.font(font(), 10.0)
        engine.operation("BT")
        assertSame(stop, assertFailsWith<PDFParseError> { engine.show(byteArrayOf()) })
    }

    @Test
    fun viewportIncludesWholeGlyphsAndRulesWithFiniteSums() {
        val glyph = PDFGlyph("A", 0.0, 0.0, 10.0, 10.0)
        val rule = PDFRule(0.0, 100.0, 100.0, 100.0)
        val page = PDFPageLayout(100.0, 100.0, listOf(glyph), listOf(rule))
        page.requireVisibleBounds()
        for (bad in listOf(
            glyph.copy(x = -0.1), glyph.copy(x = 95.0), glyph.copy(y = -0.1), glyph.copy(y = 95.0),
            glyph.copy(width = Double.POSITIVE_INFINITY), glyph.copy(x = Double.MAX_VALUE, width = Double.MAX_VALUE),
        )) {
            val width = if (bad.x == Double.MAX_VALUE) Double.MAX_VALUE else page.width
            assertEquals(PDFParseError.Branch.b002, assertFailsWith<PDFParseError> {
                page.copy(width = width, glyphs = listOf(bad)).requireVisibleBounds()
            }.branch)
        }
        assertEquals(PDFParseError.Branch.b003, assertFailsWith<PDFParseError> {
            page.copy(lines = listOf(rule.copy(x2 = 100.1))).requireVisibleBounds()
        }.branch)
    }

    private fun PDF239PathReader.path(vararg points: Pair<Double, Double>) {
        points.forEachIndexed { index, (x, y) -> operation(if (index == 0) "m" else "l", listOf(x, 400 - y)) }
    }

    @Test
    fun arrowNeedsExactlyOneMatchingStemAndKeepsTheRules() {
        for (duplicate in listOf(false, true)) {
            val reader = PDF239PathReader(display)
            fun stem() = reader.path(99.7 to 100.0, 100.3 to 100.0, 100.2 to 149.0, 99.8 to 149.0)
            stem()
            reader.path(97.0 to 148.0, 103.0 to 148.0, 100.0 to 154.0, 97.0 to 148.0)
            if (duplicate) stem() else reader.operation("re", listOf(10.0, 199.0, 20.0, 1.0))
            reader.operation("f")
            assertTrue(reader.currentPath.isEmpty())
            val vertical = PDFRule(100.0, 100.0, 100.0, 149.0)
            assertEquals(listOf(vertical, if (duplicate) vertical else PDFRule(10.0, 200.5, 30.0, 200.5)), reader.lines)
            assertEquals(if (duplicate) emptyList() else listOf(PDFArrow(100.0, 100.0, 154.0)), reader.arrows)
        }
        val reader = PDF239PathReader(display)
        reader.path(10.0 to 20.0, 30.0 to 20.0, 30.0 to 40.0)
        reader.operation("S")
        assertEquals(listOf(PDFRule(10.0, 20.0, 30.0, 20.0), PDFRule(30.0, 20.0, 30.0, 40.0)), reader.lines)
        assertTrue(reader.currentPath.isEmpty())
    }

    @Test
    fun cancellationInsideOnePaintPropagates() {
        for (paint in listOf("f", "S", "B")) {
            var painting = false
            var checks = 0
            val reader = PDF239PathReader(display) { if (painting && ++checks == 2) throw stop }
            repeat(400) { reader.operation(if (it == 0) "m" else "l", listOf(it.toDouble(), it.toDouble())) }
            painting = true
            assertSame(stop, assertFailsWith<PDFParseError> { reader.operation(paint) })
            assertEquals(2, checks)
        }
    }

    @Test
    fun stemComparisonsAndRepeatedPaintsShareThePageLimit() {
        val dense = PDF239PathReader(display)
        repeat(1100) { dense.path(0.0 to 10.0, 6.0 to 10.0, 3.0 to 16.0) }
        repeat(1100) { dense.operation("re", listOf(100.0, 390.0, 1.0, 10.0)) }
        assertEquals(PDFParseError.Code.limit, assertFailsWith<PDFParseError> { dense.operation("f") }.code)
        assertTrue(dense.arrows.isEmpty())
        val many = PDF239PathReader(display)
        fun batch() {
            repeat(128) { many.operation("re", listOf(0.0, 0.0, 10.0, 10.0)) }
            many.operation("f")
        }
        batch()
        assertEquals(PDFParseError.Code.limit, assertFailsWith<PDFParseError> { repeat(1500) { batch() } }.code)
        assertTrue(many.lines.isEmpty())
    }

    private fun PDFPaintVisibility.rules(count: Int) {
        val paths = List(count) { listOf(PDFPoint(10.0, 20.0), PDFPoint(30.0, 20.0)) }
        paths(paths, fill = false, stroke = true, strokeScale = 1.0, curved = false, clip = PDFBox(0.0, 0.0, 300.0, 400.0))
    }

    @Test
    fun disjointRulesRemainVisibleAndCheckingThemIsCancellable() {
        var cancel = false
        var calls = 0
        val visibility = PDFPaintVisibility { if (cancel && ++calls == 3) throw stop }
        repeat(1100) { visibility.glyph(PDFGlyph("甲", 100.0, 100.0, 10.0, 10.0)) }
        visibility.rules(1100)
        visibility.validate()
        cancel = true
        assertSame(stop, assertFailsWith<PDFParseError> { visibility.validate() })
        assertEquals(3, calls)
    }

    @Test
    fun aDenseGridOfDisjointGlyphsAndRulesFitsOnePage() {
        val visibility = PDFPaintVisibility()
        for (row in 0 until 17) for (column in 0 until 40) for (glyph in 0 until 18) {
            val x = column * 72.0 + 12 + glyph % 6 * 7
            val y = row * 48.0 + 8 + glyph / 6 * 13
            visibility.glyph(PDFGlyph("甲", x, y, 4.0, 6.0))
        }
        val rules = (0..17).map { listOf(PDFPoint(0.0, it * 48.0), PDFPoint(2880.0, it * 48.0)) } +
            (0..40).map { listOf(PDFPoint(it * 72.0, 0.0), PDFPoint(it * 72.0, 816.0)) }
        visibility.paths(rules, false, true, 1.0, false, PDFBox(0.0, 0.0, 2880.0, 816.0))
        visibility.validate()
    }

    @Test
    fun onePaintCannotExhaustThePageByRepeatedComparisons() {
        val visibility = PDFPaintVisibility()
        repeat(1100) { visibility.glyph(PDFGlyph("甲", -100.0, -100.0, 10.0, 10.0)) }
        visibility.glyph(PDFGlyph("乙", -5000.0, -5000.0, 1000.0, 1000.0))
        visibility.rules(3300)
        assertEquals(PDFParseError.Code.limit, assertFailsWith<PDFParseError> { visibility.validate() }.code)
    }
}
