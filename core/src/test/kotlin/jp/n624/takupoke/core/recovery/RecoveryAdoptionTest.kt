package jp.n624.takupoke.core.recovery

import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.storageJson
import jp.n624.takupoke.core.materials.MaterialRecovery
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel

class RecoveryAdoptionTest {
    private val now = Instant.parse("2026-04-06T00:00:00Z")
    private val period = SchoolDataPeriod(2026, 1)
    private val hash = RecoveryFixtures.digest

    private fun preview(id: String) = RecoveryFixtures.read(id).let { (document, result) ->
        RecoveryFixtures.preview(document, result, period)
    }

    @Test
    fun anAcceptedTimetableIsReusedOnlyWhileNothingChanged() {
        val analysis = RecoveryConversion.timetable(preview("week-plain"), now)
        assertEquals(analysis, RecoveryValidator.recertifiedTimetable(analysis, hash))
        assertTrue(RecoveryValidator.previouslyAccepted(analysis.recovery, hash))
        assertTrue(RecoveryConversion.trustsAcquisitionCache(analysis, hash))

        assertNull(RecoveryValidator.recertifiedTimetable(analysis, "b".repeat(64)))
        assertNull(RecoveryValidator.recertifiedTimetable(analysis.copy(recovery = null), hash))
        assertNull(RecoveryValidator.recertifiedTimetable(analysis.copy(lessons = analysis.lessons.drop(1)), hash))
        val adopted = analysis.recovery!!
        val changed = adopted.copy(result = adopted.result.copy(cells = adopted.result.cells.reversed()))
        assertFalse(RecoveryValidator.previouslyAccepted(changed, hash))
        assertFalse(RecoveryConversion.trustsAcquisitionCache(analysis.copy(recovery = changed), hash))
    }

    @Test
    fun anAcceptedReturnScheduleIsReusedOnlyWhileNothingChanged() {
        val analysis = RecoveryConversion.special(preview("return-western"), now)
        assertEquals(analysis, RecoveryConversion.recertifiedSpecial(analysis, hash))
        assertNull(RecoveryConversion.recertifiedSpecial(analysis.copy(coveredDates = analysis.coveredDates.drop(1)), hash))
        assertNull(RecoveryConversion.recertifiedSpecial(analysis.copy(lessons = analysis.lessons.drop(1)), hash))
    }

    @Test
    fun earlierReadingsRemainComparableButCannotCertifyTheCurrentParser() {
        val week = preview("week-plain")
        val current = RecoveryConversion.timetable(week, now)
        val prior = current.copy(version = current.version - 1)
        val result = week.result.copy(metadata = week.result.metadata.copy(recoveryVersion = "2"))
        val old = RecoveryAdopted(week.document, result, RecoveryValidator.accept(week.document, result, now))
        for (saved in listOf(prior, current.copy(recovery = old))) {
            assertFalse(RecoveryConversion.trustsAcquisitionCache(saved, hash))
            assertFalse(MaterialRecovery.trustsAcquisitionCache(saved, hash))
            assertNull(RecoveryValidator.recertifiedTimetable(saved, hash))
            assertEquals(saved, MaterialRecovery.displayable(saved, hash))
            assertEquals(RecoveryManualComparison.Result(true, emptyList()), week.changes(saved, null))
        }
        val special = RecoveryConversion.special(preview("return-western"), now)
        val earlier = special.copy(version = special.version - 1)
        assertFalse(RecoveryConversion.trustsAcquisitionCache(earlier, hash))
        assertNull(RecoveryConversion.recertifiedSpecial(earlier, hash))
        assertEquals(earlier, MaterialRecovery.displayable(earlier, hash))
    }

    /** Saved by version 0.2.3 from the fictional pages, with the fingerprints it computed. */
    @Test
    fun resultsAcceptedByVersion023StayDisplayedAndAreReadAgain() {
        fun saved(name: String) = checkNotNull(javaClass.getResource("/recovery/accepted-0.2.3-$name.json")).readText()

        val timetable = storageJson.decodeFromString<PDFAnalysis>(saved("timetable"))
        assertEquals(37, timetable.version)
        assertEquals("2", timetable.recovery!!.result.metadata.recoveryVersion)
        assertEquals(timetable, MaterialRecovery.displayable(timetable, hash))
        assertTrue(MaterialRecovery.outdated(timetable))
        assertFalse(MaterialRecovery.trustsAcquisitionCache(timetable, hash))
        assertNull(RecoveryValidator.recertifiedTimetable(timetable, hash))
        val week = preview("week-plain")
        assertEquals(RecoveryConversion.timetable(week, now).lessons, timetable.lessons)
        assertEquals(RecoveryManualComparison.Result(true, emptyList()), week.changes(timetable, null))

        val special = storageJson.decodeFromString<SpecialScheduleAnalysis>(saved("special"))
        assertEquals(41, special.version)
        assertEquals("2", special.recovery!!.result.metadata.recoveryVersion)
        assertEquals(special, MaterialRecovery.displayable(special, hash))
        assertTrue(MaterialRecovery.outdated(special))
        assertFalse(RecoveryConversion.trustsAcquisitionCache(special, hash))
        assertNull(RecoveryConversion.recertifiedSpecial(special, hash))
        val schedule = preview("return-western")
        assertEquals(RecoveryConversion.special(schedule, now).lessons, special.lessons)
        assertEquals(RecoveryManualComparison.Result(true, emptyList()), schedule.changes(null, special))
    }

