package jp.n624.takupoke.core.changes

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import jp.n624.takupoke.core.changes.ChangeParseError.Code
import jp.n624.takupoke.core.common.storageJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.Serializable

class XLSXReaderTest {
    private fun assertRejected(code: Code, name: String, rows: List<List<String>> = exampleRows, shared: Boolean = false, change: WorkbookParts.() -> Unit) =
        assertCode(code, name) { workbook(rows, shared).apply(change).changes(2032) }

    @Test
    fun unsupportedAndMalformedWorkbooks() {
        assertRejected(Code.missingSheet, "sheet name") { edit("xl/workbook.xml", "時間割変更", "架空別表") }
        assertRejected(Code.dateSystem, "date system") { edit("xl/workbook.xml", "<sheets>", "<workbookPr date1904=\"2\"/><sheets>") }
        assertRejected(Code.unsupported, "external sheet") {
            edit("xl/_rels/workbook.xml.rels", "Target=", "TargetMode=\"External\" Target=")
        }
        assertRejected(Code.unsupported, "macro") { put("xl/vbaProject.bin", "架空") }
        assertRejected(Code.unsupported, "entity") {
            put("xl/workbook.xml", "<!DOCTYPE workbook [<!ENTITY x SYSTEM 'https://example.invalid/never'>]><workbook>&x;</workbook>")
        }
        assertRejected(Code.invalidXML, "repeated cell") { edit(SHEET, "<c r=\"A2\"", "<c r=\"B2\"") }
        assertRejected(Code.invalidXML, "shared index", shared = true) { edit(SHEET, "<v>0</v>", "<v>-1</v>") }
        assertRejected(Code.invalidXML, "two tables") { edit(SHEET, "<sheetData>", "<sheetData/><sheetData>") }
        assertRejected(Code.invalidXML, "unfinished XML") { put("xl/workbook.xml", "<workbook>") }
        assertRejected(Code.mergedCells, "merged row") { merge("A2:B2") }
        assertRejected(Code.formula, "formula") {
            edit(SHEET, "<c r=\"A2\" t=\"inlineStr\"><is>", "<c r=\"A2\" t=\"inlineStr\"><f>1+1</f><is>")
        }
        assertRejected(Code.cellType, "error value") { replaceCell("B2", "ZZ", "<c r=\"B2\" t=\"e\"><v>#N/A</v></c>") }
        assertRejected(Code.invalidArchive, "outside path") { put("../outside.xml", "架空") }
        assertRejected(Code.limit, "large part") { put("xl/workbook.xml", " ".repeat(XLSXReader.maximumXMLBytes + 1)) }
        assertRejected(Code.limit, "expanded shared strings", shared = true) {
            put("xl/sharedStrings.xml", "<sst xmlns=\"${XLSXReader.spreadsheet}\"><si><t>${"A".repeat(4096)}</t></si></sst>")
            val rows = (1..4097).joinToString("") { "<row r=\"$it\"><c r=\"A$it\" t=\"s\"><v>0</v></c></row>" }
            put(SHEET, "<worksheet xmlns=\"${XLSXReader.spreadsheet}\"><sheetData>$rows</sheetData></worksheet>")
        }
    }

    @Test
    fun cancellationAndCorruption() = temporary { root ->
        val file = workbook(exampleRows).write(root.resolve("test.xlsx"), stored = true)
        var calls = 0
        assertFailsWith<CancellationException> {
            XLSXReader.read(file, check = { if (++calls > 4) throw CancellationException() })
        }
        // One changed byte of a stored part no longer matches its checksum.
        val bytes = file.readBytes()
        val name = "時間割変更".toByteArray()
        val position = bytes.indices.first { start -> name.indices.all { bytes[start + it] == name[it] } }
        bytes[position] = (bytes[position].toInt() xor 1).toByte()
        file.writeBytes(bytes)
        assertCode(Code.invalidArchive) { XLSXReader.read(file) }
        file.writeText("not a workbook")
        assertCode(Code.invalidArchive) { XLSXReader.read(file) }
    }

