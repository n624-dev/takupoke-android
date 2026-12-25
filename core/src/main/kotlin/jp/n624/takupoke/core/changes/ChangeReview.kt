package jp.n624.takupoke.core.changes

import jp.n624.takupoke.core.changes.ChangeNormalizer.ClassScope
import jp.n624.takupoke.core.changes.ChangeNormalizer.OptionalColumn
import jp.n624.takupoke.core.changes.ChangeParseError.Code
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.schoolYear

private val weekdayFormulaCodes = setOf(Code.formula, Code.formulaCache, Code.weekdayMismatch)
private val ignoredUpdateCodes = setOf(Code.date, Code.cellType, Code.formula, Code.formulaCache)

/** The cells of one row with its corrections. */
fun ChangeEditTable.values(at: Int, edit: ChangeRowEdit = ChangeRowEdit(), defaultYear: Int): List<String> {
    val source = rows.getOrNull(at - 1) ?: return emptyList()
    val values = MutableList(maxOf(source.size, headers.size)) { source.getOrElse(it) { "" } }
    for ((column, value) in edit.values) if (column in headers.indices) values[column] = value
    val weekday = weekdayColumn
    if (edit.deriveWeekday && weekday != null) {
        normalizedDate(values, at, edit, defaultYear)?.let(ChangeNormalizer::weekday)?.let { values[weekday] = it }
    }
    return values
}

/** Applies the workbook's date system after the columns are known. Saved rows keep the literal cell values. */
private fun ChangeEditTable.dateValue(value: String, row: Int, column: Int, edit: ChangeRowEdit): String {
    val edited = edit.values[column]
    if (dateCells[row]?.contains(column) == true && (edited == null || edited == rows[row - 1][column])) return value.take(10)
    val number = ChangeNormalizer.text(value)
    return if (uses1904 && ChangeNormalizer.isSerial(number)) shiftedFrom1904(number.toDouble()) else value
}

fun ChangeEditTable.normalizedDate(values: List<String>, row: Int, edit: ChangeRowEdit, defaultYear: Int): String? {
    val column = dateColumn ?: return null
    val value = values.getOrNull(column) ?: return null
    if (cellIssues[row]?.get(column) != null && column !in edit.values) return null
    return try {
        ChangeNormalizer.date(dateValue(value, row, column, edit), defaultYear)
    } catch (_: ChangeParseError) {
        null
    }
}

/** Weekday corrections that follow from the dates. */
fun ChangeEditTable.suggestedEdits(defaultYear: Int, check: () -> Unit = {}): Map<Int, ChangeRowEdit> {
    val column = weekdayColumn ?: return emptyMap()
    return rowIDs.filter { row ->
        check()
        val values = values(at = row, defaultYear = defaultYear)
        val date = normalizedDate(values, row, ChangeRowEdit(), defaultYear)
        date != null && canDeriveWeekday(row, column) && !ChangeNormalizer.weekdayMatches(values[column], date)
    }.associateWith { ChangeRowEdit(deriveWeekday = true) }
}

private fun ChangeEditTable.canDeriveWeekday(row: Int, column: Int): Boolean {
    val code = cellIssues[row]?.get(column)
    return code == null || code in weekdayFormulaCodes
}

private fun ChangeEditTable.weekdayOnly(values: List<String>, row: Int, column: Int): Boolean {
    val issue = cellIssues[row]?.get(column)
    fun blankElsewhere(cells: List<String>) = cells.withIndex().all { it.index == column || ChangeNormalizer.text(it.value).isEmpty() }
    return (issue == null || issue == Code.formula || issue == Code.formulaCache || issue == Code.weekdayOnly) &&
        (issue != null || ChangeNormalizer.text(values[column]).isNotEmpty()) &&
        blankElsewhere(rows[row - 1]) && blankElsewhere(values) &&
        cellIssues[row].orEmpty().keys.all { it == column } && cellSources[row].orEmpty().keys.all { it == column }
}

