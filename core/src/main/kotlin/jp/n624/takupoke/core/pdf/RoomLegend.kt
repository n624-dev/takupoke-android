package jp.n624.takupoke.core.pdf

import kotlin.math.abs
import kotlinx.serialization.Serializable

/** Notes below the table, starred except in an exam. An absent or malformed legend leaves the lessons untouched. */
@Serializable
data class RoomLegend(val rooms: List<Room>, val electives: List<Elective> = emptyList()) {
    @Serializable
    data class Room(val alias: String?, val name: String, val place: String? = null) {
        val fullName get() = place?.let { "$name（$it）" } ?: name
    }

    @Serializable
    data class Elective(val option: String, val room: String)

    val isValid: Boolean
        get() {
            fun valid(text: String) = text.codePointCount(0, text.length) in 1..maximumLength
            return rooms.size + electives.size in 1..maximumItems &&
                rooms.all { valid(it.name) && (it.alias == null || valid(it.alias)) && (it.place == null || valid(it.place)) } &&
                electives.all { valid(it.option) && valid(it.room) }
        }

    companion object {
        const val maximumItems = 200
        const val maximumLength = 80

        private val unstarredItem = Regex("""[^:/*]+:[^:/()]+\([^:/()]+\)""")

        /** Without a star, the whole row must consist of rooms with an abbreviation and a place. */
        internal fun isUnstarredNote(row: List<PDFGlyph>) =
            PDFSchoolParser.key(text(row)).split('/').all(unstarredItem::matches)

        internal fun text(row: List<PDFGlyph>) = ordered(row).joinToString("") { it.text }

        internal fun isMark(glyph: PDFGlyph) = glyph.text.trim().let { it == "*" || it == "＊" }

        /**
         * [marks] holds the stars of each page, for a caller that has already gone through the glyphs.
         * [notes] holds further rows, see [isUnstarredNote].
         */
        fun read(
            pages: List<PDFPageLayout>, check: () -> Unit = {},
            marks: List<List<PDFGlyph>> = pages.map { it.glyphs.filter(::isMark) },
            notes: List<List<PDFGlyph>> = emptyList(),
        ): RoomLegend? {
            val rooms = linkedSetOf<Room>()
            val electives = linkedMapOf<String, Elective>()
            val starred = pages.asSequence().zip(marks.asSequence()).map { (page, stars) -> lines(page, stars) }
            for (group in starred + sequenceOf(notes.map(::text))) {
                check()
                for (line in group) {
                    for (item in PDFSchoolParser.key(line).split('/')) {
                        val pairs = item.split(',').filter(String::isNotEmpty).map { it.split(':') }
                        if (pairs.size > 1) {
                            if (pairs.all { it.size == 2 && it.all(String::isNotEmpty) }) {
                                for ((option, room) in pairs) electives.putIfAbsent(option, Elective(option, room))
                            }
                            continue
                        }
                        val alias = if (':' in item) item.substringBefore(':') else null
                        val value = item.substringAfter(':')
                        val open = value.lastIndexOf('(')
                        val place = if (value.endsWith(')') && open in 0 until value.length - 2) {
                            value.substring(open + 1, value.lastIndex)
                        } else null
                        val name = if (place == null) value else value.take(open)
                        if (alias == "" || (place == null && (alias == null || name.isEmpty()))) continue
                        rooms += Room(alias, name.ifEmpty { alias.orEmpty() }, place)
                    }
                    if (rooms.size + electives.size > maximumItems) return null
                }
            }
            return RoomLegend(rooms.toList(), electives.values.toList()).takeIf { it.isValid }
        }

        internal fun lines(page: PDFPageLayout, marks: List<PDFGlyph> = page.glyphs.filter(::isMark)): List<String> {
            if (marks.size > 100) return emptyList()
            return marks.sortedBy { it.cy }.mapNotNull { mark ->
                val reach = maxOf(mark.height * 0.4, 1.0)
                val row = page.glyphs.filter { abs(it.cy - mark.cy) <= reach }
                if (row.any { it.cx < mark.cx && it.text.isNotBlank() }) return@mapNotNull null
                text(row).trimStart().drop(1)
            }
        }

        /** Preserve overlapping voicing marks in drawing order. A step back starts a separate run. */
        private fun ordered(row: List<PDFGlyph>): List<PDFGlyph> {
            if (row.mapNotNull { it.sourceOrder }.toSet().size != row.size) return row.sortedBy { it.cx }
            val runs = mutableListOf<MutableList<PDFGlyph>>()
            for (glyph in row.sortedBy { it.sourceOrder }) {
                val last = runs.lastOrNull()?.last()
                if (last == null || glyph.cx < last.cx - maxOf(last.height, glyph.height) * 0.6) runs.add(mutableListOf())
                runs.last().add(glyph)
            }
            return runs.sortedBy { run -> run.minOf { it.cx } }.flatten()
        }
    }
}