    @Test
    fun selectedEntryChecksumAndLinkMetadataAreCheckedIndependently() = temporary { root ->
        val path = "xl/workbook.xml"
        val parts = mutableMapOf(path to "架空データ")
        val file = parts.write(root.resolve("original.xlsx"))
        val bytes = file.readBytes()
        // One entry and no archive comment. The final record points to its central header.
        val directory = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val header = directory.getInt(bytes.size - 22 + 16)
        assertEquals(0x02014b50, directory.getInt(header))
        fun read(input: File) = XLSXArchive(input) {}.use { it.read(path, XLSXReader.maximumXMLBytes).decodeToString() }
        assertEquals("架空データ", read(file))
        val crc = root.resolve("checksum.xlsx")
        crc.writeBytes(bytes.copyOf().apply { this[header + 16] = (this[header + 16].toInt() xor 1).toByte() })
        assertCode(Code.invalidArchive) { read(crc) }
        val link = root.resolve("link.xlsx")
        link.writeBytes(bytes.copyOf().apply {
            this[header + 5] = 3 // Unix
            this[header + 41] = 0xa0.toByte() // S_IFLNK
        })
        assertCode(Code.invalidArchive) { XLSXArchive(link) {}.close() }
    }

    @Test
    fun typedDatesKeepTheirWrittenDay() {
        fun parts(value: String) = workbook(exampleRows).apply {
            replaceCell("C2", "2032/7/10", "<c r=\"C2\" t=\"d\"><v>$value</v></c>")
            for (path in listOf("xl/workbook.xml", SHEET)) this[path] = "\uFEFF" + getValue(path)
        }
        for (value in listOf("2032-07-10", "2032-07-10T23:59:59.123456789+14:00", "2032-07-10T00:00:00-12:00", "2032-07-10T01:02:03Z")) {
            assertEquals("2032-07-10", parts(value).changes(2032).first().changeDate, value)
        }
        val invalid = listOf("T24:00:00", "T01:60:00", "T01:00:60", "T01:00:00+14:01", "T01:00:00junk").map { "2032-07-10$it" }
        for (value in invalid + "2032-02-30T00:00:00") assertCode(Code.date, value) { parts(value).changes(2032) }
    }

    @Test
    fun richTextSerialDatesAndBothDateSystems() {
        val rich = workbook(exampleRows).apply {
            replaceCell("C2", "2032/7/10", "<c r=\"C2\"><v>46119</v></c>")
            edit(
                SHEET, "<t xml:space=\"preserve\">架空科目A(架空教員A)</t>",
                "<r><t>架空科目</t></r><r><t>A</t></r><rPh><t>架空読み</t></rPh>",
            )
        }
        assertEquals("架空科目A", rich.changes().first().beforeSubject)
        assertEquals("2026-04-07", rich.changes().first().changeDate)
        assertEquals("2030-04-08", rich.apply { use1904() }.changes().first().changeDate)
        assertEquals("2030-04-08", rich.table().records(emptyMap(), 2032).first().changeDate)
    }

    @Test
    fun strictDatesUseTheSameExactHeadingAsTheEditor() {
        val header = listOf("学 年", "学科・クラス", "月 日", "月日", "曜日", "変更後")
        val row = listOf("3", "ZZ", "", "架空日付", "", "架空科目A")
        val serial = workbook(listOf(header, row)).apply {
            use1904()
            replaceCell("D2", "架空日付", "<c r=\"D2\"><v>46119</v></c>")
        }
        assertEquals("2030-04-08", serial.changes().single().changeDate)
        assertEquals("2030-04-08", serial.table().records(emptyMap(), 2032).single().changeDate)
        val typed = workbook(listOf(header, row).replacing(1, 4, "土")).apply {
            replaceCell("D2", "架空日付", "<c r=\"D2\" t=\"d\"><v>2032-07-10T01:00:00Z</v></c>")
        }
        assertEquals("2032-07-10", typed.changes().single().changeDate)
    }