    @Test
    fun aResultOfAnotherPeriodOrFileIsNotAccepted() {
        val preview = preview("week-plain")
        val otherPeriod = preview.copy(source = preview.source.copy(period = SchoolDataPeriod(2026, 2)))
        assertEquals(Code.ambiguous, assertFailsWith<PDFParseError> { RecoveryConversion.timetable(otherPeriod, now) }.code)
        val otherFile = preview.copy(source = preview.source.copy(digest = "b".repeat(64)))
        assertEquals(Code.ambiguous, assertFailsWith<PDFParseError> { RecoveryConversion.timetable(otherFile, now) }.code)
        assertEquals(Code.storage, assertFailsWith<PDFParseError> { RecoveryConversion.special(preview, now) }.code)
    }

    @Test
    fun theSavedFileIsCheckedBeforeReadingAndAdopting() {
        val file = Files.createTempFile("recovery", null).toFile()
        try {
            file.writeText("架空")
            val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(Locale.ROOT, it) }
            val source = RecoverySelectedSource(RecoveryDocumentKind.timetable, file, digest, "a", "b", period)
            fun code(source: RecoverySelectedSource, current: SchoolDataPeriod = period, check: () -> Unit = {}) =
                assertFailsWith<PDFParseError> { RecoveryConversion.verifyFile(source, { current }, check) }.code
            RecoveryConversion.verifyFile(source, { period }) {}
            assertEquals(Code.storage, code(source.copy(digest = "a".repeat(64))))
            assertEquals(Code.cancelled, code(source, SchoolDataPeriod(2026, 2)))
            assertEquals(Code.cancelled, code(source) { throw PDFParseError(Code.cancelled) })
            file.writeText("")
            assertEquals(Code.storage, code(source))
            file.delete()
            assertEquals(Code.storage, code(source))
        } finally {
            file.delete()
        }
    }

    @Test
    fun cancellingStopsTheReading() {
        val item = RecoveryFixtures.cases.getValue("week-plain")
        assertNotNull(RecoveryFixtures.read(item))
        val (document, _) = RecoveryFixtures.read(item)
        var calls = 0
        val error = assertFailsWith<PDFParseError> {
            RecoveryEngine.run(document) { if (++calls > 2) throw PDFParseError(Code.cancelled) }
        }
        assertEquals(Code.cancelled, error.code)
    }

    @Test
    fun onlyTheLatestSolvableFailureIsOffered() {
        val failure = PDFParseError(Code.ambiguous, stage = Stage.gridCell)
        val job = assertNotNull(RecoveryPolicy.pendingJob(failure, hash, RecoveryDocumentKind.timetable, now))
        fun may(digest: String? = hash, version: Int? = 34, error: PDFParseError? = failure, saved: RecoveryJob? = job) =
            RecoveryPolicy.mayRecover(hash, RecoveryDocumentKind.timetable, 34, digest, version, error, saved)
        assertTrue(may())
        assertFalse(may(digest = "b".repeat(64)))
        assertFalse(may(version = 33))
        assertFalse(may(error = null))
        assertFalse(may(saved = null))
        assertFalse(may(saved = job.copy(kind = RecoveryDocumentKind.exam)))
        assertFalse(may(error = PDFParseError(Code.limit)))
        assertTrue(RecoveryPolicy.eligible(PDFParseError(Code.unsupported)))
        for (stage in listOf(Stage.rasterInput, Stage.eventColumns, Stage.duplicateClass, Stage.paintVisibility)) {
            assertNull(RecoveryPolicy.pendingJob(PDFParseError(Code.unsupported, stage = stage), hash, RecoveryDocumentKind.timetable, now))
        }
    }

    @Test
    fun waitingIsReportedWithoutStoppingAnything() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val seconds = List(2) { Channel<Unit>(Channel.UNLIMITED) }
        var timers = 0
        fun watch(channel: Channel<Unit>) = RecoveryWaitWatch<RecoveryDocumentKind>(scope, 3, 2) { timers++; channel.receive() }
        try {
            val running = watch(seconds[0])
            running.runningChanged(true)
            repeat(2) { seconds[0].trySend(Unit) }
            assertFalse(running.state.value.takingLong)
            seconds[0].trySend(Unit)
            assertTrue(running.state.value.takingLong)
            running.continueWaiting()
            assertFalse(running.state.value.takingLong)
            running.runningChanged(false)

            val ending = watch(seconds[1])
            ending.endingChanged(setOf(RecoveryDocumentKind.exam))
            ending.endingChanged(setOf(RecoveryDocumentKind.exam))
            repeat(2) { seconds[1].trySend(Unit) }
            assertEquals(setOf(RecoveryDocumentKind.exam), ending.state.value.notEnding)
            ending.endingChanged(emptySet())
            assertEquals(emptySet(), ending.state.value.notEnding)
            assertEquals(5, timers)
        } finally {
            scope.cancel()
        }
    }
}
