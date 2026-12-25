package jp.n624.takupoke.android.testing

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A workbook with one sheet of text cells; empty strings leave the cell out. */
fun syntheticWorkbook(rows: List<List<String>>, sheet: String = "時間割変更"): ByteArray {
    val main = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    val office = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    val relationships = "http://schemas.openxmlformats.org/package/2006/relationships"
    val content = rows.withIndex().joinToString("") { (row, values) ->
        val cells = values.withIndex().filter { it.value.isNotEmpty() }.joinToString("") { (column, value) ->
            "<c r=\"${'A' + column}${row + 1}\" t=\"inlineStr\"><is><t xml:space=\"preserve\">${escaped(value)}</t></is></c>"
        }
        "<row r=\"${row + 1}\">$cells</row>"
    }
    return syntheticZip(
        "[Content_Types].xml" to "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
            "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
            "<Default Extension=\"xml\" ContentType=\"application/xml\"/></Types>",
        "_rels/.rels" to "<Relationships xmlns=\"$relationships\"><Relationship Id=\"book\" " +
            "Type=\"$office/officeDocument\" Target=\"xl/workbook.xml\"/></Relationships>",
        "xl/workbook.xml" to "<workbook xmlns=\"$main\" xmlns:r=\"$office\"><sheets>" +
            "<sheet name=\"${escaped(sheet)}\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>",
        "xl/_rels/workbook.xml.rels" to "<Relationships xmlns=\"$relationships\"><Relationship Id=\"rId1\" " +
            "Type=\"$office/worksheet\" Target=\"worksheets/sheet1.xml\"/></Relationships>",
        "xl/worksheets/sheet1.xml" to "<worksheet xmlns=\"$main\"><sheetData>$content</sheetData></worksheet>",
    )
}

internal fun syntheticZip(vararg entries: Pair<String, String>): ByteArray {
    val output = ByteArrayOutputStream()
    ZipOutputStream(output).use { zip ->
        for ((name, text) in entries) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(text.toByteArray())
            zip.closeEntry()
        }
    }
    return output.toByteArray()
}

private fun escaped(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;")