fun ChangeEditTable.isOriginalWeekdayOnly(row: Int, defaultYear: Int): Boolean {
    val column = weekdayColumn ?: return false
    return weekdayOnly(values(at = row, defaultYear = defaultYear), row, column)
}

/** The editor form of the older weekday and exclusion consents. */
fun ChangeEditTable.legacyEdits(
    weekday: Boolean,
    excluded: Set<Int>,
    defaultYear: Int,
    check: () -> Unit = {},
): Map<Int, ChangeRowEdit> {
    val edits = mutableMapOf<Int, ChangeRowEdit>()
    val column = weekdayColumn
    if (weekday && column != null) {
        for ((row, suggestion) in suggestedEdits(defaultYear, check)) {
            check()
            val issue = cellIssues[row]?.get(column)
            val printed = values(at = row, defaultYear = defaultYear)[column]
            if (ChangeNormalizer.knownWeekday(printed) && (issue == null || issue == Code.weekdayMismatch || issue == Code.formula)) {
                edits[row] = suggestion
            }
        }
    }
    for (row in rowIDs) if (row in excluded) edits[row] = (edits[row] ?: ChangeRowEdit()).copy(excluded = true)
    return edits
}

/**
 * All correctable problems together, by row. Header and limit failures prevent a reliable
 * interpretation of any row and are thrown instead.
 */
fun ChangeEditTable.review(
    edits: Map<Int, ChangeRowEdit>,
    defaultYear: Int,
    check: () -> Unit = {},
    editions: Map<Int, SchoolClassCatalog.Edition> = SchoolClassCatalog.xlsxEditions,
): Map<Int, List<ChangeParseError>> {
    if (defaultYear !in ChangeNormalizer.schoolYears) throw ChangeParseError(Code.defaultYear)
    if (rows.size > ChangeNormalizer.maximumRows || headers.size > ChangeNormalizer.maximumColumns ||
        rows.any { it.size > ChangeNormalizer.maximumColumns }
    ) throw ChangeParseError(Code.limit)
    val names = headers.map(ChangeNormalizer::text)
    val named = names.filter { it.isNotEmpty() }
    if (headerRow !in 1..rows.size || named.distinct().size != named.size || named.count(ChangeNormalizer::isWeekdayHeader) > 1 ||
        !names.containsAll(ChangeNormalizer.requiredHeaders)
    ) throw ChangeParseError(Code.headers)
    if (!rowIDs.toSet().containsAll(edits.keys)) throw ChangeParseError(Code.staleConfirmation)

    val reviewer = RowReviewer(this, names, defaultYear, editions)
    val issues = linkedMapOf<Int, List<ChangeParseError>>()
    for (row in rowIDs) {
        check()
        val edit = edits[row] ?: ChangeRowEdit()
        if (!edit.values.keys.all { it in headers.indices }) throw ChangeParseError(Code.staleConfirmation)
        if (edit.values.values.any { it.utf8Size > ChangeNormalizer.maximumCellBytes }) throw ChangeParseError(Code.limit)
        if (edit.excluded) continue
        val found = reviewer.review(row, edit)
        if (found.isNotEmpty()) issues[row] = found
    }
    return issues
}

