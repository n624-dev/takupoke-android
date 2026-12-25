package jp.n624.takupoke.core.special

import java.text.Normalizer
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.pdf.PDFDisplayText

object TimetableDisplayText {
    private val rangeMark = Regex("[〜～~]")
    private val halfwidthRun = Regex("[\uFF61-\uFF9F]+")

    private val english: Boolean get() = JapaneseDateDisplay.isEnglish(JapaneseDateDisplay.locale)

    fun cellSubject(value: String): String = value.replace("・", "•")

    fun cardLine(value: String): String = value.replace("\n", " ")

    /**
     * TalkBack receives complete names, independently of the card's visual
     * abbreviation and truncation. Keeps each field's meaning explicit.
     */
    fun lessonAccessibilityLabel(
        names: TimetableLessonNames,
        time: String?,
        kind: String? = null,
        previous: Boolean = false,
        inProgress: Boolean = false,
    ): String = buildList {
        if (!kind.isNullOrEmpty()) add(kind)
        if (names.detailSubject.isNotEmpty()) add(tr("科目、%@", continuous(names.detailSubject)))
        add(if (time.isNullOrEmpty()) tr("時刻未確認") else tr("時刻、%@", clockRange(time)))
        if (names.detailTeacher.isNotEmpty()) add(tr("教員、%@", continuous(names.detailTeacher)))
        if (names.detailRoom.isNotEmpty()) add(tr("教室、%@", continuous(names.detailRoom)))
        if (previous) add(tr("前回結果"))
        if (inProgress) add(tr("授業中"))
    }.joinToString(if (english) ", " else "、")

    /**
     * Chooses the first spelling that fits one line. If none does, keeps the
     * last short spelling intact so the card can grow instead of truncating it.
     */
    fun changeCardSubject(source: String, short: String?, fitsOneLine: (String) -> Boolean): String {
        val spellings = changeCardSpellings(source, short)
        return spellings.firstOrNull(fitsOneLine) ?: spellings.last()
    }

    /** The spellings in the order they are tried; the last one is used when none fits one line. */
    fun changeCardSpellings(source: String, short: String?): List<String> {
        val original = cardLine(continuous(source))
        val shortened = short?.let { cardLine(continuous(it)) }
        val fallback = if (shortened == null) listOf(original) else listOf(shortened, halfwidthKana(shortened))
        return withoutRepetition(listOf(original, halfwidthKana(original)) + fallback)
    }

    /** The room as written, then with half-width katakana for a card it does not fit. */
    fun roomSpellings(source: String): List<String> =
        withoutRepetition(listOf(continuous(source), PDFDisplayText.continuous(halfwidthKana(source))).map(::cardLine))

    /**
     * The card's short names in both widths, or without any the full name with
     * half-width katakana; null without either.
     */
    fun shorterSpellings(full: String, short: List<String>): List<String>? {
        val halfwidth = halfwidthKana(full)
        val values = short.flatMap { listOf(it, halfwidthKana(it)) }
            .filter { it.isNotEmpty() && it != full && it != halfwidth }.distinct()
        return values.ifEmpty { listOf(halfwidth).filter { it != full } }.ifEmpty { null }
    }

    /** Leaves out a spelling equal to the one before it. */
    private fun withoutRepetition(values: List<String>): List<String> =
        values.filterIndexed { index, value -> index == 0 || values[index - 1] != value }

    fun periodLabel(first: Int, last: Int? = null): String =
        if (last != null && first != last) tr("%lld〜%lld限", first, last) else tr("%lld限", first)

    fun periodListLabel(periods: List<Int>): String {
        if (periods.isEmpty()) return ""
        val first = periods.first()
        val last = periods.last()
        if (english && first <= last && (first..last).toList() == periods) return periodLabel(first, last)
        return tr("%@限", periods.joinToString(if (english) ", " else "・"))
    }

    fun clockRange(value: String): String = periodTime(value).replace("\n", "")

    /** Start, range mark and end on three lines; text without a range is returned as it is. */
    fun periodTime(value: String): String {
        val separator = rangeMark.find(value) ?: return value
        val start = value.substring(0, separator.range.first).trim()
        val end = value.substring(separator.range.last + 1).trim()
        return "$start\n${if (english) "–" else "〜"}\n$end"
    }

    fun className(value: String): String = kana(value).replace("_", "-")

    fun classNames(values: List<String>): String = values.joinToString(tr("・")) { className(it) }

    /**
     * Converts halfwidth katakana only when presenting timetable data. Source
     * names stay unchanged so exact mapping rules still match PDF aliases.
     */
    fun kana(value: String): String =
        halfwidthRun.replace(value) { Normalizer.normalize(it.value, Normalizer.Form.NFKC) }

    /** Compact katakana, for a label that does not fit a card. */
    fun halfwidthKana(value: String): String = buildString {
        for (character in value) append(halfwidthForms[character] ?: character)
    }

    fun continuous(value: String): String = kana(PDFDisplayText.continuous(value))

    /** Fullwidth katakana -> halfwidth, with a separate voicing mark. Rare letters without a form stay fullwidth. */
    private val halfwidthForms: Map<Char, String> by lazy {
        val marks = listOf("", "\uFF9E", "\uFF9F")
        ('\uFF65'..'\uFF9D').flatMap { base -> marks.map { base + it } }.mapNotNull { halfwidth ->
            Normalizer.normalize(halfwidth, Normalizer.Form.NFKC).singleOrNull()?.let { it to halfwidth }
        }.toMap()
    }
}
