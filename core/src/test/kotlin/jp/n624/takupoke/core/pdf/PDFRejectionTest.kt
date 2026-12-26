package jp.n624.takupoke.core.pdf

import jp.n624.takupoke.core.pdf.PDFParseError.Branch
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

class PDFRejectionTest {
    private fun rejects(code: Code, branch: Branch, stage: Stage? = null, operation: () -> Unit) {
        val failure = assertFailsWith<PDFParseError>(branch.rawValue) { operation() }
        assertEquals(PDFParseError(code, stage = stage, branch = branch), failure)
    }

    @Test fun diagnosticIdentifiersRemainUniqueAndRoundTripWithoutReusingReservedNumbers() {
        val expected = (1..438).filterNot { it == 423 }.map { "R" + it.toString().padStart(3, '0') }
        assertEquals(expected, Branch.entries.map { it.rawValue })
        val serializer = PDFParseError.BranchSerializer
        for ((value, branch) in expected.zip(Branch.entries)) {
            assertEquals("\"$value\"", Json.encodeToString(serializer, branch))
            assertEquals(branch, Json.decodeFromString(serializer, "\"$value\""))
        }
        for (value in listOf("R000", "R423", "R01", "b001", "R999")) {
            assertFailsWith<SerializationException> { Json.decodeFromString(serializer, "\"$value\"") }
        }
    }

    @Test fun unicodeMapRejectionsIdentifyTheExactInvalidPart() {
        val space = "1 begincodespacerange <00> <ff> endcodespacerange "
        val first = "1 beginbfchar <01> <0041> endbfchar "
        val valid = space + first
        val cases = listOf(
            "あ" to Branch.b325, "usecmap" to Branch.b326, "beginnotdefchar" to Branch.b326,
            "1 beginbfchar <02> 0042 endbfchar" to Branch.b327,
            "1 beginbfchar <02> <004> endbfchar" to Branch.b328,
            "1 beginbfchar <02> <00ZZ> endbfchar" to Branch.b329,
            "1 beginbfchar <0002> <0042> endbfchar" to Branch.b330,
            first to Branch.b331, "1 beginbfchar <02> <d800> endbfchar" to Branch.b331,
            "1 beginbfchar <02> <000a> endbfchar" to Branch.b331,
            "1 beginbfchar <02>" to Branch.b332, "/WMode 1" to Branch.b333,
            "0 beginbfchar endbfchar" to Branch.b334, "65537 beginbfchar" to Branch.b334,
            "1 begincodespacerange <00> <01ff> endcodespacerange" to Branch.b335,
            space to Branch.b336, "1 begincodespacerange <03> <02> endcodespacerange" to Branch.b336,
            "1 beginbfrange <03> <02> <0042> endbfrange" to Branch.b337,
            "1 beginbfrange <02> <03> [<0042> <0043> <0044>] endbfrange" to Branch.b338,
            "1 beginbfrange <02> <03> <ffff> endbfrange" to Branch.b339,
            "1 beginbfchar <02> <0042> endbfrange" to Branch.b340,
        )
        for ((suffix, branch) in cases) rejects(Code.unsupported, branch, Stage.characterMapping) {
            PDF239UnicodeMap.read((valid + suffix).encodeToByteArray())
        }
        rejects(Code.unsupported, Branch.b341, Stage.characterMapping) { PDF239UnicodeMap.read(space.encodeToByteArray()) }
        val accepted = valid + "/WMode 0 1 beginbfrange <02> <03> [<0042> <0043>] endbfrange"
        val mapping = PDF239UnicodeMap.read(accepted.encodeToByteArray())
        assertEquals(1, mapping.bytes)
        assertEquals(mapOf(1 to "A", 2 to "B", 3 to "C"), mapping.values)
    }

    @Test fun pathsLimitSubpathsAndPointsSeparately() {
        fun reader() = PDF239PathReader(PDF239DisplayTransform(0.0, 0.0, 200.0, 100.0, 0))
        val point = listOf(0.0, 0.0)
        val rectangle = listOf(0.0, 0.0, 10.0, 10.0)
        val paths = reader()
        repeat(10_000) { paths.operation("m", point) }
        assertEquals(10_000, paths.currentPath.size)
        rejects(Code.limit, Branch.b346) { paths.operation("m", point) }
        val boxes = reader()
        repeat(10_000) { boxes.operation("re", rectangle) }
        assertEquals(10_000, boxes.currentPath.size)
        rejects(Code.limit, Branch.b344) { boxes.operation("re", rectangle) }
        val points = reader()
        points.operation("m", point)
        repeat(9_999) { points.operation("l", point) }
        assertEquals(10_000, points.currentPath.single().size)
        rejects(Code.limit, Branch.b345) { points.operation("l", point) }
        val stack = reader()
        repeat(64) { stack.operation("q") }
        rejects(Code.limit, Branch.b348) { stack.operation("q") }
        repeat(64) { stack.operation("Q") }
        rejects(Code.unreadable, Branch.b347) { stack.operation("Q") }
        rejects(Code.unreadable, Branch.b352) { reader().operation("m", listOf(Double.NaN, 1.0)) }
    }

