package jp.n624.takupoke.core.changes

import java.io.File
import java.io.IOException
import jp.n624.takupoke.core.changes.ChangeParseError.Code

/** Reads the change workbook. It never follows addresses and never evaluates a formula. */
object XLSXReader {
    const val spreadsheet = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    const val relationships = "http://schemas.openxmlformats.org/package/2006/relationships"
    const val documentRelationships = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    const val maximumXMLBytes = 8 * 1024 * 1024
    private const val maximumSharedStrings = 50_000

    data class PreviewTable(
        val rows: List<List<String>>,
        val warnings: List<ChangeParseError>,
        val workbook: ChangeEditTable? = null,
        val defaultYear: Int? = null,
    ) {
        val reviewRows: List<ChangeReviewRow> by lazy {
            val headers = try {
                rows[ChangeNormalizer.headerIndex(rows)]
            } catch (_: ChangeParseError) {
                return@lazy emptyList()
            }
            warnings.mapNotNull { warning ->
                val number = warning.row ?: return@mapNotNull null
                val cells = rows.getOrNull(number - 1) ?: return@mapNotNull null
                ChangeReviewRow(number, warning, cells.indices.mapNotNull { reviewField(headers, cells, it) })
            }
        }

        private fun reviewField(headers: List<String>, cells: List<String>, column: Int): ChangeReviewField? {
            val value = cells[column]
            if (ChangeNormalizer.text(value).isEmpty()) return null
            val title = headers.getOrNull(column) ?: "列${column + 1}"
            val shown = if (title == ChangeNormalizer.dateHeader) ChangeNormalizer.readableDate(value, defaultYear) ?: "月日を確認" else value
            return ChangeReviewField(title, shown)
        }

        fun rowsExcluding(excluded: Set<Int>): List<List<String>> =
            rows.mapIndexed { index, row -> if (index + 1 in excluded) emptyList() else row }

        /** The rows without the skipped ones; throws the first warning that no decision covers. */
        fun acceptedRows(
            defaultYear: Int?,
            check: () -> Unit = {},
            dateDerivedWeekdays: Boolean = false,
            skippingRows: Set<Int> = emptySet(),
        ): List<List<String>> {
            if (skippingRows.isNotEmpty()) {
                val skippable = reviewRows.filter { it.canSkip }.map { it.id }.toSet()
                if (!skippable.containsAll(skippingRows)) throw ChangeParseError(Code.unsupported)
                // Rows with contents must be valid even when they are skipped.
                ChangeNormalizer.resolve(
                    rowsExcluding(placeholderRows), defaultYear, check, allowEmptyPreview = true,
                    sourceRows = workbook?.rows, workbook = workbook,
                )
            }
            warnings.firstOrNull { it.row !in skippingRows && !(dateDerivedWeekdays && it.canCorrectWeekday) }?.let { throw it }
            return rowsExcluding(skippingRows)
        }

        /** Rows that contain nothing but a weekday. */
        internal val placeholderRows: Set<Int>
            get() = warnings.filter { it.code == Code.weekdayOnly }.mapNotNull { it.row }.toSet()
    }

    fun read(
        url: File,
        defaultYear: Int? = null,
        check: () -> Unit = {},
        dateDerivedWeekdays: Boolean = false,
        skippingRows: Set<Int> = emptySet(),
    ): List<List<String>> =
        readForPreview(url, defaultYear, check).acceptedRows(defaultYear, check, dateDerivedWeekdays, skippingRows)

    /** Only weekday problems become warnings; every other structural check still applies. */
    fun readForPreview(url: File, defaultYear: Int? = null, check: () -> Unit = {}): PreviewTable =
        withSheet(url, requested = ChangeNormalizer.sheetName, editing = false, check = check) { input ->
            readSheet(input, defaultYear, check)
        }

    internal class SheetInput(
        val sheet: XMLNode,
        val strings: List<String>,
        val names: List<String>,
        val name: String,
        val uses1904: Boolean,
        /** Style index to 「has a clock」, for date formats only. */
        val formats: Map<Int, Boolean>,
    )

    internal fun <T> withSheet(url: File, requested: String?, editing: Boolean, check: () -> Unit, body: (SheetInput) -> T): T {
        val input = try {
            XLSXArchive(url, check).use { readInput(it, requested, editing, check) }
        } catch (_: IOException) {
            throw ChangeParseError(Code.invalidArchive)
        } catch (_: IllegalArgumentException) {
            // The JDK reports entry names it cannot decode this way.
            throw ChangeParseError(Code.invalidArchive)
        }
        return body(input)
    }

    private fun readInput(archive: XLSXArchive, requested: String?, editing: Boolean, check: () -> Unit): SheetInput {
        fun xml(path: String, root: String, namespace: String = spreadsheet): XMLNode =
            BoundedXML.parse(archive.read(path, maximumXMLBytes), root, namespace, editing && root == "worksheet", check)

        if ("xl/vbaProject.bin" in archive) throw ChangeParseError(Code.unsupported)
        val workbook = xml("xl/workbook.xml", "workbook")
        val uses1904 = when (workbook.child("workbookPr")?.attributes?.get("date1904") ?: "0") {
            "0", "false" -> false
            "1", "true" -> true
            else -> throw ChangeParseError(Code.dateSystem)
        }
        if (workbook.child("externalReferences") != null) throw ChangeParseError(Code.unsupported)
        val sheets = workbook.child("sheets")?.children.orEmpty().filter { it.name == "sheet" }
        val names = sheets.mapNotNull { it.attributes["name"] }
        val chosen = requested
            ?: names.firstOrNull { it.canonical() == ChangeNormalizer.sheetName.canonical() }
            ?: names.firstOrNull()
            ?: throw ChangeParseError(Code.missingSheet)
        val id = sheets.singleOrNull { it.attributes["name"]?.canonical() == chosen.canonical() }?.attributes?.get("{$documentRelationships}id")
            ?: throw ChangeParseError(Code.missingSheet)
        val path = worksheetPath(xml("xl/_rels/workbook.xml.rels", "Relationships", relationships), id)
        val strings = if ("xl/sharedStrings.xml" in archive) sharedStrings(xml("xl/sharedStrings.xml", "sst")) else emptyList()
        val sheet = xml(path, "worksheet")
        val formats = if ("xl/styles.xml" in archive) dateFormats(xml("xl/styles.xml", "styleSheet")) else emptyMap()
        return SheetInput(sheet, strings, names, chosen, uses1904, formats)
    }

