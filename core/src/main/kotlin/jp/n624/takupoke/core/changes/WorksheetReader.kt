package jp.n624.takupoke.core.changes

import jp.n624.takupoke.core.changes.ChangeParseError.Code
import jp.n624.takupoke.core.changes.XLSXReader.CellRange

internal class WorksheetCells(
    val rows: List<List<String>>,
    val formulas: List<Formula>,
    val issues: Map<Int, Map<Int, Code>>,
    val sources: Map<Int, Map<Int, String>>,
    val numericCells: Map<Int, Set<Int>>,
    val dateCells: Map<Int, Set<Int>>,
    val formattedDates: Map<Int, Map<Int, Boolean>>,
) {
    data class Formula(val row: Int, val column: Int, val hasCachedValue: Boolean)
}

/**
 * Reads the cells of one worksheet. When [editing], problems of single cells are recorded beside the
 * cell, with enough evidence to notice a changed formula, error or type later.
 */
internal class WorksheetReader(
    private val input: XLSXReader.SheetInput,
    private val editing: Boolean,
    private val check: () -> Unit,
) {
    private class SharedMaster(val row: Int, val column: Int, val fingerprint: String)
    private class SharedFollower(val row: Int, val column: Int, val group: String)
    private class RangedMaster(val range: CellRange, val fingerprint: String?)

    private val rows = mutableListOf<List<String>>()
    private val formulas = mutableListOf<WorksheetCells.Formula>()
    private val issues = mutableMapOf<Int, MutableMap<Int, Code>>()
    private val sources = mutableMapOf<Int, MutableMap<Int, String>>()
    private val numericCells = mutableMapOf<Int, MutableSet<Int>>()
    private val dateCells = mutableMapOf<Int, MutableSet<Int>>()
    private val formattedDates = mutableMapOf<Int, MutableMap<Int, Boolean>>()
    private val sharedMasters = mutableMapOf<String, SharedMaster>()
    private val duplicateMasters = mutableSetOf<String>()
    private val sharedFollowers = mutableListOf<SharedFollower>()
    private val rangedMasters = mutableListOf<RangedMaster>()
    private var rangedCellCount = 0
    private var cellCount = 0
    private var textBytes = 0L

    fun read(): WorksheetCells {
        val data = input.sheet.child("sheetData") ?: throw ChangeParseError(Code.invalidXML)
        for (row in data.children) if (row.name == "row") readRow(row)
        rangedMasters.forEach(::markRange)
        sharedFollowers.forEach(::linkFollower)
        return WorksheetCells(rows, formulas, issues, sources, numericCells, dateCells, formattedDates)
    }

    private fun readRow(row: XMLNode) {
        check()
        val number = row.attributes["r"]?.asciiInt() ?: 0
        if (number <= rows.size || number > ChangeNormalizer.maximumRows) throw ChangeParseError(Code.limit)
        val cells = sortedMapOf<Int, String>()
        for (cell in row.children) {
            if (cell.name != "c") continue
            cellCount += 1
            val ref = cell.attributes["r"]
            if (cellCount > MAXIMUM_CELLS || ref == null) throw ChangeParseError(Code.limit)
            val position = XLSXReader.coordinate(ref)
            if (position.row != number || position.column in cells) throw ChangeParseError(Code.invalidXML)
            val value = readCell(cell, number, position.column)
            textBytes += value.utf8Size
            if (textBytes > ChangeNormalizer.maximumTextBytes) throw ChangeParseError(Code.limit)
            cells[position.column] = value
        }
        padRows(number - 1)
        rows += if (cells.isEmpty()) emptyList() else List(cells.lastKey() + 1) { cells[it].orEmpty() }
    }

    private fun padRows(count: Int) {
        while (rows.size < count) rows += emptyList<String>()
    }

    private fun readCell(cell: XMLNode, row: Int, column: Int): String {
        val type = cell.attributes["t"] ?: "n"
        val value = cell.child("v")?.text.orEmpty()
        val formula = cell.child("f")
        if (formula != null) {
            formulas += WorksheetCells.Formula(row, column, value.isNotEmpty() && type in cachedTypes)
            readFormula(formula, type, row, column)
        }
        val decoded = try {
            decode(cell, type, value, row, column, hasFormula = formula != null)
        } catch (problem: ChangeParseError) {
            if (problem.code != Code.date && problem.code != Code.cellType) throw problem
            issues.getOrPut(row) { mutableMapOf() }[column] = problem.code
            value
        }
        val isEvidence = formula != null || value.isNotEmpty() || issues[row]?.get(column) != null
        // Keep the typed value as written, including the time of a typed date.
        if (editing && isEvidence && type !in textTypes) addSource(row, column, "/type/$type/$value")
        return decoded
    }

    private fun decode(cell: XMLNode, type: String, value: String, row: Int, column: Int, hasFormula: Boolean): String = when (type) {
        "inlineStr" -> cell.child("is")?.let(XLSXReader::richText).orEmpty()
        "s" -> value.asciiInt()?.let(input.strings::getOrNull) ?: throw ChangeParseError(Code.invalidXML, row = row)
        "b" -> when (value) {
            "0" -> "FALSE"
            "1" -> "TRUE"
            else -> throw ChangeParseError(Code.invalidXML, row = row)
        }
        "str" -> XLSXReader.decodedString(value)
        "d" -> {
            requireTypedDate(value, row)
            dateCells.getOrPut(row) { mutableSetOf() }.add(column)
            value
        }
        "n" -> {
            if (value.isNotEmpty()) {
                numericCells.getOrPut(row) { mutableSetOf() }.add(column)
                val clock = (cell.attributes["s"] ?: "0").asciiInt()?.let(input.formats::get)
                if (clock != null) formattedDates.getOrPut(row) { mutableMapOf() }[column] = clock
            }
            value
        }
        // A formula's error is reported after the header has shown whether the cell belongs to the table.
        else -> if (hasFormula && !editing) "" else throw ChangeParseError(Code.cellType, row = row)
    }

    private fun readFormula(formula: XMLNode, type: String, row: Int, column: Int) {
        val kind = formula.attributes["t"]
        if (kind == "array" || kind == "dataTable") rangedMasters += rangedMaster(formula, row, column)
        if (!editing) return
        val attributes = formula.attributes.toSortedMap().flatMap { listOf(it.key, it.value) }
        sources.getOrPut(row) { mutableMapOf() }[column] = "formula/" + lengthFramed(listOf(type, formula.text) + attributes)
        issues.getOrPut(row) { mutableMapOf() }[column] = Code.formula
        if (kind == "shared") {
            val group = formula.attributes["si"].orEmpty()
            when {
                formula.text.isEmpty() -> sharedFollowers += SharedFollower(row, column, group)
                group in sharedMasters -> duplicateMasters += group
                else -> sharedMasters[group] = SharedMaster(row, column, sha256(formula.text))
            }
        }
    }

    private fun rangedMaster(formula: XMLNode, row: Int, column: Int): RangedMaster {
        val range = XLSXReader.cellRange(formula.attributes["ref"].orEmpty())
        if (range.start != XLSXReader.Coordinate(row, column) || range.start.row > range.end.row || range.start.column > range.end.column) {
            throw ChangeParseError(Code.invalidXML)
        }
        rangedCellCount += range.cellCount
        if (rangedCellCount > MAXIMUM_CELLS) throw ChangeParseError(Code.limit)
        val dependency = listOf(formula.text) + (formula.attributes - "ref").toSortedMap().flatMap { listOf(it.key, it.value) }
        return RangedMaster(range, if (editing) sha256(lengthFramed(dependency)) else null)
    }

    /** Every cell of an array formula depends on its first cell. */
    private fun markRange(master: RangedMaster) {
        val (start, end) = master.range
        padRows(end.row)
        for (row in start.row..end.row) {
            check()
            for (column in start.column..end.column) {
                if (row == start.row && column == start.column) continue
                if (master.fingerprint != null) {
                    val offsets = listOf(start.row - row, start.column - column, end.row - row, end.column - column)
                    addSource(row, column, "/array/${master.fingerprint}/" + offsets.joinToString("/"))
                }
                issues.getOrPut(row) { mutableMapOf() }.putIfAbsent(column, Code.formula)
            }
        }
    }

    private fun linkFollower(follower: SharedFollower) {
        check()
        val master = sharedMasters[follower.group]
        if (master != null && follower.group.isNotEmpty() && follower.group !in duplicateMasters) {
            val offsets = "${master.row - follower.row}/${master.column - follower.column}"
            addSource(follower.row, follower.column, "/master/${master.fingerprint}/$offsets")
        } else {
            val columns = sources.getOrPut(follower.row) { mutableMapOf() }
            columns[follower.column] = UNRESOLVED_SHARED + columns[follower.column].orEmpty()
        }
    }

    private fun addSource(row: Int, column: Int, evidence: String) {
        val columns = sources.getOrPut(row) { mutableMapOf() }
        columns[column] = columns[column].orEmpty() + evidence
    }

    /** Checks the whole ISO value but keeps its written day; a time zone must never move a lesson. */
    private fun requireTypedDate(value: String, row: Int) {
        val (hour, minute, second, offsetHour, offsetMinute) =
            typedDate.matchEntire(value)?.destructured ?: throw ChangeParseError(Code.date, row = row)
        fun number(text: String) = text.asciiInt() ?: 0
        val validClock = number(hour) <= 23 && number(minute) <= 59 && number(second) <= 59
        val validOffset = number(offsetMinute) <= 59 && (number(offsetHour) < 14 || (number(offsetHour) == 14 && number(offsetMinute) == 0))
        if (!validClock || !validOffset) throw ChangeParseError(Code.date, row = row)
        try {
            ChangeNormalizer.date(value.take(10), defaultYear = null)
        } catch (_: ChangeParseError) {
            throw ChangeParseError(Code.date, row = row)
        }
    }

    private companion object {
        const val MAXIMUM_CELLS = 100_000
        val cachedTypes = setOf("n", "str", "s", "b", "d")
        val textTypes = setOf("s", "inlineStr", "str")
        val typedDate = Regex(
            "[0-9]{4}-[0-9]{2}-[0-9]{2}" +
                "(?:T([0-9]{2}):([0-9]{2}):([0-9]{2})(?:\\.[0-9]{1,9})?(?:Z|[+-]([0-9]{2}):([0-9]{2}))?)?",
        )
    }
}