    @Test
    fun escapesAreDecodedOnce() {
        val decoded = mapOf(
            "_x005F_x0041_" to "_x0041_", "_x000Z_" to "_x000Z_", "_X000D_" to "_X000D_", "_xD83D__xDE00_" to "\uD83D\uDE00",
            "補講_x000A_" to "補講\n",
        )
        for ((source, text) in decoded) assertEquals(text, XLSXReader.decodedString(source))
        assertCode(Code.invalidXML) { XLSXReader.decodedString("_xD800_") }
        for (shared in listOf(false, true)) {
            assertEquals("休講", workbook(exampleRows.replacing(1, 4, "休講_x000D__x000A_"), shared).changes().first().changeKind)
        }
    }

    @Test
    fun weekdayFormulasNeedAMatchingSavedResult() {
        fun parts(result: String?) = workbook(skipRowsFixture.take(2)).apply {
            val value = result?.let { "<v>$it</v>" }.orEmpty()
            replaceCell("D2", "土", "<c r=\"D2\" t=\"str\"><f>TEXT(C2,&quot;aaa&quot;)</f>$value</c>")
        }
        for (result in listOf("土", "土曜", "土曜日", "（土）", "土_x000D_")) assertEquals(1, parts(result).changes().size, result)
        for (result in listOf("日", "架空文字")) assertCode(Code.weekdayMismatch, result) { parts(result).changes() }
        assertCode(Code.formulaCache) { parts(null).changes() }
        assertCode(Code.formulaCache) { parts(null).read { XLSXReader.read(it, dateDerivedWeekdays = true) } }
        val corrected = parts("日").read { XLSXReader.read(it, dateDerivedWeekdays = true) }
        assertTrue("曜日:日" in ChangeNormalizer.parse(corrected, null).first().rawText)
        assertCode(Code.weekdayMismatch) { parts("架空文字").read { XLSXReader.read(it, dateDerivedWeekdays = true) } }
    }

    @Test
    fun arrayFormulasMarkEveryCellOfTheirRange() {
        for (kind in listOf("array", "dataTable")) {
            fun parts(range: String) = workbook(skipRowsFixture.take(2)).apply {
                replaceCell("D2", "土", "<c r=\"D2\" t=\"str\"><f t=\"$kind\"$range>A2</f><v>土</v></c>")
            }
            val ranged = parts(" ref=\"D2:G2\"")
            assertCode(Code.formula, kind) { ranged.changes() }
            assertEquals(setOf(3, 4, 5, 6), ranged.table().cellIssues[2]?.keys)
            assertCode(Code.invalidXML, kind) { parts("").changes() }
        }
        val rows = listOf(listOf("", "", "", "", "架空計算")) + exampleRows
        for ((range, rejected) in listOf("E1:E3" to true, "E1:E6" to true, "E1:E1" to false)) {
            val parts = workbook(rows).apply { replaceCell("E1", "架空計算", "<c r=\"E1\"><f t=\"array\" ref=\"$range\">A1</f><v>0</v></c>") }
            if (rejected) assertCode(Code.formula, range) { parts.changes() } else assertEquals(1, parts.changes().size)
        }
    }

    @Test
    fun skippedRowsAreExplicitAndHideNoOtherError() {
        val parts = workbook(skipRowsFixture)
        assertCode(Code.weekdayMismatch) { parts.changes(2032) }
        assertCode(Code.weekdayOnly) { parts.changes(2032, setOf(3)) }
        for (rows in listOf(setOf(1, 3, 4), setOf(2, 3, 4), setOf(3, 4, 99))) assertCode(Code.unsupported) { parts.changes(2032, rows) }
        val changes = parts.changes(2032, setOf(3, 4))
        assertEquals(listOf("2032-07-10", "2032-07-12"), changes.map { it.changeDate })
        assertEquals(listOf("", "架空科目C(架空教員C)"), changes.map { it.afterSubject })
        for ((column, value, code) in listOf(Triple(2, "2032/2/30", Code.date), Triple(0, "", Code.year), Triple(1, "", Code.classes))) {
            assertCode(code) { workbook(skipRowsFixture.replacing(2, column, value)).changes(2032, setOf(3, 4)) }
        }
        assertCode(Code.mergedCells) { workbook(skipRowsFixture).apply { merge("A3:B3") }.changes(2032, setOf(3, 4)) }
        val outside = skipRowsFixture.mapIndexed { index, row -> if (index == 3) row + listOf("", "", "", "見出し外の架空値") else row }
        assertCode(Code.headers) { workbook(outside).changes(2032, setOf(3, 4)) }
    }

