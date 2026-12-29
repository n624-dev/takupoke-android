package jp.n624.takupoke.core.special

import jp.n624.takupoke.core.pdf.PDF239Grid
import jp.n624.takupoke.core.pdf.PDF239SchoolParser
import jp.n624.takupoke.core.pdf.PDFGlyph
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFParseError.Branch
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import jp.n624.takupoke.core.pdf.text

private const val CLOCK_RANGE = "([0-9]{1,2}:[0-9]{2})[~〜]([0-9]{1,2}:[0-9]{2})"
private val singlePattern = Regex("([1-8])時限目$CLOCK_RANGE")
private val consecutivePattern = Regex("([1-8])[・･]([1-8])時限連続$CLOCK_RANGE")

/** Reads the clock chart printed next to the table: single periods and consecutive periods. */
fun PDF239SpecialScheduleParser.readPeriodTimes(
    page: PDFPageLayout,
    count: Int,
    pageNumber: Int,
    rows: List<List<PDFGlyph>> = PDF239Grid.rows(page.glyphs),
): PDF239SpecialScheduleParser.Times {
    fun ambiguous(branch: Branch) =
        PDFParseError(Code.ambiguous, page = pageNumber, stage = Stage.periodHeading, branch = branch)

    val single = mutableMapOf<Int, String>()
    val consecutive = mutableMapOf<String, String>()
    for (row in rows) {
        val text = PDF239SchoolParser.key(row.text())
        val singles = singlePattern.findAll(text).toList()
        val pairs = consecutivePattern.findAll(text).toList()
        if (!areWholeHeadings((singles + pairs).map { it.range }, text)) throw ambiguous(Branch.b424)
        for (match in singles) {
            val (period, start, end) = match.destructured
            val range = clockRange(start, end)
            if (period.toInt() > count || range == null || single.put(period.toInt(), range) != null) {
                throw ambiguous(Branch.b407)
            }
        }
        for (match in pairs) {
            val (first, last, start, end) = match.destructured
            val range = clockRange(start, end)
            if (first.toInt() >= last.toInt() || last.toInt() > count || range == null ||
                consecutive.put("$first-$last", range) != null
            ) throw ambiguous(Branch.b406)
        }
    }
    if (single.size != count) {
        throw PDFParseError(Code.unsupported, page = pageNumber, stage = Stage.periodHeading, branch = Branch.b405)
    }
    return PDF239SpecialScheduleParser.Times(single = single, consecutive = consecutive)
}

/** False when a match is only a part of a longer number, clock or period list. */
private fun areWholeHeadings(ranges: List<IntRange>, text: String): Boolean {
    val matches = ranges.sortedBy { it.first }
    var first = 0
    while (first < matches.size) {
        var next = first + 1
        // Space normalization can place two complete headings directly next
        // to each other. Their shared edge is a real grammar boundary.
        while (next < matches.size && matches[next - 1].last + 1 == matches[next].first) next += 1
        val start = matches[first].first
        val end = matches[next - 1].last + 1
        // A dot after an unmatched digit belongs to a longer period list.
        // A dot separating two complete headings is independent punctuation.
        val followsHeading = first > 0 && matches[first - 1].last + 1 == start - 1
        val startsInPeriodList = start >= 2 && text[start - 1] in "・･" && isDecimalDigit(text, start - 2) &&
            !followsHeading
        // A colon or decimal point followed by a number extends the clock.
        val clockContinues = end < text.length && text[end] in ":." && isDecimalDigit(text, end + 1)
        if (isDecimalDigit(text, start - 1) || startsInPeriodList || isDecimalDigit(text, end) || clockContinues) {
            return false
        }
        first = next
    }
    return true
}

/** A digit of any script, also when [index] points at the second half of a surrogate pair. */
private fun isDecimalDigit(text: String, index: Int): Boolean {
    if (index !in text.indices) return false
    val insidePair = index > 0 && text[index].isLowSurrogate() && text[index - 1].isHighSurrogate()
    return Character.isDigit(text.codePointAt(if (insidePair) index - 1 else index))
}

private fun clockRange(start: String, end: String): String? {
    val first = paddedClock(start) ?: return null
    val last = paddedClock(end) ?: return null
    return if (first < last) "$first〜$last" else null
}

private fun paddedClock(text: String): String? {
    val (hour, minute) = text.split(":").map { it.toInt() }
    if (hour !in 0..23 || minute !in 0..59) return null
    return text.padStart(5, '0')
}
