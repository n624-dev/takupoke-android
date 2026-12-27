package jp.n624.takupoke.android.pdf

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDF239Grid
import jp.n624.takupoke.core.pdf.PDFBox
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFParseError.Branch
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import jp.n624.takupoke.core.pdf.PDFRule
import jp.n624.takupoke.core.pdf.text
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every PDF is written here from plain objects, so each case controls exactly one instruction. */
class PDFKitReaderTest {
    private val grid = "10 10 180 80 re S\n"
    private val letters = "BT /F1 10 Tf 20 50 Td (AB) Tj ET\n"

    private fun <T> withPDF(
        content: String, page: String = "", unicode: Boolean = true, widths: String = "0 65535 500",
        editObject: (String) -> String = { it }, action: (File) -> T,
    ): T {
        val cmap = "1 begincodespacerange <00> <FF> endcodespacerange 1 beginbfrange <41> <43> <0041> endbfrange"
        fun stream(value: String) = "<< /Length ${value.length} >>\nstream\n$value\nendstream"
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R /OCProperties << /OCGs [8 0 R 9 0 R] /D << /OFF [9 0 R] >> >> >>",
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 100] $page /Contents 4 0 R /Resources << /Font << /F1 5 0 R " +
                "/F2 10 0 R /F3 10 0 R /F4 10 0 R >> /ExtGState << /G0 << /ca 0 >> /G1 << /LW 4 >> >> " +
                "/Properties << /Shown 8 0 R /Hidden 9 0 R >> >> >>",
            stream(content),
            "<< /Type /Font /Subtype /TrueType /BaseFont /Fictional /FirstChar 65 /LastChar 67 /Widths [500 600 700] " +
                "/Encoding /WinAnsiEncoding /FontDescriptor 6 0 R ${if (unicode) "/ToUnicode 7 0 R" else ""} >>",
            "<< /Type /FontDescriptor /FontName /Fictional /Flags 32 /FontBBox [0 -200 1000 800] /ItalicAngle 0 " +
                "/Ascent 800 /Descent -200 /CapHeight 700 /StemV 80 >>",
            stream(cmap),
            "<< /Type /OCG /Name (Shown) >>",
            "<< /Type /OCG /Name (Hidden) >>",
            "<< /Type /Font /Subtype /Type0 /Encoding /Identity-H /ToUnicode 11 0 R " +
                "/DescendantFonts [<< /Subtype /CIDFontType2 /FontDescriptor 6 0 R /DW 700 /W [$widths] >>] >>",
            stream("1 begincodespacerange <0000> <FFFF> endcodespacerange 1 beginbfchar <0041> <0041> endbfchar"),
        )
        val text = StringBuilder("%PDF-1.7\n")
        val offsets = objects.map(editObject).mapIndexed { index, value ->
            text.length.also { text.append("${index + 1} 0 obj\n$value\nendobj\n") }
        }
        val table = text.length
        text.append("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { text.append(it.toString().padStart(10, '0')).append(" 00000 n \n") }
        text.append("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$table\n%%EOF\n")
        val file = File.createTempFile("synthetic-", ".pdf", InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
        try {
            file.writeText(text.toString(), Charsets.ISO_8859_1)
            return action(file)
        } finally {
            file.delete()
        }
    }

    private fun timetable(content: String, page: String = "", unicode: Boolean = true): PDFPageLayout =
        withPDF(content, page, unicode) { PDFKitReader.read(it, MaterialKind.timetable) {}.single() }

    private fun special(content: String): PDFPageLayout = withPDF(content) { PDFKitReader.readSpecial(it) {}.single() }
    private fun recovery(content: String): PDFPageLayout = withPDF(content) { PDFKitReader.readForRecovery(it, true) {}.single() }

    private fun rejects(stage: Stage?, action: () -> Unit) {
        val error = assertThrows(PDFParseError::class.java) { action() }
        assertEquals(stage, error.stage)
    }

    @Test
    fun readsPositionsAndRules() {
        val page = timetable(grid + letters)
        assertEquals("AB", page.glyphs.text())
        assertEquals(listOf(20.0, 25.0), page.glyphs.map { it.x })
        assertTrue(page.glyphs.all { it.y == 42.0 && it.height == 10.0 })
        assertEquals(4, page.lines.size)
    }

    @Test
    fun recoveryChecksResourceDashesOnlyWhenStrokingAndRejectsReplacementText() {
        fun read(content: String, weekly: Boolean) = withPDF(content, editObject = {
            it.replace("/LW 4", "/D [[0 500] 0]").replace("/Shown 8 0 R", "/Replacement << /ActualText (C) >>")
        }) { PDFKitReader.readForRecovery(it, weekly) {}.single() }
        for (weekly in listOf(true, false)) {
            val plain = read(grid + letters, weekly)
            assertEquals("AB", plain.glyphs.text())
            assertEquals(4, plain.lines.size)
            assertEquals(plain, read("/G1 gs [] 0 d " + grid + letters, weekly))
            assertEquals(plain, read(grid + "/G1 gs " + letters, weekly))
            rejects(Stage.paintVisibility) { read("/G1 gs " + grid + letters, weekly) }
            rejects(Stage.paintVisibility) { read(grid + "/G1 gs BT 1 Tr ET " + letters, weekly) }
        }
        rejects(Stage.contentTags) { read(grid + "/Span /Replacement BDC " + letters + "EMC", false) }
    }

    @Test
    fun recoveryNamesEveryUnsupportedDashAndReplacementText() {
        val drawn = grid + letters
        for ((content, branch) in listOf(
            "1 0 d $drawn" to Branch.b070, "[1] -1 d $drawn" to Branch.b011, "[1 /A] 0 d $drawn" to Branch.b012,
            "[1 -1] 0 d $drawn" to Branch.b012, "[0 0] 0 d $drawn" to Branch.b013, "[3 3] 0 d $drawn" to Branch.b121,
            "$grid[3 3] 0 d BT 1 Tr ET $letters" to Branch.b208,
        )) failure(branch, Stage.paintVisibility) { recovery(content) }
        failure(Branch.b065, Stage.paintVisibility) {
            withPDF("/G1 gs $drawn", editObject = { it.replace("/LW 4", "/D [[3 3]]") }) { PDFKitReader.readForRecovery(it, true) {} }
        }
        // The weekly timetable refuses every marked content, the other documents only replacement text.
        val replaced = "$grid/Span << /ActualText (C) >> BDC $letters EMC"
        failure(Branch.b282) { recovery(replaced) }
        failure(Branch.b028, Stage.contentTags) { withPDF(replaced) { PDFKitReader.readForRecovery(it, false) {} } }
    }

    @Test
    fun mixedTypeSizesKeepTheThreeSourceLines() {
        val page = timetable(grid + "BT /F1 12 Tf 20 75 Td (AB) Tj /F1 8 Tf (C) Tj " +
            "/F1 12 Tf 0 -25 Td (BA) Tj 0 -25 Td (AC) Tj ET")
        assertTrue(page.glyphs.all { it.sourceLine != null })
        assertEquals(3, page.glyphs.map { it.sourceLine }.distinct().size)
        val cell = PDFBox(10.0, 10.0, 190.0, 90.0)
        assertEquals(listOf("ABC", "BA", "AC"), PDF239Grid(page).text(cell))
        assertEquals(listOf("ABC", "BA", "AC"), PDF239Grid(page).timetableText(cell))
    }

    @Test
    fun overprintedFragmentsAreAmbiguous() {
        val page = timetable(grid + letters + letters)
        val error = assertThrows(PDFParseError::class.java) {
            PDF239Grid(page).timetableText(PDFBox(10.0, 10.0, 190.0, 90.0))
        }
        assertEquals(PDFParseError.Code.ambiguous, error.code)
        assertEquals(Stage.fragmentOverlap, error.stage)
    }

    @Test
    fun readsThinFilledGridsAndRotatedPages() {
        val filled = "10 10 180 0.5 re f 10 10 0.5 80 re f\n"
        assertEquals(2, timetable(filled + letters).lines.size)
        val rotated = timetable(grid + letters, "/Rotate 90")
        assertEquals(100.0 to 200.0, rotated.width to rotated.height)
        assertEquals(listOf(20.0, 25.0), rotated.glyphs.map { it.y })
        rejects(Stage.pageRotation) { timetable(grid + letters, "/Rotate 45") }
    }

    @Test
    fun timetableRejectsWhatCanHideText() {
        rejects(Stage.characterMapping) { timetable(grid + letters, unicode = false) }
        rejects(Stage.characterMapping) { timetable("$grid/Span BMC $letters EMC") }
        rejects(Stage.characterMapping) { timetable("0 0 200 100 re W n $grid$letters") }
        rejects(Stage.characterMapping) { timetable("$grid/G0 gs $letters") }
        rejects(Stage.characterMapping) { timetable("$grid 3 Tr $letters") }
        rejects(Stage.clippingBounds) { timetable(grid + letters, "/CropBox [100 0 200 100]") }
        rejects(null) { timetable(letters) }
    }

    @Test
    fun specialSchedulesMayUseTagsAndClipping() {
        assertEquals("AB", special("$grid/Span BMC $letters EMC").glyphs.text())
        assertEquals("AB", special("$grid/OC /Shown BDC $letters EMC").glyphs.text())
        // The clip cuts a part of the first letter only.
        assertEquals("AB", special("$grid q 22 0 100 100 re W n $letters Q").glyphs.text())
        rejects(Stage.contentTags) { special("$grid/OC /Hidden BDC $letters EMC") }
        rejects(Stage.clippingBounds) { special("$grid q 100 0 100 100 re W n $letters Q") }
        rejects(Stage.characterMapping) { special("$grid 3 Tr $letters") }
        rejects(Stage.characterMapping) { special("$grid/G0 gs $letters") }
        rejects(Stage.vectorObjects) { special("$grid$letters/X0 Do") }
    }

    @Test
    fun aDottedDividerIsReadInSpecialSchedules() {
        val dots = (0 until 180).joinToString(" ") { "${10 + it} 80 0.5 0.5 re" } + " f "
        val underline = (0 until 40).joinToString(" ") { "${20 + it} 45 0.5 0.5 re" } + " f "
        val solid = special("$grid$letters").lines
        assertEquals(1, special("$dots$underline$grid$letters").lines.size - solid.size)
        assertEquals(timetable("$grid$letters").lines, timetable("$grid$dots$letters").lines)
    }

    @Test
    fun onlyVisiblePartsOfExamRulesSurviveNestedClips() {
        val page = special(
            "q 0 0 200 60 re W n q 2 0 0 2 10 0 cm 0 5 90 40 re W* n " +
                "60 0 m 60 45 l S 70 0 1 45 re f 5 40 m 80 40 l S Q " +
                "10 0 m 10 90 l S Q 20 0 m 20 90 l S $letters",
        )
        assertEquals(
            listOf(
                PDFRule(130.0, 40.0, 130.0, 90.0), PDFRule(151.0, 40.0, 151.0, 90.0),
                PDFRule(10.0, 40.0, 10.0, 100.0), PDFRule(20.0, 10.0, 20.0, 100.0),
            ),
            page.lines,
        )
        val rotated = withPDF("q 0 0 200 60 re W n 130 0 m 130 90 l S Q $letters", "/Rotate 90") {
            PDFKitReader.readSpecial(it) {}.single()
        }
        assertEquals(listOf(PDFRule(0.0, 130.0, 60.0, 130.0)), rotated.lines)
        rejects(Stage.clippingBounds) { special("$grid q 0 0 m 200 0 l 200 100 l h W n 130 0 m 130 90 l S Q $letters") }
        for (width in listOf("4 w", "/G1 gs")) {
            rejects(Stage.clippingBounds) { special("$grid q 0 0 129 100 re W n $width 130 0 m 130 90 l S Q $letters") }
        }
    }

    @Test
    fun compositeWidthsAreLimitedAcrossSelectedFonts() {
        val selected = "$grid BT /F2 10 Tf 20 50 Td <0041> Tj "
        fun read(rest: String, widths: String = "0 65535 500") = withPDF("$selected$rest ET", widths = widths) {
            PDFKitReader.read(it, MaterialKind.timetable) {}.single()
        }
        val error = assertThrows(PDFParseError::class.java) { read("/F3 10 Tf /F4 10 Tf") }
        assertEquals(PDFParseError.Code.limit, error.code)
        assertEquals(5.0, read("/F2 10 Tf /F2 10 Tf").glyphs.single().width, 0.001)
        assertEquals(7.0, read("", "0 64 500").glyphs.single().width, 0.001)
        rejects(Stage.characterMapping) { read("", "0 65 500 65 [600]") }
    }

    @Test
    fun recoveryAlsoProvesTheColours() {
        assertEquals("AB", recovery(grid + letters).glyphs.text())
        rejects(Stage.paintVisibility) { recovery("$grid 1 g $letters") }
        rejects(Stage.paintVisibility) { recovery("$grid$letters 1 g 15 40 60 30 re f") }
        // The live path follows iOS and does not judge colours.
        assertEquals("AB", timetable("$grid 1 g $letters").glyphs.text())
    }

    @Test
    fun damagedFilesAndInterruptionsAreReported() {
        val file = File.createTempFile("synthetic-", ".pdf", InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
        try {
            file.writeText("%PDF-1.7\nbroken")
            val error = assertThrows(PDFParseError::class.java) { PDFKitReader.readSpecial(file) {} }
            assertEquals(PDFParseError.Code.unreadable, error.code)
            assertNull(error.page)
        } finally {
            file.delete()
        }
        withPDF(grid + letters) {
            assertThrows(IllegalStateException::class.java) { PDFKitReader.readSpecial(it) { error("stop") } }
        }
    }

    private fun failure(branch: Branch, stage: Stage? = Stage.characterMapping, code: Code = Code.unsupported, read: () -> Unit) {
        val error = assertThrows(PDFParseError::class.java) { read() }
        assertEquals(branch, error.branch)
        assertEquals(code, error.code)
        assertEquals(stage, error.stage)
        assertEquals(1, error.page)
        assertNull(error.cell)
    }

    @Test fun malformedInstructionsCannotReturnTheValidPrefix() {
        val prefix = grid + letters
        val cases = listOf(
            "Td" to Branch.b272, "1 10 Tf" to Branch.b273, "1 Tj" to Branch.b274,
            "(A) TJ" to Branch.b276, "[/A] TJ" to Branch.b277, "/G0 gs" to Branch.b279,
            "BT 0 0 1 \"" to Branch.b281, "/Span BMC" to Branch.b282, "W*" to Branch.b282,
            "/Missing 10 Tf" to Branch.b285, "Q" to Branch.b307, "BT BT" to Branch.b308,
            "ET" to Branch.b309, "1 0 0 1 0 0 Tm" to Branch.b310, "0 1 Td" to Branch.b311,
            "3 Tr" to Branch.b312, "/F1 0 Tf" to Branch.b314, "[1] TJ" to Branch.b315,
            "BT /F2 10 Tf <00> Tj" to Branch.b316, "BT /F1 10 Tf (Z) Tj" to Branch.b317,
            "BT /F1 10 Tf 10000001 0 Td (A) Tj" to Branch.b318, "BT" to Branch.b320,
            "-1 w" to Branch.b195,
        )
        for ((instruction, branch) in cases) failure(branch) { timetable(prefix + instruction) }
        failure(Branch.b352, null, Code.unreadable) { timetable(prefix + "10 re") }
        failure(Branch.b408, null, Code.unreadable) { timetable(letters) }
        failure(Branch.b419, Stage.pageRotation) { timetable(prefix, "/Rotate 45") }
        failure(Branch.b288) { timetable(prefix, unicode = false) }
        failure(Branch.b029, Stage.contentTags) { special("$grid/OC /Hidden BDC $letters EMC") }
        failure(Branch.b343, Stage.vectorObjects) { special("$prefix/X0 Do") }
        failure(Branch.b010, Stage.clippingBounds) { special("$grid q 100 0 100 100 re W n $letters Q") }
    }

    @Test fun nestingLimitsIncludeTheLastLegalLevel() {
        fun marked(depth: Int) = special(grid + "/Span BMC ".repeat(depth) + letters + "EMC ".repeat(depth))
        fun saved(depth: Int) = timetable(grid + "q ".repeat(depth) + letters + "Q ".repeat(depth))
        val expected = timetable(grid + letters)
        assertEquals(marked(0), marked(64))
        assertEquals(expected, saved(64))
        failure(Branch.b021, null, Code.limit) { marked(65) }
        failure(Branch.b322, null, Code.limit) { saved(65) }
    }

    @Test fun compositeWidthsRejectInvalidRangesEvenForUnusedCodes() {
        fun read(widths: String) = withPDF(grid + "BT /F2 10 Tf 20 50 Td <0041> Tj ET", widths = widths) {
            PDFKitReader.read(it, MaterialKind.timetable) {}.single()
        }
        assertEquals(read("65 65 500"), read("65 [500] 65535 [700]"))
        for ((widths, branch) in listOf(
            "-1 [500]" to Branch.b293, "65536 [500]" to Branch.b293, "0.5 [500]" to Branch.b293,
            "1 2 500 2 [400]" to Branch.b294, "1 [-1]" to Branch.b294, "1" to Branch.b295,
            "65 [0]" to Branch.b319, "1 []" to Branch.b296, "65535 [500 600]" to Branch.b296, "1 [/A]" to Branch.b297,
            "2 1 500" to Branch.b298, "1 2" to Branch.b298,
        )) failure(branch) { read(widths) }
    }

    @Test fun fontResourcesAreValidatedBeforeTheFirstGlyph() {
        fun read(old: String, replacement: String, body: String = letters) =
            withPDF(grid + body, editObject = { it.replace(old, replacement) }) {
                PDFKitReader.read(it, MaterialKind.timetable) {}.single()
            }
        val composite = "BT /F2 10 Tf 20 50 Td <0041> Tj ET"
        assertEquals(timetable(grid + letters), read("/TrueType", "/Type1"))
        for ((old, value, branch) in listOf(
            Triple("/F1 5 0 R", "/F1 42", Branch.b286),
            Triple("/Ascent 800", "/Ascent /Invalid", Branch.b287),
            Triple("/TrueType", "/Type3", Branch.b291),
            Triple("/FontDescriptor 6 0 R", "", Branch.b292),
            Triple("/FirstChar 65", "/FirstChar 65.5", Branch.b300),
            Triple("[500 600 700]", "[500 600]", Branch.b300),
            Triple("[500 600 700]", "[500 600 /Invalid]", Branch.b301),
            Triple("/LastChar 67 /Widths [500 600 700]", "/LastChar 66 /Widths [500 600]", Branch.b302),
            Triple("/Descent -200", "/Descent 800", Branch.b324),
        )) failure(branch) { read(old, value) }
        failure(Branch.b290) { read("/Identity-H", "/Identity-V", composite) }
        failure(Branch.b299) { read("/W [0 65535 500]", "/W 500", composite) }
        failure(Branch.b278) { read("/LW 4", "/TR /Identity", "/G1 gs " + letters) }
        failure(Branch.b284, null, Code.limit) { timetable(grid + "BT /F1 10 Tf (" + "A".repeat(200_001) + ") Tj ET") }
    }

    @Test fun fontCountAndWidthBudgetsApplyToTheWholePage() {
        val budget = FontWidthBudget()
        budget.reserve(65_536)
        budget.reserve(65_536)
        assertEquals(PDFParseError(Code.limit, branch = Branch.b303), assertThrows(PDFParseError::class.java) { budget.reserve(1) })
        val entries = (1..129).joinToString(" ") { "/T$it 5 0 R" }
        fun select(count: Int) = withPDF(
            grid + "BT " + (1..count).joinToString(" ") { "/T$it 10 Tf" } + " 20 50 Td (AB) Tj ET",
            editObject = { it.replace("/F1 5 0 R", entries) },
        ) { PDFKitReader.read(it, MaterialKind.timetable) {}.single() }
        assertEquals(select(1), select(128))
        failure(Branch.b304, null, Code.limit) { select(129) }
    }

    @Test fun emptyAndMalformedFilesFailBeforeTheFirstPage() {
        withPDF(grid + letters) { file ->
            for ((content, branch) in listOf("" to Branch.b422, "%PDF-1.7" to Branch.b421)) {
                file.writeText(content)
                val error = assertThrows(PDFParseError::class.java) { PDFKitReader.readSpecial(file) {} }
                assertEquals(PDFParseError(Code.unreadable, branch = branch), error)
            }
        }
    }

    @Test fun unreadableStreamsIdentifyThePageOrFontThatOwnsThem() {
        fun corrupt(prefix: String) = withPDF(grid + letters, editObject = { obj ->
            if ("stream\n$prefix" in obj) obj.replace("/Length", "/Filter /Invalid /Length") else obj
        }) { PDFKitReader.read(it, MaterialKind.timetable) {} }
        failure(Branch.b289) { corrupt("1 begincodespacerange") }
        failure(Branch.b420, null, Code.unreadable) { corrupt("10 10 180 80") }
    }
}