private class RowReviewer(
    private val table: ChangeEditTable,
    names: List<String>,
    private val defaultYear: Int,
    private val editions: Map<Int, SchoolClassCatalog.Edition>,
) {
    private val date = names.indexOf(ChangeNormalizer.dateHeader)
    private val grade = names.indexOf(ChangeNormalizer.gradeHeader)
    private val classroom = names.indexOf(ChangeNormalizer.classHeader)
    private val weekday = table.weekdayColumn
    private val aliases = OptionalColumn.columns(names)

    fun review(row: Int, edit: ChangeRowEdit): List<ChangeParseError> {
        val values = table.values(at = row, edit = edit, defaultYear = defaultYear)
        if (weekday != null && table.weekdayOnly(values, row, weekday)) {
            return listOf(ChangeParseError(Code.weekdayOnly, row = row, printedWeekday = values[weekday], column = weekday))
        }
        val issues = mutableListOf<ChangeParseError>()
        fun report(issue: ChangeParseError) {
            if (issues.none { it.column == issue.column }) issues += issue.copy(row = row)
        }
        val day = table.normalizedDate(values, row, edit, defaultYear)
        for ((column, code) in table.cellIssues[row].orEmpty().toSortedMap()) {
            cellIssue(row, column, code, edit, values, day)?.let(::report)
        }
        if (day == null) report(ChangeParseError(Code.date, column = date))
        if (weekday != null && day != null && ChangeNormalizer.text(values[weekday]).isNotEmpty() &&
            !ChangeNormalizer.weekdayMatches(values[weekday], day)
        ) report(weekdayMismatch(values[weekday], day, weekday))
        reviewTargets(values, day, ::report)
        reviewAliases(row, edit, values, issues)
        val outside = (table.headers.size until values.size).firstOrNull { ChangeNormalizer.text(values[it]).isNotEmpty() }
        if (outside != null) report(ChangeParseError(Code.headers, column = outside))
        return issues
    }

    private fun weekdayMismatch(printed: String, day: String, column: Int) = ChangeParseError(
        Code.weekdayMismatch, printedWeekday = printed, calculatedWeekday = ChangeNormalizer.weekday(day), column = column,
    )

    private fun cellIssue(
        row: Int, column: Int, code: Code, edit: ChangeRowEdit, values: List<String>, day: String?,
    ): ChangeParseError? {
        // The weekday is compared again after any date edit.
        if (code == Code.weekdayMismatch || code == Code.weekdayOnly || column in edit.values) return null
        val header = table.headers.getOrNull(column)
        if (header != null && ChangeNormalizer.token(header) in OptionalColumn.updated.aliases && code in ignoredUpdateCodes) return null
        if (column != weekday) return ChangeParseError(code, column = column)
        val cachedValueMatches = code == Code.formula && day != null && ChangeNormalizer.weekdayMatches(values[column], day)
        val derived = edit.deriveWeekday && day != null && table.canDeriveWeekday(row, column)
        if (cachedValueMatches || derived) return null
        if (code != Code.formula && code != Code.formulaCache) return ChangeParseError(code, column = column)
        return when {
            ChangeNormalizer.text(values[column]).isEmpty() ->
                ChangeParseError(Code.formulaCache, calculatedWeekday = day?.let(ChangeNormalizer::weekday), column = column)
            day != null -> weekdayMismatch(values[column], day, column)
            else -> null
        }
    }

    private fun reviewTargets(values: List<String>, day: String?, report: (ChangeParseError) -> Unit) {
        val years = orNull { ChangeNormalizer.years(ChangeNormalizer.number(values[grade])) }
        val classes = orNull { ChangeNormalizer.classScope(ChangeNormalizer.number(values[classroom])) }
        if (years == null) report(ChangeParseError(Code.year, column = grade))
        if (classes == null) report(ChangeParseError(Code.classes, column = classroom))
        val schoolYear = day?.let { SchoolDate(iso8601 = it) }?.schoolYear
        if (classes is ClassScope.All && years != null && schoolYear != null) {
            val pending = SchoolClassCatalog.allTargets(years, schoolYear, editions).pending
            if (pending != null) report(ChangeParseError(Code.unknownAll, column = classroom, unresolvedScope = pending))
        }
    }

    private fun reviewAliases(row: Int, edit: ChangeRowEdit, values: List<String>, issues: MutableList<ChangeParseError>) {
        for ((field, columns) in aliases) {
            if (columns.size < 2) continue
            try {
                field.resolve(columns, values, row) { table.timestamp(row, it, edit) }
            } catch (conflict: ChangeParseError) {
                issues += conflict
            }
        }
    }

    private inline fun <T> orNull(body: () -> T): T? =
        try {
            body()
        } catch (_: ChangeParseError) {
            null
        }
}

