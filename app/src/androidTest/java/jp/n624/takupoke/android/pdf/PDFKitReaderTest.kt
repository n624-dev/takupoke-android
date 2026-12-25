package jp.n624.takupoke.android.pdf

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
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

    private fun <T> withPDF(content: String, page: String = "", unicode: Boolean = true, action: (File) -> T): T {
        val cmap = "1 begincodespacerange <00> <FF> endcodespacerange 1 beginbfrange <41> <43> <0041> endbfrange"
        fun stream(value: String) = "<< /Length ${value.length} >>\nstream\n$value\nendstream"
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R /OCProperties << /OCGs [8 0 R 9 0 R] /D << /OFF [9 0 R] >> >> >>",
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 100] $page /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> " +
                "/ExtGState << /G0 << /ca 0 >> >> /Properties << /Shown 8 0 R /Hidden 9 0 R >> >> >>",
            stream(content),
            "<< /Type /Font /Subtype /TrueType /BaseFont /Fictional /FirstChar 65 /LastChar 67 /Widths [500 600 700] " +
                "/Encoding /WinAnsiEncoding /FontDescriptor 6 0 R ${if (unicode) "/ToUnicode 7 0 R" else ""} >>",
            "<< /Type /FontDescriptor /FontName /Fictional /Flags 32 /FontBBox [0 -200 1000 800] /ItalicAngle 0 " +
                "/Ascent 800 /Descent -200 /CapHeight 700 /StemV 80 >>",
            stream(cmap),
            "<< /Type /OCG /Name (Shown) >>",
            "<< /Type /OCG /Name (Hidden) >>",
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
