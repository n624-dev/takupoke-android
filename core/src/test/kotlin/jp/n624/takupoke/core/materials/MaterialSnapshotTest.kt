package jp.n624.takupoke.core.materials

import java.io.File
import java.io.IOException
import java.time.Instant
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeParseError
import jp.n624.takupoke.core.countdown.CountdownAvailability
import jp.n624.takupoke.core.countdown.classExamInputIssue
import jp.n624.takupoke.core.mapping.fictionalChange
import jp.n624.takupoke.core.mapping.fictionalLesson
import jp.n624.takupoke.core.mapping.fictionalTimetable
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFClassAssignment
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.status.DataUpdateState
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

class MaterialSnapshotTest {
    @TempDir lateinit var root: File
    private val live get() = root.resolve("live")
    private val timetable = MaterialKind.timetable
    private val changes = MaterialKind.changes

    private fun MaterialLibrary.acquire(text: String, kind: MaterialKind = timetable, modified: Instant? = null) {
        val workbook = kind == changes
        val bytes = ((if (workbook) "PK\u0003\u0004" else "%PDF-") + text).encodeToByteArray()
        val staged = newStagingURL()
        val receipt = MaterialFileReader.copy(bytes.inputStream(), staged, workbook, {})
        try {
            commit(staged, kind, MaterialSource(), "fictional.${kind.fileExtension}", receipt.count, receipt.digest,
                modified, reuseUnchanged = modified != null)
        } finally {
            discardStaging(staged)
        }
    }

    @Test fun firstFailureSurvivesCancellationAndReopenWithoutAnOriginal() {
        for (kind in listOf(timetable, changes)) for (problem in AcquisitionProblem.entries) {
            val library = MaterialLibrary(live)
            library.recordFailure(kind, problem.message, problem = problem)
            library.recordFailure(kind, MaterialError.Code.cancelled.localizedDescription, cancelled = true)
            val reopened = MaterialLibrary(live)
            assertNull(reopened.state.record(kind))
            assertEquals(problem, reopened.state.attempts[kind.rawValue]?.problem)
            val status = FileStatusPresentation.material(reopened.state, kind, 2032)
            assertEquals(problem.message, status.status.detail)
            assertEquals(DataUpdateState.unavailable, status.updateState)
        }
    }

    @Test fun sameDigestReusesTheCopyAndUpdatesMetadataButRepairsAMissingCopy() {
        val library = MaterialLibrary(live)
        library.acquire("A")
        val first = assertNotNull(library.state.record(timetable))
        val url = assertNotNull(library.localURL(timetable))
        library.acquire("A", modified = Instant.EPOCH)
        val saved = assertNotNull(MaterialLibrary(live).state.record(timetable))
        assertEquals(first.storedName, saved.storedName)
        assertEquals(first.acquiredAt, saved.acquiredAt)
        assertEquals(Instant.EPOCH, saved.sourceModifiedAt)
        assertTrue(url.delete())
        val expected = library.pipelineIdentity(timetable)
        val copy = library.pipelineSnapshot(timetable).open(root.resolve("job"))
        copy.acquire("A", modified = Instant.EPOCH)
        library.acceptPipeline(copy, timetable, expected, ticket(Source.timetable), testPeriod)
        val repaired = assertNotNull(MaterialLibrary(live).localURL(timetable))
        assertFalse(url == repaired)
        assertEquals("%PDF-A", repaired.readText())
    }

    @Test fun isolatedCommitKeepsAnIndependentWorkbookAndRejectsStaleOrReselectedInput() {
        val library = MaterialLibrary(live)
        library.acquire("A")
        val expected = library.pipelineIdentity(timetable)
        val copy = library.pipelineSnapshot(timetable).open(root.resolve("job"))
        copy.acquire("B")
        library.acquire("other", changes)
        val workbook = library.pipelineIdentity(changes)
        library.acceptPipeline(copy, timetable, expected, ticket(Source.timetable), testPeriod)
        assertEquals("%PDF-B", library.localURL(timetable)?.readText())
        for (previous in listOf(expected, library.pipelineIdentity(timetable))) {
            library.acquire("B")
            assertSame(FilePipeline.Failure.stale, assertFailsWith<FilePipeline.Failure> {
                library.acceptPipeline(copy, timetable, previous, ticket(Source.timetable), testPeriod)
            })
            val reopened = MaterialLibrary(live)
            assertEquals("%PDF-B", reopened.localURL(timetable)?.readText())
            assertEquals(workbook, reopened.pipelineIdentity(changes))
            assertEquals(library.pipelineIdentity(timetable), reopened.pipelineIdentity(timetable))
        }
    }

