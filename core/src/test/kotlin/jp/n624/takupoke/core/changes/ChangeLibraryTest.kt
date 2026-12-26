package jp.n624.takupoke.core.changes

import java.io.File
import jp.n624.takupoke.core.changes.ChangeParseError.Code
import jp.n624.takupoke.core.materials.MaterialFileReader
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibrary
import jp.n624.takupoke.core.materials.MaterialRecord
import jp.n624.takupoke.core.materials.MaterialSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Without [digest], the real one: only then does the stored copy count as intact after a restart. */
internal fun MaterialLibrary.acquire(parts: WorkbookParts, digest: String? = null, reuse: Boolean = true): MaterialRecord {
    val staged = parts.write(newStagingURL())
    val saved = digest ?: staged.inputStream().use { MaterialFileReader.copy(it, null, isWorkbook = true, check = {}).digest }
    commit(
        staged, MaterialKind.changes, MaterialSource(), "架空資料.xlsx", staged.length().toInt(), saved,
        modifiedAt = null, reuseUnchanged = reuse,
    )
    return record
}

internal val MaterialLibrary.record: MaterialRecord get() = assertNotNull(state.record(MaterialKind.changes))

class ChangeLibraryTest {
    private val year = 2032
    private val header = listOf("学 年", "学科・クラス", "月日", "時限", "変更後")

    private fun library(body: (File, MaterialLibrary) -> Unit) = temporary { body(it, MaterialLibrary(it)) }

    private fun MaterialLibrary.save(view: ChangeWorkbookReview, edits: Map<Int, ChangeRowEdit>, manual: Boolean = true) =
        saveChangeEditor(view, year, record.selectionIdentity, record.digest, edits, manual)

    private fun values(vararg values: Pair<Int, String>) = ChangeRowEdit(values = mapOf(*values))
    private val excluded = ChangeRowEdit(excluded = true)

    @Test
    fun skippedRowsAreSavedOnlyForTheShownFile() = library { root, library ->
        library.acquire(workbook(skipRowsFixture), "first")
        assertCode(Code.unsupported) { library.previewChanges() }
        library.recordParseFailure(ChangeParseError(Code.weekdayMismatch, row = 3), year)
        val preview = library.previewChanges()
        val before = library.state
        val other = preview.reviewRows.map { it.copy(fields = emptyList()) }
        assertCode(Code.staleConfirmation) { library.applyRowSkips(preview.copy(reviewRows = other), setOf(3, 4), year) }
        assertCode(Code.staleConfirmation) { library.applyRowSkips(preview, setOf(3, 4), year + 1) }
        assertCode(Code.weekdayMismatch) { library.applyRowSkips(preview, setOf(4), year) }
        assertCode(Code.cancelled) {
            library.applyRowSkips(preview, setOf(3, 4), year, check = { throw ChangeParseError(Code.cancelled) })
        }
        assertEquals(before, library.state)

        library.applyRowSkips(preview, setOf(4), year, correctWeekdays = true)
        assertEquals(3, library.state.changeAnalysis?.records?.size)
        library.applyRowSkips(library.previewChanges(year), setOf(3, 4), year)
        val analysis = assertNotNull(MaterialLibrary(root).state.changeAnalysis)
        assertEquals(2, analysis.records.size)
        assertEquals(listOf(3, 4), analysis.rowSkipConsent?.rows)
        assertTrue(analysis.matches(library.record, year))
        assertFalse(analysis.matches(library.record, year + 1))

        library.acquire(workbook(skipRowsFixture), "second")
        assertNull(library.record.source.rowSkipConsent)
        assertCode(Code.staleConfirmation) { library.applyRowSkips(preview, setOf(3, 4), year) }
        assertEquals(analysis.records, library.state.changeAnalysis?.records)
    }

