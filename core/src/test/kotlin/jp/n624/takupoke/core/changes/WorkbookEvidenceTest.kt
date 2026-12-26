package jp.n624.takupoke.core.changes

import jp.n624.takupoke.core.changes.ChangeParseError.Code
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkbookEvidenceTest {
    private val header = changeHeaders.take(3)
    private val correction = ChangeRowEdit(values = mapOf(3 to "架空訂正"))
    private val exclude = ChangeRowEdit(excluded = true)
    private val saturday = listOf("", "", "", "土")

    private fun ChangeEditTable.save(edits: Map<Int, ChangeRowEdit>) = assertNotNull(savedEdits("s", "old", 2032, edits))
    private fun ChangeEditTable.restore(saved: ChangeEdits) = restoreDetailed(saved, "s", "new", 2032)

    @Test
    fun aliasesKeepRawTextAndAllExpandedClassRows() {
        val inputs = listOf("1" to "AI", "AI" to "1", "2" to "AI", "AI" to "2", "1～2" to "ZZ,AI", "AI" to "2,1", "1" to "ZZ")
        val rows = listOf(header + "科目") + inputs.mapIndexed { index, (grade, group) ->
            listOf(grade, group, "2032/7/${10 + index}", "架空科目${'A' + index}")
        }
        val expected = listOf("AI_1", "AI_1", "AI_2", "AI_2", "1_ZZ", "AI_1", "2_ZZ", "AI_2", "AI_2", "AI_1", "1_ZZ")
        for (shared in listOf(false, true)) {
            val records = workbook(rows, shared).changes()
            assertEquals(expected, records.map { it.className })
            assertEquals(expected, records.map { it.displayClassName })
            assertEquals("学 年:1 | 学科・クラス:AI | 月日:2032/7/10 | 科目:架空科目A", records[0].rawText)
            assertEquals("学 年:AI | 学科・クラス:1 | 月日:2032/7/11 | 科目:架空科目B", records[1].rawText)
            assertEquals("2032-07-10 | AI_1 | 架空科目A | ${records[0].rawText}", records[0].canonicalText)
            assertEquals(listOf("AI_1", "AI_1"), workbook(rows.take(2) + listOf(rows[1]), shared).changes().map { it.className })
        }
        assertEquals("2_YY", ChangeNormalizer.canonicalClassName("2_YY"))
    }

    @Test
    fun identicalRowsNeedTheSameDecisionForEveryOccurrence() {
        val row = listOf("2", "CN", "9/8")
        val table = ChangeEditTable("架空", header, listOf(header, row, row), 1)
        val partial = table.save(mapOf(2 to exclude))
        assertEquals(mapOf(2 to exclude), table.restore(partial, "s", "old", 2032).edits)
        val moved = table.copy(rows = listOf(header, emptyList(), row, row))
        val ambiguous = moved.restore(partial)
        assertEquals(emptyMap(), ambiguous.edits)
        assertEquals(setOf(3, 4), ambiguous.conflicts)
        assertEquals(2, ambiguous.unmatched.single().row)
        assertEquals(mapOf(3 to exclude, 4 to exclude), moved.restore(table.save(mapOf(2 to exclude, 3 to exclude))).edits)
    }

    @Test
    fun completeWeekdayExclusionsFollowOnlyUnchangedSubsets() {
        val headers = header + listOf("曜日", "教室")
        val rows = listOf(headers, listOf("2", "ZZ", "4/1", "", "架空教室A")) + List(46) { saturday }
        val old = ChangeEditTable("架空", headers, rows, 1)
        val edits = (3..48).associateWith { exclude }
        val saved = old.save(edits)
        assertEquals(edits, old.restore(saved, "s", "old", 2032).edits)
        val reduced = old.copy(rows = rows.take(2) + listOf(listOf("3", "ZZ", "4/2", "", "架空教室B")) + rows.drop(3))
        val restored = reduced.restore(saved)
        assertEquals(ChangeEditTable.Restored(edits - 3), restored)
        assertEquals(listOf("架空教室A", "架空教室B"), reduced.records(restored.edits, 2032).map { it.room })
        val grown = old.copy(rows = rows + listOf(saturday)).restore(saved)
        assertTrue(grown.edits.isEmpty())
        assertEquals((3..49).toSet(), grown.conflicts)
        val first = saved.entries.first()
        for (entries in listOf(
            saved.entries.dropLast(1), listOf(first.copy(edit = exclude.copy(values = mapOf(4 to "架空個別判断")))) + saved.entries.drop(1),
            listOf(first, first) + saved.entries.drop(2),
        )) {
            val ambiguous = reduced.restore(saved.copy(entries = entries))
            assertTrue(ambiguous.edits.isEmpty())
            assertEquals((4..48).toSet(), ambiguous.conflicts)
        }
        val formula = reduced.copy(cellIssues = mapOf(4 to mapOf(3 to Code.formula)), cellSources = mapOf(4 to mapOf(3 to "/formula/FAKE()")))
        assertEquals(edits - 3 - 4, formula.restore(saved).edits)
        assertTrue(reduced.restore(saved, "other", "new", 2032).edits.isEmpty())
        assertTrue(reduced.restore(saved, "s", "new", 2033).edits.isEmpty())
        assertTrue(reduced.copy(sheet = "架空別表").restore(saved).edits.isEmpty())
        val shared = old.copy(cellSources = edits.keys.associateWith { mapOf(3 to "unresolved-shared/fictional") })
        val unresolved = shared.copy(rows = rows.dropLast(1)).restore(shared.save(edits))
        assertTrue(unresolved.edits.isEmpty())
        assertEquals((3..47).toSet(), unresolved.conflicts)
    }

    @Test
    fun conflictingExclusionsRequireMatchingFormulaEvidence() {
        val headers = header + "曜日"
        val table = ChangeEditTable(
            "架空", headers, listOf(headers, listOf("2", "ZZ", "4/1")) + List(5) { saturday }, 1,
            cellIssues = listOf(5, 6).associateWith { mapOf(3 to Code.formula) },
            cellSources = mapOf(5 to mapOf(3 to "/formula/FAKEA()"), 6 to mapOf(3 to "/formula/FAKEB()")),
        )
        val prior = table.save(mapOf(3 to exclude)).entries
        val conflicts = (3..6).toSet()
        val problems = table.review(emptyMap(), 2032)
        val groups = ChangeIssueGroup.groups(problems, table, conflicts = conflicts, previous = prior)
        assertEquals(listOf(listOf(3, 4), listOf(5), listOf(6), listOf(7)), groups.map { it.rows })
        assertEquals(listOf(true, false, false, null), groups.map { it.carryover?.offersPriorExclusion })
        val draft = groups.first().confirmExclusions(setOf(4, 5, 6, 7, 100), table, 2032, emptyMap(), conflicts)
        assertEquals(mapOf(4 to exclude), draft.edits)
        assertEquals(setOf(3, 5, 6), draft.conflicts)
        assertEquals(setOf(3, 5, 6, 7), table.review(draft.edits, 2032).keys)
        val different = prior.single().copy(edit = ChangeRowEdit(values = mapOf(3 to "木")))
        val mixed = ChangeIssueGroup.groups(problems, table, conflicts = setOf(3, 4), previous = prior + different)
        assertTrue(mixed.none { 3 in it.rows || 4 in it.rows })
    }

    @Test
    fun reviewIncludesAllIssuesAndEmptyFormulaRows() {
        val headers = header + listOf("曜日", "教室")
        val table = ChangeEditTable(
            "架空", headers, listOf(headers, listOf("", "全", "2/30"), emptyList(), listOf("3", "IT", "8/1")), 1,
            cellIssues = mapOf(3 to mapOf(4 to Code.formula)), cellSources = mapOf(3 to mapOf(4 to "架空数式")),
        )
        val issues = table.review(emptyMap(), 2032)
        assertEquals(setOf(Code.year, Code.date), issues.getValue(2).map { it.code }.toSet())
        assertEquals(setOf(Code.formula, Code.year, Code.classes, Code.date), issues.getValue(3).map { it.code }.toSet())
        val edits = mapOf(2 to ChangeRowEdit(mapOf(0 to "3", 1 to "IT", 2 to "8/1"), deriveWeekday = true), 3 to exclude)
        assertEquals(listOf("3_IT", "3_IT"), table.records(edits, 2032).map { it.className })
        assertEquals(listOf("3_IT"), table.records(edits + (4 to exclude), 2032).map { it.className })
        val old = table.copy(rows = listOf(headers, listOf("3", "IT", "8/1", "月"), listOf("", "", "", "金")), cellIssues = emptyMap(), cellSources = emptyMap())
        val migrated = old.legacyEdits(true, setOf(3), 2032)
        assertEquals(ChangeNormalizer.weekday("2032-08-01") != "月", migrated[2]?.deriveWeekday == true)
        assertEquals(exclude, migrated[3])
    }

    @Test
    fun editorUsesExistingAliases() {
        val names = header + listOf("校時", "種別", "変更前 科目", "変更先", "担任", "場所", "メモ", "科目（担当教員）", "理由", "最終更新日時")
        val row = listOf("2", "ZZ", "4/1", "3", "補講", "架空前", "架空後", "架空教員", "架空教室", "架空連絡", "架空科目")
        val table = workbook(listOf(names, row)).table()
        assertEquals(names, table.headers)
        val record = table.records(mapOf(2 to ChangeRowEdit(mapOf(3 to "5", 8 to "架空新教室"))), 2032).single()
        assertEquals("5", record.period)
        assertEquals("架空新教室", record.room)
        assertEquals("架空教員", record.teacher)
    }

    private fun formulas() = workbook(listOf(header + "備考", listOf("2", "ZZ", "4/1", "架空元"), listOf("2", "ZZ", "4/2", "架空下")))

    @Test
    fun sharedFormulaFollowerRequiresAnUnchangedKnownMaster() {
        fun table(master: String?) = formulas().apply {
            val formula = master?.let { """<f t="shared" si="0" ref="D2:D3">$it</f>""" }.orEmpty()
            replaceCell("D2", "架空元", """<c r="D2" t="e">$formula<v>#VALUE!</v></c>""")
            replaceCell("D3", "架空下", """<c r="D3" t="e"><f t="shared" si="0"/><v>#VALUE!</v></c>""")
        }.table()
        val original = table("A2+B2")
        val missing = table(null)
        val edits = mapOf(3 to correction)
        assertEquals(edits, original.restore(original.save(edits)).edits)
        assertTrue(table("A2-B2").restore(original.save(edits)).edits.isEmpty())
        assertTrue(missing.restore(missing.save(edits)).edits.isEmpty())
    }

    @Test
    fun arrayFormulaIdentityReachesFollowersButNotFormattedBlanks() {
        fun table(formula: String) = formulas().apply {
            replaceCell("D2", "架空元", """<c r="D2"><f t="array" ref="D2:D3">$formula</f><v>1</v></c>""")
            replaceCell("D3", "架空下", """<c r="D3"><v>2</v></c>""")
            edit(SHEET, "</sheetData>", """<row r="4"><c r="A4" s="1"/></row></sheetData>""")
        }.table()
        val old = table("A2:A3+1")
        val changed = table("A2:A3-1")
        assertEquals(listOf(2, 3), old.rowIDs)
        assertNotEquals(old.original(3), changed.original(3))
        val saved = old.save(mapOf(3 to correction))
        assertEquals(mapOf(3 to correction), old.restore(saved).edits)
        assertTrue(changed.restore(saved).edits.isEmpty())
        assertEquals(listOf("2032-04-01", "2032-04-02"), old.records(mapOf(2 to correction, 3 to correction), 2032).map { it.changeDate })
    }

    @Test
    fun mergedFollowersIncludingImplicitLastRowTrackAnchor() {
        fun table(grade: String) = workbook(listOf(header, listOf(grade, "ZZ", "4/1"), listOf("", "ZZ", "4/2"))).apply {
            merge("A2:A4")
        }.table()
        val old = table("2")
        assertEquals(listOf(2, 3, 4), old.rowIDs)
        val saved = old.save(mapOf(3 to ChangeRowEdit(mapOf(0 to "2"))))
        assertTrue(table("3").restore(saved).edits.isEmpty())
    }

    @Test
    fun numericCorrectionsKeepTheirYearColumnAndDateSystem() {
        val table = ChangeEditTable("時間割変更", header, listOf(header, listOf("3", "IT", "11/24")), 1)
        val edit = ChangeRowEdit(mapOf(2 to "48545.0"))
        val entry = table.save(mapOf(2 to edit)).entries.single()
        assertEquals(edit, table.priorEdit(entry, 2, 2032))
        assertNull(table.priorEdit(entry, 2, 2033))
        assertNull(table.copy(uses1904 = true).priorEdit(entry, 2, 2032))
        assertNull(table.copy(headers = listOf(header[0], header[2], header[1])).priorEdit(entry, 2, 2032))
        val old = table.copy(rows = listOf(header, listOf("2", "ZZ", "")), uses1904 = true)
        val new = old.copy(uses1904 = false)
        val edits = mapOf(2 to ChangeRowEdit(mapOf(2 to "45000")))
        assertEquals("2027-03-16", old.records(edits, 2032).single().changeDate)
        assertEquals("2023-03-15", new.records(edits, 2032).single().changeDate)
        val result = new.restore(old.save(edits))
        assertTrue(result.edits.isEmpty())
        assertEquals(edits[2], result.unmatched.single().edit)
    }

    @Test
    fun formattingABlankDateDoesNotInvalidateCorrection() {
        fun table(cell: String) = workbook(listOf(header, listOf("2", "ZZ", "仮"))).apply {
            use1904()
            replaceCell("C2", "仮", cell)
        }.table()
        val old = table("")
        val new = table("""<c r="C2" s="1"/>""")
        val edits = mapOf(2 to ChangeRowEdit(mapOf(2 to "2032/4/1")))
        assertEquals(old.original(2), new.original(2))
        assertEquals(edits, new.restore(old.save(edits)).edits)
    }

    @Test
    fun onlyTheMappedDateUsesThe1904System() {
        val table = workbook(listOf(header + listOf("時限", "曜日"), listOf("1", "ZZ", "0", "2", "?"))).apply {
            use1904()
            for ((ref, value) in listOf("C2" to "0", "D2" to "2")) replaceCell(ref, value, """<c r="$ref"><v>$value</v></c>""")
        }.table()
        val original = table.original(2)
        assertEquals(listOf("1", "ZZ", "0", "2", "?"), original.values)
        assertEquals("0", table.values(2, defaultYear = 2032)[2])
        val edit = table.suggestedEdits(2032).getValue(2)
        val record = table.records(mapOf(2 to edit), 2032).single()
        assertEquals("1904-01-01" to "2", record.changeDate to record.period)
        assertTrue("月日:0" in record.rawText)
        assertEquals("金", table.values(2, edit, 2032)[4])
        val swapped = table.copy(headers = table.headers.toMutableList().apply { java.util.Collections.swap(this, 2, 3) })
        val other = swapped.records(mapOf(2 to edit), 2032).single()
        assertEquals("1904-01-03" to "0", other.changeDate to other.period)
        assertEquals(original, swapped.original(2))
    }

    @Test
    fun blankFirstSheetAllowsSelectingAnother() {
        val parts = workbook(exampleRows)
        parts["xl/worksheets/empty.xml"] = """<worksheet xmlns="${XLSXReader.spreadsheet}"><sheetData/></worksheet>"""
        parts.edit("xl/workbook.xml", "<sheets>", """<sheets><sheet name="空欄" q:id="s0"/>""")
        parts.edit("xl/_rels/workbook.xml.rels", "<Relationship Id=",
            """<Relationship Id="s0" Type="${XLSXReader.documentRelationships}/worksheet" Target="worksheets/empty.xml"/><Relationship Id=""")
        parts.read { file ->
            val preferred = XLSXReader.editableWorkbook(file, null)
            assertEquals(listOf("空欄", "時間割変更"), preferred.sheets)
            assertEquals("時間割変更", preferred.table.sheet)
            assertFalse(preferred.requiresLayoutConfirmation)
            assertEquals("2032-07-10", preferred.table.records(emptyMap(), 2032).single().changeDate)
        }
        parts.edit("xl/workbook.xml", "時間割変更", "架空変更")
        parts.read { file ->
            val empty = XLSXReader.editableWorkbook(file, null)
            assertEquals(listOf("空欄", "架空変更"), empty.sheets)
            assertEquals("空欄", empty.table.sheet)
            assertTrue(empty.table.rows.isEmpty())
            assertTrue(empty.requiresLayoutConfirmation)
            assertCode(Code.headers) { empty.table.records(emptyMap(), 2032) }
            val selected = XLSXReader.editableWorkbook(file, null, sheet = "架空変更")
            assertEquals("2032-07-10", selected.table.records(emptyMap(), 2032).single().changeDate)
        }
    }

    @Test
    fun decliningWeekdayCompletionFollowsAMovedRow() {
        val headers = header + "曜日"
        val row = listOf("2", "ZZ", "4/1", "")
        val old = ChangeEditTable("架空", headers, listOf(headers, row), 1)
        val edit = old.suggestedEdits(2032).getValue(2).chooseDateDerivedWeekday(false)
        val moved = old.copy(rows = listOf(headers, emptyList(), row))
        val restored = moved.restore(old.save(mapOf(2 to edit))).edits.getValue(3)
        assertEquals(true, restored.keepPrintedWeekday)
        assertFalse(restored.deriveWeekday)
        assertEquals("", moved.values(3, restored, 2032)[3])
    }

    @Test
    fun matchingCachedWeekdayNeedsNoCorrectionAndTwoWeekdayHeadingsConflict() {
        val day = assertNotNull(ChangeNormalizer.weekday("2032-04-01"))
        val table = workbook(listOf(header + "曜日", listOf("2", "ZZ", "4/1", day), listOf("", "", "", "金"))).apply {
            replaceCell("D2", day, """<c r="D2" t="str"><f>A1</f><v>$day</v></c>""")
        }.table()
        val skip = table.legacyEdits(false, setOf(3), 2032)
        assertEquals(mapOf(3 to exclude), skip)
        assertNull(table.suggestedEdits(2032)[2])
        assertEquals("2_ZZ", table.records(skip, 2032).single().className)
        assertCode(Code.headers) { table.copy(headers = table.headers + "曜").records(skip, 2032) }
    }

    @Test
    fun previousRoomCorrectionFollowsItsOriginalHeadingAcrossConflicts() {
        val names = header + listOf("時限", "変更後")
        val row = listOf("3", "IT", "11/24", "1", "架空科目A")
        val first = workbook(listOf(names, row)).table()
        val room = first.headers.indexOf("教室")
        val edit = ChangeRowEdit(mapOf(room to "架空実習室A"))
        val conflict = workbook(listOf(names, row, row)).table().restore(first.save(mapOf(2 to edit)))
        assertEquals(setOf(2, 3), conflict.conflicts)
        val next = workbook(listOf(names + "備考", row, row)).table()
        assertEquals("教員", next.headers[room])
        val mapped = assertNotNull(next.priorEdit(conflict.unmatched.single(), 2, 2032))
        assertEquals(mapOf(next.headers.indexOf("教室") to "架空実習室A"), mapped.values)
        val records = next.records(mapOf(2 to mapped), 2032)
        assertEquals(listOf("架空実習室A", ""), records.map { it.room })
        assertEquals(listOf("", ""), records.map { it.teacher })
    }

    @Test
    fun styledBlanksAddedColumnsAndComputedHeadersHaveDifferentEvidence() {
        val rows = listOf(header, listOf("2", "ZZ", "4/1"))
        val first = workbook(rows).read { XLSXReader.editableWorkbook(it, null) }
        val saved = first.table.save(mapOf(2 to ChangeRowEdit(mapOf(0 to "3", 3 to "2"))))
        fun refresh(parts: WorkbookParts) = parts.read { XLSXReader.editableWorkbook(it, first.layout) }
        val style = refresh(workbook(rows).apply {
            edit(SHEET, """</row><row r="2">""", """<c r="D1" s="1"/></row><row r="2">""")
        })
        assertFalse(style.requiresLayoutConfirmation)
        assertEquals("3", style.table.restore(saved).edits[2]?.values?.get(0))
        val expanded = refresh(workbook(rows + listOf(listOf("3", "ZZ", "4/2", "架空教室"))))
        assertTrue(expanded.requiresLayoutConfirmation)
        val table = expanded.table
        assertEquals("列4", table.headers[3])
        val shifted = table.headers.indexOf("時限")
        assertEquals(mapOf(2 to ChangeRowEdit(mapOf(0 to "3", shifted to "2"))), table.restore(saved).edits)
        val labels = table.headers.toMutableList()
        java.util.Collections.swap(labels, 3, labels.indexOf("教室"))
        val record = table.copy(headers = labels).records(emptyMap(), 2032).last()
        assertEquals("架空教室", record.room)
        assertTrue("列4:架空教室" in record.rawText)
        val formula = refresh(workbook(rows).apply {
            replaceCell("A1", "学 年", """<c r="A1" t="str"><f>J1</f><v>学 年</v></c>""")
        })
        assertTrue(formula.requiresLayoutConfirmation)
        assertTrue(formula.table.restore(saved).edits.isEmpty())
    }

    @Test
    fun classSeparatorsDoNotSplitSubjectsOrRemarks() {
        val names = header + listOf("曜日", "科目", "備考")
        for (label in listOf("ES・IT", "ES•IT", "ＥＳ ･ ＩＴ", "ES·IT", "ES,IT・ES")) {
            val table = workbook(listOf(names, listOf("2", label, "46343", "火", "架空科目・A", "架空備考•B"))).table()
            assertEquals(listOf(2), table.rowIDs)
            val records = table.records(emptyMap(), 2026)
            assertEquals(listOf("2_ES", "2_IT"), records.map { it.displayClassName })
            for (record in records) {
                assertEquals(2, record.sourceRow)
                assertEquals("2026年11月17日", record.displayDate)
                assertTrue("架空科目・A" in record.rawText)
                assertTrue("架空備考•B" in record.rawText)
            }
        }
    }

    @Test
    fun timestampsUseTheWorkbookEpochAndEditsPreserveTheSchoolNote() {
        val names = header + listOf("変更後", "備考", "最終更新日時", "理由")
        for (epoch in listOf(false, true)) {
            val serial = if (epoch) "44881" else "46343"
            val row = listOf("2", "IT", serial, "架空科目A", "理由：架空理由A\n架空の連絡", "架空日時", "")
            val parts = workbook(listOf(names, row)).apply {
                if (epoch) use1904()
                replaceCell("C2", serial, """<c r="C2"><v>$serial</v></c>""")
                replaceCell("F2", "架空日時", """<c r="F2" s="1"><v>$serial.5</v></c>""")
                val format = if (epoch) """<numFmts><numFmt numFmtId="164" formatCode="m/d h:mm"/></numFmts>""" else ""
                val id = if (epoch) 164 else 22
                this["xl/styles.xml"] = """<styleSheet xmlns="${XLSXReader.spreadsheet}">$format<cellXfs><xf numFmtId="0"/><xf numFmtId="$id"/></cellXfs></styleSheet>"""
            }
            val source = parts.read { XLSXReader.readForPreview(it, 2026) }
            val strict = ChangeNormalizer.parse(source.rows, 2026, sourceRows = source.workbook?.rows, workbook = source.workbook).single()
            val table = parts.table()
            val accepted = table.records(emptyMap(), 2026).single()
            assertEquals("2026-11-17", accepted.changeDate)
            assertEquals(accepted.changeDate, strict.changeDate)
            assertEquals(accepted.updated, strict.updated)
            assertEquals("2026/11/17 12:00", accepted.updated?.display)
            assertEquals("架空理由A", accepted.reason)
            assertEquals("備考", accepted.reasonSource)
            assertEquals("架空の連絡", accepted.remainingNote)
            assertTrue("月日:2026年11月17日" in accepted.originalForDisplay)
            val edit = ChangeRowEdit(mapOf(5 to "2026-11-15T23:05:00Z", 6 to "架空の個人理由"))
            val personal = table.records(mapOf(2 to edit), 2026).single()
            assertEquals("2026/11/16 08:05", personal.updated?.display)
            assertEquals(true, personal.personalUpdate)
            assertEquals("架空の個人理由", personal.reason)
            assertEquals("理由", personal.reasonSource)
            assertEquals(true, personal.personalReason)
            assertEquals(accepted.note, personal.note)
        }
    }

    @Test
    fun groupCorrectionsAndUndoTouchOnlySelectedRowsWithMatchingIssues() {
        val rows = listOf(
            header + listOf("曜日", "備考"), listOf("１，３", "ZZ", "46343", "?"), listOf("1,2", "ZZ", "46344", "?"),
            listOf("", "ZZ", "7/12", "月"), listOf("", "ZZ", "7/10", "土"), saturday, saturday, saturday, saturday + "架空数式",
        )
        val table = workbook(rows).apply {
            for (row in 7..8) replaceCell("D$row", "土", """<c r="D$row" t="str"><f>FAKE()</f><v>土</v></c>""")
            replaceCell("E9", "架空数式", """<c r="E9"><f>FAKE()</f></c>""")
        }.table()
        val issues = table.review(emptyMap(), 2032)
        val groups = ChangeIssueGroup.groups(issues, table)
        val blanks = groups.filter { it.code == Code.weekdayOnly }
        assertEquals(listOf(listOf(6), listOf(7, 8)), blanks.map { it.rows })
        assertEquals(setOf(Code.formula, Code.date, Code.year, Code.classes), issues.getValue(9).map { it.code }.toSet())
        val dates = groups.first { it.code == Code.weekdayMismatch }
        assertEquals(listOf(2, 3), dates.rows)
        var edits = dates.apply(ChangeIssueGroup.Action.Weekday, setOf(2, 3, 6), table.headers, emptyMap())
        assertNull(edits[6])
        val grades = groups.first { it.code == Code.year }
        edits = grades.apply(ChangeIssueGroup.Action.Value("2"), setOf(4), table.headers, edits)
        assertEquals(listOf(Code.year), table.review(edits, 2032).getValue(5).map { it.code })
        edits = grades.apply(ChangeIssueGroup.Action.Value("3"), setOf(5), table.headers, edits)
        for (group in blanks) edits = group.apply(ChangeIssueGroup.Action.Exclude, group.rows.toSet(), table.headers, edits)
        edits = edits + (9 to exclude)
        val saved = ChangeIssueGroup.savedGroups(edits)
        val exclusions = saved.single { it.saved == ChangeIssueGroup.Saved.Excluded }
        assertEquals(listOf(6, 7, 8, 9), exclusions.rows)
        val undone = exclusions.apply(ChangeIssueGroup.Action.Undo, setOf(7, 42), table.headers, edits)
        assertEquals(edits + (7 to ChangeRowEdit()), undone)
        assertEquals(listOf(Code.weekdayOnly), table.review(undone, 2032).getValue(7).map { it.code })
        val records = table.records(edits, 2032)
        assertEquals(listOf("1_ZZ", "3_ZZ", "1_ZZ", "2_ZZ", "2_ZZ", "3_ZZ"), records.map { it.className })
        assertTrue("月日:46343" in records.first().rawText)
        val moved = table.copy(rows = table.rows.toMutableList().apply { java.util.Collections.swap(this, 3, 4) })
        assertEquals(edits[4], moved.restore(table.save(edits)).edits[5])
    }

    private val targetHeader = header + listOf("時限", "変更後")

    @Test
    fun leadingZerosAndDecimalGradesKeepCanonicalTargets() {
        for (grade in listOf("1", "01", "001", "００１", "1.0", "01.0", "０１．０")) {
            val parts = workbook(listOf(targetHeader, listOf(grade, "CN", "2032/7/10", "1", "架空科目A"),
                listOf("1", "CN", "2032/7/11", "2", "架空科目B")))
            assertEquals(listOf("1_CN", "1_CN"), parts.changes(2032).map { it.className })
        }
        assertEquals(listOf("1", "2", "3"), ChangeNormalizer.years("01～03"))
        assertEquals(listOf("3", "2", "1"), ChangeNormalizer.years("03～01"))
    }

    @Test
    fun anIncompleteCatalogExpandsOnlyTheGradesItKnows() {
        val rows = listOf(targetHeader, listOf("4〜2", "全", "2032/4/1", "1", "架空科目A"), listOf("3", "IT", "2032/4/1", "2", "架空科目B"))
        val editions = mapOf(2032 to SchoolClassCatalog.Edition(83, mapOf("2" to listOf("2_CN"), "4" to listOf("4_IT"))))
        val parts = workbook(rows)
        val strict = parts.read { ChangeNormalizer.resolve(XLSXReader.read(it), 2032, editions = editions) }
        val table = parts.table()
        val editor = table.resolution(emptyMap(), 2032, editions = editions)
        for (result in listOf(strict, editor)) {
            assertEquals(listOf("4_IT", "2_CN", "3_IT"), result.records.map { it.className })
            assertEquals(listOf("3"), result.unresolved.single().scope.grades)
            assertEquals(83, result.unresolved.single().catalogVersion)
            assertEquals(83, result.records.first().allTargets?.catalogVersion)
        }
        assertEquals(strict.unresolved.single().scope, editor.unresolved.single().scope)
        val corrected = table.resolution(mapOf(2 to ChangeRowEdit(mapOf(1 to "IT"))), 2032, editions = editions)
        assertTrue(corrected.unresolved.isEmpty())
        assertEquals(listOf("4_IT", "3_IT", "2_IT", "3_IT"), corrected.records.map { it.className })
        assertCode(Code.headers) { ChangeNormalizer.resolve(listOf(targetHeader + "月日") + rows.drop(1), 2032, editions = editions) }
    }

    @Test
    fun aTargetCannotBeInferredFromOtherRowsOfTheSameYear() {
        for (year in listOf(2026, 2032)) for (count in 0..2) {
            val rows = listOf(targetHeader, listOf("3", "全", "$year/7/11", "2", "架空科目A"),
                listOf("3", "CN", "$year/7/10", "1", "架空科目B"), listOf("3", "ES", "$year/7/12", "3", "架空科目C")).take(2 + count)
            val parts = workbook(rows)
            val parsed = parts.read { ChangeNormalizer.resolve(XLSXReader.read(it, year), year) }
            val table = parts.table()
            val explicit = listOf("3_CN", "3_ES")
            val automatic = if (year == 2032) emptyList() else explicit + "3_IT"
            assertEquals(automatic + explicit.take(count), parsed.records.map { it.className })
            if (year == 2032) {
                val pending = parsed.unresolved.single()
                assertEquals(2, pending.sourceRow)
                assertEquals(ChangeUnresolvedTargets.Scope(2032, listOf("3"), ChangeUnresolvedTargets.Scope.Reason.undefinedSchoolYear), pending.scope)
                assertEquals(listOf(Code.unknownAll), table.review(emptyMap(), year).getValue(2).map { it.code })
            } else assertTrue(parsed.unresolved.isEmpty())
            val corrected = table.records(mapOf(2 to ChangeRowEdit(mapOf(1 to "CN,ES"))), year)
            assertEquals(explicit + explicit.take(count), corrected.map { it.className })
            assertEquals(automatic + explicit.take(count), table.resolution(emptyMap(), year).records.map { it.className })
        }
    }

    @Test
    fun equivalentColumnsNeedReviewOnlyWhenTheyDisagree() {
        for (pair in listOf(listOf("", "3限"), listOf("3", "３限"), listOf("2限", "3限"))) for (reverse in listOf(false, true)) {
            fun order(fields: List<String>) = if (reverse) fields.reversed() else fields
            val names = header + order(listOf("時限", "校時")) + listOf("変更後", "変更後科目")
            val values = listOf("3", "IT", "2032/7/10") + order(pair) + listOf("", "架空科目")
            val parts = workbook(listOf(names, values))
            val table = parts.table()
            val issues = table.review(emptyMap(), 2032)
            val record = if (pair.first() == "2限") {
                val issue = issues.getValue(2).first()
                assertEquals(Code.conflictingColumns, issue.code)
                assertEquals(setOf(3, 4), listOfNotNull(issue.column, issue.competingColumn).toSet())
                assertCode(Code.conflictingColumns) { parts.changes(2032) }
                table.records(mapOf(2 to ChangeRowEdit(mapOf((if (reverse) 4 else 3) to ""))), 2032).single()
            } else {
                assertTrue(issues.isEmpty())
                parts.changes(2032).single()
            }
            assertEquals("3", record.period)
            assertEquals("架空科目", record.afterSubject)
        }
    }
}