    @Test fun specialSnapshotPreservesTheOtherSelectionAndRefusesAStaleCommit() {
        val exam = SpecialScheduleKind.exam
        val other = SpecialScheduleKind.examReturn
        fun SpecialScheduleStore.pick(kind: SpecialScheduleKind, value: String) {
            val staged = newStagingURL()
            val receipt = MaterialFileReader.copy("%PDF-$value".byteInputStream(), staged, false, {})
            saveSelection(staged, kind, "fictional.pdf", receipt.count, receipt.digest)
        }
        val store = SpecialScheduleStore(live)
        store.pick(exam, "before")
        val expected = store.pipelineIdentity(exam)
        val copy = store.pipelineSnapshot(exam).open(root.resolve("job"))
        copy.pick(exam, "after")
        store.pick(other, "other")
        store.acceptPipeline(copy, exam, expected, ticket(Source.exam), testPeriod)
        assertSame(FilePipeline.Failure.stale, assertFailsWith<FilePipeline.Failure> {
            store.acceptPipeline(copy, exam, expected, ticket(Source.exam), testPeriod)
        })
        val reopened = SpecialScheduleStore(live)
        assertEquals(store.sources, reopened.sources)
        assertEquals("%PDF-after", reopened.selectedURL(exam)?.readText())
        assertEquals("%PDF-other", reopened.selectedURL(other)?.readText())
    }

    @Test fun failedWritesPreserveTheAnalysisAndItsOwnOriginalAcrossReplacement() {
        val library = MaterialLibrary(live)
        library.acquire("A")
        val first = assertNotNull(library.localURL(timetable))
        val digest = assertNotNull(library.state.record(timetable)).digest
        val analysis = fictionalTimetable(listOf(fictionalLesson("3_XY", "架空科目A"))).copy(sourceDigest = digest)
        library.savePDFAnalysis(analysis)
        val blocked = MaterialLibrary(live) { _, _ -> throw IOException() }
        val saved = live.resolve("timetable.json").readBytes()
        assertFailsWith<IOException> { blocked.acquire("B") }
        assertFailsWith<IOException> { blocked.savePDFAnalysis(analysis.copy(parsedAt = Instant.EPOCH)) }
        assertEquals(library.state, blocked.state)
        assertContentEquals(saved, live.resolve("timetable.json").readBytes())
        assertEquals(listOf(first), library.files.listFiles()!!.toList())
        library.acquire("B")
        val reopened = MaterialLibrary(live)
        assertEquals(first, reopened.analysisPDFURL(timetable))
        assertEquals("%PDF-A", first.readText())
        assertEquals("%PDF-B", reopened.localURL(timetable)?.readText())
        assertEquals(analysis, reopened.state.pdfAnalyses[timetable.rawValue])
        // A lost copy stops the updates instead of discarding what is left.
        assertTrue(assertNotNull(reopened.localURL(timetable)).delete())
        val kept = live.resolve("timetable.json").readBytes()
        assertEquals(MaterialError.Code.invalidState, assertFailsWith<MaterialError> { MaterialLibrary(live) }.code)
        assertContentEquals(kept, live.resolve("timetable.json").readBytes())
        assertEquals("%PDF-A", first.readText())
    }

    @Test fun missingOrDamagedMarkerCannotCollectOriginals() {
        val library = MaterialLibrary(live)
        library.acquire("A")
        val marker = live.resolve("library.json")
        assertTrue(marker.delete())
        for (value in listOf(null, "invalid")) {
            if (value != null) marker.writeText(value)
            assertEquals(MaterialError.Code.invalidState, assertFailsWith<MaterialError> { MaterialLibrary(live) }.code)
            assertEquals(value, marker.takeIf { it.exists() }?.readText())
            assertEquals("%PDF-A", library.localURL(timetable)?.readText())
        }
    }

