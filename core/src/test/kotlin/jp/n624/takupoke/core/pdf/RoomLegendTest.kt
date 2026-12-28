package jp.n624.takupoke.core.pdf

import jp.n624.takupoke.core.pdf.RoomLegend.Elective
import jp.n624.takupoke.core.pdf.RoomLegend.Room
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoomLegendTest {
    private fun glyphs(text: String, y: Double = 500.0, order: Int = 0) = text.mapIndexed { index, ch ->
        PDFGlyph(ch.toString(), 40 + index * 8.0, y, 8.0, 8.0, sourceOrder = order + index)
    }

    private fun page(row: List<PDFGlyph>) = PDFPageLayout(800.0, 600.0, row, emptyList())

    @Test fun starredRowsGiveUniqueRoomsAndOrderedOptions() {
        val first = page(glyphs("* 架A：架空教室A（架空棟1階）/架空広場（架空棟2階）") +
            glyphs("* 芸術/音楽：架空教室C，美術：架空教室D", 520.0, 100) + glyphs("架空科目A 架B", 200.0, 200))
        val last = page(glyphs("＊ 架A:架空教室A(架空棟1階)/架B:(別棟)/美術:別室,書道:架空教室E"))
        val legend = requireNotNull(RoomLegend.read(listOf(first, last)))
        assertEquals(listOf(Room("架A", "架空教室A", "架空棟1階"), Room(null, "架空広場", "架空棟2階"),
            Room("架B", "架B", "別棟")), legend.rooms)
        assertEquals("架空教室A（架空棟1階）", legend.rooms.first().fullName)
        assertEquals(listOf(Elective("音楽", "架空教室C"), Elective("美術", "架空教室D"), Elective("書道", "架空教室E")), legend.electives)
    }

    @Test fun interiorMarksSentencesAndMissingNotesAreIgnored() {
        for (line in listOf("4XY * 架A：架空教室A（架空棟1階）", "* 架空の連絡，当日に確認すること", "架A：架空教室A（架空棟1階）",
            "* :/架B:", "*".repeat(101) + "架A:架空室")) assertNull(RoomLegend.read(listOf(page(glyphs(line)))))
        assertNull(RoomLegend.read(emptyList()))
    }

    @Test fun drawingOrderWithinRunsKeepsOverlappingMarks() {
        fun glyph(text: String, x: Double, order: Int) = PDFGlyph(text, x, 500.0, 8.0, 8.0, sourceOrder = order)
        val row = glyphs("* 架A：", order = 50) + listOf(glyph("カ", 90.0, 10), glyph("゛", 89.0, 11), glyph("ク", 98.0, 12))
        assertEquals(listOf(" 架A：カ゛ク"), RoomLegend.lines(page(row)))
        val unordered = glyphs("* 架A:架空室").reversed().map { it.copy(sourceOrder = null) }
        assertEquals(listOf(" 架A:架空室"), RoomLegend.lines(page(unordered)))
    }

    @Test fun oversizedNotesAreRejected() {
        assertFalse(RoomLegend(listOf(Room(null, "架".repeat(81), "架空棟"))).isValid)
        assertFalse(RoomLegend(emptyList()).isValid)
        val many = (0..200).map { Room("架$it", "架空室$it") }
        assertFalse(RoomLegend(many).isValid)
        assertTrue(RoomLegend(many.dropLast(1)).isValid)
    }
}