    private fun worksheetPath(relations: XMLNode, id: String): String {
        val relation = relations.children.singleOrNull { it.name == "Relationship" && it.attributes["Id"] == id }
        val target = relation?.attributes?.get("Target")
        if (relation == null || target == null || relation.attributes["Type"] != "$documentRelationships/worksheet" ||
            (relation.attributes["TargetMode"] ?: "Internal") != "Internal" || target.any { it in ":%\\?#" }
        ) throw ChangeParseError(Code.unsupported)
        val path = if (target.startsWith("/")) target.drop(1) else "xl/$target"
        if (path.split("/").any { it == ".." || it == "." }) throw ChangeParseError(Code.invalidArchive)
        return path
    }

    private fun sharedStrings(table: XMLNode): List<String> {
        val items = table.children.filter { it.name == "si" }
        if (items.size > maximumSharedStrings) throw ChangeParseError(Code.limit)
        return items.map(::richText)
    }

    private val builtInDates = setOf(14, 15, 16, 17, 27, 28, 29, 30, 31, 34, 35, 36, 50, 51, 52, 53, 54, 57, 58)
    private const val builtInDateTime = 22

    private fun dateFormats(styles: XMLNode): Map<Int, Boolean> {
        val custom = mutableMapOf<Int, String>()
        for (format in styles.child("numFmts")?.children.orEmpty()) {
            val id = format.attributes["numFmtId"]?.asciiInt() ?: continue
            format.attributes["formatCode"]?.let { custom[id] = it }
        }
        val formats = mutableMapOf<Int, Boolean>()
        styles.child("cellXfs")?.children.orEmpty().forEachIndexed { style, format ->
            val id = format.attributes["numFmtId"]?.asciiInt()
            val clock = when (id) {
                null -> null
                in builtInDates -> false
                builtInDateTime -> true
                else -> custom[id]?.let(::clockInDateFormat)
            }
            if (clock != null) formats[style] = clock
        }
        return formats
    }

    /** Null when the format does not show a date. */
    private fun clockInDateFormat(format: String): Boolean? {
        val code = ChangeNormalizer.replace(format.lowercase(), "\"[^\"]*\"|\\\\.|\\[[^\\]]*\\]", "")
        val showsDate = ('y' in code && ('d' in code || 'm' in code)) || ('d' in code && 'm' in code)
        return if (showsDate) 'h' in code || 's' in code else null
    }

    internal fun richText(node: XMLNode): String {
        // rPh is a phonetic guide, not the displayed value.
        val result = node.children.joinToString("") { child ->
            when (child.name) {
                "t" -> decodedString(child.text)
                "r" -> child.children.filter { it.name == "t" }.joinToString("") { decodedString(it.text) }
                else -> ""
            }
        }
        if (result.utf8Size > ChangeNormalizer.maximumCellBytes) throw ChangeParseError(Code.limit)
        return result
    }

    private val escapedUnit = Regex("_x([0-9A-Fa-f]{4})_")

    /** `_x000D_` stands for one UTF-16 unit. One pass keeps an escaped underscore from starting another escape. */
    internal fun decodedString(source: String): String {
        val decoded = escapedUnit.replace(source) { it.groupValues[1].toInt(16).toChar().toString() }
        var index = 0
        while (index < decoded.length) {
            val char = decoded[index]
            val pair = char.isHighSurrogate() && decoded.getOrNull(index + 1)?.isLowSurrogate() == true
            if (char.isSurrogate() && !pair) throw ChangeParseError(Code.invalidXML)
            index += if (pair) 2 else 1
        }
        return decoded
    }

    internal data class Coordinate(val row: Int, val column: Int)

    private val coordinatePattern = Regex("([A-Z]{1,3})([1-9][0-9]{0,6})")

    internal fun coordinate(ref: String): Coordinate {
        val (letters, digits) = coordinatePattern.matchEntire(ref)?.destructured ?: throw ChangeParseError(Code.invalidXML)
        val column = letters.fold(0) { value, letter -> value * 26 + (letter - 'A') + 1 }
        val row = digits.toInt()
        if (column > ChangeNormalizer.maximumColumns || row > ChangeNormalizer.maximumRows) throw ChangeParseError(Code.limit)
        return Coordinate(row, column - 1)
    }

    internal data class CellRange(val start: Coordinate, val end: Coordinate) {
        val cellCount: Int get() = (end.row - start.row + 1) * (end.column - start.column + 1)
    }

    /** The corners as written; the caller decides whether a reversed range is an error. */
    internal fun cellRange(ref: String): CellRange {
        val ends = ref.split(":")
        if (ends.size > 2) throw ChangeParseError(Code.invalidXML)
        return CellRange(coordinate(ends.first()), coordinate(ends.last()))
    }
}