    @Test fun reopeningDistinguishesAnAbsentWorkbookFromFailedOrCancelledFirstAcquisition() {
        fun issue(index: Int, message: String? = null, cancelled: Boolean? = null): CountdownAvailability? {
            val folder = root.resolve("case-$index")
            val library = MaterialLibrary(folder)
            if (message != null) library.recordFailure(changes, message, cancelled)
            val state = MaterialLibrary(folder).state
            assertNull(state.record(changes))
            return CountdownAvailability.classExamInputIssue(state, true, false, 2032, false)
        }
        val cancelled = MaterialError.Code.cancelled.diagnosticMessage
        assertNull(issue(0))
        assertEquals(CountdownAvailability.changesUnavailable, issue(1, MaterialError.Code.providerReadFailed.diagnosticMessage))
        assertNull(issue(2, cancelled))
        assertEquals(CountdownAvailability.changesUnavailable, issue(3, cancelled, false))
        assertNull(issue(4, "fictional cancellation", true))
    }

    @Test fun openingCleansAnInterruptedSaveAndOrphanButKeepsTheReferencedOriginal() {
        val library = MaterialLibrary(live)
        library.acquire("A")
        val orphan = library.files.resolve(SelectedFileStorage.newStoredName("pdf")).apply { writeText("%PDF-orphan") }
        val interrupted = live.resolve("interrupted.tmp").apply { writeText("incomplete") }
        val reopened = MaterialLibrary(live)
        assertFalse(interrupted.exists())
        assertFalse(orphan.exists())
        assertEquals(library.state, reopened.state)
        assertEquals("%PDF-A", reopened.localURL(timetable)?.readText())
    }

    @Test fun reopeningAfterDamagePreservesTheWorkbookBytesAndTheHealthyAnalysis() {
        val library = MaterialLibrary(live)
        library.acquire("fictional")
        library.acquire("\u0000", changes)
        val good = assertNotNull(library.localURL(timetable))
        val bad = assertNotNull(library.localURL(changes))
        val bytes = bad.readBytes()
        val digest = assertNotNull(library.state.record(timetable)).digest
        val analysis = fictionalTimetable(listOf(fictionalLesson("3_IT", "架空科目A")), 2033).copy(sourceDigest = digest)
        library.savePDFAnalysis(analysis)
        live.resolve("changes.json").writeText("{")
        val reopened = MaterialLibrary(live)
        assertTrue(reopened.wasPartiallyRecovered)
        assertNull(reopened.state.record(changes))
        assertEquals(mapOf("timetable" to analysis), reopened.state.pdfAnalyses)
        assertEquals(good, reopened.analysisPDFURL(timetable))
        assertEquals("%PDF-fictional", good.readText())
        assertEquals("{", live.resolve("damaged/changes.json").readText())
        assertContentEquals(bytes, live.resolve("damaged/files").resolve(bad.name).readBytes())
    }

    @Test fun newWorkbookYearsAndTimetableReplacementKeepBothAnalysesAndAttempts() {
        val library = MaterialLibrary(live)
        library.acquire("A")
        library.acquire("rows", changes)
        val original = assertNotNull(library.localURL(timetable))
        val pdf = assertNotNull(library.state.record(timetable))
        val workbook = assertNotNull(library.state.record(changes))
        val lessons = listOf("架空科目A", "架空科目B").map { fictionalLesson("3_IT", it) }
        val analysis = fictionalTimetable(lessons, 2033).copy(sourceDigest = pdf.digest)
        library.savePDFAnalysis(analysis)
        val row = fictionalChange("架空科目C", before = "架空科目A", period = "1,2", date = "2033-04-11")
        for ((index, year) in listOf(2033, 2033, 2034).withIndex()) {
            val parsed = ChangeAnalysis(sourceDigest = workbook.digest, sourceName = workbook.originalName, defaultYear = year,
                parsedAt = Instant.ofEpochSecond(index.toLong()), records = listOf(row))
            library.saveChangeAnalysis(parsed)
            assertEquals(parsed.copy(sourceSelectionIdentity = workbook.selectionIdentity), MaterialLibrary(live).state.changeAnalysis)
        }
        library.recordParseFailure(ChangeParseError(ChangeParseError.Code.storage), 2033)
        library.recordPDFFailure(PDFParseError(PDFParseError.Code.storage), timetable)
        library.acquire("B")
        assertEquals(listOf(changes, timetable), library.state.records.map { it.kind })
        val reopened = MaterialLibrary(live)
        for (kind in listOf(timetable, changes)) assertEquals(library.pipelineIdentity(kind), reopened.pipelineIdentity(kind))
        assertEquals(lessons, reopened.state.pdfAnalyses.getValue("timetable").lessons)
        assertEquals(original, reopened.analysisPDFURL(timetable))
        assertEquals(listOf(row), reopened.state.changeAnalysis?.records)
    }

