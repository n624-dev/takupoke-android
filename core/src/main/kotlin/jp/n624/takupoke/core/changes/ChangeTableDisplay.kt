package jp.n624.takupoke.core.changes

import java.util.Locale
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr

fun ChangeEditTable.displayCell(
    row: Int,
    column: Int,
    edit: ChangeRowEdit = ChangeRowEdit(),
    year: Int,
    dateFallback: String = "月日を確認",
    displayLocale: Locale? = null,
): String {
    val values = values(at = row, edit = edit, defaultYear = year)
    val value = values.getOrNull(column) ?: return ""
    val header = headers.getOrNull(column) ?: return value
    if (ChangeNormalizer.text(header) != ChangeNormalizer.dateHeader) return value
    return displayDate(values, row, edit, year, displayLocale) ?: dateFallback
}

fun ChangeEditTable.displayDate(values: List<String>, row: Int, edit: ChangeRowEdit, year: Int, displayLocale: Locale? = null): String? =
    normalizedDate(values, row, edit, year)?.let { ChangeNormalizer.readableDate(it, year, displayLocale = displayLocale) }

fun ChangeEditTable.timestamp(row: Int, column: Int, edit: ChangeRowEdit): ChangeTimestamp? {
    edit.values[column]?.let { return ChangeTimestamp.parse(it) }
    if (cellIssues[row]?.get(column) != null) return null
    val value = rows[row - 1].getOrNull(column) ?: return null
    if (numericCells[row]?.contains(column) != true) return ChangeTimestamp.parse(value)
    // A number is a time only when its cell has a date format.
    val clock = formattedDates[row]?.get(column) ?: return null
    return ChangeTimestamp.serial(value, uses1904, clock)
}

fun ChangeEditTable.weekdayComparison(row: Int, edit: ChangeRowEdit, year: Int): String? {
    val column = weekdayColumn ?: return null
    val date = normalizedDate(values(at = row, edit = edit, defaultYear = year), row, edit, year) ?: return null
    val calculated = ChangeNormalizer.weekday(date) ?: return null
    val printed = rows[row - 1].getOrElse(column) { "" }
    return tr("元のファイルの曜日 %@ → 補完後 %@", printed.ifEmpty { tr("空欄") }, tr(calculated))
}

fun ChangeEditTable.summary(
    row: Int,
    edit: ChangeRowEdit,
    year: Int,
    displayLocale: Locale = JapaneseDateDisplay.locale,
): String {
    val values = values(at = row, edit = edit, defaultYear = year)
    return headers.indices.mapNotNull { column ->
        val header = headers[column]
        val isGrade = ChangeNormalizer.token(header) == "学年"
        val shown = when {
            ChangeNormalizer.text(header) == ChangeNormalizer.dateHeader ->
                displayCell(row, column, edit, year, dateFallback = tr("月日を確認"), displayLocale = displayLocale)
            values[column].isNotEmpty() -> values[column]
            isGrade || header == ChangeNormalizer.classHeader -> tr("空欄")
            else -> return@mapNotNull null
        }
        tr("%@ %@", if (isGrade) tr("学年") else header, shown)
    }.joinToString("　")
}