    @Test fun invisiblePaintAndInvalidColourStateAreDistinguished() {
        val glyph = PDFGlyph("A", 20.0, 20.0, 5.0, 10.0)
        fun paint(vararg values: Double) = PDFPaintVisibility().apply {
            operation("rg", values.toList())
            glyph(glyph)
            validate()
        }
        paint(0.0, 0.0, 0.0)
        rejects(Code.unsupported, Branch.b203, Stage.paintVisibility) { paint(1.0, 1.0, 1.0) }
        rejects(Code.unsupported, Branch.b006, Stage.paintVisibility) { paint(0.0, 0.0, 1.01) }
        rejects(Code.unsupported, Branch.b019, Stage.paintVisibility) { paint(0.0, 0.0) }
        rejects(Code.unsupported, Branch.b007, Stage.paintVisibility) { PDFPaintVisibility().colourSpace(false, 2) }
        val state = PDFPaintVisibility()
        repeat(64) { state.operation("q") }
        rejects(Code.limit, Branch.b189) { state.operation("q") }
        repeat(64) { state.operation("Q") }
        rejects(Code.unsupported, Branch.b190, Stage.characterMapping) { state.operation("Q") }
    }

    @Test fun visibleBoundsIncludeExactlyTheEdgesOfThePage() {
        val glyph = PDFGlyph("A", 95.0, 90.0, 5.0, 10.0)
        val rule = PDFRule(0.0, 0.0, 100.0, 0.0)
        val page = PDFPageLayout(100.0, 100.0, listOf(glyph), listOf(rule))
        page.requireVisibleBounds()
        for (size in listOf(Double.NaN, Double.POSITIVE_INFINITY, 0.0, -1.0)) {
            rejects(Code.unsupported, Branch.b001, Stage.rasterInput) { page.copy(width = size).requireVisibleBounds() }
            rejects(Code.unsupported, Branch.b001, Stage.rasterInput) { page.copy(height = size).requireVisibleBounds() }
        }
        for (bad in listOf(glyph.copy(x = -0.01), glyph.copy(width = 5.01), glyph.copy(height = 10.01), glyph.copy(y = Double.NaN))) {
            rejects(Code.unsupported, Branch.b002, Stage.rasterInput) { page.copy(glyphs = listOf(bad)).requireVisibleBounds() }
        }
        for (bad in listOf(rule.copy(x1 = -0.01), rule.copy(x2 = 100.01), rule.copy(y2 = Double.NaN))) {
            rejects(Code.unsupported, Branch.b003, Stage.rasterInput) { page.copy(lines = listOf(bad)).requireVisibleBounds() }
        }
        val recorder = PDFDiagnosticRecorder()
        val attached = recorder.attaching(IllegalArgumentException("damaged input"))
        assertEquals(PDFParseError(Code.unreadable, branch = Branch.b032, trace = recorder.snapshot), attached)
    }

    @Test fun fragmentsRequireUniqueOrderAndAnUnambiguousBand() {
        val box = PDFBox(0.0, 0.0, 100.0, 100.0)
        val a = PDFGlyph("A", 2.0, 2.0, 5.0, 10.0, 0, 0)
        val b = a.copy(text = "B", x = 7.0, sourceLine = 1, sourceOrder = 1)
        val c = b.copy(text = "C", x = 12.0, sourceLine = 2, sourceOrder = 2)
        fun grid(vararg glyphs: PDFGlyph) = PDF239Grid(PDFPageLayout(100.0, 100.0, glyphs.toList(), emptyList()))
        assertEquals(listOf("ABC"), grid(c, a, b).timetableText(box))
        rejects(Code.unsupported, Branch.b360, Stage.gridColumn) { grid(a).column(5.0, 5.0) }
        rejects(Code.unsupported, Branch.b358, Stage.gridCell) { grid(a).box(5.0, 5.0) }
        for (bad in listOf(b.copy(sourceOrder = 0), b.copy(sourceLine = null), b.copy(sourceOrder = -1))) {
            rejects(Code.ambiguous, Branch.b357, Stage.textOrder) { grid(a, bad).timetableRows(box) }
        }
        rejects(Code.ambiguous, Branch.b354, Stage.fragmentOverlap) { grid(a, b.copy(x = a.x)).timetableRows(box) }
        // Equal centres keep source order. Only C aligns to both of the first two bands.
        rejects(Code.ambiguous, Branch.b355, Stage.fragmentAlignment) {
            grid(a, b.copy(y = 2.5, height = 9.0), c.copy(y = 2.25, height = 9.5)).timetableRows(box)
        }
        val limit = "字".repeat(1365) + "A"
        assertEquals(listOf(limit), grid(a.copy(text = limit)).timetableText(box))
        rejects(Code.limit, Branch.b356) { grid(a.copy(text = limit + "B")).timetableText(box) }
    }