    @Test
    fun skippingAWeekdayUsesTheSameUpdateCellsAsPreviewAndImport() {
        val header = listOf("学 年", "学科・クラス", "月日", "曜日", "時限", "変更後", "更新日時", "最終更新日時")
        val row = listOf("1", "ZZ", "2032/7/10", "土", "2", "架空科目A")
        val literal = "2032/07/09 15:30"
        val other = "2032/07/09 16:00"
        fun preview(left: String, right: String) = workbook(
            listOf(header, row + listOf(left, right), listOf("", "", "", "日")),
        ).apply {
            if ("架空式" in listOf(left, right)) {
                val cell = if (left == "架空式") "G2" else "H2"
                replaceCell(cell, "架空式", """<c r="$cell" t="str"><f>A2</f><v>$other</v></c>""")
            }
        }.read { XLSXReader.readForPreview(it, 2032) }

        for ((left, right) in listOf(literal to "-", "-" to literal, literal to "架空式", "架空式" to literal, literal to literal)) {
            val table = preview(left, right)
            assertEquals(setOf(3), table.placeholderRows)
            val book = table.workbook
            val shown = ChangeNormalizer.resolve(
                table.rowsExcluding(table.placeholderRows), 2032, allowEmptyPreview = true, sourceRows = book?.rows, workbook = book,
            )
            val accepted = table.acceptedRows(2032, skippingRows = setOf(3))
            assertEquals(table.rowsExcluding(setOf(3)), accepted)
            assertEquals(shown, ChangeNormalizer.resolve(accepted, 2032, sourceRows = book?.rows, workbook = book))
            assertTrue(shown.unresolved.isEmpty())
            val record = shown.records.single()
            assertEquals(Triple(2, "1_ZZ", "2032-07-10"), Triple(record.sourceRow, record.className, record.changeDate))
            assertEquals("2" to "架空科目A", record.period to record.afterSubject)
            assertEquals(ChangeTimestamp(literal, hasTime = true), record.updated)
        }
        val conflict = preview(literal, other)
        assertCode(Code.conflictingColumns) { conflict.acceptedRows(2032, skippingRows = setOf(3)) }
    }

    @Test
    fun everyUpdateTimeAliasAllowsUnreadableCellsButReadableValuesMustAgree() {
        val header = listOf("学 年", "学科・クラス", "月日", "変更後", "更新日時", "最終更新日時")
        val row = listOf("2", "ZZ", "2032/6/4", "架空科目A", "", "架空日時")
        val parts = workbook(listOf(header, row, row, row).replacing(3, 4, "2032/6/4")).apply {
            replaceCell("F2", "架空日時", "<c r=\"F2\" t=\"e\"><v>#VALUE!</v></c>")
            replaceCell("F3", "架空日時", "<c r=\"F3\" t=\"str\"><f>A3</f><v>2032/6/5</v></c>")
            replaceCell("F4", "架空日時", "<c r=\"F4\" t=\"e\"><v>#VALUE!</v></c>")
        }
        val preview = parts.read { XLSXReader.readForPreview(it, 2032) }
        val records = ChangeNormalizer.parse(preview.acceptedRows(2032), 2032, workbook = preview.workbook)
        for (result in listOf(records, parts.table().records(emptyMap(), 2032))) {
            assertEquals(listOf(null, null, "2032/06/04"), result.map { it.updated?.display })
        }
        val conflict = workbook(listOf(header, row.take(4) + listOf("2032/6/4", "2032/6/5")))
        assertCode(Code.conflictingColumns) { conflict.changes() }
    }

