package jp.n624.takupoke.core.changes

import java.io.File
import java.io.IOException
import java.time.Instant
import jp.n624.takupoke.core.changes.ChangeParseError.Code
import jp.n624.takupoke.core.mapping.fictionalChange
import jp.n624.takupoke.core.materials.MaterialFileReader
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibrary
import jp.n624.takupoke.core.materials.MaterialRecord
import jp.n624.takupoke.core.materials.MaterialSource
import jp.n624.takupoke.core.materials.excludedChangeRows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

    private val headings = header + listOf("備考", "教室")
    private val literal = "架空科目A | 備考:架空メモ"
    private val printed = listOf("3", "ZZ", "2032/6/4", "2")
    private val joined = printed + listOf(literal, "", "架空室")
    private val split = printed + listOf("架空科目A", "架空メモ", "架空室")
    private val pending = listOf("3", "全", "2032/6/4", "1", "架空科目P")
    private val missingGrade = listOf("", "ZZ", "2032/6/4", "3", "架空科目C")
    private val firstPeriod = values(3 to "1")

    private data class Lesson(
        val row: Int?,
        val period: String,
        val subject: String,
        val note: String = "",
        val edited: Boolean = false,
        val retainedFrom: String? = null,
    )

    private fun MaterialLibrary.assertLessons(vararg expected: Lesson, excludedRows: List<Int> = emptyList()) {
        val analysis = assertNotNull(state.changeAnalysis)
        assertEquals(excludedRows, state.excludedChangeRows(year))
        assertEquals(expected.toList(), analysis.scheduleRecords.map {
            assertEquals("2032-06-04", it.changeDate)
            assertEquals("3_ZZ", it.displayClassName)
            assertEquals("架空室", it.room)
            Lesson(it.sourceRow, it.period, it.afterSubject, it.note, it.personallyEdited == true, it.retainedFrom?.sourceDigest)
        })
    }

    private fun MaterialLibrary.assertPendingPeriod(period: String) {
        val target = assertNotNull(state.changeAnalysis).pendingTargets.single()
        assertEquals(2, target.sourceRow)
        assertEquals("2032-06-04", target.date)
        assertEquals(listOf("3"), target.scope.grades)
        assertEquals(period, target.period)
    }

    @Test
    fun collidingRowsKeepTheirOwnCorrectionsAndExclusions() = library { root, library ->
        library.acquire(workbook(listOf(headings, joined, split)))
        val view = library.changeEditor(year)
        assertNotEquals(view.table.original(2), view.table.original(3))
        library.save(view, emptyMap())
        library.assertLessons(Lesson(2, "2", literal), Lesson(3, "2", "架空科目A", "架空メモ"))
        val correction = values(4 to "架空科目B")
        library.save(library.changeEditor(year), mapOf(2 to excluded, 3 to correction))
        library.acquire(workbook(listOf(headings, split, joined)))
        val moved = library.changeEditor(year)
        assertEquals(mapOf(2 to correction, 3 to excluded), moved.edits)
        assertEquals(emptyList(), moved.previous)
        library.save(moved, moved.edits, manual = false)
        val reopened = MaterialLibrary(root)
        reopened.assertLessons(Lesson(2, "2", "架空科目B", "架空メモ", edited = true), excludedRows = listOf(3))
        assertEquals(moved.edits, reopened.changeEditor(year).edits)
    }

    @Test
    fun sameFileUndoUsesThePhysicalRowDespiteIdenticalText() = library { _, library ->
        library.acquire(workbook(listOf(headings, pending, split, joined)), "one")
        library.save(library.changeEditor(year), mapOf(3 to firstPeriod, 4 to firstPeriod))
        val kept = Lesson(3, "1", "架空科目A", "架空メモ", edited = true)
        library.assertLessons(kept, Lesson(4, "1", literal, edited = true))
        library.save(library.changeEditor(year), mapOf(3 to firstPeriod))
        assertEquals(mapOf(3 to firstPeriod), library.changeEditor(year).edits)
        library.assertPendingPeriod("1")
        library.assertLessons(kept, Lesson(4, "2", literal))
    }

    // The second workbook leaves the first period pending.
    private fun MaterialLibrary.replaceLesson(replacement: List<String>) {
        acquire(workbook(listOf(headings, joined)), "first")
        save(changeEditor(year), mapOf(2 to firstPeriod))
        assertLessons(Lesson(2, "1", literal, edited = true))
        acquire(workbook(listOf(headings, pending, replacement)), "second")
        val view = changeEditor(year)
        assertEquals(emptyMap(), view.edits)
        assertEquals(listOf(2 to firstPeriod), view.previous.map { it.row to it.edit })
        assertNull(view.table.priorEdit(view.previous.single(), 3, year))
        reconcileChangeEdits(view, year)
        save(view, view.edits, manual = false)
        assertPendingPeriod("1")
        assertLessons(earlierLesson, Lesson(3, "2", replacement[4], replacement[5]))
    }

    private val earlierLesson = Lesson(2, "1", literal, edited = true, retainedFrom = "first")

    @Test
    fun excludingAnUnrelatedRowKeepsTheEarlierLesson() = library { _, library ->
        library.replaceLesson(printed + listOf("架空科目B", "架空メモ", "架空室"))
        library.save(library.changeEditor(year), mapOf(3 to excluded))
        assertEquals(mapOf(3 to excluded), library.changeEditor(year).edits)
        library.assertLessons(earlierLesson, excludedRows = listOf(3))
    }

    @Test
    fun excludingACollidingRowKeepsTheLastUneditedLesson() = library { _, library ->
        library.acquire(workbook(listOf(headings, joined)), "first")
        library.reanalyzeChanges(year)
        library.assertLessons(Lesson(2, "2", literal))
        val rows = listOf(headings, pending, split, missingGrade).replacing(1, 3, "2")
        library.acquire(workbook(rows), "second")
        assertCode(Code.year) { library.reanalyzeChanges(year) }
        library.save(library.changeEditor(year), mapOf(3 to excluded, 4 to excluded))
        library.assertPendingPeriod("2")
        library.assertLessons(Lesson(2, "2", literal, retainedFrom = "first"), excludedRows = listOf(3, 4))
    }

    @Test
    fun excludingARowWithDifferentHeadingsKeepsTheEarlierLesson() = library { root, library ->
        library.acquire(workbook(listOf(headings, joined)))
        library.reanalyzeChanges(year)
        val changed = headings.toMutableList().also { it[5] = "予備" }
        val rows = listOf(changed, pending, joined).replacing(1, 3, "2")
        val reopened = MaterialLibrary(root)
        reopened.acquire(workbook(rows))
        val view = reopened.changeEditor(year)
        reopened.save(view.copy(requiresLayoutConfirmation = false), mapOf(3 to excluded))
        reopened.assertPendingPeriod("2")
        assertEquals(literal, assertNotNull(reopened.state.changeAnalysis).retainedRecords.single().records.single().afterSubject)
    }

    @Test
    fun excludingACollidingRowKeepsTheEarlierLesson() = library { _, library ->
        library.replaceLesson(split)
        library.save(library.changeEditor(year), mapOf(3 to excluded))
        assertEquals(mapOf(3 to excluded), library.changeEditor(year).edits)
        library.assertLessons(earlierLesson, excludedRows = listOf(3))
    }

    @Test
    fun undoingACollidingPeriodEditKeepsTheEarlierLesson() = library { _, library ->
        library.replaceLesson(split)
        library.save(library.changeEditor(year), mapOf(3 to firstPeriod))
        library.assertLessons(earlierLesson, Lesson(3, "1", "架空科目A", "架空メモ", edited = true))
        library.save(library.changeEditor(year), emptyMap())
        assertEquals(emptyMap(), library.changeEditor(year).edits)
        library.assertLessons(earlierLesson, Lesson(3, "2", "架空科目A", "架空メモ"))
    }

    @Test
    fun undoWithdrawsOnlyTheMatchingRowWhenBothOriginalsLookAlike() = library { _, library ->
        library.acquire(workbook(listOf(headings, joined, split)), "first")
        library.save(library.changeEditor(year), mapOf(2 to firstPeriod, 3 to firstPeriod))
        library.assertLessons(Lesson(2, "1", literal, edited = true), Lesson(3, "1", "架空科目A", "架空メモ", edited = true))
        // A missing grade prevents automatic acceptance before the user resets the period.
        library.acquire(workbook(listOf(headings, pending, split, joined, missingGrade)), "second")
        val opened = library.changeEditor(year)
        library.reconcileChangeEdits(opened, year)
        assertCode(Code.year) { library.save(opened, opened.edits, manual = false) }
        val view = library.changeEditor(year)
        assertEquals(mapOf(3 to firstPeriod, 4 to firstPeriod), view.edits)
        library.save(view, mapOf(3 to firstPeriod, 5 to excluded))
        assertEquals(mapOf(3 to firstPeriod, 5 to excluded), library.changeEditor(year).edits)
        library.assertPendingPeriod("1")
        library.assertLessons(
            Lesson(3, "1", "架空科目A", "架空メモ", edited = true), Lesson(4, "2", literal), excludedRows = listOf(5),
        )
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
    fun legacyDigestWithoutEditsCannotConfirmRepeatedHeadersAfterAYearChange() = library { root, library ->
        val row = listOf("3", "ZZ", "2032/6/4", "1", "架空科目A")
        val rows = listOf(header, row, header, row)
        library.acquire(workbook(rows))
        val selected = library.changeEditor(year, headerRow = 3)
        library.save(selected.copy(requiresLayoutConfirmation = false), emptyMap())
        val confirmed = MaterialLibrary(root).changeEditor(year)
        assertFalse(confirmed.requiresLayoutConfirmation)
        assertEquals(3, confirmed.layout.headerRow)
        assertEquals(listOf(4), confirmed.table.rowIDs)
        library.save(confirmed, confirmed.edits, manual = false)
        val reanalyzed = MaterialLibrary(root).changeEditor(year)
        assertFalse(reanalyzed.requiresLayoutConfirmation)
        assertEquals(3, reanalyzed.layout.headerRow)

        val record = library.acquire(workbook(rows.replacing(1, 4, "架空科目B")))
        val legacy = PersonalChangeSettings(year, confirmed.layout, history = emptyList(), reviewedDigest = record.digest)
        library.persist(library.state.replacing(record.copy(source = record.source.copy(personalChanges = legacy))))
        library.recordParseFailure(ChangeParseError(Code.staleConfirmation), year)
        library.recordParseFailure(ChangeParseError(Code.date), year + 1)

        val reopened = MaterialLibrary(root)
        assertEquals(year + 1, reopened.state.changeParseAttempt?.defaultYear)
        assertNull(reopened.record.source.personalChanges?.rows)
        assertTrue(reopened.changeEditor(year).requiresLayoutConfirmation)
        reopened.acquire(workbook(listOf(listOf("架空表"), header, row)))
        val moved = reopened.changeEditor(year)
        assertFalse(moved.requiresLayoutConfirmation)
        assertEquals(2, moved.layout.headerRow)
        reopened.save(moved, moved.edits, manual = false)
        val result = assertNotNull(reopened.state.changeAnalysis).records.single()
        assertEquals(Triple(3, "1", "架空科目A"), Triple(result.sourceRow, result.period, result.afterSubject))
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
        // An unused heading and a corrected value may contain the characters that join the older text.
        val headings = header + "予備:欄"
        val pending = listOf("3", "全", "2032/6/4", "1", "架空科目A")
        fun lesson(subject: String) = listOf("3", "ZZ", "2032/6/4", "2", subject)
        val lessons = listOf("架空科目B", "架空科目C", "架空科目D", "架空科目E", "架空科目F").map(::lesson)
        library.acquire(workbook(listOf(headings, pending) + lessons), "first")
        library.save(library.changeEditor(year), (3..7).associateWith { values(3 to "1") } + (3 to values(3 to "1", 4 to "架空 | 科目B")))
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
        val next = listOf(headings) + lessons + listOf(lessons[1], pending.dropLast(1) + "架空科目G")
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
    fun undoingAPeriodAfterAColumnWasAddedWithdrawsTheEarlierLesson() = library { _, library ->
        val lesson = listOf("3", "ZZ", "2032/6/4", "2", "架空科目B")
        library.acquire(workbook(listOf(header, listOf("3", "全", "2032/6/4", "5", "架空科目A"), lesson)), "one")
        library.save(library.changeEditor(year), mapOf(3 to values(3 to "1")))
        val pending = listOf("3", "全", "2032/6/4", "1", "架空科目A", "架空メモ")
        library.acquire(workbook(listOf(header + "予備", pending, lesson)), "two")
        val view = library.changeEditor(year)
        assertEquals(mapOf(3 to values(3 to "1")), view.edits)
        library.save(view.copy(requiresLayoutConfirmation = false), emptyMap())
        val result = assertNotNull(library.state.changeAnalysis)
        assertEquals(listOf("2"), result.scheduleRecords.map { it.period })
        assertTrue(result.retainedRecords.isEmpty())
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

    @Test fun weekdayAndRowSkipConsentCommitOrRollBackWithTheAcceptedRows() = library { root, library ->
        val record = library.acquire(workbook(skipRowsFixture))
        val version = ChangeAnalysis.parserVersion
        val weekday = ChangeWeekdayConsent(record.digest, year, version)
        val skipped = ChangeRowSkipConsent(record.selectionIdentity, record.digest, year, version, listOf(3, 4))
        val rows = listOf(fictionalChange("架空科目A", period = "1,2", sourceRow = 2))
        val original = ChangeAnalysis(sourceDigest = record.digest, sourceName = record.originalName, defaultYear = year,
            parsedAt = Instant.EPOCH, records = rows)
        for (analysis in listOf(original.copy(weekdayConsent = weekday), original.copy(weekdayConsent = weekday, rowSkipConsent = skipped))) {
            val before = library.state
            val blocked = MaterialLibrary(root) { _, _ -> throw IOException() }
            assertFailsWith<IOException> {
                blocked.saveChangeAnalysis(analysis, authorizeWeekdayCorrection = true, authorizeRowSkip = true)
            }
            assertEquals(before, blocked.state)
            assertEquals(before, MaterialLibrary(root).state)
            library.saveChangeAnalysis(analysis, authorizeWeekdayCorrection = true, authorizeRowSkip = true)
            val reopened = MaterialLibrary(root)
            assertEquals(analysis.copy(sourceSelectionIdentity = record.selectionIdentity), reopened.state.changeAnalysis)
            assertEquals(analysis.weekdayConsent, reopened.record.source.weekdayConsent)
            assertEquals(analysis.rowSkipConsent, reopened.record.source.rowSkipConsent)
            assertEquals(library.state, reopened.state)
        }
        library.recordParseFailure(ChangeParseError(Code.date), year + 1)
        assertEquals(year + 1, MaterialLibrary(root).state.changeParseAttempt?.defaultYear)
        library.acquire(workbook(skipRowsFixture), reuse = false)
        val replacement = MaterialLibrary(root)
        assertNotEquals(record.selectionIdentity, replacement.record.selectionIdentity)
        assertNull(replacement.record.source.weekdayConsent)
        assertNull(replacement.record.source.rowSkipConsent)
        assertNull(replacement.state.changeParseAttempt)
    }
}