    @Test
    fun correctionsFollowTheirRowAndYieldToTheSchool() = library { root, library ->
        val blank = listOf("", "IT", "2032/7/10", "3", "架空科目A")
        val other = listOf("2", "CN", "2032/7/11", "2", "架空科目B")
        library.acquire(workbook(listOf(header, blank)), "a", reuse = false)
        val first = library.changeEditor(year)
        library.save(first, mapOf(2 to values(0 to "3")))
        assertCode(Code.staleConfirmation) { library.save(first, mapOf(2 to values(0 to "4"))) }

        library.acquire(workbook(listOf(header, other, blank)), "b")
        val moved = library.changeEditor(year)
        assertEquals(mapOf(3 to values(0 to "3")), moved.edits)
        library.save(moved, moved.edits, manual = false)
        assertEquals(listOf("2_CN", "3_IT"), MaterialLibrary(root).state.changeAnalysis?.records?.map { it.className })

        library.acquire(workbook(listOf(header, other, listOf("2") + blank.drop(1))), "c")
        val official = library.changeEditor(year)
        assertTrue(official.edits.isEmpty())
        assertEquals(1, official.previous.size)
        library.save(official, emptyMap(), manual = false)
        library.acquire(workbook(listOf(header, blank)), "d")
        assertTrue(library.changeEditor(year).edits.isEmpty())
    }

    @Test
    fun onlyAnExplicitExclusionOfEveryRowMeansNoChanges() = library { root, library ->
        library.acquire(workbook(exampleRows), "one")
        library.reanalyzeChanges(year)
        val before = library.state
        val view = library.changeEditor(year)
        assertEquals(0, ChangeWorkbookVerification.evaluate(view, mapOf(2 to excluded), year).recordCount)
        assertCode(Code.staleConfirmation) { library.save(view, mapOf(2 to excluded), manual = false) }
        assertEquals(before, library.state)
        library.save(view, mapOf(2 to excluded))
        val accepted = assertNotNull(MaterialLibrary(root).state.changeAnalysis)
        assertTrue(accepted.records.isEmpty())
        assertEquals(1, accepted.excludedSourceRowCount)
        assertTrue(accepted.hasValidRecordCount)
        assertFalse(accepted.copy(excludedSourceRowCount = null).hasValidRecordCount)
    }

    @Test
    fun sameBytesOfAnotherSelectionDoNotInheritCorrections() = library { _, library ->
        val parts = workbook(listOf(header, listOf("", "ZZ", "2032/4/1", "2", "架空科目A")))
        val first = library.acquire(parts, "identical", reuse = false)
        library.save(library.changeEditor(year), mapOf(2 to values(0 to "2")))
        val analysis = assertNotNull(library.state.changeAnalysis)
        val second = library.acquire(parts, "identical", reuse = false)
        assertNotEquals(first.selectionIdentity, second.selectionIdentity)
        assertCode(Code.year) { library.reanalyzeChanges(year) }
        assertEquals("2_ZZ", library.state.changeAnalysis?.records?.first()?.className)
        assertFalse(analysis.matches(second, year))
    }

    @Test
    fun excludedAndUndoneRowsDoNotReturnForAPendingTarget() = library { _, library ->
        val all = listOf("3", "全", "2032/6/4", "1", "架空科目A")
        fun lesson(subject: String) = listOf("3", "IT", "2032/6/4", "1", subject)
        library.acquire(workbook(listOf(header, all, lesson("架空科目B"), lesson("架空科目C"))), "before")
        library.save(library.changeEditor(year), mapOf(2 to values(1 to "IT")))
        assertEquals(3, library.state.changeAnalysis?.records?.size)
        library.save(library.changeEditor(year), mapOf(3 to excluded))
        val undone = assertNotNull(library.state.changeAnalysis)
        assertEquals(listOf(2), undone.pendingTargets.map { it.sourceRow })
        assertEquals(listOf("架空科目C"), undone.scheduleRecords.map { it.afterSubject })

        library.acquire(workbook(listOf(header, all, lesson("架空科目B"))), "after")
        library.save(library.changeEditor(year), mapOf(3 to excluded))
        assertEquals(listOf("架空科目C"), library.state.changeAnalysis?.scheduleRecords?.map { it.afterSubject })
    }

    @Test
    fun clearedOptionalHeadingAndCorrectionsSurviveReanalysis() = library { root, library ->
        val row = listOf("3", "ZZ", "2032/6/4", "1", "架空科目A", "架空備考")
        library.acquire(workbook(listOf(header + "備考", row)), "one")
        val view = library.changeEditor(year)
        val headings = view.table.headers.toMutableList().also { it[5] = "" }
        val edited = view.copy(table = view.table.copy(headers = headings), layout = view.layout.copy(headers = headings))
        val edits = mapOf(2 to values(4 to "架空科目B"))
        library.save(edited, edits)

        val reopened = MaterialLibrary(root)
        val restored = reopened.changeEditor(year)
        assertEquals(headings, restored.table.headers)
        assertEquals(edits, restored.edits)
        reopened.save(restored, restored.edits, manual = false)
        assertEquals("架空科目B", reopened.state.changeAnalysis?.records?.single()?.afterSubject)
    }