    @Test
    fun anUnreadableUpdateTimeDoesNotBlockTheLesson() {
        val header = listOf("学 年", "学科・クラス", "月日", "変更後", "更新日時")
        val cells = listOf("n" to "46343", "d" to "2026-02-30", "e" to "#VALUE!")
        val parts = workbook(listOf(header) + cells.map { listOf("2", "ES", "2026/11/17", "架空科目A", "架空日時") })
        cells.forEachIndexed { index, (type, value) ->
            parts.replaceCell("E${index + 2}", "架空日時", "<c r=\"E${index + 2}\" t=\"$type\"><v>$value</v></c>")
        }
        val preview = parts.read { XLSXReader.readForPreview(it, 2026) }
        val strict = ChangeNormalizer.parse(
            preview.acceptedRows(2026), 2026, sourceRows = preview.workbook?.rows, workbook = preview.workbook,
        )
        for (records in listOf(strict, parts.table().records(emptyMap(), 2026))) {
            assertEquals(listOf(2, 3, 4), records.map { it.sourceRow })
            records.zip(cells).forEach { (record, cell) ->
                assertNull(record.updated)
                assertTrue("更新日時:" + cell.second in record.originalForDisplay)
            }
        }
    }

    @Serializable
    private data class Target(
        val grade: String,
        val scope: String,
        val date: String,
        val targets: List<String>? = null,
        val unresolved: ChangeUnresolvedTargets.Scope? = null,
        val error: Code? = null,
    )

    @Test
    fun catalogTargetsAreTheSameInBothReaders() {
        for (example in storageJson.decodeFromString<List<Target>>(fixture("grade-targets.json"))) {
            val rows = listOf(
                listOf("学 年", "学科・クラス", "月日", "時限", "変更後"), listOf(example.grade, example.scope, example.date, "1", "架空科目A"),
            )
            val name = example.toString()
            val table = workbook(rows).table()
            if (example.error != null) {
                assertEquals(listOf(example.error), table.review(emptyMap(), 2026)[2]?.map { it.code }, name)
                assertCode(example.error, name) { workbook(rows).changes(2026) }
                continue
            }
            val strict = ChangeNormalizer.resolve(workbook(rows).read { XLSXReader.read(it, 2026) }, 2026)
            for (result in listOf(strict, table.resolution(emptyMap(), 2026))) {
                assertEquals(example.targets.orEmpty(), result.records.map { it.className }, name)
                assertEquals(listOfNotNull(example.unresolved), result.unresolved.map { it.scope }, name)
            }
        }
    }

    @Test
    fun editorEvidenceNoticesChangedFormulas() {
        fun table(formula: String) = workbook(listOf(changeHeaders.take(3) + "備考", listOf("2", "ZZ", "4/1", "架空備考"))).apply {
            replaceCell("D2", "架空備考", "<c r=\"D2\" t=\"e\"><f>$formula</f><v>#VALUE!</v></c>")
        }.table()
        val previous = table("A2+B2")
        val changed = table("A2-B2")
        val edit = ChangeRowEdit(values = mapOf(3 to "架空訂正"))
        val saved = previous.savedEdits("selection", "before", 2032, mapOf(2 to edit))
        assertEquals("#VALUE!", previous.rows[1][3])
        assertNotEquals(previous.original(2), changed.original(2))
        assertTrue(changed.restore(saved, "selection", "after", 2032).edits.isEmpty())
        assertEquals(mapOf(2 to edit), previous.restore(saved, "selection", "after", 2032).edits)
    }

    @Test
    fun verificationPassesCancellationThrough() {
        val rows = listOf(changeHeaders) + List(200) { exampleRows[1] }
        val table = ChangeEditTable(sheet = "架空", headers = changeHeaders, rows = rows, headerRow = 1)
        val layout = ChangeColumnLayout("架空", headerRow = 1, original = changeHeaders, headers = changeHeaders)
        val view = ChangeWorkbookReview(sheets = listOf("架空"), table = table, layout = layout, requiresLayoutConfirmation = false)
        assertTrue(ChangeWorkbookVerification.evaluate(view, emptyMap(), 2032).viable)
        val invalid = ChangeWorkbookVerification.evaluate(view, mapOf(2 to ChangeRowEdit(values = mapOf(2 to "架空の不正日付"))), 2032)
        assertEquals(false, invalid.viable)
        assertEquals(setOf(2), invalid.issues.keys)
        var checks = 0
        assertFailsWith<CancellationException> {
            ChangeWorkbookVerification.evaluate(view, emptyMap(), 2032) { if (++checks >= 60) throw CancellationException() }
        }
    }
}