fun ChangeEditTable.records(edits: Map<Int, ChangeRowEdit>, defaultYear: Int, check: () -> Unit = {}): List<ScheduleChange> =
    resolution(edits, defaultYear, check).records

/** Throws the first problem that the edits leave open. Undefined 「全」 targets stay pending instead. */
fun ChangeEditTable.resolution(
    edits: Map<Int, ChangeRowEdit>,
    defaultYear: Int,
    check: () -> Unit = {},
    editions: Map<Int, SchoolClassCatalog.Edition> = SchoolClassCatalog.xlsxEditions,
): ChangeResolution {
    review(edits, defaultYear, check, editions).toSortedMap().values.flatten()
        .firstOrNull { it.code != Code.unknownAll }?.let { throw it }
    return recordsAfterReview(edits, defaultYear, check, editions)
}

internal fun ChangeEditTable.recordsAfterReview(
    edits: Map<Int, ChangeRowEdit>,
    defaultYear: Int,
    check: () -> Unit,
    editions: Map<Int, SchoolClassCatalog.Edition> = SchoolClassCatalog.xlsxEditions,
): ChangeResolution {
    val date = dateColumn ?: throw ChangeParseError(Code.headers)
    val effective = MutableList(rows.size) { emptyList<String>() }
    effective[headerRow - 1] = headers
    for (row in rowIDs) {
        check()
        val edit = edits[row] ?: ChangeRowEdit()
        if (edit.excluded) continue
        val values = values(at = row, edit = edit, defaultYear = defaultYear).toMutableList()
        values[date] = dateValue(values[date], row, date, edit)
        effective[row - 1] = values
    }
    val allExcluded = rowIDs.isNotEmpty() && rowIDs.all { edits[it]?.excluded == true }
    return ChangeNormalizer.resolve(
        effective, defaultYear, check, allowEmptyPreview = allExcluded, sourceRows = rows,
        sourceHeaders = originalHeaders ?: headers, workbook = this, edits = edits, editions = editions,
    )
}

/** The school's own valid rows, independent of any correction. Null when the sheet needed a manual layout. */
internal fun ChangeEditTable.schoolNoticeRecords(defaultYear: Int, check: () -> Unit): List<ScheduleChange>? {
    val original = originalHeaders ?: return null
    val automatic = try {
        ChangeNormalizer.headerIndex(rows)
    } catch (_: ChangeParseError) {
        return null
    }
    if (sheet != ChangeNormalizer.sheetName || original.size > headers.size || automatic != headerRow - 1 ||
        !headerSources.isNullOrEmpty() || !cellIssues[headerRow].isNullOrEmpty()
    ) return null
    val names = original.map(ChangeNormalizer::text).filter { it.isNotEmpty() }
    val unchangedHeaders = original.withIndex().all { (column, header) ->
        if (header.isEmpty()) headers[column] == "列${column + 1}"
        else ChangeNormalizer.text(headers[column]) == ChangeNormalizer.text(header)
    }
    if (names.distinct().size != names.size || names.count(ChangeNormalizer::isWeekdayHeader) > 1 || !unchangedHeaders) return null

    val invalid = review(emptyMap(), defaultYear, check).filterValues { issues -> issues.any { it.code != Code.unknownAll } }.keys
    val outside = rowIDs.filter { row ->
        check()
        rows[row - 1].drop(original.size).any { ChangeNormalizer.text(it).isNotEmpty() }
    }
    val exclusions = (invalid + outside).associateWith { ChangeRowEdit(excluded = true) }
    return try {
        recordsAfterReview(exclusions, defaultYear, check).records
    } catch (error: ChangeParseError) {
        if (error.code == Code.limit) null else throw error
    }
}