    @Test
    fun confirmedRepeatedHeaderIsUsedOnlyForTheReviewedWorkbook() = library { root, library ->
        val row = listOf("3", "ZZ", "2032/6/4", "1", "架空科目A")
        val rows = listOf(header, row, header, row)
        library.acquire(workbook(rows), "one")
        val second = library.changeEditor(year, headerRow = 3)
        val edits = mapOf(4 to values(4 to "架空科目B"))
        library.save(second.copy(requiresLayoutConfirmation = false), edits)

        val reopened = MaterialLibrary(root)
        val restored = reopened.changeEditor(year)
        assertEquals(3, restored.table.headerRow)
        assertFalse(restored.requiresLayoutConfirmation)
        assertEquals(edits, restored.edits)
        reopened.save(restored, restored.edits, manual = false)
        assertEquals(1, reopened.changeEditor(year, headerRow = 1).table.headerRow)
        reopened.acquire(workbook(rows.replacing(1, 4, "架空科目C")), "two")
        val ambiguous = reopened.changeEditor(year)
        assertTrue(ambiguous.requiresLayoutConfirmation)
        reopened.reconcileChangeEdits(ambiguous, year)
        assertTrue(reopened.changeEditor(year).requiresLayoutConfirmation)
    }

    @Test
    fun resettingAPeriodRemovesOnlyThatRowsCorrection() = library { _, library ->
        val pending = listOf("3", "全", "2032/6/4", "1", "架空科目A")
        val lesson = listOf("3", "ZZ", "2032/6/4", "2", "架空科目B")
        val other = listOf("3", "ZZ", "2032/6/4", "1", "架空科目C")
        library.acquire(workbook(listOf(header, pending, lesson, other)), "one")
        library.save(library.changeEditor(year), mapOf(3 to values(3 to "1")))
        val prior = assertNotNull(library.state.changeAnalysis)
        library.save(library.changeEditor(year), emptyMap())
        val result = assertNotNull(library.state.changeAnalysis)
        assertEquals(listOf("2", "1"), result.scheduleRecords.map { it.period })
        assertTrue(result.retainedRecords.isEmpty())

        val stale = RetainedChangeEdition(
            prior.sourceDigest, prior.sourceName, 17, year, prior.parsedAt, personalSourceIdentity = prior.personalSourceIdentity,
            records = prior.records.filter { it.sourceRow == 3 },
        )
        val legacy = result.copy(version = 17, retainedEditions = listOf(stale), undonePersonalNoticeFingerprints = null)
        library.persist(library.state.copy(changeAnalysis = legacy))
        assertTrue(library.needsStoredChangeAnalysis(year))
        library.save(library.changeEditor(year), emptyMap(), manual = false)
        assertEquals(result.scheduleRecords, library.state.changeAnalysis?.scheduleRecords)
    }

    @Test
    fun resettingAPeriodAlsoWithdrawsItWhenTheHeadingMoves() = library { root, library ->
        val pending = listOf("3", "全", "2032/6/4", "1", "架空科目A", "1")
        val lesson = listOf("3", "ZZ", "2032/6/4", "2", "架空科目B", "2")
        library.acquire(workbook(listOf(header + "予備", pending, lesson)), "one")
        library.save(library.changeEditor(year), mapOf(3 to values(3 to "1")))
        val reopened = MaterialLibrary(root)
        val view = reopened.changeEditor(year)
        val headings = view.table.headers.toMutableList().also {
            it[3] = ""
            it[5] = "時限"
        }
        val moved = view.copy(table = view.table.copy(headers = headings), layout = view.layout.copy(headers = headings))
        reopened.save(moved, emptyMap())
        val result = assertNotNull(reopened.state.changeAnalysis)
        assertEquals("1", result.pendingTargets.single().period)
        assertEquals(listOf("2"), result.scheduleRecords.map { it.period })
        assertTrue(result.retainedRecords.isEmpty())
    }

