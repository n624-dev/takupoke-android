package jp.n624.takupoke.core.special

import java.io.IOException
import java.time.Instant
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.recovery.RecoveryConversion
import jp.n624.takupoke.core.recovery.RecoveryEngine
import jp.n624.takupoke.core.recovery.recoveryKind
import jp.n624.takupoke.core.recovery.RecoveryFixtures
import jp.n624.takupoke.core.changes.temporary
import jp.n624.takupoke.core.materials.MaterialError
import jp.n624.takupoke.core.common.storageJson
import jp.n624.takupoke.core.materials.StoredSpecialSchedule
import jp.n624.takupoke.core.materials.SpecialScheduleStore
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.special.SpecialScheduleKind.exam
import jp.n624.takupoke.core.special.SpecialScheduleKind.examReturn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpecialDocumentStoreTest {
    private fun SpecialScheduleStore.select(kind: SpecialScheduleKind, id: String) {
        val file = newStagingURL().apply { writeText(id) }
        saveSelection(file, kind, "架空.pdf", id.length, id)
    }

    private fun SpecialScheduleStore.save(kind: SpecialScheduleKind): SpecialScheduleAnalysis {
        val pages = if (kind == exam) {
            listOf(SpecialScheduleFixtures.flexibleExamPage(listOf("3-IT"), listOf(1, 2)))
        } else listOf(SpecialScheduleFixtures.returnPageWithSplitCell())
        select(kind, kind.name)
        val result = SpecialScheduleParser.parse(pages, kind, kind.name, "架空.pdf")
        assertEquals(if (kind == exam) 2 else 7, result.lessons.size)
        saveAnalysis(result)
        return result
    }

    @Test
    fun replacementFailureAndProviderRenameRetainTheOriginalAndPendingJob() = temporary { root ->
        val store = SpecialScheduleStore(root)
        store.save(exam)
        val saved = store.records
        store.select(exam, "next")
        val failure = PDFParseError(PDFParseError.Code.ambiguous, 1, PDFParseError.Stage.lessonLines)
        store.recordFailure(failure, exam)
        val source = store.sources.getValue(exam)
        assertEquals("next", assertNotNull(source.recoveryJob).pdfHash)
        assertEquals(failure, source.failure)
        val cancelled = PDFParseError(PDFParseError.Code.cancelled)
        store.recordFailure(cancelled, exam)
        assertEquals(source, SpecialScheduleStore(root).sources.getValue(exam))
        store.recordAcquisitionFailure(exam, MaterialError(MaterialError.Code.unavailable))
        val reopened = SpecialScheduleStore(root)
        assertEquals(saved, reopened.records)
        assertNotNull(reopened.sources.getValue(exam).acquisitionFailure)
        val checked = Instant.ofEpochSecond(2100000000)
        reopened.recordSuccessfulCheck(exam, "next", "架空改.pdf", checked)
        val checkedStore = SpecialScheduleStore(root)
        assertEquals(saved, checkedStore.records)
        assertEquals(source.copy(originalName = "架空改.pdf", lastCheckedAt = checked, lastAcquiredAt = checked), checkedStore.sources[exam])
        assertTrue(checkedStore.acquisitionAttempts.isEmpty())
        assertEquals("exam", checkedStore.savedURL(exam)?.readText())
        assertEquals("next", checkedStore.selectedURL(exam)?.readText())
        checkedStore.select(exam, "third")
        checkedStore.recordFailure(cancelled, exam)
        assertNull(SpecialScheduleStore(root).sources.getValue(exam).recoveryJob)
    }

    @Test
    fun acquisitionErrorsSurviveWithoutCreatingFilesOrParseAttempts() = temporary { root ->
        val store = SpecialScheduleStore(root)
        val errors = mapOf(exam to MaterialError.Code.invalidFile, examReturn to MaterialError.Code.tooLarge)
        errors.forEach { (kind, code) -> store.recordAcquisitionFailure(kind, MaterialError(code)) }
        val reopened = SpecialScheduleStore(root)
        assertEquals(store.acquisitionAttempts, reopened.acquisitionAttempts)
        assertEquals(errors.keys, reopened.acquisitionAttempts.keys)
        assertTrue(reopened.sources.isEmpty())
        assertTrue(reopened.records.isEmpty())
        for ((kind, code) in errors) {
            assertEquals(code.diagnosticMessage, reopened.acquisitionAttempts.getValue(kind).failure)
            assertNull(reopened.selectedURL(kind))
        }
    }

    @Test
    fun inconsistentScopeOrMissingClocksCannotReplaceACompleteAnalysis() = temporary { root ->
        val store = SpecialScheduleStore(root)
        val small = store.save(exam)
        val full = store.save(examReturn)
        val records = store.records
        val subset = full.coveredClasses.dropLast(1)
        val scope = full.copy(
            coveredClasses = subset, lessons = full.lessons.filter { it.className in subset },
            scopes = full.scopes!!.map { it.copy(classes = it.classes.filter { name -> name in subset }) },
        )
        assertTrue(scope.validScopes)
        for (invalid in listOf(
            scope, small.copy(scopes = null), small.copy(coveredClasses = small.coveredClasses + "2_ZZ"),
            full.copy(periodTimes = full.periodTimes - 8), small.copy(periodTimes = small.periodTimes - 6),
            full.copy(dedicatedTimeDate = "2030-04-01"),
        )) {
            assertEquals(MaterialError.Code.invalidState, assertFailsWith<MaterialError> { store.saveAnalysis(invalid) }.code)
            assertEquals(records, SpecialScheduleStore(root).records)
        }
    }

    @Test
    fun brokenExamMetadataLeavesTheReturnDocumentReadable() = temporary { root ->
        val store = SpecialScheduleStore(root)
        store.save(exam)
        store.save(examReturn)
        root.resolve("exam.json").writeText("{")
        val reopened = SpecialScheduleStore(root)
        assertTrue(reopened.wasPartiallyRecovered)
        assertEquals(store.records - exam, reopened.records)
        assertEquals(store.sources - exam, reopened.sources)
        assertEquals("examReturn", reopened.savedURL(examReturn)?.readText())
    }

    @Test
    fun failedRemovalKeepsBothCopiesUntilDeletionSucceeds() = temporary { root ->
        val store = SpecialScheduleStore(root)
        store.save(exam)
        store.save(examReturn)
        val original = assertNotNull(store.savedURL(exam))
        val records = store.records
        val file = root.resolve("exam.json")
        val backup = root.resolve("saved")
        assertTrue(file.renameTo(backup))
        assertTrue(file.mkdir())
        val obstacle = file.resolve("occupied").apply { writeText("x") }
        assertFailsWith<IOException> { store.removeSelection(exam) }
        assertEquals(records, store.records)
        assertTrue(original.isFile)
        assertTrue(obstacle.delete() && file.delete() && backup.renameTo(file))
        val reopened = SpecialScheduleStore(root)
        assertEquals(records, reopened.records)
        reopened.removeSelection(exam)
        assertFalse(original.exists())
        assertEquals(records - exam, SpecialScheduleStore(root).records)
    }

    @Test
    fun interruptedInitializationAndMissingOrInvalidMetadataProtectPrivateCopies() = temporary { root ->
        assertTrue(root.resolve("files").mkdir())
        val store = SpecialScheduleStore(root)
        store.save(exam)
        val marker = root.resolve("library.json")
        val bytes = marker.readBytes()
        val file = assertNotNull(store.savedURL(exam))
        assertTrue(marker.delete())
        for (missing in listOf(true, false)) {
            if (!missing) marker.writeText("unknown")
            assertEquals(MaterialError.Code.invalidState, assertFailsWith<MaterialError> { SpecialScheduleStore(root) }.code)
            assertEquals("exam", file.readText())
        }
        val orphan = store.files.resolve("unreferenced.pdf").apply { writeText("unused") }
        marker.writeBytes(bytes)
        assertEquals(store.records, SpecialScheduleStore(root).records)
        assertFalse(orphan.exists())
        assertEquals("exam", file.readText())
    }

    @Test
    fun printedContinuousClockAndEveryBlankSurviveReload() = temporary { root ->
        val store = SpecialScheduleStore(root)
        val times = listOf("8:10~8:55", "9:20~10:00", "10:15~10:55", "11:50~12:35", "13:20~14:05", "14:20~15:05")
        val pages = SpecialScheduleFixtures.examPages(times = times, separateContinuousExam = true)
        val parsed = SpecialScheduleParser.parse(pages, exam, "first", "架空.pdf")
        store.select(exam, "first")
        store.saveAnalysis(parsed)
        val reopened = SpecialScheduleStore(root).records.getValue(exam).analysis
        assertEquals(parsed, reopened)
        assertEquals(86, reopened.lessons.size)
        val snapshot = assertNotNull(reopened.strictComparisonSnapshot())
        assertEquals(510, snapshot.entries.size)
        assertEquals(424, snapshot.entries.values.count { it.isEmpty() })
        assertEquals("09:20〜10:40", reopened.independentContinuousClock("2026-04-01", "1_1", 2..3, displayed = null))
        assertEquals("10:15〜10:55", reopened.periodTime("2026-04-01", 3))
        val legacy = reopened.copy(strictComparisonCoverage = null)
        assertEquals(86, assertNotNull(legacy.strictComparisonSnapshot()).entries.size)
        val truncated = pages.map { page -> page.withoutGlyphs { it.y == 470.0 && it.x < 280 } }
        assertFailsWith<PDFParseError> { SpecialScheduleParser.parse(truncated, exam, "first", "架空.pdf") }
        assertEquals(parsed, SpecialScheduleStore(root).records.getValue(exam).analysis)
    }

    @Test
    fun previousReturnAnalysisKeepsThePrintedClockDateAndEveryPeriod() = temporary { root ->
        val dedicated = listOf("07:00〜07:40", "07:50〜08:30", "08:40〜09:20", "09:30〜10:10",
            "10:30〜11:10", "11:10〜11:50", "12:00〜12:40", "12:40〜13:20")
        val ordinary = listOf("08:50〜09:35", "09:35〜10:20", "10:30〜11:15", "11:15〜12:00",
            "12:50〜13:35", "13:35〜14:20", "14:30〜15:15", "15:15〜16:00")
        for (order in listOf(listOf(1, 2, 3, 4, 5), listOf(2, 1, 3, 4, 5))) {
            val store = SpecialScheduleStore(root)
            val page = SpecialScheduleFixtures.returnPageWithSplitCell(order)
            val digest = "return${order.first()}"
            store.select(examReturn, digest)
            val parsed = SpecialScheduleParser.parse(listOf(page), examReturn, digest, "架空.pdf")
            store.saveAnalysis(parsed)
            val file = root.resolve("examReturn.json")
            val serializer = StoredSpecialSchedule.serializer()
            val saved = storageJson.decodeFromString(serializer, file.readText())
            val record = assertNotNull(saved.record)
            val older = parsed.copy(version = parsed.version - 1, strictComparisonCoverage = null)
            file.writeText(storageJson.encodeToString(serializer, saved.copy(record = record.copy(analysis = older))))
            val actual = SpecialScheduleStore(root).records.getValue(examReturn).analysis
            assertEquals(older, actual)
            assertEquals(7, actual.lessons.size)
            assertEquals("2026-04-0${order.first()}", actual.dedicatedTimeDate)
            assertEquals((1..5).map { "2026-04-0$it" }, actual.coveredDates)
            for (date in actual.coveredDates) {
                assertEquals(if (date == actual.dedicatedTimeDate) dedicated else ordinary, (1..8).map { actual.periodTime(date, it) })
                assertTrue((1..8).all { actual.copy(dedicatedTimeDate = null).periodTime(date, it) == null })
            }
        }
    }

    @Test
    fun adjacentPeriodsKeepTheirOwnEndTimesAndThePrintedContinuousClock() {
        val times = listOf("8:50~9:35", "9:35~10:35", "10:50~11:35", "11:50~12:35", "13:20~14:05", "14:20~15:05")
        val pages = SpecialScheduleFixtures.examPages(mergedFirstTwo = true, times = times)
        val result = SpecialScheduleParser.parse(pages, exam, "first", "架空.pdf")
        assertEquals(86, result.lessons.size)
        assertEquals(510, assertNotNull(result.strictComparisonSnapshot()).entries.size)
        assertEquals(listOf("08:50〜09:35", "09:35〜10:35", "10:50〜11:35", "11:50〜12:35", "13:20〜14:05", "14:20〜15:05"),
            (1..6).map { result.periodTimes[it] })
        val lessons = result.lessons.filter { it.className == "1_1" && it.date == "2026-04-01" && it.period <= 2 }
        assertEquals(listOf(1, 2), lessons.map { it.period })
        assertEquals(List(2) { "08:50〜10:20" }, lessons.map { it.timeRange })
        assertEquals(List(2) { listOf("架空科目A", "架空教員A", "架空教室A") }, lessons.map { it.lines })
    }

    @Test
    fun previousAcceptanceRemainsVisibleWhileTheReplacementFails() = temporary { root ->
        val store = SpecialScheduleStore(root)
        val (doc, result) = RecoveryFixtures.read("exam-pages")
        val preview = RecoveryFixtures.preview(doc, result, SchoolDataPeriod(2026, 1))
        val current = RecoveryConversion.special(preview, Instant.EPOCH)
        store.select(exam, doc.pdfHash)
        store.saveAnalysis(current)
        val file = root.resolve("exam.json")
        val serializer = StoredSpecialSchedule.serializer()
        val saved = storageJson.decodeFromString(serializer, file.readText())
        val record = assertNotNull(saved.record)
        val prior = current.copy(version = current.version - 1)
        file.writeText(storageJson.encodeToString(serializer, saved.copy(record = record.copy(analysis = prior))))
        val replacing = SpecialScheduleStore(root)
        replacing.select(exam, "next")
        val failure = PDFParseError(PDFParseError.Code.ambiguous, 1, PDFParseError.Stage.lessonLines)
        replacing.recordFailure(failure, exam)
        val reopened = SpecialScheduleStore(root)
        assertEquals(failure, reopened.sources.getValue(exam).failure)
        assertEquals(prior, reopened.records.getValue(exam).analysis)
        val visible = reopened.displayableRecords()
        assertTrue(visible.rejected.isEmpty())
        assertEquals(current, visible.records.getValue(exam).analysis)
        assertEquals(4, current.lessons.size)
        assertEquals(prior, SpecialScheduleStore(root).records.getValue(exam).analysis)

        val adopted = assertNotNull(prior.recovery)
        val changed = prior.copy(recovery = adopted.copy(acceptance = adopted.acceptance.copy(resultHash = "f".repeat(64))))
        val replacement = storageJson.decodeFromString(serializer, file.readText())
        file.writeText(storageJson.encodeToString(serializer, replacement.copy(record = record.copy(analysis = changed))))
        val rejected = SpecialScheduleStore(root).displayableRecords()
        assertEquals(setOf(exam), rejected.rejected)
        assertTrue(rejected.records.isEmpty())
    }

    @Test
    fun legacyExplicitReturnClockRequiresARecheckWithoutLosingTheSavedCopy() = temporary { root ->
        val page = RecoveryFixtures.pages("return-merged").single()
            .adding("5・6時限連続10:30~11:50", 20.0, 910.0, 4.0, 4.0, 9001, 90000)
        val (doc, result) = RecoveryEngine.recover(listOf(page), examReturn.recoveryKind, RecoveryFixtures.digest)
        assertEquals(false, doc.clockBindings["2026-04-01:5-6"]?.derivedSpan)
        val accepted = RecoveryConversion.special(RecoveryFixtures.preview(doc, result, SchoolDataPeriod(2026, 1)))
        assertEquals(5, accepted.lessons.size)
        assertEquals(listOf(5, 6), accepted.lessons.filter {
            it.date == "2026-04-01" && it.timeRange == "10:30〜11:50"
        }.map { it.period })
        val store = SpecialScheduleStore(root)
        store.select(examReturn, doc.pdfHash)
        store.saveAnalysis(accepted)
        val file = root.resolve("examReturn.json")
        val serializer = StoredSpecialSchedule.serializer()
        val saved = storageJson.decodeFromString(serializer, file.readText())
        assertEquals(accepted, RecoveryConversion.projectedSpecial(accepted.copy(version = 39), doc.pdfHash))
        val legacy = accepted.copy(version = 38)
        assertNull(RecoveryConversion.projectedSpecial(legacy, doc.pdfHash))
        val text = storageJson.encodeToString(serializer, saved.copy(record = assertNotNull(saved.record).copy(analysis = legacy)))
        file.writeText(text)
        val reopened = SpecialScheduleStore(root)
        assertEquals(legacy, reopened.records.getValue(examReturn).analysis)
        assertEquals(setOf(examReturn), reopened.displayableRecords().rejected)
        assertTrue(reopened.displayableRecords().records.isEmpty())
        assertFalse(RecoveryConversion.trustsAcquisitionCache(legacy, doc.pdfHash))
        assertEquals(text, file.readText())
        assertEquals(doc.pdfHash, reopened.savedURL(examReturn)?.readText())
        reopened.recordFailure(PDFParseError(PDFParseError.Code.ambiguous), examReturn)
        assertEquals(accepted.recovery, SpecialScheduleStore(root).records.getValue(examReturn).analysis.recovery)
        assertEquals(setOf(examReturn), SpecialScheduleStore(root).displayableRecords().rejected)
    }
}
