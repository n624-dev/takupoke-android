package jp.n624.takupoke.core.special

import java.time.LocalDate
import jp.n624.takupoke.core.pdf.PDF239Grid
import jp.n624.takupoke.core.pdf.PDFGlyph
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFSchoolParser
import jp.n624.takupoke.core.pdf.RoomLegend

/**
 * The remarks below the exam table of the first year that name the classroom of a department's exam:
 * 「4月1日(水)の架空演習ITの試験は、1年3組教室で架空学科のみ実施します。」 and
 * 「4月2日(木)の架空基礎の試験会場は、CNが1年1組、ESが1年2組、ITが1年3組です。」.
 * Another wording is left out, and the room stays blank as in the table.
 */
internal class ExamRoomNotes(private val notes: Set<Note>) {
    /** [subject] ends with the department when the remark names a room for each. */
    data class Note(val month: Int, val day: Int, val subject: String, val room: String)

    /** Null unless the remarks name exactly one room for the exam. */
    fun room(date: String, subject: String): String? {
        if (notes.isEmpty()) return null
        val day = LocalDate.parse(date)
        val key = subjectKey(subject)
        return notes.filter { it.month == day.monthValue && it.day == day.dayOfMonth && it.subject == key }
            .map { it.room }.distinct().singleOrNull()
    }

    companion object {
        private val remark = Regex(
            "(?<![0-9])([0-9]{1,2})月([0-9]{1,2})日(?:\\([月火水木金土日]\\))?の([^。、,]{1,40}?)の試験(?:会場)?は[、,]?([^。]{1,200})。",
        )
        private val oneRoom = Regex("([1-5]年[1-9]組)(?:教室)?で(?:[^0-9、,。]{1,30}のみ)?(?:実施します|実施する|行います|行う)")
        private const val PAIR = "(CN|ES|IT)が([1-5]年[1-9]組)(?:教室)?"
        private val pair = Regex(PAIR)
        private val pairs = Regex("$PAIR(?:[、,]$PAIR)*です")

        /** Punctuation can stand off the middle of its row, so the drawn lines are read as well. */
        fun read(page: PDFPageLayout, rows: List<List<PDFGlyph>>): ExamRoomNotes {
            val text = rows.joinToString("", transform = RoomLegend::text)
            if ("試験は" !in text && "試験会場" !in text) return ExamRoomNotes(emptySet())
            val drawn = try {
                PDF239Grid.contentRows(page.glyphs).joinToString("") { row -> row.joinToString("") { it.text } }
            } catch (_: PDFParseError) {
                ""
            }
            return ExamRoomNotes(parse(text) + parse(drawn))
        }

        fun parse(text: String): Set<Note> = remark.findAll(PDFSchoolParser.key(text)).flatMap { match ->
            val (month, day, name, body) = match.destructured
            fun note(suffix: String, room: String) = Note(month.toInt(), day.toInt(), subjectKey(name) + suffix, room)
            val single = oneRoom.matchEntire(body)
            when {
                single != null -> sequenceOf(note("", single.groupValues[1]))
                pairs.matches(body) -> pair.findAll(body).map { note(it.groupValues[1], it.groupValues[2]) }
                else -> emptySequence()
            }
        }.toSet()

        /** 「架空基礎（IT）」 and 「架空基礎IT」 are the same exam. */
        private fun subjectKey(value: String) = PDFSchoolParser.key(value).filterNot { it in "()・" }
    }
}
