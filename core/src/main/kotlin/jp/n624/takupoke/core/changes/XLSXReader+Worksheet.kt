package jp.n624.takupoke.core.changes

import jp.n624.takupoke.core.changes.ChangeNormalizer.OptionalColumn
import jp.n624.takupoke.core.changes.ChangeParseError.Code

/** The strict reading of 「時間割変更」. Only weekday problems are returned as warnings. */
internal fun XLSXReader.readSheet(input: XLSXReader.SheetInput, defaultYear: Int?, check: () -> Unit): XLSXReader.PreviewTable {
    val content = WorksheetReader(input, editing = false, check = check).read()
    val header = ChangeNormalizer.headerIndex(rowsWithoutFormulas(content)) + 1
    val rows = content.rows.toMutableList()
    val headers = rows[header - 1].map(ChangeNormalizer::token)
    val dateColumn = dateHeaderColumn(rows[header - 1]) ?: throw ChangeParseError(Code.headers, row = header)
    val updatedColumns = headers.indices.filter { headers[it] in OptionalColumn.updated.aliases }.toSet()
    val issues = content.issues.mapValues { it.value.toMutableMap() }.toMutableMap()

    for ((row, columns) in content.issues.toSortedMap()) {
        for ((column, issue) in columns.toSortedMap()) {
            // Formulas above the table are not read. An update time with a problem is only left out.
            val ignored = if (row <= header) row < header && issue == Code.formula else column in updatedColumns
            if (!ignored) throw ChangeParseError(issue, row = row)
        }
    }
    for (row in header + 1..rows.size) rows[row - 1] = withCalendarDate(rows[row - 1], row, dateColumn, content, input.uses1904)

    val weekdayFormulas = mutableMapOf<Int, Boolean>()
    for (formula in content.formulas) {
        check()
        when {
            formula.row < header -> rows[formula.row - 1] = rows[formula.row - 1].toMutableList().also { it[formula.column] = "" }
            formula.row > header && formula.column in updatedColumns ->
                issues.getOrPut(formula.row) { mutableMapOf() }[formula.column] = Code.formula
            formula.row > header && headers.getOrNull(formula.column) in setOf("曜日", "曜") ->
                weekdayFormulas[formula.row] = formula.hasCachedValue
            else -> throw ChangeParseError(Code.formula, row = formula.row)
        }
    }
    val warnings = weekdayWarnings(rows, headers, header, dateColumn, weekdayFormulas, defaultYear, check)
    for (merge in input.sheet.child("mergeCells")?.children.orEmpty()) {
        if (merge.name != "mergeCell") continue
        val end = cellRange(merge.attributes["ref"] ?: throw ChangeParseError(Code.invalidXML)).end
        if (end.row >= header) throw ChangeParseError(Code.mergedCells, row = end.row)
    }
    val workbook = ChangeEditTable(
        sheet = ChangeNormalizer.sheetName, headers = content.rows[header - 1], rows = content.rows, headerRow = header,
        cellIssues = issues, uses1904 = input.uses1904, numericCells = content.numericCells,
        dateCells = content.dateCells, formattedDates = content.formattedDates,
    )
    return XLSXReader.PreviewTable(rows, warnings, workbook, defaultYear)
}

/** The header must be literal text, never the saved result of a formula. */
private fun rowsWithoutFormulas(content: WorksheetCells): List<List<String>> {
    val formulas = content.formulas.groupBy({ it.row }, { it.column })
    return content.rows.mapIndexed { index, cells ->
        val columns = formulas[index + 1].orEmpty() +
            content.issues[index + 1].orEmpty().filterValues { it == Code.formula }.keys
        if (columns.isEmpty()) cells else cells.mapIndexed { column, value -> if (column in columns) "" else value }
    }
}

private fun withCalendarDate(cells: List<String>, row: Int, column: Int, content: WorksheetCells, uses1904: Boolean): List<String> {
    val value = cells.getOrNull(column) ?: return cells
    val number = ChangeNormalizer.text(value)
    val date = when {
        content.dateCells[row]?.contains(column) == true -> value.take(10)
        uses1904 && ChangeNormalizer.isSerial(number) -> shiftedFrom1904(number.toDouble())
        else -> return cells
    }
    return cells.toMutableList().also { it[column] = date }
}

private fun weekdayWarnings(
    rows: List<List<String>>,
    headers: List<String>,
    header: Int,
    dateColumn: Int,
    formulas: Map<Int, Boolean>,
    defaultYear: Int?,
    check: () -> Unit,
): List<ChangeParseError> {
    val columns = headers.indices.filter { headers[it] == "曜日" || headers[it] == "曜" }
    if (columns.size > 1) throw ChangeParseError(Code.headers, row = header)
    val column = columns.firstOrNull() ?: return emptyList()
    return (header + 1..rows.size).mapNotNull { number ->
        check()
        val row = rows[number - 1]
        if (row.drop(headers.size).any { ChangeNormalizer.text(it).isNotEmpty() }) throw ChangeParseError(Code.headers, row = number)
        val printed = row.getOrElse(column) { "" }
        if (number !in formulas && printed.trimSpaces().isEmpty()) return@mapNotNull null
        if (row.withIndex().all { it.index == column || ChangeNormalizer.text(it.value).isEmpty() }) {
            return@mapNotNull ChangeParseError(Code.weekdayOnly, row = number, printedWeekday = printed)
        }
        val date = try {
            ChangeNormalizer.date(row.getOrElse(dateColumn) { "" }, defaultYear)
        } catch (_: ChangeParseError) {
            throw ChangeParseError(Code.date, row = number)
        }
        when {
            formulas[number] == false -> ChangeParseError(Code.formulaCache, row = number)
            ChangeNormalizer.weekdayMatches(printed, date) -> null
            else -> ChangeParseError(
                Code.weekdayMismatch, row = number, printedWeekday = printed, calculatedWeekday = ChangeNormalizer.weekday(date),
            )
        }
    }
}
