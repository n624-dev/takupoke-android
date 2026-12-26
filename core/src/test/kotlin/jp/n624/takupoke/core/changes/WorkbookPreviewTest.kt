package jp.n624.takupoke.core.changes

import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.timetable.TimetableDaySchedule
import jp.n624.takupoke.core.timetable.TimetableSchedule
import jp.n624.takupoke.core.changes.ChangeParseError.Code
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.materials.MaterialLibrary
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialSource
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkbookPreviewTest {
    private fun weekday(cached: String? = "土", date: String = "2032/7/10"): WorkbookParts {
        val rows = listOf(listOf("架空の確認表"), emptyList(), emptyList()) + skipRowsFixture.take(2).replacing(1, 2, date)
        return workbook(rows).apply {
            edit(SHEET, """<row r="3"></row>""", """<row r="3"><c r="G3"><f>TODAY()</f><v>48000</v></c></row>""")
            val formula = "<f>TEXT(架空表[[#This Row],[月日]], &quot;aaa&quot;)</f>"
            val value = cached?.let { "<v>$it</v>" }.orEmpty()
            replaceCell("D5", "土", """<c r="D5" t="str">$formula$value</c>""")
            merge("A1:G1")
        }
    }

    @Test
    fun weekdayCorrectionRequiresARecognizedLiteralAndPreservesIt() {
        for (printed in listOf("日", "（日）", "架空曜日")) {
            workbook(skipRowsFixture.take(2).replacing(1, 3, printed)).read { file ->
                assertCode(Code.weekdayMismatch) { XLSXReader.read(file) }
                val warning = XLSXReader.readForPreview(file).warnings.single()
                assertEquals(printed != "架空曜日", warning.canCorrectWeekday)
                if (printed == "架空曜日") {
                    assertCode(Code.weekdayMismatch) { XLSXReader.read(file, dateDerivedWeekdays = true) }
                } else {
                    val record = ChangeNormalizer.parse(XLSXReader.read(file, dateDerivedWeekdays = true), null).single()
                    assertEquals("2032-07-10", record.changeDate)
                    assertTrue(ChangeNormalizer.text(printed) in record.rawText)
                }
            }
        }
        assertCode(Code.formulaCache) { weekday(null).read { XLSXReader.read(it, dateDerivedWeekdays = true) } }
    }

    @Test
    fun cachedWeekdaysDecodeOnceAndMetadataStaysOutsideTheTable() {
        for (cached in listOf("土_x000D_", "_x571F__x000D_")) {
            val rows = weekday(cached).read { XLSXReader.read(it) }
            assertEquals("土\r", rows[4][3])
            assertEquals("2032-07-10", ChangeNormalizer.parse(rows, null).single().changeDate)
        }
        assertEquals("土_x000D_", weekday("土_x005F_x000D_").read { XLSXReader.readForPreview(it) }.warnings.single().printedWeekday)
        assertCode(Code.invalidXML) { weekday("_xD800_").changes() }
        for (cached in listOf("土", "土曜", "土曜日", "（土）")) {
            val rows = weekday(cached).read { XLSXReader.read(it) }
            assertEquals("", rows[2][6])
            val record = ChangeNormalizer.parse(rows, null).single()
            assertEquals("架空科目A(架空教員A)", record.beforeSubject)
            assertTrue("曜日:" + ChangeNormalizer.text(cached) in record.rawText)
        }
        val yearless = weekday(date = "7/10")
        assertCode(Code.date) { yearless.changes() }
        assertEquals("2032-07-10", yearless.changes(2032).single().changeDate)
        for (cache in listOf(null, "日", "架空文字")) {
            assertCode(if (cache == null) Code.formulaCache else Code.weekdayMismatch) { weekday(cache).changes() }
        }
    }

    @Test
    fun structuralFailuresNeverBecomeWarnings() {
        for ((parts, code) in listOf(
            weekday(null, "2032/2/30") to Code.date,
            weekday("金").apply { edit(SHEET, """<c r="G5" t="inlineStr"><is>""", """<c r="G5" t="inlineStr"><f>1+1</f><is>""") } to Code.formula,
            weekday("金").apply { edit(SHEET, "A1:G1", "A5:B5") } to Code.mergedCells,
            weekday("金").apply { edit("xl/workbook.xml", "<sheets>", """<workbookPr date1904="2"/><sheets>""") } to Code.dateSystem,
        )) {
            assertCode(code) { parts.read { XLSXReader.readForPreview(it) } }
            assertCode(code) { parts.read { XLSXReader.read(it) } }
            assertFalse(ChangeParseError(code).permitsPreview)
        }
    }

    @Test
    fun sharedTextExpansionIsBounded() {
        val parts = workbook(exampleRows, shared = true)
        val ns = XLSXReader.spreadsheet
        parts["xl/sharedStrings.xml"] = """<sst xmlns="$ns"><si><t>${"A".repeat(4096)}</t></si></sst>"""
        val rows = (1..4097).joinToString("") { """<row r="$it"><c r="A$it" t="s"><v>0</v></c></row>""" }
        parts[SHEET] = """<worksheet xmlns="$ns"><sheetData>$rows</sheetData></worksheet>"""
        assertCode(Code.limit) { parts.read { XLSXReader.read(it) } }
    }

    @Test
    fun previewPreservesBothThePreviousSuccessAndTheCurrentFailure() {
        for (cached in listOf(null, "日", "架空文字")) temporary { root ->
            val library = MaterialLibrary(root)
            library.acquire(weekday(), "good")
            val good = ChangeAnalysis(sourceDigest = "good", sourceName = "架空資料.xlsx", parsedAt = Instant.EPOCH, records = weekday().changes())
            library.saveChangeAnalysis(good)
            val input = weekday(cached, "7/10")
            library.acquire(input, "warning")
            assertCode(Code.unsupported) { library.previewChanges() }
            val failure = assertFailsWith<ChangeParseError> { input.read { XLSXReader.read(it, 2032) } }
            assertTrue(failure.permitsPreview)
            library.recordParseFailure(failure, 2032)
            val file = root.resolve("changes.json")
            val before = file.readBytes()
            val preview = library.previewChanges()
            assertEquals(2032, preview.defaultYear)
            assertEquals("2032-07-10", preview.records.single().changeDate)
            assertEquals("架空科目A(架空教員A)", preview.records.single().beforeSubject)
            val code = if (cached == null) Code.formulaCache else Code.weekdayMismatch
            assertEquals(listOf(ChangeParseError(code, 5, cached, if (cached == null) null else "土")), preview.warnings)
            assertContentEquals(before, file.readBytes())
            val reopened = MaterialLibrary(root).state
            assertEquals(good.records, reopened.changeAnalysis?.records)
            assertEquals("good", reopened.changeAnalysis?.sourceDigest)
            assertEquals(failure, reopened.changeParseAttempt?.failure)
            assertCode(Code.cancelled) { library.previewChanges { throw ChangeParseError(Code.cancelled) } }
            assertContentEquals(before, file.readBytes())
            library.acquire(weekday(cached), "other")
            assertCode(Code.unsupported) { library.previewChanges() }
        }
    }

    @Test
    fun weekdayConsentIsAtomicAndCannotReturnAfterReplacement() = temporary { root ->
        val library = MaterialLibrary(root)
        val parts = weekday("日")
        library.acquire(parts, "first", reuse = false)
        val consent = ChangeWeekdayConsent("first", 2032, ChangeAnalysis.parserVersion)
        val answer = ChangeAnalysis(
            sourceDigest = "first", sourceName = "架空資料.xlsx", defaultYear = 2032, parsedAt = Instant.EPOCH,
            records = weekday().changes(), weekdayConsent = consent,
        )
        assertCode(Code.storage) { library.saveChangeAnalysis(answer) }
        assertNull(library.record.source.weekdayConsent)
        library.saveChangeAnalysis(answer, authorizeWeekdayCorrection = true)
        val selection = library.record.selectionIdentity
        library.acquire(parts, "first")
        assertEquals(selection, library.record.selectionIdentity)
        assertEquals(consent, library.record.source.weekdayConsent)
        assertEquals(consent, MaterialLibrary(root).record.source.weekdayConsent)
        for (digest in listOf("second", "first")) {
            library.acquire(parts, digest)
            assertNull(library.record.source.weekdayConsent)
        }
        assertEquals("first", library.state.changeAnalysis?.sourceDigest)
        library.acquire(parts, "first", reuse = false)
        assertNotEquals(selection, library.record.selectionIdentity)
    }

    @Test
    fun groupedPlaceholdersStillRequireFullExplicitConsent() {
        val ids = (200..300).toSet()
        val rows = skipRowsFixture.take(2) + List(197) { emptyList<String>() } + List(101) { listOf("", "", "", "土") }
        val parts = workbook(rows)
        val preview = parts.read { XLSXReader.readForPreview(it, 2032) }
        val block = ChangeReviewGroup.group(preview.reviewRows).single()
        assertEquals(ids, block.rowIDs)
        assertCode(Code.weekdayOnly) { parts.changes(2032) }
        assertCode(Code.weekdayOnly) { parts.changes(2032, ids - 300) }
        val record = parts.changes(2032, ids).single()
        assertEquals("2032-07-10" to "1_ZZ", record.changeDate to record.className)
        assertEquals("1", record.period)
        assertEquals("架空科目A(架空教員A)", record.beforeSubject)
    }

    @Test
    fun onlyConsecutiveIdenticalPlaceholdersGroup() {
        val previous = L10n.language
        try {
            L10n.language = AppLanguage.JAPANESE
            fun row(id: Int, day: String = "土", populated: Boolean = false): ChangeReviewRow {
                val code = if (populated) Code.weekdayMismatch else Code.weekdayOnly
                val fields = listOf(ChangeReviewField("曜日", day)) + if (populated) listOf(ChangeReviewField("備考", "架空備考")) else emptyList()
                return ChangeReviewRow(id, ChangeParseError(code, id, day), fields)
            }
            val rows = listOf(row(198, populated = true)) + (200..300).map { row(it) } +
                listOf(row(301, "日"), row(302, populated = true), row(303), row(305))
            val groups = ChangeReviewGroup.group(rows)
            assertEquals(listOf(1, 101, 1, 1, 1, 1), groups.map { it.rows.size })
            assertEquals((200..300).toSet(), groups[1].rowIDs)
            assertEquals("200〜300行目", groups[1].rangeLabel)
            assertEquals("change-skip-group-200-300", groups[1].accessibilityID)
            assertEquals("change-skip-row-198", groups.first().accessibilityID)
            assertEquals(rows, groups.flatMap { it.rows })
            assertEquals("200〜201行目、203行目、300行目", ChangeReviewGroup.rangeLabel(listOf(300, 200, 201, 203, 203)))
            assertEquals("", ChangeReviewGroup.rangeLabel(emptyList()))
            val malformed = row(304).copy(fields = row(304, populated = true).fields)
            assertEquals(3, ChangeReviewGroup.group(listOf(row(303), malformed, row(305))).size)
        } finally {
            L10n.language = previous
        }
    }

    @Test
    fun excludingOnePhysicalRowRemovesEveryExpandedClass() {
        val rows = skipRowsFixture.replacing(2, 0, "1～2").replacing(2, 1, "ZZ,YY")
        for (shared in listOf(false, true)) workbook(rows, shared).read { file ->
            val preview = XLSXReader.readForPreview(file, 2032)
            assertEquals(listOf(3, 4), preview.reviewRows.map { it.id })
            assertEquals(listOf(Code.weekdayMismatch, Code.weekdayOnly), preview.warnings.map { it.code })
            assertEquals("1～2", preview.reviewRows.first().fields.first().value)
            fun read(vararg ids: Int) = XLSXReader.read(file, 2032, skippingRows = ids.toSet())
            assertCode(Code.weekdayMismatch) { read() }
            assertCode(Code.weekdayMismatch) { read(4) }
            assertCode(Code.weekdayOnly) { read(3) }
            for (extra in listOf(1, 2, 99)) assertCode(Code.unsupported) { read(3, 4, extra) }
            val filtered = read(3, 4)
            assertEquals(5, filtered.size)
            assertTrue(filtered[2].isEmpty() && filtered[3].isEmpty())
            val changes = ChangeNormalizer.parse(filtered, 2032)
            assertEquals(listOf("2032-07-10", "2032-07-12"), changes.map { it.changeDate })
            assertEquals(listOf("1", "3"), changes.map { it.period })
            assertEquals(listOf("", "架空科目C(架空教員C)"), changes.map { it.afterSubject })
        }
    }

    @Test
    fun excludedClassesCannotResolveAnUnknownAllTarget() {
        val rows = skipRowsFixture.replacing(1, 1, "YY").replacing(4, 1, "全")
        fun resolve(input: List<List<String>>) = workbook(input).read {
            ChangeNormalizer.resolve(XLSXReader.read(it, 2032, skippingRows = setOf(3, 4)), 2032)
        }
        val first = resolve(rows)
        assertEquals(listOf("1_YY"), first.records.map { it.className })
        assertEquals(listOf(5), first.unresolved.map { it.sourceRow })
        val other = resolve(rows.toMutableList().apply { set(1, emptyList()) })
        assertTrue(other.records.isEmpty())
        assertEquals(first.unresolved, other.unresolved)
    }

    @Test
    fun weekdayFormulaAloneIsNeverAutomaticallySkipped() {
        for (value in listOf(null, "火", "")) workbook(skipRowsFixture).apply {
            val cached = value?.let { "<v>$it</v>" }.orEmpty()
            replaceCell("D4", "火", """<c r="D4" t="str"><f>TEXT(A4,&quot;aaa&quot;)</f>$cached</c>""")
        }.read { file ->
            val preview = XLSXReader.readForPreview(file, 2032)
            assertEquals(Code.weekdayOnly, preview.warnings.last().code)
            assertCode(Code.weekdayOnly) { XLSXReader.read(file, 2032, dateDerivedWeekdays = true) }
            val filtered = XLSXReader.read(file, 2032, skippingRows = setOf(3, 4))
            assertEquals(listOf("1", "3"), ChangeNormalizer.parse(filtered, 2032).map { it.period })
        }
    }

    @Test
    fun confirmedExclusionsCanBeRemovedOnlyAfterTheRemainingRowsAreVerified() = temporary { root ->
        val library = MaterialLibrary(root)
        library.acquire(workbook(skipRowsFixture.filterIndexed { index, _ -> index != 3 }))
        library.recordParseFailure(ChangeParseError(Code.weekdayMismatch, row = 3), 2032)
        val preview = library.previewChanges()
        library.applyRowSkips(preview, setOf(3), 2032)
        val reopened = MaterialLibrary(root)
        val confirmed = reopened.previewChanges(2032)
        assertEquals(setOf(3), confirmed.excludedRows)
        assertEquals(listOf("1", "3"), reopened.state.changeAnalysis?.records?.map { it.period })
        val before = reopened.state
        assertCode(Code.staleConfirmation) { reopened.applyRowSkips(confirmed, emptySet(), 2032) }
        assertCode(Code.cancelled) { reopened.reanalyzeChanges(2032) { throw ChangeParseError(Code.cancelled) } }
        assertEquals(before, reopened.state)
        reopened.applyRowSkips(confirmed, emptySet(), 2032, correctWeekdays = true)
        val restored = MaterialLibrary(root)
        assertNull(restored.record.source.rowSkipConsent)
        assertEquals(ChangeWeekdayConsent(restored.record.digest, 2032, ChangeAnalysis.parserVersion), restored.record.source.weekdayConsent)
        assertEquals(listOf("1", "2", "3"), restored.state.changeAnalysis?.records?.map { it.period })
    }

    @Test
    fun failedRevalidationLeavesDecisionsAndLastAnalysisIntact() = temporary { root ->
        val library = MaterialLibrary(root)
        library.acquire(workbook(skipRowsFixture))
        library.recordParseFailure(ChangeParseError(Code.weekdayMismatch, row = 3), 2032)
        library.applyRowSkips(library.previewChanges(), setOf(3, 4), 2032)
        val file = root.resolve("changes.json")
        val bytes = file.readBytes()
        val refusing = MaterialLibrary(root) { _, _ -> throw java.io.IOException() }
        val previous = refusing.state
        assertCode(Code.storage) { refusing.reanalyzeChanges(2032) }
        assertEquals(previous, refusing.state)
        assertContentEquals(bytes, file.readBytes())
        val restored = MaterialLibrary(root)
        assertEquals(listOf(3, 4), restored.record.source.rowSkipConsent?.rows)
        assertEquals(previous.changeAnalysis, restored.state.changeAnalysis)
        val interrupted = restored.state
        assertCode(Code.cancelled) { restored.changeEditor(2032) { throw ChangeParseError(Code.cancelled) } }
        assertEquals(interrupted, restored.state)
        assertContentEquals(bytes, file.readBytes())
    }

    @Test
    fun exclusionsAreRevalidatedAfterUpgradeAndCannotReturnAfterReplacement() = temporary { root ->
        val library = MaterialLibrary(root)
        library.acquire(workbook(skipRowsFixture), "first")
        library.recordParseFailure(ChangeParseError(Code.weekdayMismatch, row = 3), 2032)
        val preview = library.previewChanges()
        library.applyRowSkips(preview, setOf(3, 4), 2032)
        val record = library.record
        val analysis = requireNotNull(library.state.changeAnalysis)
        val consent = requireNotNull(record.source.rowSkipConsent)
        assertEquals(listOf(3, 4), consent.rows)
        assertEquals(listOf("1", "3"), analysis.records.map { it.period })
        val old = consent.copy(parserVersion = consent.parserVersion - 1)
        library.persist(library.state.replacing(record.copy(source = record.source.copy(rowSkipConsent = old))).copy(
            changeAnalysis = analysis.copy(version = analysis.version - 1, rowSkipConsent = old),
        ))
        val reopened = MaterialLibrary(root)
        assertEquals(old, reopened.record.source.rowSkipConsent)
        reopened.reanalyzeChanges(2032)
        assertEquals(consent, reopened.record.source.rowSkipConsent)
        assertEquals(analysis.records, reopened.state.changeAnalysis?.records)
        reopened.acquire(workbook(skipRowsFixture), "first")
        assertEquals(consent, reopened.record.source.rowSkipConsent)
        reopened.acquire(workbook(skipRowsFixture), "second")
        assertNull(reopened.record.source.rowSkipConsent)
        reopened.acquire(workbook(skipRowsFixture), "first", reuse = false)
        assertNull(MaterialLibrary(root).record.source.rowSkipConsent)
    }

    @Test
    fun skippingTheOnlyPlaceholderIsNotAConfirmedEmptyWorkbook() {
        workbook(listOf(skipRowsFixture.first(), listOf("", "", "", "火"))).read { file ->
            assertCode(Code.weekdayOnly) { XLSXReader.read(file, 2032) }
            assertCode(Code.empty) {
                ChangeNormalizer.parse(XLSXReader.read(file, 2032, skippingRows = setOf(2)), 2032)
            }
        }
    }

    @Test
    fun verificationFreezesEditsAndChecksCancellationDuringReview() {
        val header = listOf("学 年", "学科・クラス", "月日", "曜日", "時限", "変更内容", "科目")
        val rows = listOf(header) + List(1200) { listOf("3", "IT", "2032/4/5", "月", "1", "休講", "架空科目$it") }
        workbook(rows).read { file ->
            val review = XLSXReader.editableWorkbook(file, null)
            val original = ChangeWorkbookVerification.evaluate(review, emptyMap(), 2032)
            val edits = mapOf(2 to ChangeRowEdit(values = mapOf(2 to "架空の不正日付")))
            val invalid = ChangeWorkbookVerification.evaluate(review, edits, 2032)
            assertTrue(original.viable)
            assertEquals(1200, original.recordCount)
            assertTrue(original.issues.isEmpty())
            assertFalse(invalid.viable)
            assertEquals(setOf(2), invalid.issues.keys)
            var checks = 0
            val stop = IllegalStateException()
            val error = assertFailsWith<IllegalStateException> {
                ChangeWorkbookVerification.evaluate(review, emptyMap(), 2032) { if (++checks == 60) throw stop }
            }
            assertTrue(error === stop)
            assertEquals(60, checks)
        }
    }

    @Test
    fun pendingOnlyWorkbookOffersOnlyExistingClasses() {
        val header = listOf("学 年", "学科・クラス", "月日", "時限", "変更後")
        val resolution = ChangeNormalizer.resolve(listOf(header, listOf("3〜6", "全", "2032/6/4", "1", "架空科目A")), 2032)
        val analysis = ChangeAnalysis("new", "架空.xlsx", 2032, Instant.EPOCH, resolution)
        val expected = (3..5).flatMap { listOf("${it}_CN", "${it}_ES", "${it}_IT") }
        assertTrue(analysis.records.isEmpty())
        assertEquals(expected, ChangeUnresolvedTargets.selectableClasses(analysis.pendingTargets))
        assertEquals(expected, TimetableSchedule.classes(MaterialLibraryState(changeAnalysis = analysis)))
        assertEquals(listOf(2), analysis.pendingTargets(listOf("3_IT")).map { it.sourceRow })
        assertTrue(analysis.pendingTargets(listOf("2_IT")).isEmpty())
    }

    @Test
    fun changeKindDoesNotComeFromRemarksEvenAfterReload() = temporary { root ->
        val header = listOf("学 年", "学科・クラス", "月日", "時限", "変更内容", "科目", "備考")
        val day = LocalDate.of(2032, 4, 5)
        for (shared in listOf(false, true)) for (kind in listOf("休講", "補講", "変更", "")) {
            for (note in listOf("", "架空備考A", "休講")) {
                val library = MaterialLibrary(root)
                library.acquire(workbook(listOf(header, listOf("1", "ZZ", "2032/4/5", "1", kind, "架空科目A", note)), shared))
                library.reanalyzeChanges(2032)
                val analysis = requireNotNull(MaterialLibrary(root).state.changeAnalysis)
                assertEquals(library.state.changeAnalysis, analysis)
                val row = analysis.records.single()
                assertEquals(kind, row.changeKind)
                assertEquals(note.ifEmpty { kind }, row.note)
                assertEquals(kind == "休講", row.isCancellation)
                assertEquals(kind == "補講", row.isMakeup)
                assertEquals(kind.ifEmpty { "変更" }, row.cardKindLabel)
                val schedule = TimetableDaySchedule(null, analysis, null, emptyList(), true)
                val block = schedule.blocks(day, "1_ZZ", false).single()
                assertEquals(1 to 1, block.startPeriod to block.endPeriod)
                assertEquals(kind != "休講", schedule.isInProgress(block, day, "1_ZZ", Instant.parse("2032-04-05T00:00:00Z")))
            }
        }
    }

    @Test
    fun legacySelectionSurvivesRenameButNotAnExplicitNewSelection() = temporary { root ->
        val library = MaterialLibrary(root)
        fun acquire(name: String, reuse: Boolean) {
            val file = workbook(skipRowsFixture).write(library.newStagingURL())
            library.commit(file, MaterialKind.changes, MaterialSource(), name, file.length().toInt(), "same", null, reuse)
        }
        acquire("架空.xlsx", false)
        val record = library.record
        library.persist(library.state.replacing(record.copy(source = record.source.copy(selectionID = null))))
        library.recordParseFailure(ChangeParseError(Code.weekdayMismatch, row = 3), 2032)
        val old = library.previewChanges()
        acquire("架空改.xlsx", true)
        assertEquals(old.sourceIdentity, library.record.selectionIdentity)
        assertNotEquals(old.sourceIdentity, library.record.storedName)
        library.applyRowSkips(old, setOf(3, 4), 2032)
        assertEquals(listOf("1", "3"), library.state.changeAnalysis?.records?.map { it.period })
        acquire("別の架空.xlsx", false)
        assertCode(Code.staleConfirmation) { library.applyRowSkips(old, setOf(3, 4), 2032) }
    }
}
