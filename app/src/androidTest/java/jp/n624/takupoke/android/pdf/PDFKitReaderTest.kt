package jp.n624.takupoke.android.pdf

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDF239Grid
import jp.n624.takupoke.core.pdf.PDFBox
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFParseError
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
        content: String, page: String = "", unicode: Boolean = true, widths: String = "0 65535 500", action: (File) -> T,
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
        val offsets = objects.mapIndexed { index, value ->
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
}
