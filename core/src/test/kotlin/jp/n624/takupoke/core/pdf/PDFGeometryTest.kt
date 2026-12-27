package jp.n624.takupoke.core.pdf

import jp.n624.takupoke.core.pdf.PDFParseError.Branch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PDFGeometryTest {
    private val font = PDF239TextFont(
        mapOf(65 to "A", 32 to " ", 66 to "B", 67 to "C"), 1, mapOf(65 to 500.0, 32 to 250.0, 66 to 600.0, 67 to 700.0), 0.0, 800.0, -200.0,
    )

    private fun engine(keepSpaces: Boolean = false, check: () -> Unit = {}) = PDF239TextGeometry(keepSpaces, check = check).apply {
        font(font, 10.0)
        operation("BT")
    }

    private fun numbers(vararg values: Int) = values.map { it.toDouble() }
    private fun bytes(value: String) = value.encodeToByteArray()

    @Test
    fun readsCharactersRangesAndSurrogatePairs() {
        val map = PDF239UnicodeMap.read(
            """
            /WMode 0 def
            1 begincodespacerange <0000> <FFFF> endcodespacerange
            2 beginbfchar <0001> <D83DDE00> <0002> <00650301> endbfchar
            2 beginbfrange <0003> <0004> <0041> <0005> <0006> [<0043> <0044>] endbfrange
            """.encodeToByteArray(),
        )
        assertEquals(2, map.bytes)
        assertEquals(mapOf(1 to "😀", 2 to "e\u0301", 3 to "A", 4 to "B", 5 to "C", 6 to "D"), map.values)
    }

    @Test
    fun rejectsMalformedOrUnsupportedMaps() {
        val bodies = listOf(
            "1 beginbfchar <41> <D800> endbfchar", "2 beginbfchar <41> <0041> <41> <0042> endbfchar",
            "1 beginbfchar <0141> <0041> endbfchar", "1 beginbfrange <41> <43> [<0041>] endbfrange",
            "1 beginbfrange <43> <41> <0041> endbfrange", "/Inherited usecmap", "/WMode 1 def",
            "1 beginbfchar <41> <0041> endbfrange",
        )
        for (body in bodies) {
            assertFailsWith<PDFParseError>(body) {
                PDF239UnicodeMap.read("1 begincodespacerange <00> <FF> endcodespacerange $body".encodeToByteArray())
            }
        }
    }

    @Test
    fun spacingAndAdjustmentsPlaceEachCharacter() {
        for (keepSpaces in listOf(false, true)) {
            val engine = engine(keepSpaces)
            engine.operation("Tm", numbers(1, 0, 0, 1, 20, 80))
            engine.operation("Tc", numbers(1))
            engine.operation("Tw", numbers(2))
            engine.show(bytes("A B"))
            engine.adjust(-2000.0)
            engine.show(bytes("C"))
            engine.operation("ET")
            val all = engine.finish()
            assertEquals(if (keepSpaces) "A BC" else "ABC", all.text())
            val glyphs = all.filterNot { it.text.isPDFBlank() }
            assertEquals(listOf(20.0, 31.5, 58.5), glyphs.map { it.x })
            assertEquals(listOf(5.0, 6.0, 7.0), glyphs.map { it.width })
            assertEquals(listOf(0, 2, 3), glyphs.map { it.sourceOrder })
            assertEquals(1, glyphs.map { it.sourceLine }.distinct().size)
            assertTrue(glyphs.all { it.y == 78.0 && it.height == 10.0 })
        }
    }

    @Test
    fun positioningStartsANewLineFromTheLineMatrix() {
        val engine = engine()
        engine.operation("Td", numbers(10, 50))
        engine.show(bytes("AB"))
        engine.font(font, 5.0)
        engine.show(bytes("C"))
        engine.operation("Td", numbers(0, -20))
        engine.show(bytes("A"))
        engine.operation("ET")
        val glyphs = engine.finish()
        assertEquals(listOf(10.0, 15.0, 21.0, 10.0), glyphs.map { it.x })
        assertEquals(3, glyphs.count { it.sourceLine == glyphs[0].sourceLine })
    }

    @Test
    fun undefinedCodesUnbalancedStateAndCancellationFail() {
        assertFailsWith<PDFParseError> { engine().show(bytes("D")) }
        assertFailsWith<PDFParseError> { engine().operation("Q") }
        assertFailsWith<PDFParseError> { engine().operation("Tr", numbers(3)) }
        assertFailsWith<PDFParseError> { engine().apply { show(bytes("A")) }.finish() }
        assertFailsWith<IllegalStateException> { engine { error("stop") }.show(bytes("A")) }
    }

    @Test
    fun rotationMapsToDisplayedCoordinates() {
        fun point(rotation: Int) = PDF239DisplayTransform(10.0, 20.0, 200.0, 100.0, rotation).point(15.0, 40.0)
        assertEquals(PDFPoint(5.0, 80.0), point(0))
        assertEquals(PDFPoint(20.0, 5.0), point(90))
        assertEquals(PDFPoint(195.0, 20.0), point(180))
        assertEquals(PDFPoint(80.0, 195.0), point(270))
        assertEquals(100.0, PDF239DisplayTransform(10.0, 20.0, 200.0, 100.0, 90).width)
    }

    @Test
    fun strokesAndThinFillsAreRulesButBackgroundsAreNot() {
        val reader = PDF239PathReader(PDF239DisplayTransform(0.0, 0.0, 200.0, 100.0, 0))
        reader.operation("re", numbers(10, 90, 100, 1))
        reader.operation("re", numbers(10, 10, 1, 80))
        reader.operation("re", numbers(20, 20, 50, 30))
        reader.operation("f")
        assertEquals(listOf(PDFRule(10.0, 9.5, 110.0, 9.5), PDFRule(10.5, 10.0, 10.5, 90.0)), reader.lines)
        reader.operation("m", numbers(0, 50))
        reader.operation("l", numbers(100, 50))
        reader.operation("S")
        assertEquals(PDFRule(0.0, 50.0, 100.0, 50.0), reader.lines.last())
        reader.operation("re", numbers(0, 0, 50, 50))
        reader.operation("n")
        assertEquals(3, reader.lines.size)
    }

    /** A cell from 9.75 to 50.25 beside one from 50.25 to 90.25, and the dotted dividers found in them. */
    private fun dividers(
        dotted: Boolean = true,
        clip: PDFBox? = null,
        certainClip: Boolean = true,
        draw: PDF239PathReader.() -> Unit,
    ): List<PDFRule> {
        val reader = PDF239PathReader(PDF239DisplayTransform(0.0, 0.0, 200.0, 100.0, 0), dottedRules = dotted)
        reader.draw()
        reader.operation("f", clip = clip, certainClip = certainClip)
        // The table is painted later than the squares.
        for (x in listOf(9.5, 50.0, 90.0)) reader.operation("re", listOf(x, 10.0, 0.5, 80.0))
        for (y in listOf(10.0, 89.5)) reader.operation("re", listOf(9.5, y, 81.0, 0.5))
        reader.operation("f")
        assertEquals(5, reader.lines.size)
        return reader.finish().drop(5)
    }

    private fun PDF239PathReader.dot(x: Double, y: Double) = operation("re", listOf(x, y, 0.5, 0.5))
    private fun PDF239PathReader.row(y: Double, from: Int = 10, count: Int = 40) =
        repeat(count) { dot(from.toDouble() + it, y) }

    @Test
    fun aRowOfSmallSquaresFromRuleToRuleIsADividerOnlyWhereAsked() {
        assertEquals(listOf(PDFRule(10.0, 49.75, 49.5, 49.75)), dividers { row(50.0) })
        assertEquals(emptyList(), dividers(dotted = false) { row(50.0) })
        assertEquals(listOf(PDFRule(20.25, 10.5, 20.25, 89.0)), dividers { repeat(79) { dot(20.0, 11.0 + it) } })
        // A gap of exactly twice the size, and a wider one.
        assertEquals(1, dividers { repeat(27) { dot(10.0 + it * 1.5, 50.3) } }.size)
        assertEquals(emptyList(), dividers { repeat(20) { dot(10.0 + it * 2, 50.0) } })
        // Dividers of neighbouring cells at slightly different heights.
        assertEquals(2, dividers { row(50.0); row(52.0, from = 51, count = 39) }.size)
        assertEquals(2, dividers { row(50.0); row(40.0) }.size)
    }

    @Test
    fun aDottedUnderlineOrShadingIsNoDivider() {
        assertEquals(emptyList(), dividers { row(50.0, from = 15, count = 20) })
        assertEquals(emptyList(), dividers { row(50.0, count = 30) })
        assertEquals(emptyList(), dividers { row(50.0, from = 20, count = 30) })
        for (count in listOf(2, 3, 20)) {
            assertEquals(emptyList(), dividers { repeat(count) { row(50.0 + it) } })
            // Each row painted on its own.
            assertEquals(emptyList(), dividers { repeat(count) { row(50.0 + it); operation("f") } })
        }
    }

    @Test
    fun aClipAcrossDotsMattersOnlyForADivider() {
        val clip = PDFBox(0.0, 0.0, 200.0, 49.7)
        val underline: PDF239PathReader.() -> Unit = { row(50.0, from = 15, count = 20) }
        assertEquals(emptyList(), dividers(clip = clip, draw = underline))
        assertEquals(emptyList(), dividers(clip = PDFBox(0.0, 0.0, 200.0, 90.0), certainClip = false, draw = underline))
        assertEquals(emptyList(), dividers(clip = PDFBox(0.0, 0.0, 200.0, 40.0)) { row(50.0) })
        assertEquals(Branch.b010, assertFailsWith<PDFParseError> { dividers(clip = clip) { row(50.0) } }.branch)
        val area = PDFBox(0.0, 0.0, 200.0, 90.0)
        assertEquals(1, dividers(clip = area) { row(50.0) }.size)
        assertFailsWith<PDFParseError> { dividers(clip = area, certainClip = false) { row(50.0) } }
    }

    @Test
    fun aStemWithATriangleIsAnArrow() {
        val reader = PDF239PathReader(PDF239DisplayTransform(0.0, 0.0, 200.0, 100.0, 0))
        reader.operation("re", numbers(49, 40, 2, 40))
        reader.operation("m", numbers(46, 40))
        reader.operation("l", numbers(54, 40))
        reader.operation("l", numbers(50, 32))
        reader.operation("h")
        reader.operation("f")
        assertEquals(listOf(PDFArrow(50.0, 20.0, 68.0)), reader.arrows)
    }

    @Test
    fun recoveryUsesThePrintedStrokeWidthInEitherPaintOrder() {
        val area = PDFBox(0.0, 0.0, 200.0, 100.0)
        val letter = PDFGlyph("A", 20.0, 20.0, 10.0, 6.0)
        fun PDFPaintVisibility.rule(y: Double, width: Double) {
            operation("w", listOf(width))
            paths(listOf(listOf(PDFPoint(0.0, y), PDFPoint(100.0, y))), false, true, 1.0, false, area)
        }
        for (textFirst in listOf(false, true)) {
            fun page(paint: PDFPaintVisibility.() -> Unit) = PDFPaintVisibility().apply {
                if (textFirst) glyph(letter)
                paint()
                if (!textFirst) glyph(letter)
            }.validate()

            page { rule(25.8, 0.4) }
            fun obscured(paint: PDFPaintVisibility.() -> Unit) {
                val error = assertFailsWith<PDFParseError> { page(paint) }
                assertEquals(PDFParseError.Stage.paintVisibility, error.stage)
                assertEquals(PDFParseError.Branch.b212, error.branch)
            }
            obscured { rule(23.0, 0.4) }
            obscured { rule(25.8, 1.0) }
            obscured { rule(25.8, 0.0) }
            obscured {
                val cover = listOf(PDFPoint(10.0, 15.0), PDFPoint(40.0, 15.0), PDFPoint(40.0, 30.0), PDFPoint(10.0, 30.0))
                paths(listOf(cover), true, false, 1.0, false, area)
            }
        }
    }

    @Test
    fun recoveryRejectsTextThatIsNotSeen() {
        val area = PDFBox(0.0, 0.0, 200.0, 100.0)
        val glyph = PDFGlyph("A", 20.0, 20.0, 10.0, 10.0)
        fun box(left: Double, top: Double, right: Double, bottom: Double) = listOf(
            PDFPoint(left, top), PDFPoint(right, top), PDFPoint(right, bottom), PDFPoint(left, bottom), PDFPoint(left, top),
        )
        fun page(actions: PDFPaintVisibility.() -> Unit) = PDFPaintVisibility().apply(actions).validate()
        fun PDFPaintVisibility.fill(path: List<PDFPoint>) = paths(listOf(path), true, false, 1.0, false, area)
        val background = box(0.0, 0.0, 100.0, 50.0)

        page { glyph(glyph) }
        page { operation("g", listOf(0.8)); fill(background); operation("g", numbers(0)); glyph(glyph) }
        page { operation("g", numbers(0)); fill(background); operation("g", numbers(1)); glyph(glyph) }
        // A rule at the edge of the font box does not hide the letter.
        page { glyph(glyph); fill(box(0.0, 29.5, 100.0, 30.5)) }

        assertFailsWith<PDFParseError> { page { operation("g", numbers(1)); glyph(glyph) } }
        assertFailsWith<PDFParseError> { page { fill(background); glyph(glyph) } }
        assertFailsWith<PDFParseError> { page { glyph(glyph); operation("g", numbers(1)); fill(background) } }
        assertFailsWith<PDFParseError> { page { glyph(glyph); fill(box(0.0, 24.0, 100.0, 25.0)) } }
        assertFailsWith<PDFParseError> { page { operation("g", numbers(1)); fill(box(0.0, 40.0, 100.0, 41.0)) } }
    }
}