    @Test fun textAndPathReadersHaveIndependentOperationBudgets() {
        val text = PDF239TextGeometry()
        val paths = PDF239PathReader(PDF239DisplayTransform(0.0, 0.0, 100.0, 100.0, 0))
        val spacing = listOf(0.0)
        repeat(1_000_000) {
            text.operation("Tc", spacing)
            paths.operation("n")
        }
        rejects(Code.limit, Branch.b323) { text.operation("Tc", spacing) }
        rejects(Code.limit, Branch.b353) { paths.operation("n") }
        val paint = PDFPaintVisibility()
        val glyph = PDFGlyph("A", 2.0, 2.0, 4.0, 6.0)
        repeat(100_000) { paint.glyph(glyph) }
        rejects(Code.limit, Branch.b009) { paint.glyph(glyph) }
    }

    @Test fun invalidTransformSpacingAndFontMetricsAreSeparateFailures() {
        val identity = listOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
        assertEquals(PDF239TextMatrix(), PDF239TextMatrix.of(identity))
        for (matrix in listOf(identity.dropLast(1), identity.dropLast(1) + Double.NaN)) {
            rejects(Code.unsupported, Branch.b305, Stage.characterMapping) { PDF239TextMatrix.of(matrix) }
            rejects(Code.unsupported, Branch.b306, Stage.characterMapping) { PDF239TextGeometry().operation("cm", matrix) }
        }
        for (width in listOf(-1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            rejects(Code.unsupported, Branch.b324, Stage.characterMapping) {
                PDF239TextFont(mapOf(65 to "A"), 1, mapOf(65 to width), 0.0, 800.0, -200.0)
            }
        }
    }

    @Test fun curvesAndPaintOverTextFailForDifferentReasons() {
        val clip = PDFBox(0.0, 0.0, 100.0, 100.0)
        val rectangle = listOf(PDFPoint(10.0, 10.0), PDFPoint(80.0, 10.0), PDFPoint(80.0, 80.0), PDFPoint(10.0, 80.0))
        val glyph = PDFGlyph("A", 20.0, 20.0, 5.0, 10.0)
        fun draw(curved: Boolean, covers: Boolean) {
            val paint = PDFPaintVisibility()
            if (covers) paint.glyph(glyph)
            paint.operation("g", listOf(1.0))
            paint.paths(listOf(rectangle + rectangle.first()), true, false, 1.0, curved, clip)
            paint.operation("g", listOf(0.0))
            if (!covers) paint.glyph(glyph)
            paint.validate()
        }
        draw(curved = false, covers = false)
        rejects(Code.unsupported, Branch.b020, Stage.paintVisibility) { draw(curved = true, covers = false) }
        rejects(Code.unsupported, Branch.b212, Stage.paintVisibility) { draw(curved = false, covers = true) }
    }

    @Test fun pathPaintWorkIncludesSegmentsThatDoNotProduceRules() {
        fun reader() = PDF239PathReader(PDF239DisplayTransform(0.0, 0.0, 200.0, 100.0, 0))
        val box = listOf(10.0, 10.0, 20.0, 20.0)
        fun batch(paths: PDF239PathReader, count: Int) {
            repeat(count) { paths.operation("re", box) }
            paths.operation("S")
        }
        val rules = reader()
        repeat(5) { batch(rules, 5000) }
        assertEquals(100_000, rules.lines.size)
        rejects(Code.limit, Branch.b351) { batch(rules, 1) }
        val diagonal = reader()
        diagonal.operation("cm", listOf(1.0, 1.0, -1.0, 1.0, 100.0, 0.0))
        // Each rectangle contributes one path and four non-axis-aligned segments.
        repeat(20) { batch(diagonal, 10_000) }
        assertEquals(emptyList(), diagonal.lines)
        rejects(Code.limit, Branch.b350) { batch(diagonal, 1) }
    }
}