    @Test
    fun legacyResetFollowsOnlyUniqueRowsFromTheSameSelectionAndYear() = library { root, library ->
        val pending = listOf("3", "全", "2032/6/4", "1", "架空科目A")
        fun lesson(subject: String) = listOf("3", "ZZ", "2032/6/4", "2", subject)
        val lessons = listOf("架空科目B", "架空科目C", "架空科目D", "架空科目E", "架空科目F").map(::lesson)
        library.acquire(workbook(listOf(header, pending) + lessons), "first")
        library.save(library.changeEditor(year), (3..7).associateWith { values(3 to "1") })
        val prior = assertNotNull(library.state.changeAnalysis)
        val edition = RetainedChangeEdition(
            prior.sourceDigest, prior.sourceName, 17, year, prior.parsedAt, personalSourceIdentity = prior.personalSourceIdentity,
            records = prior.records.take(3) + prior.records[2].copy(sourceRow = 8, notificationOccurrence = 2),
        )
        val others = listOf(
            edition.copy(defaultYear = year - 1, records = listOf(prior.records[3])),
            edition.copy(personalSourceIdentity = "another", records = listOf(prior.records[4])),
        )
        library.save(library.changeEditor(year), emptyMap())
        val next = listOf(header) + lessons + listOf(lessons[1], pending.dropLast(1) + "架空科目G")
        library.acquire(workbook(next), "second")
        library.save(library.changeEditor(year), emptyMap(), manual = false)
        val legacy = assertNotNull(library.state.changeAnalysis).copy(
            version = 17, retainedEditions = listOf(edition) + others, undonePersonalNoticeFingerprints = null,
        )
        library.persist(library.state.copy(changeAnalysis = legacy))

        val reopened = MaterialLibrary(root)
        assertTrue(reopened.needsStoredChangeAnalysis(year))
        repeat(2) {
            reopened.save(reopened.changeEditor(year), emptyMap(), manual = false)
            val result = assertNotNull(reopened.state.changeAnalysis)
            assertEquals(listOf("2"), result.scheduleRecords.filter { it.afterSubject == "架空科目B" }.map { it.period })
            val retained = result.retainedRecords.flatMap { it.records }.map { it.afterSubject }.toSet()
            assertEquals(setOf("架空科目C", "架空科目D", "架空科目E", "架空科目F"), retained)
        }
    }

    @Test
    fun replacingDateAndPeriodCorrectionsFollowsUniqueRowsAcrossEditions() = library { _, library ->
        val headings = header.map { if (it == "時限") "校 時" else it }
        val pending = listOf("3", "全", "2032/6/4", "1", "架空科目A")
        val dated = listOf("3", "ZZ", "2032/6/5", "1", "架空科目B")
        val timed = listOf("3", "ZZ", "2032/6/4", "2", "架空科目C")
        val other = listOf("3", "ZZ", "2032/6/4", "1", "架空科目D")
        library.acquire(workbook(listOf(headings, pending, dated, timed, other)), "one")
        library.save(library.changeEditor(year), mapOf(3 to values(2 to "2032/6/4"), 4 to values(3 to "1")))
        library.acquire(workbook(listOf(headings, timed, pending, dated)), "two")
        library.save(library.changeEditor(year), mapOf(2 to values(3 to "3"), 4 to values(2 to "2032/6/6")))
        val result = assertNotNull(library.state.changeAnalysis)
        assertEquals(listOf("架空科目D"), result.retainedRecords.flatMap { it.records }.map { it.afterSubject })
    }

    @Test
    fun anInvalidYearKeepsTheAcceptedResult() = library { _, library ->
        library.acquire(workbook(exampleRows), "one")
        library.reanalyzeChanges(year)
        val accepted = library.state
        for (invalid in listOf(203, 1899, 9999)) assertCode(Code.defaultYear) { library.reanalyzeChanges(invalid) }
        assertEquals(accepted, library.state)
        assertFalse(library.needsStoredChangeAnalysis(year))
        library.persist(accepted.copy(changeAnalysis = accepted.changeAnalysis?.copy(version = ChangeAnalysis.parserVersion - 1)))
        assertTrue(library.needsStoredChangeAnalysis(year))
    }
}