    @Test fun firstYearAssignmentRollsBackAndOnlyTheDestinationIsSaved() {
        val library = MaterialLibrary(live)
        library.acquire("A")
        val digest = assertNotNull(library.state.record(timetable)).digest
        val original = listOf(fictionalLesson("1_1", "架空科目（CN）"), fictionalLesson("1_1", "架空共通科目", period = 2))
        val old = fictionalTimetable(original).copy(version = 32, sourceDigest = digest)
        library.savePDFAnalysis(old)
        val moved = old.copy(version = PDFAnalysis.parserVersion, lessons = original.map(PDFClassAssignment::assign))
        val blocked = MaterialLibrary(live) { _, _ -> throw IOException() }
        assertFailsWith<IOException> { blocked.savePDFAnalysis(moved) }
        assertEquals(old, blocked.state.pdfAnalyses["timetable"])
        assertEquals(old, MaterialLibrary(live).state.pdfAnalyses["timetable"])
        val expected = listOf(original.first().copy(className = "1_CN", sourceClassName = "1_1"), original.last())
        assertEquals(expected, moved.lessons)
        library.savePDFAnalysis(moved)
        val forged = moved.copy(lessons = listOf(expected.first().copy(className = "1_IT"), expected.last()))
        assertEquals(PDFParseError.Code.storage, assertFailsWith<PDFParseError> { library.savePDFAnalysis(forged) }.code)
        assertEquals(mapOf("timetable" to moved), MaterialLibrary(live).state.pdfAnalyses)
    }

    @Test fun unchangedPipelinePreservesTheAnalysisAndExactCopyUntilReselection() {
        val library = MaterialLibrary(live)
        library.acquire("A")
        val first = assertNotNull(library.localURL(timetable))
        val digest = assertNotNull(library.state.record(timetable)).digest
        val analysis = fictionalTimetable(listOf(fictionalLesson("3_IT", "架空科目A"))).copy(sourceDigest = digest)
        library.savePDFAnalysis(analysis)
        val before = library.pipelineIdentity(timetable)
        val blocked = MaterialLibrary(live) { _, _ -> throw IOException() }
        assertFailsWith<IOException> { blocked.acquire("A", modified = Instant.EPOCH) }
        assertEquals(before, blocked.pipelineIdentity(timetable))
        assertEquals(before, MaterialLibrary(live).pipelineIdentity(timetable))
        val copy = library.pipelineSnapshot(timetable).open(root.resolve("job"))
        copy.acquire("A", modified = Instant.EPOCH)
        library.acceptPipeline(copy, timetable, before, ticket(Source.timetable), testPeriod)
        val reopened = MaterialLibrary(live)
        assertEquals(first, reopened.analysisPDFURL(timetable))
        assertEquals(Instant.EPOCH, reopened.state.record(timetable)?.sourceModifiedAt)
        assertEquals(analysis, reopened.state.pdfAnalyses["timetable"])
        reopened.acquire("A")
        val next = assertNotNull(reopened.localURL(timetable))
        assertFalse(first == next)
        val parsed = analysis.copy(parsedAt = analysis.parsedAt.plusSeconds(1))
        reopened.savePDFAnalysis(parsed)
        val state = MaterialLibrary(live)
        assertEquals(next, state.analysisPDFURL(timetable))
        assertEquals(parsed, state.state.pdfAnalyses["timetable"])
    }
}
