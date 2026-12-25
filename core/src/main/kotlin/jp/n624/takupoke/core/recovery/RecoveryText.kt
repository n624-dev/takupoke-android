package jp.n624.takupoke.core.recovery

import java.text.BreakIterator
import java.text.Normalizer
import java.time.LocalDate
import java.util.Locale
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.schoolWeekday
import jp.n624.takupoke.core.pdf.PDFGlyph
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import jp.n624.takupoke.core.pdf.isPDFSpace

internal fun unsupported(stage: Stage? = null) = PDFParseError(Code.unsupported, stage = stage)

internal fun ambiguous(stage: Stage? = null) = PDFParseError(Code.ambiguous, stage = stage)

internal fun overLimit() = PDFParseError(Code.limit)

internal object RecoveryText {
    /** Compatibility form without any whitespace. */
    fun key(text: String): String = buildString {
        Normalizer.normalize(text, Normalizer.Form.NFKC).codePoints().forEach { if (!isPDFSpace(it)) appendCodePoint(it) }
    }

    fun joined(glyphs: List<PDFGlyph>): String = glyphs.joinToString("") { it.text }

    fun bytes(text: String): Int = text.toByteArray().size

    fun parts(text: String): List<String> = text.replace('･', '・').split('・')

    fun hasSeparator(text: String): Boolean = text.any { it in "・･/／" }

    /** The user-visible characters of the text. */
    fun characters(text: String): List<String> {
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(text)
        return buildList {
            var start = iterator.first()
            var end = iterator.next()
            while (end != BreakIterator.DONE) {
                add(text.substring(start, end))
                start = end
                end = iterator.next()
            }
        }
    }

    /** A printed school year at the characters [first] until [end] of its row. */
    data class YearMarker(val year: Int, val first: Int, val end: Int)

    private val yearPattern = Regex("(?<!\\p{N})(?:令和[^年]*?|\\p{N}+)年度")

    /** Numbers keep their printed form until a marker is found: a Roman numeral must not turn into letters and hide it. */
    fun yearMarkers(header: String): List<YearMarker> {
        val normalized = StringBuilder()
        val origins = mutableListOf<Int>()
        characters(header).forEachIndexed { index, character ->
            for (codePoint in character.codePoints().toArray()) {
                val printed = String(Character.toChars(codePoint))
                val value = when (Character.getType(codePoint).toByte()) {
                    Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER -> when {
                        Character.isBmpCodePoint(codePoint) -> printed
                        Character.isDigit(codePoint) -> Character.digit(codePoint, 10).toString()
                        else -> "Ⅿ"
                    }
                    else -> Normalizer.normalize(printed, Normalizer.Form.NFKC)
                }
                for (part in value) {
                    if (isPDFSpace(part.code)) continue
                    normalized.append(part)
                    origins += index
                }
            }
        }
        return yearPattern.findAll(normalized).map { match ->
            val era = match.value.startsWith("令和")
            val digits = Normalizer.normalize(match.value.removePrefix("令和").removeSuffix("年度"), Normalizer.Form.NFKC)
            val validLength = if (era) digits.length in 1..2 else digits.length == 4
            if (!validLength || digits.any { it !in '0'..'9' }) throw unsupported(Stage.yearHeading)
            val value = digits.toInt()
            val year = if (era) 2018 + value else value
            if (value < 1 || year !in 1900..9998) throw unsupported(Stage.yearHeading)
            YearMarker(year, origins[match.range.first], origins[match.range.last] + 1)
        }.toList()
    }

    private val monthDay = Regex("([0-9]{1,2})月([0-9]{1,2})日(?:\\(([月火水木金土日])(?:曜日?)?\\)|([月火水木金土日])(?:曜日?)?)?")
    private val slashDay = Regex("([0-9]{1,2})/([0-9]{1,2})")

    private fun date(match: MatchResult, schoolYear: Int): LocalDate? {
        val month = match.groupValues[1].toInt()
        return SchoolDate(if (month >= 4) schoolYear else schoolYear + 1, month, match.groupValues[2].toInt())
    }

    /** The whole text must be one date, and a printed weekday must agree with it. */
    fun examDate(text: String, schoolYear: Int): LocalDate? {
        val match = monthDay.matchEntire(text) ?: return null
        val date = date(match, schoolYear) ?: return null
        val weekday = match.groupValues[3] + match.groupValues[4]
        return date.takeIf { weekday.isEmpty() || weekday == weekdayName(date) }
    }

    fun returnDate(text: String, schoolYear: Int): LocalDate? = slashDay.matchEntire(text)?.let { date(it, schoolYear) }

    fun weekdayName(date: LocalDate): String = "月火水木金土日"[date.schoolWeekday - 1].toString()

    /** 「1・2・3時限連続」 must not be read as 「2・3時限連続」: a heading that continues a longer number or list is refused. */
    fun allWholeHeadings(text: String, matches: List<MatchResult>): Boolean {
        var first = 0
        while (first < matches.size) {
            var next = first + 1
            // Complete headings may abut once the spaces are gone.
            while (next < matches.size && matches[next - 1].range.last + 1 == matches[next].range.first) next++
            val start = matches[first].range.first
            val end = matches[next - 1].range.last + 1
            fun digitBefore(index: Int) = index > 0 && Character.isDigit(text.codePointBefore(index))
            fun digitAt(index: Int) = index < text.length && Character.isDigit(text.codePointAt(index))
            val followsHeading = first > 0 && matches[first - 1].range.last + 1 == start - 1
            val continuesList = start >= 2 && text[start - 1] in "・･" && !followsHeading && digitBefore(start - 1)
            val clockContinues = end < text.length && text[end] in ":." && digitAt(end + 1)
            if (digitBefore(start) || continuesList || digitAt(end) || clockContinues) return false
            first = next
        }
        return true
    }
}
