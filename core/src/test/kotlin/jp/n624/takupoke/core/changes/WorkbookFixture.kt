package jp.n624.takupoke.core.changes

import java.io.File
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal const val SHEET = "xl/worksheets/sheet1.xml"
private const val MAIN = XLSXReader.spreadsheet
private const val RELATIONS = XLSXReader.documentRelationships

/** The parts of a small workbook by path. Everything in it is made up. */
internal typealias WorkbookParts = MutableMap<String, String>

internal val changeHeaders = listOf("学 年", "学科・クラス", "月日", "時限", "変更内容", "科目(担当教員)")
internal val exampleRows = listOf(changeHeaders, listOf("1", "ZZ", "2032/7/10", "1,2", "休講", "架空科目A(架空教員A)"))

internal fun workbook(rows: List<List<String>>, shared: Boolean = false): WorkbookParts {
    val strings = mutableListOf<String>()
    val contents = rows.withIndex().joinToString("") { (row, cells) ->
        val line = cells.withIndex().joinToString("") { (column, value) ->
            val reference = "${'A' + column}${row + 1}"
            when {
                // Omitted cells test sparse rows.
                value.isEmpty() -> ""
                shared -> "<c r=\"$reference\" t=\"s\"><v>${strings.size}</v></c>".also { strings += value }
                else -> textCell(reference, value)
            }
        }
        "<row r=\"${row + 1}\">$line</row>"
    }
    val parts = mutableMapOf(
        "xl/workbook.xml" to "<workbook xmlns=\"$MAIN\" xmlns:q=\"$RELATIONS\"><sheets>" +
            "<sheet name=\"時間割変更\" sheetId=\"1\" q:id=\"s1\"/></sheets></workbook>",
        "xl/_rels/workbook.xml.rels" to "<Relationships xmlns=\"${XLSXReader.relationships}\">" +
            "<Relationship Id=\"s1\" Type=\"$RELATIONS/worksheet\" Target=\"worksheets/sheet1.xml\"/></Relationships>",
        SHEET to "<worksheet xmlns=\"$MAIN\"><sheetData>$contents</sheetData></worksheet>",
    )
    if (shared) {
        val items = strings.joinToString("") { "<si><r><t>${escaped(it)}</t></r></si>" }
        parts["xl/sharedStrings.xml"] = "<sst xmlns=\"$MAIN\">$items</sst>"
    }
    return parts
}

internal fun textCell(reference: String, value: String) =
    "<c r=\"$reference\" t=\"inlineStr\"><is><t xml:space=\"preserve\">${escaped(value)}</t></is></c>"

internal fun escaped(value: String) =
    value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

internal fun WorkbookParts.edit(path: String, before: String, after: String) {
    val text = getValue(path)
    check(before in text) { "The fixture does not contain $before" }
    this[path] = text.replace(before, after)
}

internal fun WorkbookParts.replaceCell(reference: String, value: String, cell: String) = edit(SHEET, textCell(reference, value), cell)

internal fun WorkbookParts.use1904() = edit("xl/workbook.xml", "<sheets>", "<workbookPr date1904=\"1\"/><sheets>")

internal fun WorkbookParts.merge(range: String) =
    edit(SHEET, "</worksheet>", "<mergeCells><mergeCell ref=\"$range\"/></mergeCells></worksheet>")

internal fun WorkbookParts.write(file: File, stored: Boolean = false): File {
    ZipOutputStream(file.outputStream()).use { output ->
        for ((path, text) in toSortedMap()) {
            val bytes = text.toByteArray()
            val entry = ZipEntry(path)
            if (stored) {
                entry.method = ZipEntry.STORED
                entry.size = bytes.size.toLong()
                entry.crc = CRC32().apply { update(bytes) }.value
            }
            output.putNextEntry(entry)
            output.write(bytes)
            output.closeEntry()
        }
    }
    return file
}

internal fun temporary(body: (File) -> Unit) {
    val root = Files.createTempDirectory("takupoke-changes-").toFile()
    try {
        body(root)
    } finally {
        root.deleteRecursively()
    }
}

/** Writes the workbook, reads it with [body] and deletes it. */
internal fun <T> WorkbookParts.read(body: (File) -> T): T {
    val file = File.createTempFile("takupoke-changes-", ".xlsx")
    try {
        return body(write(file))
    } finally {
        file.delete()
    }
}

internal fun WorkbookParts.table(): ChangeEditTable = read { XLSXReader.editableWorkbook(it, layout = null) }.table

/** The strict import of the file, without the editor. */
internal fun WorkbookParts.changes(defaultYear: Int? = null, skippingRows: Set<Int> = emptySet()): List<ScheduleChange> =
    ChangeNormalizer.parse(read { XLSXReader.read(it, defaultYear, skippingRows = skippingRows) }, defaultYear)

internal fun assertCode(code: ChangeParseError.Code, message: String? = null, body: () -> Unit) {
    assertEquals(code, assertFailsWith<ChangeParseError>(message) { body() }.code, message)
}

internal fun fixture(name: String): String =
    checkNotNull(ChangeNormalizerTest::class.java.getResource("/changes/$name")) { "Missing fixture $name" }.readText()

internal val skipRowsFixture = listOf(
    listOf("学 年", "学科・クラス", "月日", "曜日", "時限", "変更内容", "科目(担当教員)"),
    listOf("1", "ZZ", "2032/7/10", "土", "1", "休講", "架空科目A(架空教員A)"),
    listOf("1", "ZZ", "2032/7/11", "月", "2", "補講", "架空科目B(架空教員B)"),
    listOf("", "", "", "火"),
    listOf("1", "ZZ", "2032/7/12", "月", "3", "補講", "架空科目C(架空教員C)"),
)

internal fun List<List<String>>.replacing(row: Int, column: Int, value: String): List<List<String>> =
    mapIndexed { index, cells -> if (index == row) cells.toMutableList().also { it[column] = value } else cells }

/** Turns plain values into JSON for a comparison with the results of the iOS code. */
internal fun json(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Map<*, *> -> JsonObject(value.entries.associate { it.key.toString() to json(it.value) })
    is Iterable<*> -> JsonArray(value.map(::json))
    else -> error("Unexpected value $value")
}

internal fun ScheduleChange.referenceFields(): Map<String, Any?> = mapOf(
    "changeDate" to changeDate, "className" to className, "period" to period, "beforeSubject" to beforeSubject,
    "afterSubject" to afterSubject, "teacher" to teacher, "room" to room, "note" to note, "rawText" to rawText,
    "canonicalText" to canonicalText,
)
