package jp.n624.takupoke.core.changes

import java.io.File
import jp.n624.takupoke.core.changes.ChangeNormalizer.OptionalColumn
import jp.n624.takupoke.core.changes.ChangeParseError.Code

/** Reads one sheet for the editor. Problems of single cells stay beside the cell instead of stopping the read. */
fun XLSXReader.editableWorkbook(
    url: File,
    layout: ChangeColumnLayout?,
    sheet: String? = null,
    headerRow: Int? = null,
    confirmedDigest: Boolean = false,
    check: () -> Unit = {},
): ChangeWorkbookReview =
    withSheet(url, requested = sheet ?: layout?.sheet, editing = true, check = check) { input ->
        EditableSheet(input, layout?.takeIf { it.sheet == input.name }, headerRow, confirmedDigest, check).review()
    }

private class EditableSheet(
    private val input: XLSXReader.SheetInput,
    private val saved: ChangeColumnLayout?,
    private val requestedRow: Int?,
    private val confirmedDigest: Boolean,
    private val check: () -> Unit,
) {
    private val cells = WorksheetReader(input, editing = true, check = check).read()
    private val rows = cells.rows.toMutableList()
    private val issues = cells.issues.mapValues { it.value.toMutableMap() }.toMutableMap()
    private val sources = cells.sources.mapValues { it.value.toMutableMap() }.toMutableMap()

    fun review(): ChangeWorkbookReview {
        if (rows.isEmpty()) return emptySheet()
        markMergedCells()
        val likely = try {
            ChangeNormalizer.headerIndex(rows)
        } catch (_: ChangeParseError) {
            null
        }
        val matches = if (saved == null) emptyList() else rows.indices.filter { header(it).canonical() == saved.original.canonical() }
        if (requestedRow != null && requestedRow !in 1..rows.size) throw ChangeParseError(Code.headers)
        val confirmed = saved?.headerRow?.minus(1)?.takeIf { confirmedDigest && it in matches }
        val position = requestedRow?.minus(1) ?: confirmed ?: matches.singleOrNull() ?: likely
            ?: rows.indices.firstOrNull { meaningfulWidth(it) > 0 } ?: 0

        val original = header(position)
        val width = (position until rows.size).maxOf(::meaningfulWidth)
        val headerSources = sources[position + 1].orEmpty().toMap()
        val reused = saved?.takeIf {
            val sameSchema = it.original.canonical() == original.canonical() && it.headerSources.orEmpty() == headerSources &&
                physicalWidth(it) >= width
            val sameRow = it.headerRow == position + 1 && (confirmedDigest || requestedRow != null)
            sameSchema && (matches.size == 1 || sameRow)
        }
        val headers = reused?.headers ?: titled(withMissingColumns(original + List(width - original.size) { "" }))
        val layout = ChangeColumnLayout(
            sheet = input.name, headerRow = position + 1, original = original, headers = headers,
            physicalWidth = reused?.let(::physicalWidth) ?: width, headerSources = headerSources.ifEmpty { null },
        )
        val automatic = saved == null && input.name.canonical() == ChangeNormalizer.sheetName.canonical() && likely == position &&
            width <= original.size && hasUnambiguousNames(original) && issues[position + 1] == null
        return ChangeWorkbookReview(
            sheets = input.names, table = table(layout), layout = layout, requiresLayoutConfirmation = reused == null && !automatic,
        )
    }

    private fun emptySheet(): ChangeWorkbookReview {
        if (input.names.size <= 1) throw ChangeParseError(Code.empty)
        return ChangeWorkbookReview(
            sheets = input.names,
            table = ChangeEditTable(sheet = input.name, headers = emptyList(), rows = emptyList(), headerRow = 0),
            layout = ChangeColumnLayout(sheet = input.name, headerRow = 0, original = emptyList(), headers = emptyList()),
            requiresLayoutConfirmation = true,
        )
    }

    private fun table(layout: ChangeColumnLayout) = ChangeEditTable(
        sheet = layout.sheet, headers = layout.headers, rows = rows, headerRow = layout.headerRow,
        cellIssues = issues, cellSources = sources, originalHeaders = layout.original, headerSources = layout.headerSources,
        physicalWidth = layout.physicalWidth, uses1904 = input.uses1904, numericCells = cells.numericCells,
        dateCells = cells.dateCells, formattedDates = cells.formattedDates,
    )

    /** Every merged cell remembers its position in the range and the value of the first cell. */
    private fun markMergedCells() {
        var area = 0
        for (merge in input.sheet.child("mergeCells")?.children.orEmpty()) {
            if (merge.name != "mergeCell") continue
            check()
            val range = XLSXReader.cellRange(merge.attributes["ref"].orEmpty())
            val (start, end) = range
            if (start.row > end.row || start.column > end.column) throw ChangeParseError(Code.mergedCells)
            area += range.cellCount
            if (area > MAXIMUM_MERGED_AREA) throw ChangeParseError(Code.limit)
            while (rows.size < end.row) rows += emptyList<String>()
            val fingerprint = anchorFingerprint(start)
            for (row in start.row..end.row) {
                check()
                val rowIssues = issues.getOrPut(row) { mutableMapOf() }
                val rowSources = sources.getOrPut(row) { mutableMapOf() }
                for (column in start.column..end.column) {
                    val offsets = "${start.row - row}/${end.row - row}/${start.column - column}/${end.column - column}"
                    rowIssues[column] = Code.mergedCells
                    rowSources[column] = rowSources[column].orEmpty() + "/merge/$offsets/$fingerprint"
                }
            }
        }
    }

    private fun anchorFingerprint(cell: XLSXReader.Coordinate): String = sha256(
        lengthFramed(
            listOf(
                rows[cell.row - 1].getOrElse(cell.column) { "" },
                cells.sources[cell.row]?.get(cell.column).orEmpty(),
                cells.issues[cell.row]?.get(cell.column)?.name.orEmpty(),
            ),
        ),
    )

    private fun meaningfulWidth(index: Int): Int =
        maxOf(rows[index].indexOfLast { it.isNotEmpty() }, sources[index + 1]?.keys?.maxOrNull() ?: -1) + 1

    private fun header(index: Int): List<String> = List(meaningfulWidth(index)) { rows[index].getOrElse(it) { "" } }

    private fun physicalWidth(layout: ChangeColumnLayout): Int = layout.physicalWidth ?: layout.original.size

    /** Adds the known columns that the sheet does not have, so that the user can fill them in. */
    private fun withMissingColumns(headers: List<String>): List<String> {
        val names = headers.map(ChangeNormalizer::text)
        val tokens = headers.map(ChangeNormalizer::token)
        val missing = (ChangeNormalizer.requiredHeaders - names.toSet()) +
            OptionalColumn.entries.filter { it.index(tokens) == null }.map { it.rawValue }
        return headers + missing.take(ChangeNormalizer.maximumColumns - headers.size)
    }

    private fun titled(headers: List<String>): List<String> = headers.mapIndexed { index, header -> header.ifEmpty { "列${index + 1}" } }

    private fun hasUnambiguousNames(headers: List<String>): Boolean {
        val names = headers.map(ChangeNormalizer::text).filter { it.isNotEmpty() }
        return names.distinct().size == names.size && names.count(ChangeNormalizer::isWeekdayHeader) <= 1
    }

    private companion object {
        const val MAXIMUM_MERGED_AREA = 100_000
    }
}
