package jp.n624.takupoke.core.materials

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeParseAttempt
import jp.n624.takupoke.core.changes.ChangeParseError
import jp.n624.takupoke.core.changes.ChangeRowEdit
import jp.n624.takupoke.core.changes.acquire
import jp.n624.takupoke.core.changes.changeEditor
import jp.n624.takupoke.core.changes.exampleRows
import jp.n624.takupoke.core.changes.read
import jp.n624.takupoke.core.changes.reconcileChangeEdits
import jp.n624.takupoke.core.changes.record
import jp.n624.takupoke.core.changes.replacing
import jp.n624.takupoke.core.changes.saveChangeEditor
import jp.n624.takupoke.core.changes.workbook
import jp.n624.takupoke.core.common.MemoryDocumentStore
import jp.n624.takupoke.core.common.MemoryPreferences
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.storageJson
import jp.n624.takupoke.core.countdown.CountdownAutomatic
import jp.n624.takupoke.core.countdown.CountdownAvailability
import jp.n624.takupoke.core.countdown.CountdownClassSelection
import jp.n624.takupoke.core.countdown.CountdownExamMode
import jp.n624.takupoke.core.countdown.CountdownExamSources
import jp.n624.takupoke.core.countdown.CountdownInputs
import jp.n624.takupoke.core.countdown.CountdownLibrary
import jp.n624.takupoke.core.countdown.CountdownModel
import jp.n624.takupoke.core.countdown.CountdownPreferences
import jp.n624.takupoke.core.countdown.CountdownReminder
import jp.n624.takupoke.core.countdown.CountdownReminders
import jp.n624.takupoke.core.countdown.CountdownStore
import jp.n624.takupoke.core.countdown.FakeCountdownDelivery
import jp.n624.takupoke.core.countdown.countdownAvailability
import jp.n624.takupoke.core.materials.FileCheckRun.Outcome
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.recovery.RecoveryConversion
import jp.n624.takupoke.core.recovery.RecoveryEngine
import jp.n624.takupoke.core.recovery.RecoveryFixtures
import jp.n624.takupoke.core.recovery.RecoveryJobState
import jp.n624.takupoke.core.recovery.RecoveryPreview
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleLesson
import jp.n624.takupoke.core.special.SpecialScheduleRecord
import jp.n624.takupoke.core.special.SpecialScheduleScope
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.status.DataUpdateState
import jp.n624.takupoke.core.status.StatusPresentation.Tone
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest

/** Selecting, checking and removing files, from the provider to the saved state. All documents are invented. */
class SelectedFilesTest {
    private val root: File = Files.createTempDirectory("materials").toFile()
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val provider = FakeProvider()
    private val analyzer = FakeAnalyzer()
    private val preferences = MemoryPreferences()

    private class FakeProvider : SelectedFileProviding {
        val documents = ConcurrentHashMap<String, ByteArray>()
        val failures = ConcurrentHashMap<String, MaterialError>()
        val reads = AtomicInteger()
        val sweeps = ConcurrentLinkedQueue<Set<String>>()
        val permissions = CopyOnWriteArraySet<String>()
        val released = ConcurrentLinkedQueue<String>()

        @Volatile
        var beforeRead: (String) -> Unit = {}

        @Volatile
        var beforeRelease: (String) -> Unit = {}

        @Volatile
        var used: Set<String>? = null

        @Volatile
        var blocked: CountDownLatch? = null

        override fun copy(url: String, to: File, source: Source?, workbook: Boolean, control: AcquisitionControl): SelectedFileCopy {
            reads.incrementAndGet()
            beforeRead(url)
            blocked?.await(10, TimeUnit.SECONDS)
            failures[url]?.let { throw it }
            val bytes = documents[url] ?: throw MaterialError(MaterialError.Code.bookmarkUnresolved)
            val receipt = control.read(bytes.inputStream(), to, workbook)
            return SelectedFileCopy(if (workbook) "架空資料.xlsx" else "架空資料.pdf", receipt.count, receipt.digest, null)
        }

        override fun grant(url: String, name: String) = SourceGrant(url, name)

        override fun persistedGrants() = permissions.toSet()

        override fun takeGrant(url: String) {
            permissions.add(url)
        }

        override fun releaseGrant(url: String) {
            beforeRelease(url)
            permissions.remove(url)
            released.add(url)
        }

        override fun releaseGrants(used: () -> Set<String>) {
            super.releaseGrants(used)
            val kept = used()
            sweeps.add(kept)
            this.used = kept
        }
    }

    private class FakeAnalyzer : MaterialPDFAnalyzer {
        @Volatile
        var failure: PDFParseError? = null

        @Volatile
        var positionsAvailable = true

        @Volatile
        var beforeSpecial: () -> Unit = {}

        @Volatile
        var beforeTimetable: () -> Unit = {}

        override fun timetable(file: File, digest: String, name: String, check: () -> Unit): PDFAnalysis {
            beforeTimetable()
            failure?.let { throw it }
            val lesson = PDFLesson("3_1", 1, 1, TimetableLessonNames("架空科目A"), "架空科目A", 1)
            return PDFAnalysis(
                kind = MaterialKind.timetable, sourceDigest = digest, sourceName = name, parsedAt = Instant.now(), schoolYear = 2032,
                term = "前期", lessons = listOf(lesson), events = emptyList(), notices = emptyList(),
            )
        }

        override fun special(
            file: File,
            kind: SpecialScheduleKind,
            digest: String,
            name: String,
            check: () -> Unit,
        ): SpecialScheduleAnalysis {
            beforeSpecial()
            failure?.let { throw it }
            return if (kind == SpecialScheduleKind.exam) exam(digest, name) else examReturn(digest, name)
        }

        override fun returnPositions(file: File, lesson: SpecialScheduleLesson, digest: String, name: String, check: () -> Unit) =
            "positions of ${lesson.date}".takeIf { positionsAvailable }
    }

    private class QuietDocument(private val events: ObservationEvents) : SelectedFileObserving {
        override fun start() {
            events.registered(true)
            events.registrationEnded()
        }
        override fun stop() = Unit
        override fun refreshCompleted() = Unit
    }

    private class Registration : SelectedFileObserving {
        lateinit var events: ObservationEvents
        override fun start() = Unit
        override fun stop() = Unit
        override fun refreshCompleted() = Unit
    }

    private class Models(
        val files: FileServices, val materials: MaterialsModel, val specials: SpecialSchedulesModel, now: () -> Instant,
    ) {
        val center = FileCheckCenter(files, materials, specials, now)
    }

    private fun <T> onMain(body: suspend () -> T): T = runBlocking(main) { body() }

    private fun open(
        load: Boolean = true,
        year: () -> String = { "2032" },
        limits: FilePipeline.Limits = FilePipeline.Limits(retryDelay = 0.02),
        registration: Registration? = null,
        currentPeriod: () -> SchoolDataPeriod = { SchoolDataPeriod.current() },
        now: () -> Instant = Instant::now,
        removed: (SpecialScheduleKind) -> Unit = {},
    ): Models {
        val models = onMain {
            val files = FileServices(
                root, provider, analyzer, main = main, currentPeriod = currentPeriod,
                observe = { _, events -> registration?.also { it.events = events } ?: QuietDocument(events) },
                limits = limits, preferences = preferences,
            )
            Models(files, MaterialsModel(files, year), SpecialSchedulesModel(files, removed), now).also {
                if (load) {
                    it.materials.loadIfNeeded()
                    it.specials.loadIfNeeded()
                }
            }
        }
        models.settle()
        return models
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!onMain { condition() }) {
            check(System.nanoTime() < end) { "Timed out: $what" }
            Thread.sleep(10)
        }
    }

    private fun Models.settle() = waitFor("operations end") {
        !materials.state.value.busy && !specials.state.value.busy && files.pipeline.activeSources.isEmpty()
    }

    private fun Models.selectTimetable(text: String = "A") {
        provider.documents[TIMETABLE] = pdf(text)
        onMain { materials.selectFile(ScopedMaterialSelection(TIMETABLE), MaterialKind.timetable) }
        settle()
    }

    private fun Models.selectExam(text: String = "A", kind: SpecialScheduleKind = SpecialScheduleKind.exam) {
        provider.documents[EXAM] = pdf(text)
        onMain { specials.importPDF(ScopedMaterialSelection(EXAM), kind) }
        settle()
    }

    private fun Models.checkAll(): FileCheckRun {
        val id = assertNotNull(onMain { center.checkSelectedFiles() })
        waitFor("check") { !center.isRunning(id) }
        settle()
        return assertNotNull(onMain { center.run(id) })
    }

    private fun Models.timetableStatus() =
        FileStatusPresentation.material(materials.state.value.library, MaterialKind.timetable, 2032)

    @AfterTest
    fun cleanUp() {
        main.close()
        root.deleteRecursively()
    }

    @Test
    fun selectedFilesAreAnalyzedAndLoadedAgain() {
        val first = open()
        first.selectTimetable()
        assertEquals("${MaterialKind.timetable.title}を取得して解析しました。", first.materials.state.value.message)
        assertEquals(DataUpdateState.confirmed, first.timetableStatus().updateState)
        first.selectExam()

        val second = open()
        val state = second.materials.state.value
        assertTrue(state.ready)
        assertEquals("架空科目A", state.library.pdfAnalyses.getValue("timetable").lessons.single().names.subject)
        assertNotNull(state.analysisPDFURLs[MaterialKind.timetable])
        assertEquals(1, second.specials.state.value.scheduleAnalyses.size)
        waitFor("both grants protected") { provider.used == setOf(TIMETABLE, EXAM) }
    }

    private fun saveOldSpecial(kind: SpecialScheduleKind = SpecialScheduleKind.exam, at: Instant? = null): StoredSpecialSchedule {
        val file = root.resolve("${FileServices.SPECIALS}/${kind.name}.json")
        val saved = storageJson.decodeFromString(StoredSpecialSchedule.serializer(), file.readText())
        val source = assertNotNull(saved.source)
        val record = assertNotNull(saved.record)
        val old = saved.copy(
            source = source.copy(acquiredAt = at ?: source.acquiredAt, attemptParserVersion = 39),
            record = record.copy(acquiredAt = at ?: record.acquiredAt, analysis = record.analysis.copy(version = 39)),
        )
        file.writeText(storageJson.encodeToString(StoredSpecialSchedule.serializer(), old))
        return old
    }

    @Test
    fun missingExamClocksAreReadAgainAfterAFailedSaveButNotAfterAnUnreadablePdf() {
        val kind = SpecialScheduleKind.exam
        open().selectExam()
        val file = root.resolve("${FileServices.SPECIALS}/${kind.name}.json")
        val saved = storageJson.decodeFromString(StoredSpecialSchedule.serializer(), file.readText())
        val source = assertNotNull(saved.source)
        val record = assertNotNull(saved.record)
        val reads = AtomicInteger()
        analyzer.beforeSpecial = { reads.incrementAndGet() }
        for ((code, expected) in listOf(
            null to 1, PDFParseError.Code.storage to 1, PDFParseError.Code.cancelled to 1, PDFParseError.Code.unsupported to 0,
        )) {
            val old = saved.copy(
                source = source.copy(failure = code?.let { PDFParseError(it) }),
                record = record.copy(analysis = record.analysis.copy(consecutiveTimes = null)),
            )
            file.writeText(storageJson.encodeToString(StoredSpecialSchedule.serializer(), old))
            val next = open()
            reads.set(0)
            next.checkAll()
            val state = next.specials.state.value
            assertEquals(expected, reads.get(), "$code")
            val times = state.records.getValue(kind).analysis.consecutiveTimes
            assertEquals(if (expected == 1) emptyMap() else null, times, "$code")
        }
    }

    private fun recoveryPreview(id: String, digest: String, name: String): RecoveryPreview {
        val (document, result) = RecoveryFixtures.read(id)
        val fresh = document.copy(pdfHash = digest)
        val source = RecoveryFixtures.preview(document, result, SchoolDataPeriod(2026, 1)).source
        return RecoveryPreview(fresh, RecoveryEngine.run(fresh), source.copy(digest = digest, originalName = name))
    }

    @Test
    fun retryOfACurrentAcceptanceOffersRecoveryAgainOnlyForTheSelectedFile() {
        val first = open()
        first.selectTimetable()
        val library = MaterialLibrary(root.resolve(FileServices.MATERIALS))
        val record = library.state.records.single()
        val week = RecoveryConversion.timetable(recoveryPreview("week-plain", record.digest, record.originalName))
        library.savePDFAnalysis(week)
        val reads = AtomicInteger()
        analyzer.beforeTimetable = { reads.incrementAndGet() }
        val next = open()
        assertEquals(0, reads.get())
        for (failure in listOf(null, PDFParseError(PDFParseError.Code.unsupported))) {
            analyzer.failure = failure
            onMain { next.materials.analyzePDF(MaterialKind.timetable) }
            next.settle()
            val state = next.materials.state.value.library
            assertEquals(week, state.pdfAnalyses.values.single())
            assertEquals(RecoveryJobState.pending, state.pdfParseAttempts.values.single().recoveryJob?.state)
        }
        assertEquals(2, reads.get())
        analyzer.failure = null
        next.selectTimetable("B")
        val replacement = next.materials.state.value.library
        assertNull(replacement.pdfAnalyses.values.single().recovery)
        assertNull(replacement.pdfParseAttempts.values.single().recoveryJob)
    }

    @Test
    fun acceptedPdfsAreReadOnUpgradeAndManualRetryWithoutReplacingTheAcceptedLessons() {
        val kind = SpecialScheduleKind.examReturn
        val first = open()
        first.selectTimetable()
        first.selectExam(kind = kind)
        val library = MaterialLibrary(root.resolve(FileServices.MATERIALS))
        val record = library.state.records.single()
        val week = RecoveryConversion.timetable(recoveryPreview("week-plain", record.digest, record.originalName))
            .copy(version = PDFAnalysis.parserVersion - 1)
        library.savePDFAnalysis(week)
        val store = SpecialScheduleStore(root.resolve(FileServices.SPECIALS))
        val selected = store.sources.getValue(kind)
        store.saveAnalysis(RecoveryConversion.special(recoveryPreview("return-western", selected.digest, selected.originalName)))
        val special = assertNotNull(saveOldSpecial(kind).record).analysis
        val regularReads = AtomicInteger()
        val specialReads = AtomicInteger()
        analyzer.beforeTimetable = { regularReads.incrementAndGet() }
        analyzer.beforeSpecial = { specialReads.incrementAndGet() }
        val next = open()
        fun retained(count: Int) {
            assertEquals(count, regularReads.get())
            assertEquals(count, specialReads.get())
            val state = next.materials.state.value.library
            assertEquals(week, state.pdfAnalyses.values.single().copy(failedUpgradeVersion = null))
            assertEquals(special, next.specials.state.value.records.getValue(kind).analysis)
            assertEquals(RecoveryJobState.pending, state.pdfParseAttempts.values.single().recoveryJob?.state)
            assertEquals(RecoveryJobState.pending, next.specials.state.value.sources.getValue(kind).recoveryJob?.state)
        }
        retained(1)
        analyzer.failure = PDFParseError(PDFParseError.Code.unsupported)
        onMain { next.materials.analyzePDF(MaterialKind.timetable) }
        next.settle()
        onMain { next.specials.analyzePDF(kind) }
        next.settle()
        retained(2)
    }

    @Test
    fun localExamUpgradeKeepsTheAutomaticCandidateAndReservation() = checkExamUpgrade()

    @Test
    fun reopeningDuringACancelledExamUpgradeKeepsTheReservation() = checkExamUpgrade(Interruption.Background)

    @Test
    fun retryAfterRetentionWaitsForTheOldExamParser() = checkExamUpgrade(Interruption.Retention)

    @Test
    fun theReturnTimetableOpensWhileTheExamUpgradeKeepsItsReservation() =
        checkExamUpgrade(Interruption.Retention, withReturn = true)

    @Test
    fun cancellingAnExamUpgradeKeepsTheReservationUntilRetry() = checkExamUpgrade(Interruption.User)

    @Test
    fun cancellingADeferredExamUpgradeKeepsTheReservationUntilRetry() = checkExamUpgrade(Interruption.Deferred)

    @Test
    fun reanalyzingAfterCancellingADeferredExamUpgradeRestoresCountdowns() =
        checkExamUpgrade(Interruption.Retention, withReturn = true, afterCancel = AfterCancel.Reanalyze)

    @Test
    fun removingAfterCancellingADeferredExamUpgradeClearsTheReservation() =
        checkExamUpgrade(Interruption.Retention, withReturn = true, afterCancel = AfterCancel.Remove)

    @Test
    fun replacingAfterCancellingADeferredExamUpgradeWaitsForANewResult() =
        checkExamUpgrade(Interruption.Retention, withReturn = true, afterCancel = AfterCancel.Replace)

    @Test
    fun aFailedBackgroundRetryKeepsTheDeferredExamUpgrade() =
        checkExamUpgrade(Interruption.Retention, withReturn = true, afterCancel = AfterCancel.StoppedBySystem)

    @Test
    fun aStoppedExamUpgradeWaitsForExplicitRetryAndKeepsTheReservationOnFailure() =
        checkExamUpgrade(Interruption.Retention, withReturn = true, afterCancel = AfterCancel.Background)

    private enum class Interruption { Background, Retention, User, Deferred }
    private enum class AfterCancel { Reanalyze, Remove, Replace, Background, StoppedBySystem }

    private fun checkExamUpgrade(interrupt: Interruption? = null, withReturn: Boolean = false, afterCancel: AfterCancel? = null) {
        val first = open()
        first.selectExam()
        if (withReturn) first.selectExam(kind = SpecialScheduleKind.examReturn)
        val now = Instant.parse("2032-06-01T03:00:00Z")
        val record = first.specials.state.value.records.getValue(SpecialScheduleKind.exam).copy(acquiredAt = now)
        saveOldSpecial(at = now)
        provider.documents.clear()

        val documents = MemoryDocumentStore()
        val store = CountdownStore(documents, MemoryDocumentStore())
        val preferences = CountdownPreferences(notifications = true, reminders = listOf(CountdownReminder(1, 20, 0)))
        store.save(CountdownLibrary(automatic = CountdownAutomatic(true, CountdownExamMode.selectedClass, preferences)))
        val delivery = FakeCountdownDelivery()
        var alarm: Instant? = null
        val reminders = CountdownReminders(documents, delivery, { alarm = it }, { emptySet() }, root.resolve("receipt")) { now }
        var state = first.specials.state.value.copy(records = mapOf(SpecialScheduleKind.exam to record))
        val countdown = CountdownModel(store, reminders, delivery, {
            CountdownInputs(
                loadedPeriod = SchoolDataPeriod(2032, 1), selection = CountdownClassSelection(listOf("3_1"), false),
                exams = CountdownExamSources(MaterialLibraryState(), true, false, 2032, state.countdownAvailability, state.scheduleAnalyses),
            )
        }, main = main, now = { now })
        onMain { countdown.update() }
        val expected = assertNotNull(alarm)
        val next = open(load = false)
        val parsing = CountDownLatch(1)
        val resume = CountDownLatch(1)
        analyzer.beforeSpecial = {
            parsing.countDown()
            check(resume.await(10, TimeUnit.SECONDS))
        }
        try {
            val background = if (interrupt == Interruption.Background || interrupt == Interruption.Deferred) {
                next.files.scope.launch { next.specials.refreshInBackground() }
            } else null
            if (background == null) onMain { next.specials.loadIfNeeded() }
            assertTrue(parsing.await(5, TimeUnit.SECONDS))
            if (interrupt != null) {
                onMain {
                    if (background != null) background.cancelAndJoin()
                    if (interrupt == Interruption.Retention) {
                        next.specials.closeForRetention()
                        next.specials.resumeAfterRetention()
                    }
                    assertTrue(next.files.pipeline.isRecovering(Source.exam))
                    if (interrupt != Interruption.User) next.specials.loadIfNeeded()
                    if (interrupt == Interruption.User || interrupt == Interruption.Deferred) next.specials.cancelCurrentOperation()
                }
                waitFor("the interrupted operation ends") { !next.specials.state.value.busy }
                if (withReturn) {
                    val opened = next.specials.state.value
                    assertTrue(opened.ready && !opened.failed)
                    val kind = SpecialScheduleKind.examReturn
                    assertEquals(first.specials.state.value.records.getValue(kind), opened.records[kind])
                    if (afterCancel != null) onMain {
                        next.specials.cancelCurrentOperation(userInitiated = afterCancel != AfterCancel.StoppedBySystem)
                    }
                } else assertFalse(next.specials.state.value.ready)
            }
            state = next.specials.state.value
            onMain { countdown.update() }
            assertEquals(CountdownAvailability.loading, countdown.state.value.cards.single().availability)
            assertEquals(expected, alarm)
            if (interrupt == Interruption.User || interrupt == Interruption.Deferred) {
                assertTrue(state.failed && state.operation.lastOperationWasCancelled)
                onMain { next.specials.loadIfNeeded() }
            }
        } finally {
            resume.countDown()
        }
        if (afterCancel != null) {
            next.settle()
            val kind = SpecialScheduleKind.exam
            assertEquals(setOf(Source.exam), next.specials.state.value.operation.pendingUpgrades)
            when (afterCancel) {
                AfterCancel.Reanalyze -> onMain { next.specials.analyzePDF(kind) }
                AfterCancel.Remove -> onMain { next.specials.removeSelection(kind) }
                AfterCancel.Replace -> {
                    analyzer.failure = PDFParseError(PDFParseError.Code.unreadable)
                    next.selectExam("B")
                    assertEquals(setOf(Source.exam), next.specials.state.value.operation.pendingUpgrades)
                    analyzer.failure = null
                    next.selectExam("C")
                }
                AfterCancel.StoppedBySystem -> {
                    analyzer.failure = PDFParseError(PDFParseError.Code.storage)
                    assertFalse(onMain { next.specials.refreshInBackground() })
                    state = next.specials.state.value
                    assertEquals(PDFParseError.Code.storage, state.sources.getValue(kind).failure?.code)
                    assertEquals(setOf(Source.exam), state.operation.pendingUpgrades)
                    onMain { countdown.update() }
                    assertEquals(expected, alarm)
                    return
                }
                AfterCancel.Background -> {
                    val before = next.specials.state.value
                    analyzer.failure = PDFParseError(PDFParseError.Code.storage)
                    assertFalse(onMain { next.specials.refreshInBackground() })
                    state = next.specials.state.value
                    assertEquals(before.sources.getValue(kind), state.sources.getValue(kind))
                    assertEquals(before.records, state.records)
                    assertEquals(setOf(Source.exam), state.operation.pendingUpgrades)
                    assertFalse(state.operation.widgetReady)
                    onMain { countdown.update() }
                    assertEquals(expected, alarm)

                    // Only the explicit retry can reach the failing parser.
                    onMain { next.specials.loadIfNeeded() }
                    next.settle()
                    state = next.specials.state.value
                    assertEquals(PDFParseError.Code.storage, state.sources.getValue(kind).failure?.code)
                    assertEquals(setOf(Source.exam), state.operation.pendingUpgrades)
                    onMain { countdown.update() }
                    assertEquals(expected, alarm)
                    return
                }
            }
            next.settle()
            state = next.specials.state.value
            assertTrue(state.countdownAvailability.ready && state.operation.pendingUpgrades.isEmpty())
            onMain { countdown.update() }
            if (afterCancel == AfterCancel.Remove) {
                assertEquals(CountdownAvailability.noDocument, countdown.state.value.cards.single().availability)
                assertNull(alarm)
            } else {
                assertEquals(SpecialScheduleAnalysis.parserVersion, state.records.getValue(kind).analysis.version)
                if (afterCancel == AfterCancel.Reanalyze) {
                    assertEquals(CountdownAvailability.available, countdown.state.value.cards.single().availability)
                    assertEquals(expected, alarm)
                }
            }
            return
        }
        waitFor("the local exam upgrade resumes") { next.specials.state.value.countdownAvailability.ready }
        next.settle()
        state = next.specials.state.value
        onMain { countdown.update() }
        assertEquals(expected, alarm)
        assertEquals(LocalDate.of(2032, 6, 7), countdown.state.value.automaticCandidates.single().dates?.start)
        assertEquals(if (withReturn) 2 else 1, state.scheduleAnalyses.size)
        assertEquals(SpecialScheduleAnalysis.parserVersion, state.scheduleAnalyses.single { it.kind == SpecialScheduleKind.exam }.version)
        assertEquals(if (withReturn) 2 else 1, provider.reads.get())
        assertFalse(onMain { next.specials.refreshInBackground() })
        state = next.specials.state.value
        onMain { countdown.update() }
        assertEquals(CountdownAvailability.available, countdown.state.value.cards.single().availability)
        assertEquals(expected, alarm)
    }

    @Test
    fun stoppingTheFirstExamUpgradeKeepsBothSavedSchedulesUntilEachIsRequested() {
        val first = open()
        first.selectExam()
        first.selectExam(kind = SpecialScheduleKind.examReturn)
        val saved = SpecialScheduleKind.entries.associateWith { assertNotNull(saveOldSpecial(it).record) }
        val next = open(load = false)
        val model = next.specials
        val parses = AtomicInteger()
        val parsing = CountDownLatch(1)
        val resume = CountDownLatch(1)
        analyzer.beforeSpecial = {
            parses.incrementAndGet()
            parsing.countDown()
            check(resume.await(10, TimeUnit.SECONDS))
        }
        try {
            onMain { model.loadAutomatically() }
            assertTrue(parsing.await(5, TimeUnit.SECONDS))
            onMain { model.cancelCurrentOperation() }
            waitFor("the opening ends before the parser exits") { !model.state.value.busy }
            onMain { model.loadAutomatically() }
        } finally {
            resume.countDown()
        }
        next.settle()
        val stopped = model.state.value
        assertEquals(saved, stopped.records)
        assertEquals(saved.values.map { it.analysis }, stopped.scheduleAnalyses)
        assertEquals(setOf(Source.exam, Source.examReturn), stopped.operation.pendingUpgrades)
        assertTrue(stopped.availability.ready)
        assertFalse(stopped.operation.widgetReady)
        assertFalse(stopped.countdownAvailability.ready)
        next.assertExam()
        onMain {
            model.loadAutomatically()
            assertFalse(model.refreshInBackground())
            assertNotNull(model.checkForUpdates(SpecialScheduleKind.exam))
        }
        next.settle()
        next.assertExam()
        val checked = model.state.value
        assertEquals(SpecialScheduleAnalysis.parserVersion, checked.records.getValue(SpecialScheduleKind.exam).analysis.version)
        assertEquals(setOf(Source.examReturn), checked.operation.pendingUpgrades)
        assertTrue(checked.countdownAvailability.ready)
        assertFalse(checked.operation.widgetReady)
        onMain {
            model.loadAutomatically()
            model.setFileMonitoring(true)
        }
        waitFor("both registration checks are delivered") {
            next.files.diagnostics.snapshot.entries.count { it.step == FileRefreshDiagnostics.Step.delivered } >= 2
        }
        next.settle()
        onMain { model.setFileMonitoring(false) }
        assertEquals(2, parses.get())
        val kind = SpecialScheduleKind.examReturn
        assertEquals(saved.getValue(kind), model.state.value.records.getValue(kind))
        onMain { model.analyzePDF(kind) }
        next.settle()
        val result = model.state.value
        assertTrue(result.operation.widgetReady)
        assertTrue(result.operation.pendingUpgrades.isEmpty())
        assertEquals(3, parses.get())
        assertEquals(2, result.scheduleAnalyses.size)
        next.assertExam()
        val returned = result.records.getValue(kind).analysis
        assertEquals(SpecialScheduleAnalysis.parserVersion, returned.version)
        assertEquals((1..8).toSet(), returned.periodTimes.keys)
        assertEquals(listOf(SpecialScheduleLesson("2032-06-07", "3_1", 1, 1, 1, null, listOf("架空科目A"), 1)), returned.lessons)
    }

    @Test
    fun stoppingABackgroundTimetableOpeningSurvivesYearAndForegroundChangesUntilRestart() =
        interruptTimetableUpgrade(Interruption.User)

    @Test
    fun stoppingTheQueuedTimetableUpgradeSurvivesTheOldParsersExit() =
        interruptTimetableUpgrade(Interruption.Deferred)

    @Test
    fun aSystemInterruptionResumesTheQueuedTimetableUpgrade() =
        interruptTimetableUpgrade(Interruption.Background)

    private fun interruptTimetableUpgrade(interruption: Interruption) {
        open().selectTimetable()
        val library = storedWorkbook()
        val saved = library.state.pdfAnalyses.values.single().copy(version = 34)
        library.persist(library.state.copy(pdfAnalyses = mapOf("timetable" to saved)))
        val next = open(load = false)
        val model = next.materials
        val parsing = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val parses = AtomicInteger()
        analyzer.beforeTimetable = {
            parses.incrementAndGet()
            parsing.countDown()
            check(resume.await(10, TimeUnit.SECONDS))
        }
        val background = next.files.scope.launch { model.refreshInBackground() }
        try {
            assertTrue(parsing.await(5, TimeUnit.SECONDS))
            if (interruption == Interruption.User) {
                onMain {
                    model.cancelCurrentOperation()
                    background.join()
                }
            } else {
                onMain {
                    background.cancelAndJoin()
                    model.loadAutomatically()
                }
                waitFor("the upgrade waits for the old parser") { !model.state.value.busy }
                assertEquals(setOf(Source.timetable), model.state.value.operation.pendingUpgrades)
                assertTrue(next.files.pipeline.isRecovering(Source.timetable))
                if (interruption == Interruption.Deferred) onMain { model.cancelCurrentOperation() }
            }
            onMain {
                model.resumePostponedUpgrade()
                model.loadAutomatically()
            }
        } finally {
            resume.countDown()
        }
        if (interruption == Interruption.Background) {
            waitFor("the automatic retry finishes") { model.state.value.operation.widgetReady }
            next.settle()
            next.assertTimetable()
            assertEquals(2, parses.get())
            assertEquals(PDFAnalysis.parserVersion, model.state.value.library.pdfAnalyses.values.single().version)
            assertEquals(1, provider.reads.get())
            return
        }
        next.settle()
        assertFalse(onMain { model.refreshInBackground() })
        assertEquals(saved, model.state.value.library.pdfAnalyses.values.single())
        assertTrue(model.state.value.operation.savedFilesAvailable)
        assertFalse(model.state.value.operation.widgetReady)
        next.assertTimetable()
        assertEquals(1, parses.get())
        assertEquals(1, provider.reads.get())
        val restarted = open()
        restarted.assertTimetable()
        assertEquals(2, parses.get())
        assertEquals(PDFAnalysis.parserVersion, restarted.materials.state.value.library.pdfAnalyses.values.single().version)
        assertTrue(restarted.materials.state.value.operation.widgetReady)
    }

    @Test
    fun coldBackgroundCheckUpgradesLocalFilesAndKeepsWorkbookCorrections() {
        val first = open()
        first.selectTimetable()
        first.selectExam()
        first.selectExam(kind = SpecialScheduleKind.examReturn)
        val changes = "content://example/changes"
        provider.documents[changes] = workbook(exampleRows).read { it.readBytes() }
        val model = first.materials
        onMain { model.selectFile(ScopedMaterialSelection(changes), MaterialKind.changes) }
        first.settle()
        onMain { model.openChangeEditor() }
        first.settle()
        val preview = assertNotNull(model.state.value.changePreview)
        val edit = ChangeRowEdit(values = mapOf(0 to "2"))
        assertNull(onMain { model.savePersonalChanges(preview, assertNotNull(preview.editor), mapOf(2 to edit)) })
        first.settle()
        val library = MaterialLibrary(root.resolve(FileServices.MATERIALS))
        val before = library.state
        val workbook = assertNotNull(before.changeAnalysis)
        assertEquals("2_ZZ", workbook.records.first().className)
        library.persist(before.copy(
            pdfAnalyses = before.pdfAnalyses.mapValues { it.value.copy(version = 34) },
            changeAnalysis = workbook.copy(version = 17),
            changeParseAttempt = before.changeParseAttempt?.copy(parserVersion = 17),
        ))
        for (kind in SpecialScheduleKind.entries) saveOldSpecial(kind)
        provider.documents.clear()
        val next = open(load = false)
        onMain {
            assertFalse(next.materials.refreshInBackground())
            assertFalse(next.specials.refreshInBackground())
        }
        val after = next.materials.state.value.library
        assertEquals(PDFAnalysis.parserVersion, after.pdfAnalyses.values.single().version)
        assertEquals(ChangeAnalysis.parserVersion, after.changeAnalysis?.version)
        assertEquals("2_ZZ", after.changeAnalysis?.records?.first()?.className)
        val source = assertNotNull(after.record(MaterialKind.changes)?.source)
        assertEquals(before.record(MaterialKind.changes)?.source?.selectionID, source.selectionID)
        assertEquals(edit.values, source.personalChanges?.rows?.entries?.single()?.edit?.values)
        val specials = next.specials.state.value.scheduleAnalyses
        assertEquals(2, specials.size)
        assertTrue(specials.all { it.version == SpecialScheduleAnalysis.parserVersion })
    }

    @Test
    fun missingExamCopyKeepsTheAcceptedLessonsAndReservation() = checkUnavailableExamCopy(missing = true)

    @Test
    fun damagedExamCopyKeepsTheAcceptedLessonsAndReservation() = checkUnavailableExamCopy(missing = false)

    private fun checkUnavailableExamCopy(missing: Boolean) {
        val now = Instant.parse("2032-06-01T03:00:00Z")
        val kind = SpecialScheduleKind.exam
        fun openFiles() = open(currentPeriod = { SchoolDataPeriod.current(now) }, now = { now })
        val first = openFiles()
        first.selectExam()
        val accepted = first.specials.state.value.records.getValue(kind).copy(acquiredAt = now)
        val old = assertNotNull(saveOldSpecial(at = now).record)
        val documents = MemoryDocumentStore()
        val store = CountdownStore(documents, MemoryDocumentStore())
        val preferences = CountdownPreferences(notifications = true, reminders = listOf(CountdownReminder(1, 20, 0)))
        store.save(CountdownLibrary(automatic = CountdownAutomatic(true, CountdownExamMode.selectedClass, preferences)))
        val delivery = FakeCountdownDelivery()
        var alarm: Instant? = null
        val reminders = CountdownReminders(documents, delivery, { alarm = it }, { emptySet() }, root.resolve("receipt")) { now }
        var state = first.specials.state.value.copy(records = mapOf(kind to accepted))
        val countdown = CountdownModel(store, reminders, delivery, {
            CountdownInputs(
                loadedPeriod = SchoolDataPeriod.current(now), selection = CountdownClassSelection(listOf("3_1"), false),
                exams = CountdownExamSources(MaterialLibraryState(), true, false, 2032, state.countdownAvailability, state.scheduleAnalyses),
            )
        }, main = main, now = { now })
        onMain { countdown.update() }
        val target = countdown.state.value.cards.single().noticeTarget
        val expected = Instant.parse("2032-06-06T11:00:00Z")
        assertEquals(expected, alarm)

        provider.documents.clear()
        val file = state.urls.getValue(kind)
        if (missing) check(file.delete()) else file.writeBytes(pdf("B"))
        val reopened = openFiles()
        state = reopened.specials.state.value
        assertEquals(old, state.records[kind])
        assertEquals((1..6).toSet(), state.scheduleAnalyses.single().periodTimes.keys)
        assertEquals(listOf(Triple("2032-06-07", 1, "架空科目A")), state.scheduleAnalyses.single().lessons.map {
            Triple(it.date, it.period, it.subject)
        })
        if (missing) {
            assertNull(state.urls[kind])
            assertNull(state.analysisPDFURLs[kind])
        }
        onMain { countdown.update() }
        val card = countdown.state.value.automaticCandidates.single()
        assertEquals(CountdownAvailability.previousResult, card.availability)
        assertEquals(target, card.noticeTarget)
        assertEquals(listOf("架空科目A"), card.classSubjects)
        assertEquals(expected, alarm)

        // Dates that cannot be read now do not mean that the exams are gone. Only an expired record stops the alarm.
        fun reject(record: SpecialScheduleRecord, reason: CountdownAvailability, kept: Instant? = null) {
            state = reopened.specials.state.value
            onMain { countdown.update() }
            assertEquals(expected, alarm)
            state = state.copy(records = mapOf(kind to record), scheduleAnalyses = listOf(record.analysis))
            onMain { countdown.update() }
            assertEquals(reason, countdown.state.value.cards.single().availability)
            assertEquals(kept, alarm)
        }
        reject(old.copy(digest = "other"), CountdownAvailability.analysisFailed, kept = expected)
        reject(old.copy(analysis = old.analysis.copy(version = 34)), CountdownAvailability.analysisFailed, kept = expected)
        val future = old.analysis.copy(version = SpecialScheduleAnalysis.parserVersion + 1)
        reject(old.copy(analysis = future), CountdownAvailability.analysisFailed, kept = expected)
        reject(old.copy(acquiredAt = Instant.parse("2032-03-31T03:00:00Z")), CountdownAvailability.expired)
        state = reopened.specials.state.value
        onMain { countdown.update() }
        assertEquals(expected, alarm)
        onMain { reopened.specials.removeSelection(kind) }
        reopened.settle()
        state = reopened.specials.state.value
        onMain { countdown.update() }
        assertEquals(CountdownAvailability.noDocument, countdown.state.value.cards.single().availability)
        assertNull(alarm)
    }

    @Test
    fun wrongLocalBytesCannotUpgradeAnExamRecord() {
        val first = open()
        first.selectExam()
        first.selectExam(kind = SpecialScheduleKind.examReturn)
        val old = saveOldSpecial()
        saveOldSpecial(SpecialScheduleKind.examReturn)
        first.specials.state.value.urls.getValue(SpecialScheduleKind.exam).writeBytes(pdf("B"))
        provider.documents.clear()
        val records = open().specials.state.value.records
        assertEquals(old.record, records[SpecialScheduleKind.exam])
        assertEquals(SpecialScheduleAnalysis.parserVersion, records[SpecialScheduleKind.examReturn]?.analysis?.version)
    }

    @Test
    fun aDamagedReselectionWithTheSameDigestKeepsTheAcceptedExamCopy() {
        val first = open()
        first.selectExam()
        analyzer.failure = PDFParseError(PDFParseError.Code.unreadable)
        first.selectExam()
        analyzer.failure = null
        val old = saveOldSpecial()
        val source = assertNotNull(old.source)
        val record = assertNotNull(old.record)
        assertEquals(record.digest, source.digest)
        assertFalse(record.storedName == source.storedName)
        first.specials.state.value.urls.getValue(SpecialScheduleKind.exam).writeBytes(pdf("B"))
        provider.documents.clear()

        val state = open().specials.state.value
        val upgraded = state.records.getValue(SpecialScheduleKind.exam)
        assertEquals(SpecialScheduleAnalysis.parserVersion, upgraded.analysis.version)
        assertEquals(record.storedName, upgraded.storedName)
        assertEquals(source, state.sources[SpecialScheduleKind.exam])
        assertEquals(PDFParseError.Code.unreadable, source.failure?.code)
        assertEquals(2, provider.reads.get())
    }

    @Test
    fun upgradeOfLastGoodPdfsDoesNotReplaceTheNewerFailedSelections() {
        val first = open()
        first.selectTimetable()
        first.selectExam()
        analyzer.failure = PDFParseError(PDFParseError.Code.unsupported)
        first.selectTimetable("B")
        first.selectExam("B")
        analyzer.failure = null
        provider.documents.clear()
        val library = MaterialLibrary(root.resolve(FileServices.MATERIALS))
        val before = library.state
        library.persist(before.copy(pdfAnalyses = before.pdfAnalyses.mapValues { it.value.copy(version = 34) }))
        val saved = saveOldSpecial()
        val record = assertNotNull(saved.record)
        val next = open()
        val regular = next.materials.state.value
        assertEquals(PDFAnalysis.parserVersion, regular.library.pdfAnalyses.values.single().version)
        assertEquals(before.records, regular.library.records)
        assertEquals(PDFParseError.Code.unsupported, regular.library.pdfParseAttempts.values.single().failure?.code)
        assertEquals(first.materials.state.value.analysisPDFURLs, regular.analysisPDFURLs)
        val special = next.specials.state.value
        assertEquals(SpecialScheduleAnalysis.parserVersion, special.scheduleAnalyses.single().version)
        assertEquals(record.digest, special.records.values.single().digest)
        assertEquals(saved.source?.digest, special.sources.values.single().digest)
        assertEquals(PDFParseError.Code.unsupported, special.sources.values.single().failure?.code)
    }

    @Test
    fun failedUpgradesOfPreviousPdfsAreRememberedSeparatelyFromTheSelection() {
        val first = open()
        first.selectTimetable()
        for (kind in SpecialScheduleKind.entries) first.selectExam(kind = kind)
        analyzer.failure = PDFParseError(PDFParseError.Code.unsupported)
        first.selectTimetable("B")
        for (kind in SpecialScheduleKind.entries) first.selectExam("B", kind)
        val library = MaterialLibrary(root.resolve(FileServices.MATERIALS))
        val before = library.state
        library.persist(before.copy(pdfAnalyses = before.pdfAnalyses.mapValues { it.value.copy(version = 34) }))
        val sources = SpecialScheduleKind.entries.associateWith { assertNotNull(saveOldSpecial(it).source) }

        val regular = AtomicInteger()
        val special = AtomicInteger()
        analyzer.beforeTimetable = { regular.incrementAndGet() }
        analyzer.beforeSpecial = { special.incrementAndGet() }
        analyzer.failure = PDFParseError(PDFParseError.Code.storage)
        open()
        analyzer.failure = PDFParseError(PDFParseError.Code.ambiguous)
        open()
        assertEquals(2, regular.get())
        assertEquals(4, special.get())

        analyzer.failure = null
        val next = open()
        assertEquals(2, regular.get())
        assertEquals(4, special.get())
        assertEquals(before.pdfParseAttempts, next.materials.state.value.library.pdfParseAttempts)
        assertEquals(sources, next.specials.state.value.sources)
        onMain { next.materials.analyzePDF(MaterialKind.timetable) }
        next.settle()
        onMain { next.specials.analyzePDF(SpecialScheduleKind.exam) }
        next.settle()
        next.selectExam("C", SpecialScheduleKind.examReturn)
        assertEquals(3, regular.get())
        assertEquals(6, special.get())
    }

    @Test
    fun checksTellUnchangedFromChangedFiles() {
        val models = open()
        models.selectTimetable()
        models.selectExam()
        val generation = models.materials.state.value.scheduleGeneration

        assertEquals("2ファイルを確認しました。変更はありません。", models.checkAll().resultMessage)
        assertEquals(generation, models.materials.state.value.scheduleGeneration)

        provider.documents[EXAM] = pdf("B")
        onMain { models.center.check(Source.exam) }
        waitFor("single check") { models.center.state.value.singleFiles[Source.exam]?.isFinished == true }
        assertEquals("1ファイルを更新しました。", models.center.state.value.singleFiles[Source.exam]?.resultMessage)
    }

    private val workbookUrl = "content://example/editions"
    private val header = listOf("学 年", "学科・クラス", "月日", "時限", "変更後")
    private val lessonA = listOf("3", "ZZ", "2032/6/4", "1", "架空科目A")
    private val lessonB = listOf("3", "ZZ", "2032/6/4", "2", "架空科目B")
    private val lessonC = listOf("3", "ZZ", "2032/6/4", "3", "架空科目C")
    private val repeatedHeader = listOf(header, lessonC, header, lessonA, lessonB)
    private val correction = ChangeRowEdit(values = mapOf(4 to "架空科目X"))
    private val exclusion = ChangeRowEdit(excluded = true)
    private val oldCorrection = ChangeRowEdit(values = mapOf(4 to "架空科目Y"))

    private fun Models.refreshWorkbook(rows: List<List<String>>) {
        provider.documents[workbookUrl] = workbook(rows).read { it.readBytes() }
        onMain { materials.refresh(MaterialKind.changes) }
        settle()
    }

    private fun storedWorkbook() = MaterialLibrary(root.resolve(FileServices.MATERIALS))

    private fun MaterialLibrary.assertWorkbook(
        headerRow: Int,
        edits: Map<Int, ChangeRowEdit>,
        vararg lessons: Triple<Int, String, String>,
    ) {
        val analysis = assertNotNull(state.changeAnalysis)
        assertEquals(lessons.toList(), analysis.scheduleRecords.map {
            assertEquals("2032-06-04", it.changeDate)
            assertEquals("3_ZZ", it.displayClassName)
            Triple(assertNotNull(it.sourceRow), it.period, it.afterSubject)
        })
        assertEquals(edits.filterValues { it.excluded }.keys.sorted(), state.excludedChangeRows(2032))
        val view = changeEditor(2032)
        assertEquals(headerRow, view.table.headerRow)
        assertFalse(view.requiresLayoutConfirmation)
        assertEquals(emptySet(), view.conflicts)
        assertEquals(edits, view.edits)
        assertEquals(listOf(Triple(4, lessonC, oldCorrection)), view.previous.map { Triple(it.row, it.original.values, it.edit) })
        assertEquals(record.digest, analysis.sourceDigest)
        assertNull(state.changeParseAttempt?.failure)
    }

    private fun awaitingHeader(rows: List<List<String>>): Models {
        val models = open()
        val model = models.materials
        provider.documents[workbookUrl] = workbook(listOf(header, lessonA, lessonB, lessonC)).read { it.readBytes() }
        onMain { model.selectFile(ScopedMaterialSelection(workbookUrl), MaterialKind.changes) }
        models.settle()
        onMain { model.openChangeEditor() }
        models.settle()
        val preview = assertNotNull(model.state.value.changePreview)
        val active = mapOf(2 to correction, 3 to exclusion)
        assertNull(onMain { model.savePersonalChanges(preview, assertNotNull(preview.editor), active + (4 to oldCorrection)) })
        models.settle()

        // Only C has already moved to history in a confirmed edition.
        models.refreshWorkbook(listOf(header, lessonA, lessonB))
        val accepted = storedWorkbook()
        accepted.assertWorkbook(1, active, Triple(2, "1", "架空科目X"))
        models.refreshWorkbook(rows)
        val waiting = storedWorkbook()
        assertEquals(ChangeParseError.Code.staleConfirmation, waiting.state.changeParseAttempt?.failure?.code)
        assertEquals(accepted.state.changeAnalysis, waiting.state.changeAnalysis)
        assertTrue(waiting.changeEditor(2032).requiresLayoutConfirmation)
        return models
    }

    private fun Models.confirmHeader(row: Int, extra: Map<Int, ChangeRowEdit> = emptyMap()) {
        onMain { materials.openChangeEditor() }
        settle()
        val suggested = assertNotNull(materials.state.value.changePreview?.editor)
        assertTrue(suggested.requiresLayoutConfirmation)
        assertEquals(1, suggested.table.headerRow)
        if (row != suggested.table.headerRow) {
            onMain { materials.openChangeEditor(suggested.table.sheet, row) }
            settle()
        }
        val preview = assertNotNull(materials.state.value.changePreview)
        val view = assertNotNull(preview.editor)
        assertEquals(row, view.table.headerRow)
        val confirmed = view.copy(requiresLayoutConfirmation = false)
        assertNull(onMain { materials.savePersonalChanges(preview, confirmed, view.edits + extra) })
        settle()
    }

    private fun assertTwoLessons(year: Int) {
        val analysis = assertNotNull(storedWorkbook().state.changeAnalysis)
        assertEquals(year, analysis.defaultYear)
        assertEquals(
            listOf(Triple("$year-06-04", listOf(1), "架空科目A"), Triple("$year-06-04", listOf(2), "架空科目B")),
            analysis.scheduleRecords.map { Triple(it.changeDate, assertNotNull(it.detailPeriods), it.afterSubject) },
        )
        assertTrue(analysis.pendingTargets.isEmpty())
    }

    @Test
    fun anUnchangedWorkbookWithoutPersonalSettingsRetriesAnOldConfirmationFailure() {
        val first = open()
        provider.documents[workbookUrl] = workbook(listOf(header, lessonA, lessonB)).read { it.readBytes() }
        onMain { first.materials.selectFile(ScopedMaterialSelection(workbookUrl), MaterialKind.changes) }
        first.settle()
        val library = storedWorkbook()
        assertNull(library.record.source.personalChanges)
        library.persist(library.state.copy(changeAnalysis = null))
        library.recordParseFailure(ChangeParseError(ChangeParseError.Code.staleConfirmation), 2032)
        val models = open()
        assertEquals(Outcome.Reanalyzed, models.checkAll().outcome(Source.changes))
        assertTwoLessons(2032)
        assertNull(storedWorkbook().state.changeParseAttempt?.failure)
        assertEquals(Outcome.Unchanged, models.checkAll().outcome(Source.changes))
    }

    @Test
    fun manualAndAutomaticChecksWaitForAllYearDraftsAndUseTheCommittedYear() {
        val year = AtomicReference("2032")
        val registration = Registration()
        val models = open(year = year::get, registration = registration)
        val model = models.materials
        val rows = listOf(header, lessonA, lessonB).replacing(1, 2, "6/4").replacing(2, 2, "6/4")
        provider.documents[workbookUrl] = workbook(rows).read { it.readBytes() }
        onMain { model.selectFile(ScopedMaterialSelection(workbookUrl), MaterialKind.changes) }
        models.settle()
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        onMain {
            model.setFileMonitoring(true)
            models.center.check(Source.changes)
            registration.events.registered(true)
            model.setSchoolYearEditing(first, true)
            model.setSchoolYearEditing(second, true)
            registration.events.registrationEnded()
        }
        waitFor("automatic request") {
            models.files.diagnostics.snapshot.entries.any { it.step == FileRefreshDiagnostics.Step.delivered }
        }
        onMain {
            year.set("2033")
            model.setSchoolYearEditing(first, false)
            assertFalse(model.state.value.busy)
            assertEquals(1, provider.reads.get())
            model.setSchoolYearEditing(second, false)
        }
        waitFor("both deferred checks") {
            provider.reads.get() == 3 && models.center.state.value.singleFiles[Source.changes]?.isFinished == true
        }
        models.settle()
        assertEquals(Outcome.Reanalyzed, models.center.state.value.singleFiles[Source.changes]?.outcome(Source.changes))
        assertTwoLessons(2033)
        assertEquals(3, provider.reads.get())
    }

    @Test
    fun abandoningOrClearingTheYearResumesWorkbookChecksWithoutBlockingTheTimetable() {
        val year = AtomicReference("2032")
        val models = open(year = year::get)
        val model = models.materials
        models.selectTimetable()
        val rows = listOf(header, lessonA, lessonB).replacing(1, 2, "6/4").replacing(2, 2, "6/4")
        provider.documents[workbookUrl] = workbook(rows).read { it.readBytes() }
        onMain { model.selectFile(ScopedMaterialSelection(workbookUrl), MaterialKind.changes) }
        models.settle()
        for (clear in listOf(false, true)) {
            val before = provider.reads.get()
            val editor = UUID.randomUUID()
            val id = onMain {
                model.setSchoolYearEditing(editor, true)
                assertNotNull(models.center.checkSelectedFiles())
            }
            waitFor("PDF checked") { models.center.run(id)?.outcome(Source.timetable) == Outcome.Unchanged }
            assertEquals(Outcome.WaitingForPrevious, models.center.run(id)?.outcome(Source.changes))
            assertEquals(before + 1, provider.reads.get())
            onMain {
                if (clear) year.set("")
                model.setSchoolYearEditing(editor, false)
            }
            waitFor("workbook checked") { !models.center.isRunning(id) }
            models.settle()
            val expectedYear = assertNotNull(model.automaticChangeSchoolYear)
            val expected = if (expectedYear == 2032) Outcome.Unchanged else Outcome.Reanalyzed
            assertEquals(expected, models.center.run(id)?.outcome(Source.changes))
            assertEquals(before + 2, provider.reads.get())
            assertTwoLessons(expectedYear)
        }
    }

    @Test
    fun unchangedChecksKeepThePendingHeaderWithoutParsingAgain() {
        val models = awaitingHeader(repeatedHeader)
        val waiting = storedWorkbook()
        val edits = assertNotNull(waiting.record.source.personalChanges)
        val diagnostics = models.files.diagnostics
        diagnostics.clear()
        fun analyses() = diagnostics.snapshot.entries.count {
            it.source == Source.changes && it.stage == FilePipeline.Stage.parsing
        }
        repeat(2) {
            assertEquals(FileCheckRun.Outcome.Unchanged, models.checkAll().outcome(Source.changes))
            assertEquals(0, analyses())
            val saved = storedWorkbook()
            assertEquals(waiting.state.changeParseAttempt, saved.state.changeParseAttempt)
            assertEquals(waiting.state.changeAnalysis, saved.state.changeAnalysis)
            assertEquals(edits, saved.record.source.personalChanges)
            assertTrue(models.materials.canPreviewChanges)
        }
        assertTrue(storedWorkbook().changeEditor(2032).requiresLayoutConfirmation)

        provider.documents[workbookUrl] = workbook(listOf(header, lessonB, lessonA, lessonC)).read { it.readBytes() }
        assertEquals(FileCheckRun.Outcome.Updated, models.checkAll().outcome(Source.changes))
        assertEquals(1, analyses())
        storedWorkbook().assertWorkbook(
            1, mapOf(2 to exclusion, 3 to correction),
            Triple(3, "1", "架空科目X"), Triple(4, "3", "架空科目C"),
        )
    }

    @Test
    fun confirmingTheSuggestedHeaderKeepsEditsAndHistory() {
        val models = awaitingHeader(repeatedHeader)
        models.confirmHeader(1, mapOf(3 to exclusion))
        storedWorkbook().assertWorkbook(
            1, mapOf(3 to exclusion, 4 to correction, 5 to exclusion),
            Triple(2, "3", "架空科目C"), Triple(4, "1", "架空科目X"),
        )
    }

    @Test
    fun choosingTheSecondHeaderKeepsEditsBelowIt() {
        val models = awaitingHeader(repeatedHeader)
        models.confirmHeader(3)
        storedWorkbook().assertWorkbook(3, mapOf(4 to correction, 5 to exclusion), Triple(4, "1", "架空科目X"))
    }

    private fun checkNextEdition(intermediate: List<List<String>>) {
        awaitingHeader(intermediate).refreshWorkbook(listOf(header, lessonB, lessonA, lessonC))
        storedWorkbook().assertWorkbook(
            1, mapOf(2 to exclusion, 3 to correction),
            Triple(3, "1", "架空科目X"), Triple(4, "3", "架空科目C"),
        )
    }

    @Test
    fun editsSurviveAnUnconfirmedRepeatedHeaderWithUniqueRows() = checkNextEdition(repeatedHeader)

    @Test
    fun anUnconfirmedHeadingChangeDoesNotRetireEditsBeforeTheNextEdition() =
        checkNextEdition(listOf(header, lessonA, lessonB).replacing(0, 3, "校時"))

    @Test
    fun aDuplicateAboveAnUnconfirmedHeaderDoesNotBlockTheNextEdition() =
        checkNextEdition(listOf(header, lessonA, header, lessonA, lessonB))

    @Test
    fun workbookUpgradeWithdrawsOnlyUnambiguousLegacyResets() {
        val library = storedWorkbook()
        val headings = header + "備考"
        val literal = "架空科目B | 備考:架空メモ"
        val joined = lessonB.dropLast(1) + literal
        val split = lessonB + "架空メモ"
        val pending = lessonA.toMutableList().also { it[1] = "全" }
        val first = library.acquire(workbook(listOf(headings, joined, lessonC)))
        val period = ChangeRowEdit(values = mapOf(3 to "1"))
        library.saveChangeEditor(
            library.changeEditor(2032), 2032, first.selectionIdentity, first.digest, mapOf(2 to period, 3 to period), true,
        )
        val second = library.acquire(workbook(listOf(headings, pending, split, lessonC)))
        library.saveChangeEditor(library.changeEditor(2032), 2032, second.selectionIdentity, second.digest, emptyMap(), false)
        val analysis = assertNotNull(library.state.changeAnalysis)
        val retained = analysis.retainedRecords.single()
        val legacy = analysis.copy(
            version = 17, records = analysis.records.map { it.copy(originalRowFingerprint = null) },
            retainedEditions = listOf(retained.copy(
                parserVersion = 17, records = retained.records.map { it.copy(originalRowFingerprint = null) },
            )),
        )
        val attempt = assertNotNull(library.state.changeParseAttempt).copy(parserVersion = 17)
        library.persist(library.state.copy(changeAnalysis = legacy, changeParseAttempt = attempt))

        val upgraded = assertNotNull(open().materials.state.value.library.changeAnalysis)
        assertEquals(ChangeAnalysis.parserVersion, upgraded.version)
        assertTrue(upgraded.records.all { it.originalRowFingerprint != null })
        val lessons = upgraded.scheduleRecords.map { it.afterSubject to it.period }
        assertEquals(listOf(literal to "1", "架空科目B" to "2", "架空科目C" to "3"), lessons)
    }

    @Test
    fun storedWorkbookRecoveryDoesNotConfirmALegacyHeaderMismatch() {
        val year = 2032
        val edits = storeLegacyHeaderMismatch(year)
        val saved = MaterialLibrary(File(root, FileServices.MATERIALS))
        val accepted = saved.state.changeAnalysis
        val legacy = saved.record.source.personalChanges

        val model = open().materials
        val recovered = model.state.value.library
        assertEquals(ChangeAnalysis.parserVersion, recovered.changeParseAttempt?.parserVersion)
        assertEquals(ChangeParseError(ChangeParseError.Code.staleConfirmation), recovered.changeParseAttempt?.failure)
        assertEquals(accepted, recovered.changeAnalysis)
        assertEquals(legacy, recovered.record(MaterialKind.changes)?.source?.personalChanges)
        assertEquals(recovered.changeParseAttempt, open().materials.state.value.library.changeParseAttempt)
        val reopened = MaterialLibrary(File(root, FileServices.MATERIALS)).changeEditor(year)
        assertTrue(reopened.requiresLayoutConfirmation)
        assertEquals(edits, reopened.edits)
    }

    @Test
    fun aDelayedWorkbookUpgradeThatNeedsAHeaderConfirmationStillOpensTheEditor() {
        val models = open()
        val model = models.materials
        val url = "content://example/changes"
        provider.documents[url] = workbook(exampleRows).read { it.readBytes() }
        onMain { model.selectFile(ScopedMaterialSelection(url), MaterialKind.changes) }
        models.settle()
        val resume = CountDownLatch(1)
        provider.beforeRead = { resume.await(10, TimeUnit.SECONDS) }
        var edits = emptyMap<Int, ChangeRowEdit>()
        try {
            onMain { model.refresh(MaterialKind.changes) }
            waitFor("the workbook refresh starts") { provider.reads.get() == 2 }
            onMain { model.closeForRetention() }
            edits = storeLegacyHeaderMismatch(2032)
            onMain {
                model.resumeAfterRetention()
                model.loadIfNeeded()
            }
            waitFor("the upgrade waits for the old refresh") { !model.state.value.busy }
            assertFalse(model.state.value.ready)
            assertTrue(models.files.pipeline.isRecovering(Source.changes))
        } finally {
            resume.countDown()
        }
        waitFor("the upgrade asks for a confirmation") {
            val state = model.state.value
            !state.busy && state.library.changeParseAttempt?.parserVersion == ChangeAnalysis.parserVersion
        }
        models.settle()
        assertEquals(ChangeParseError.Code.staleConfirmation, model.state.value.library.changeParseAttempt?.failure?.code)
        assertTrue(model.state.value.ready)

        onMain { model.openChangeEditor() }
        models.settle()
        val editor = assertNotNull(model.state.value.changePreview?.editor)
        assertTrue(editor.requiresLayoutConfirmation)
        assertEquals(edits, editor.edits)
    }

    /** Corrections of a workbook whose header moved afterwards, saved by an older version. */
    private fun storeLegacyHeaderMismatch(year: Int): Map<Int, ChangeRowEdit> {
        val library = MaterialLibrary(File(root, FileServices.MATERIALS))
        val rows = exampleRows.replacing(1, 3, "3") + exampleRows
        val first = library.acquire(workbook(rows))
        val view = library.changeEditor(year, headerRow = 3)
        val edits = mapOf(4 to ChangeRowEdit(values = mapOf(3 to "4")))
        library.saveChangeEditor(view.copy(requiresLayoutConfirmation = false), year, first.selectionIdentity, first.digest, edits, true)
        val accepted = assertNotNull(library.state.changeAnalysis).copy(version = 17)

        library.acquire(workbook(rows.replacing(1, 3, "5")))
        library.reconcileChangeEdits(library.changeEditor(year), year)
        val record = library.record
        val legacy = assertNotNull(record.source.personalChanges).copy(reviewedDigest = record.digest)
        assertEquals(3, legacy.layout.headerRow)
        assertEquals(1, legacy.rows?.reviewedHeaderRow)
        val stale = ChangeParseError(ChangeParseError.Code.staleConfirmation)
        library.persist(
            library.state.replacing(record.copy(source = record.source.copy(personalChanges = legacy))).copy(
                changeAnalysis = accepted, changeParseAttempt = ChangeParseAttempt(Instant.now(), record.digest, year, stale, 17),
            ),
        )
        return edits
    }

    @Test
    fun openingTheEditorKeepsTheTimeAndOutcomeOfATimedOutCheck() {
        val models = open(limits = FilePipeline.Limits(access = 1.0, retries = 0))
        val changes = "content://example/changes"
        provider.documents[changes] = workbook(exampleRows).read { it.readBytes() }
        val model = models.materials
        val pipeline = models.files.pipeline
        onMain { model.selectFile(ScopedMaterialSelection(changes), MaterialKind.changes) }
        models.settle()
        val acquired = assertNotNull(model.state.value.library.attempts["changes"])
        assertTrue(pipeline.observation.providerAttempts[Source.changes]?.acquiredThisAttempt == true)

        val gate = CountDownLatch(1)
        provider.blocked = gate
        try {
            onMain { model.checkForUpdates(MaterialKind.changes) }
            waitFor("provider timeout") { pipeline.snapshot[Source.changes]?.stage == FilePipeline.Stage.timedOut }
        } finally {
            gate.countDown()
        }
        models.settle()
        val timeout = pipeline.observation.providerAttempts.getValue(Source.changes)
        assertEquals(FilePipeline.Stage.timedOut, timeout.stage)
        assertNotNull(timeout.finishedAt)
        assertEquals(FileCheckRun.Outcome.Failed, FileCheckRun.outcome(timeout))
        assertEquals(acquired, model.state.value.library.attempts["changes"])

        onMain { model.openChangeEditor() }
        models.settle()
        assertNotNull(model.state.value.changePreview?.editor)
        assertEquals(FilePipeline.Stage.succeeded, pipeline.snapshot[Source.changes]?.stage)
        assertEquals(timeout, pipeline.observation.providerAttempts[Source.changes])
        onMain { model.closeForRetention() }
        assertNull(pipeline.observation.providerAttempts[Source.changes])
    }

    @Test
    fun checksPreserveTheOpenEditorAndRejectASaveAfterTheWorkbookChanges() {
        val models = open()
        val changes = "content://example/changes"
        provider.documents[changes] = workbook(exampleRows).read { it.readBytes() }
        val model = models.materials
        onMain { model.selectFile(ScopedMaterialSelection(changes), MaterialKind.changes) }
        models.settle()
        onMain { model.openChangeEditor() }
        models.settle()
        val preview = assertNotNull(model.state.value.changePreview)
        val editor = assertNotNull(preview.editor)

        assertTrue(onMain { model.refreshInBackground() })
        assertSame(preview, model.state.value.changePreview)
        assertNull(onMain { model.changePreviewActionFailure(preview) })
        provider.failures[changes] = MaterialError(MaterialError.Code.accessExpired)
        assertFalse(onMain { model.refreshInBackground() })
        assertSame(preview, model.state.value.changePreview)
        provider.failures.remove(changes)
        models.checkAll()
        assertSame(preview, model.state.value.changePreview)
        provider.documents[changes] = workbook(exampleRows.replacing(1, 3, "3")).read { it.readBytes() }
        models.checkAll()
        assertSame(preview, model.state.value.changePreview)
        assertNotNull(onMain { model.savePersonalChanges(preview, editor, emptyMap()) })
    }

    @Test
    fun returningToTheForegroundReadsEqualLengthContentWithoutANotification() {
        val models = open()
        onMain { models.materials.setFileMonitoring(true) }
        models.selectTimetable()
        val before = assertNotNull(models.materials.state.value.record(MaterialKind.timetable))
        waitFor("registered") { !models.materials.fileMonitor.isRegistering(Source.timetable) }
        assertFalse(models.files.diagnostics.snapshot.entries.any { it.step == FileRefreshDiagnostics.Step.scheduled })

        onMain { models.materials.setFileMonitoring(false) }
        provider.documents[TIMETABLE] = pdf("B")
        onMain { models.materials.setFileMonitoring(true) }
        waitFor("new digest") { models.materials.state.value.record(MaterialKind.timetable)?.digest != before.digest }
        models.settle()
        assertEquals(2, provider.reads.get())
    }

    private fun Models.assertTimetable() {
        val analysis = materials.state.value.library.pdfAnalyses.getValue("timetable")
        assertEquals(assertNotNull(materials.state.value.record(MaterialKind.timetable)).digest, analysis.sourceDigest)
        assertEquals(listOf(PDFLesson("3_1", 1, 1, TimetableLessonNames("架空科目A"), "架空科目A", 1)), analysis.lessons)
    }

    @Test
    fun cancellingBothModelsDropsTheManualRereadButRegistrationStillChecksOnce() {
        val registration = Registration()
        val models = open(registration = registration)
        models.selectTimetable()
        models.selectExam()
        val gate = CountDownLatch(1)
        provider.blocked = gate
        try {
            onMain {
                models.materials.setFileMonitoring(true)
                models.materials.refresh(MaterialKind.timetable)
                assertFalse(models.materials.state.value.busy)
                models.specials.refresh(SpecialScheduleKind.exam)
            }
            waitFor("exam read") { provider.reads.get() == 3 }
            onMain {
                models.materials.cancelCurrentOperation()
                models.specials.cancelCurrentOperation()
                models.center.cancelRunning()
            }
        } finally {
            gate.countDown()
        }
        models.settle()
        assertTrue(models.specials.state.value.operation.lastOperationWasCancelled)
        onMain {
            registration.events.registered(true)
            registration.events.registrationEnded()
        }
        waitFor("initial automatic check") {
            models.files.pipeline.snapshot[Source.timetable]?.reason == FilePipeline.Reason.automatic
        }
        models.settle()
        val timetable = models.files.diagnostics.snapshot.entries.filter {
            it.source == Source.timetable && it.step == FileRefreshDiagnostics.Step.pipelineFinished
        }
        assertEquals(listOf(FilePipeline.Reason.selection, FilePipeline.Reason.automatic), timetable.map { it.reason })
        assertEquals(4, provider.reads.get())
        models.assertTimetable()
        val exam = models.specials.state.value.records.getValue(SpecialScheduleKind.exam).analysis
        assertEquals((1..6).toSet(), exam.periodTimes.keys)
        assertEquals(listOf(SpecialScheduleLesson("2032-06-07", "3_1", 1, 1, 1, null, listOf("架空科目A"), 1)), exam.lessons)
    }

    private fun Models.assertExam() {
        val analysis = specials.state.value.records.getValue(SpecialScheduleKind.exam).analysis
        assertEquals((1..6).toSet(), analysis.periodTimes.keys)
        assertEquals(listOf(SpecialScheduleLesson("2032-06-07", "3_1", 1, 1, 1, null, listOf("架空科目A"), 1)), analysis.lessons)
    }

    @Test
    fun stoppingOneFileDropsItsQueuedRefreshes() = stopDuringRead(status = false)

    @Test
    fun stoppingTheStatusCheckDropsItsQueuedRefreshes() = stopDuringRead(status = true)

    private fun stopDuringRead(status: Boolean) {
        val registration = Registration()
        val models = open(registration = registration)
        models.selectExam()
        val center = models.center
        val model = models.specials
        val kind = SpecialScheduleKind.exam
        val before = model.state.value.records.getValue(kind).digest
        provider.documents[EXAM] = pdf("B")
        val gate = CountDownLatch(1)
        provider.blocked = gate
        val id = try {
            val id = onMain {
                model.setFileMonitoring(true)
                registration.events.registrationEnded()
                if (status) assertNotNull(center.checkSelectedFiles(FileCheckCenter.Scope.statusCheck))
                else {
                    center.check(Source.exam)
                    center.state.value.singleFiles.getValue(Source.exam).id
                }
            }
            waitFor("manual read") { provider.reads.get() == 2 }
            val old = registration.events.changed
            old()
            waitFor("queued notification") {
                models.files.diagnostics.snapshot.entries.any { it.step == FileRefreshDiagnostics.Step.delivered }
            }
            onMain {
                model.refresh(kind)
                center.cancel(id)
                old() // A provider query that started before cancellation returns late.
            }
            id
        } finally {
            gate.countDown()
        }
        waitFor("cancelled check") { !center.isRunning(id) }
        models.settle()
        assertEquals(Outcome.Cancelled, center.run(id)?.outcome(Source.exam))
        assertEquals(1, models.files.diagnostics.snapshot.entries.count { it.step == FileRefreshDiagnostics.Step.scheduled })
        assertEquals(2, provider.reads.get())
        assertEquals(before, model.state.value.records.getValue(kind).digest)
        models.assertExam()
        registration.events.changed()
        waitFor("new notification") { model.state.value.records.getValue(kind).digest != before }
        models.settle()
        assertEquals(3, provider.reads.get())
        models.assertExam()
    }

    @Test
    fun stoppingAQueuedCheckKeepsTheOtherDocumentsNotificationAndSelection() {
        val registration = Registration()
        val models = open(registration = registration)
        models.selectExam()
        val model = models.specials
        val examEvents = onMain {
            model.setFileMonitoring(true)
            registration.events
        }
        val other = SpecialScheduleKind.examReturn
        val url = "content://example/return"
        provider.documents[url] = pdf("B")
        onMain { model.importPDF(ScopedMaterialSelection(url), other) }
        models.settle()
        val returnEvents = registration.events
        val before = model.state.value.records.getValue(other).digest
        provider.documents[url] = pdf("C")
        onMain {
            models.center.check(Source.exam)
            model.importPDF(ScopedMaterialSelection(url), other)
            examEvents.changed()
            returnEvents.changed()
        }
        waitFor("both notifications queued") {
            models.files.diagnostics.snapshot.entries.count { it.step == FileRefreshDiagnostics.Step.delivered } == 2
        }
        onMain {
            models.center.cancel(models.center.state.value.singleFiles.getValue(Source.exam).id)
            examEvents.registrationEnded()
            returnEvents.registrationEnded()
        }
        waitFor("selection and notification") { provider.reads.get() >= 4 }
        models.settle()
        val reads = models.files.diagnostics.snapshot.entries.filter { it.step == FileRefreshDiagnostics.Step.pipelineFinished }
        assertEquals(listOf(Source.exam, Source.examReturn, Source.examReturn, Source.examReturn), reads.map { it.source })
        assertEquals(listOf(FilePipeline.Reason.selection, FilePipeline.Reason.automatic), reads.takeLast(2).map { it.reason })
        assertEquals(4, provider.reads.get())
        models.assertExam()
        val record = model.state.value.records.getValue(other)
        assertTrue(record.digest != before)
        assertEquals((1..8).toSet(), record.analysis.periodTimes.keys)
        assertEquals(listOf(SpecialScheduleLesson("2032-06-07", "3_1", 1, 1, 1, null, listOf("架空科目A"), 1)), record.analysis.lessons)
    }

    @Test
    fun stoppingADeferredCheckDropsOnlyItsEarlierManualRetry() = stopDuringRetry(status = false)

    @Test
    fun stoppingTheStatusCheckDropsTheAutomaticRetryButKeepsAnotherChecksRetry() = stopDuringRetry(status = true)

    private fun stopDuringRetry(status: Boolean) {
        val models = open(limits = FilePipeline.Limits(retryDelay = 2.0, retries = 1))
        models.selectTimetable()
        models.selectExam()
        provider.failures[EXAM] = MaterialError(MaterialError.Code.providerReadFailed)
        provider.failures[TIMETABLE] = MaterialError(MaterialError.Code.providerReadFailed)
        val center = models.center
        onMain {
            if (status) models.specials.setFileMonitoring(true) else models.specials.refresh(SpecialScheduleKind.exam)
            center.check(Source.timetable)
        }
        waitFor("both retries reserved") {
            val statuses = models.files.pipeline.snapshot
            listOf(Source.exam, Source.timetable).all { statuses[it]?.stage == FilePipeline.Stage.queued }
        }
        onMain {
            val stopped = if (status) assertNotNull(center.checkSelectedFiles(FileCheckCenter.Scope.statusCheck))
            else {
                center.check(Source.exam)
                center.state.value.singleFiles.getValue(Source.exam).id
            }
            center.cancel(stopped)
            assertEquals(Outcome.Cancelled, center.run(stopped)?.outcome(Source.exam))
            if (status) assertEquals(Outcome.Cancelled, center.run(stopped)?.outcome(Source.timetable))
            assertEquals(setOf(Source.timetable), models.files.pipeline.activeSources)
            provider.failures.clear()
        }
        waitFor("other retry") { center.state.value.singleFiles.getValue(Source.timetable).isFinished }
        models.settle()
        assertEquals(Outcome.Unchanged, center.state.value.singleFiles.getValue(Source.timetable).outcome(Source.timetable))
        assertEquals(5, provider.reads.get())
        models.assertTimetable()
        models.assertExam()
    }

    @Test
    fun cancellingWhileIdleDropsAnAutomaticReadBlockedByRegistration() {
        val registration = Registration()
        val models = open(registration = registration)
        models.selectTimetable()
        onMain {
            models.materials.setFileMonitoring(true)
            registration.events.registered(true)
        }
        waitFor("automatic check queued") {
            models.files.diagnostics.snapshot.entries.any { it.step == FileRefreshDiagnostics.Step.delivered }
        }
        onMain {
            assertFalse(models.materials.state.value.busy)
            models.materials.cancelCurrentOperation()
            registration.events.registrationEnded()
        }
        waitFor("registration ended") { !models.materials.fileMonitor.isRegistering(Source.timetable) }
        models.settle()
        assertEquals(1, provider.reads.get())
        models.assertTimetable()
    }

    @Test
    fun cancellingAnAutomaticReadRejectsOnlyTheOldProviderQuery() {
        val registration = Registration()
        val models = open(registration = registration)
        models.selectTimetable()
        val model = models.materials
        val before = assertNotNull(model.state.value.record(MaterialKind.timetable)).digest
        provider.documents[TIMETABLE] = pdf("B")
        val gate = CountDownLatch(1)
        provider.blocked = gate
        val metadata = CompletableDeferred<FileContentVersion?>()
        val query = try {
            onMain {
                model.setFileMonitoring(true)
                registration.events.registered(true)
                registration.events.registrationEnded()
            }
            waitFor("automatic read") { provider.reads.get() == 2 }
            onMain {
                val change = registration.events.changed
                val pending = models.files.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    if (FileContentChangeGate().shouldRefresh(metadata.await())) change()
                }
                model.cancelCurrentOperation()
                pending
            }
        } finally {
            gate.countDown()
        }
        models.settle()
        assertTrue(model.state.value.operation.lastOperationWasCancelled)
        onMain {
            metadata.complete(null)
            query.join()
            delay(550)
        }
        assertEquals(2, provider.reads.get())
        assertEquals(before, model.state.value.record(MaterialKind.timetable)?.digest)
        assertEquals(1, models.files.diagnostics.snapshot.entries.count { it.step == FileRefreshDiagnostics.Step.scheduled })
        onMain { registration.events.changed() }
        waitFor("fresh notification") { model.state.value.record(MaterialKind.timetable)?.digest != before }
        models.settle()
        assertEquals(3, provider.reads.get())
        assertEquals(FilePipeline.Reason.automatic, models.files.pipeline.snapshot[Source.timetable]?.reason)
        models.assertTimetable()
    }

    @Test
    fun cancellationDropsTheDebounceAndCallbacksStillWaitingForMain() = runTest {
        val registration = Registration()
        val delivered = mutableListOf<Source>()
        val monitor = SelectedFileMonitor(this, FileRefreshDiagnostics(), { _, events ->
            registration.also { it.events = events }
        }) { delivered.add(it) }
        monitor.update(listOf(SelectedFileSource(Source.timetable, TIMETABLE)))
        monitor.setForeground(true)
        registration.events.registered(true)
        registration.events.registrationEnded()
        monitor.discardPendingRefreshes()
        testScheduler.advanceUntilIdle()
        assertEquals(SelectedFileMonitor.Registration.registered, monitor.registrations.value[Source.timetable])
        assertEquals(emptyList(), delivered)
        registration.events.changed()
        testScheduler.runCurrent()
        registration.events.changed()
        monitor.discardPendingRefreshes()
        testScheduler.advanceUntilIdle()
        assertEquals(emptyList(), delivered)
        registration.events.changed()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(Source.timetable), delivered)
    }

    @Test
    fun cancellationDropsTheCheckWaitingForATimedOutRegistrationToExit() = runTest {
        val registration = Registration()
        val delivered = mutableListOf<Source>()
        val monitor = SelectedFileMonitor(this, FileRefreshDiagnostics(), { _, events ->
            registration.also { it.events = events }
        }) { delivered.add(it) }
        monitor.update(listOf(SelectedFileSource(Source.timetable, TIMETABLE)))
        monitor.setForeground(true)
        testScheduler.advanceUntilIdle()
        assertEquals(SelectedFileMonitor.Registration.timedOut, monitor.registrations.value[Source.timetable])
        monitor.discardPendingRefreshes()
        registration.events.registrationEnded()
        testScheduler.advanceUntilIdle()
        assertFalse(monitor.isRegistering(Source.timetable))
        assertEquals(emptyList(), delivered)
    }

    @Test
    fun discardingAnUnreadVersionAllowsANewNotificationWithoutForgettingTheSavedVersion() {
        val gate = FileContentChangeGate()
        val saved = FileContentVersion(1, 10)
        val next = FileContentVersion(2, 10)
        gate.record(saved)
        assertTrue(gate.shouldRefresh(next))
        gate.discardPendingRead()
        assertFalse(gate.shouldRefresh(saved))
        assertTrue(gate.shouldRefresh(next))
        assertFalse(gate.shouldRefresh(next))
    }

    @Test
    fun deferredSuccessDoesNotAdoptTheNextFailure() = deferredAnswers(firstFails = false)

    @Test
    fun deferredFailureDoesNotAdoptTheNextSuccess() = deferredAnswers(firstFails = true)

    private fun deferredAnswers(firstFails: Boolean) {
        val registration = Registration()
        val models = open(registration = registration)
        models.selectTimetable()
        fun fail(value: Boolean) {
            if (value) provider.failures[TIMETABLE] = MaterialError(MaterialError.Code.accessExpired)
            else provider.failures.remove(TIMETABLE)
        }
        fail(firstFails)
        val source = Source.timetable
        val center = models.center
        onMain {
            models.materials.setFileMonitoring(true)
            center.check(source)
            registration.events.registrationEnded()
        }
        waitFor("deferred operation") { provider.reads.get() == 2 && !models.materials.state.value.busy }
        fail(!firstFails)
        val next = assertNotNull(onMain { center.checkSelectedFiles(FileCheckCenter.Scope.statusCheck) })
        waitFor("independent results") { center.state.value.singleFiles[source]?.isFinished == true && !center.isRunning(next) }
        assertEquals(if (firstFails) Outcome.Failed else Outcome.Unchanged, center.state.value.singleFiles[source]?.outcome(source))
        assertEquals(if (firstFails) Outcome.Unchanged else Outcome.Failed, center.run(next)?.outcome(source))
        assertEquals(3, provider.reads.get())
    }

    @Test
    fun cancellingAQueuedCheckDoesNotLeaveAReadBehind() = cancelQueued(shared = false)

    @Test
    fun anotherQueuedConsumerKeepsExactlyOneRead() = cancelQueued(shared = true)

    private fun cancelQueued(shared: Boolean) {
        val models = open()
        models.selectTimetable()
        val center = models.center
        val source = Source.timetable
        val gate = CountDownLatch(1)
        provider.blocked = gate
        onMain { center.check(source) }
        val other = try {
            waitFor("first read") { provider.reads.get() == 2 }
            onMain {
                val stopped = assertNotNull(center.checkSelectedFiles(FileCheckCenter.Scope.statusCheck))
                val other = if (shared) assertNotNull(center.checkSelectedFiles()) else null
                center.cancel(stopped)
                assertEquals(Outcome.Cancelled, center.run(stopped)?.outcome(source))
                other
            }
        } finally {
            gate.countDown()
        }
        waitFor("remaining checks") { center.state.value.singleFiles[source]?.isFinished == true && !center.isRunning(other) }
        models.settle()
        assertEquals(Outcome.Unchanged, center.state.value.singleFiles[source]?.outcome(source))
        if (shared) assertEquals(Outcome.Unchanged, center.run(other)?.outcome(source))
        assertEquals(if (shared) 3 else 2, provider.reads.get())
    }

    @Test
    fun anAbandonedCheckDoesNotRunWhenRegistrationReturns() = abandonQueued(shared = false)

    @Test
    fun aNewerCheckSurvivesTheFirstChecksTimeout() = abandonQueued(shared = true)

    private fun abandonQueued(shared: Boolean) {
        val registration = Registration()
        var now = Instant.EPOCH
        val models = open(registration = registration, now = { now })
        models.selectTimetable()
        val center = models.center
        val source = Source.timetable
        val other = onMain {
            models.materials.setFileMonitoring(true)
            center.check(source)
            now = now.plusSeconds(250)
            val other = if (shared) assertNotNull(center.checkSelectedFiles()) else null
            now = now.plusSeconds(51)
            other
        }
        waitFor("registration timeout") { center.state.value.singleFiles[source]?.isFinished == true }
        assertEquals(Outcome.Failed, center.state.value.singleFiles[source]?.outcome(source))
        onMain { registration.events.registrationEnded() }
        waitFor("registration returned") { !models.materials.fileMonitor.isRegistering(source) && !center.isRunning(other) }
        models.settle()
        if (shared) assertEquals(Outcome.Unchanged, center.run(other)?.outcome(source))
        assertEquals(if (shared) 2 else 1, provider.reads.get())
    }

    @Test
    fun aFastPickDuringRegistrationConsumesOnlyTheEarlierCheck() {
        val registration = Registration()
        val models = open(registration = registration)
        models.selectTimetable()
        val replacement = "content://example/replacement"
        provider.documents[replacement] = pdf("A") // Equal bytes, different grant.
        val center = models.center
        val id = onMain {
            models.materials.setFileMonitoring(true)
            val id = assertNotNull(center.checkSelectedFiles())
            models.materials.selectFile(ScopedMaterialSelection(replacement), MaterialKind.timetable)
            models.materials.setFileMonitoring(false)
            registration.events.registrationEnded()
            id
        }
        waitFor("new grant") { models.materials.state.value.record(MaterialKind.timetable)?.source?.grant?.bookmark == replacement }
        models.settle()
        assertEquals(2, provider.reads.get())
        onMain { center.check(Source.timetable) }
        waitFor("later check") { center.state.value.singleFiles[Source.timetable]?.isFinished == true }
        assertEquals(Outcome.Replaced, center.run(id)?.outcome(Source.timetable))
        assertEquals(Outcome.Unchanged, center.state.value.singleFiles[Source.timetable]?.outcome(Source.timetable))
        assertEquals(3, provider.reads.get())
    }

    @Test
    fun stoppingOneConsumerAfterDispatchKeepsTheSharedOperation() {
        val registration = Registration()
        val models = open(registration = registration)
        models.selectTimetable()
        val center = models.center
        val source = Source.timetable
        val gate = CountDownLatch(1)
        provider.blocked = gate
        try {
            val stopped = onMain {
                models.materials.setFileMonitoring(true)
                center.check(source)
                val id = assertNotNull(center.checkSelectedFiles(FileCheckCenter.Scope.statusCheck))
                registration.events.registrationEnded()
                id
            }
            waitFor("shared read") { provider.reads.get() == 2 }
            onMain { center.cancel(stopped) }
            assertEquals(Outcome.Cancelled, center.run(stopped)?.outcome(source))
        } finally {
            gate.countDown()
        }
        waitFor("surviving consumer") { center.state.value.singleFiles[source]?.isFinished == true }
        models.settle()
        assertEquals(Outcome.Unchanged, center.state.value.singleFiles[source]?.outcome(source))
        assertEquals(2, provider.reads.get())
    }

    @Test
    fun aQueuedCheckIsCoveredByTheNewSelectionEvenIfParsingFails() {
        val registration = Registration()
        val models = open(registration = registration)
        models.selectExam()
        val replacement = "content://example/replacement"
        provider.documents[replacement] = pdf("B")
        analyzer.failure = PDFParseError(PDFParseError.Code.unsupported)
        val kind = SpecialScheduleKind.exam
        val id = onMain {
            models.specials.setFileMonitoring(true)
            val id = assertNotNull(models.center.checkSelectedFiles())
            models.specials.importPDF(ScopedMaterialSelection(replacement), kind)
            models.specials.setFileMonitoring(false)
            registration.events.registrationEnded()
            id
        }
        waitFor("selection") { !models.center.isRunning(id) }
        models.settle()
        assertEquals(Outcome.Replaced, models.center.run(id)?.outcome(Source.exam))
        assertEquals(2, provider.reads.get())
        val saved = open().specials.state.value.sources.getValue(kind)
        assertEquals(replacement, saved.grant?.bookmark)
        assertEquals(PDFParseError.Code.unsupported, saved.failure?.code)
        assertEquals(FilePipeline.Stage.failed, models.files.pipeline.snapshot[Source.exam]?.stage)
    }

    @Test
    fun aTimedOutPickWaitsForTheOldWorkerBeforeRetrying() {
        val models = open(limits = FilePipeline.Limits(access = 1.0, retryDelay = 0.1, retries = 1))
        models.selectTimetable()
        val replacement = "content://example/replacement"
        provider.documents[replacement] = pdf("B")
        val gate = CountDownLatch(1)
        provider.blocked = gate
        val source = Source.timetable
        val id = try {
            val id = onMain {
                models.materials.selectFile(ScopedMaterialSelection(replacement), MaterialKind.timetable)
                assertNotNull(models.center.checkSelectedFiles())
            }
            waitFor("timeout with provider still held") {
                val status = models.files.pipeline.snapshot[source]
                status?.stage == FilePipeline.Stage.timedOut && status.waitingForWorker
            }
            onMain { models.center.refresh() }
            assertEquals(Outcome.WaitingForPrevious, models.center.run(id)?.outcome(source))
            assertEquals(TIMETABLE, storedWorkbook().state.record(MaterialKind.timetable)?.source?.grant?.bookmark)
            assertEquals(2, provider.reads.get())
            id
        } finally {
            gate.countDown()
        }
        waitFor("retried pick") { !models.center.isRunning(id) }
        models.settle()
        assertEquals(Outcome.Replaced, models.center.run(id)?.outcome(source))
        assertEquals(replacement, storedWorkbook().state.record(MaterialKind.timetable)?.source?.grant?.bookmark)
        assertEquals(3, provider.reads.get())
    }

    @Test
    fun aTimedOutPickCanOutliveBothChecksAndStillRetryAfterExit() {
        var now = Instant.EPOCH
        val models = open(limits = FilePipeline.Limits(access = 1.0, retryDelay = 0.1, retries = 1), now = { now })
        models.selectTimetable()
        val replacement = "content://example/replacement"
        provider.documents[replacement] = pdf("B")
        val gate = CountDownLatch(1)
        provider.blocked = gate
        val center = models.center
        val source = Source.timetable
        val finished = try {
            val id = onMain {
                models.materials.selectFile(ScopedMaterialSelection(replacement), MaterialKind.timetable)
                assertNotNull(center.checkSelectedFiles(FileCheckCenter.Scope.statusCheck))
            }
            waitFor("hung pick") {
                val status = models.files.pipeline.snapshot[source]
                status?.stage == FilePipeline.Stage.timedOut && status.waitingForWorker && !models.materials.isBusy
            }
            onMain {
                now = now.plusSeconds(300)
                center.refresh()
                assertEquals(Outcome.WaitingForPrevious, center.run(id)?.outcome(source))
                now = now.plusSeconds(1)
                center.refresh()
                val run = assertNotNull(center.run(id))
                assertEquals(now, run.finishedAt)
                assertEquals(mapOf(source to Outcome.TimedOut), run.outcomes)
                assertEquals("通常時間割の更新確認が期限切れになりました。", run.resultMessage)
                center.check(source)
                val single = center.state.value.singleFiles.getValue(source).id
                assertTrue(center.isRunning(single))
                now = now.plusSeconds(301)
                center.refresh()
                assertEquals(now, center.run(single)?.finishedAt)
                assertEquals(mapOf(source to Outcome.TimedOut), center.run(single)?.outcomes)
                assertEquals(setOf(source), models.files.pipeline.activeSources)
                assertEquals(2, provider.reads.get())
                center.state.value
            }
        } finally {
            gate.countDown()
        }
        models.settle()
        onMain { center.refresh() }
        assertEquals(finished, center.state.value)
        assertEquals(replacement, storedWorkbook().state.record(MaterialKind.timetable)?.source?.grant?.bookmark)
        assertEquals(3, provider.reads.get())
        models.assertTimetable()
    }

    @Test
    fun aSlowPickWithinItsOwnLimitsStillAnswersTheCheck() {
        var now = Instant.EPOCH
        val models = open(limits = FilePipeline.Limits(access = 1.0, retries = 0), now = { now })
        models.selectTimetable()
        models.selectExam()
        val replacement = "content://example/replacement"
        provider.documents[replacement] = pdf("B")
        val gate = CountDownLatch(1)
        analyzer.beforeTimetable = { gate.await(10, TimeUnit.SECONDS) }
        provider.beforeRead = { if (it == EXAM) gate.await(10, TimeUnit.SECONDS) }
        val center = models.center
        val id = try {
            val id = onMain {
                models.materials.selectFile(ScopedMaterialSelection(replacement), MaterialKind.timetable)
                assertNotNull(center.checkSelectedFiles())
            }
            waitFor("pick still parsing after exam timeout") {
                val statuses = models.files.pipeline.snapshot
                statuses[Source.timetable]?.stage == FilePipeline.Stage.parsing &&
                    statuses[Source.exam]?.waitingForWorker == true
            }
            onMain {
                now = now.plusSeconds(301)
                center.refresh()
                assertTrue(center.isRunning(id))
                assertEquals(Outcome.Running(FilePipeline.Stage.parsing), center.run(id)?.outcome(Source.timetable))
                assertEquals(Outcome.TimedOut, center.run(id)?.outcome(Source.exam))
                assertEquals(1, center.run(id)?.completedCount)
            }
            id
        } finally {
            gate.countDown()
        }
        waitFor("pick finished") { !center.isRunning(id) }
        models.settle()
        assertEquals(mapOf(Source.timetable to Outcome.Replaced, Source.exam to Outcome.TimedOut), center.run(id)?.outcomes)
        assertEquals(4, provider.reads.get())
        models.assertTimetable()
        models.assertExam()
    }

    @Test
    fun aHungManualReadTimesOutOnlyItsFileAndKeepsTheReservation() = hungManualRead(single = false)

    @Test
    fun aHungSingleFileReadAlsoTimesOut() = hungManualRead(single = true)

    private fun hungManualRead(single: Boolean) {
        var now = Instant.EPOCH
        val models = open(limits = FilePipeline.Limits(access = 1.0, retries = 1), now = { now })
        if (!single) models.selectTimetable()
        models.selectExam()
        val gate = CountDownLatch(1)
        provider.beforeRead = { if (it == EXAM) gate.await(10, TimeUnit.SECONDS) }
        val source = Source.exam
        val center = models.center
        val reads = if (single) 2 else 4
        val finished = try {
            val id = onMain {
                if (single) {
                    center.check(source)
                    center.state.value.singleFiles.getValue(source).id
                } else assertNotNull(center.checkSelectedFiles())
            }
            waitFor("hung manual read") {
                val status = models.files.pipeline.snapshot[source]
                status?.stage == FilePipeline.Stage.timedOut && status.waitingForWorker &&
                    !models.specials.isBusy && !models.materials.isBusy
            }
            onMain {
                center.refresh()
                assertEquals(Outcome.WaitingForPrevious, center.run(id)?.outcome(source))
                now = now.plusSeconds(301)
                center.refresh()
                val run = assertNotNull(center.run(id))
                val expected = if (single) {
                    mapOf(source to Outcome.TimedOut)
                } else {
                    mapOf(Source.timetable to Outcome.Unchanged, source to Outcome.TimedOut)
                }
                assertEquals(expected, run.outcomes)
                assertEquals(now, run.finishedAt)
                assertEquals(Tone.attention, run.resultTone)
                val prefix = if (single) "" else "ほか1ファイルに変更はありません。"
                assertEquals("${prefix}試験時間割の更新確認が期限切れになりました。", run.resultMessage)
                assertEquals(setOf(source), models.files.pipeline.activeSources)
                if (!single) {
                    center.check(source)
                    val next = center.state.value.singleFiles.getValue(source).id
                    assertTrue(center.isRunning(next))
                    now = now.plusSeconds(301)
                    center.refresh()
                    assertEquals(now, center.run(next)?.finishedAt)
                    assertEquals(mapOf(source to Outcome.TimedOut), center.run(next)?.outcomes)
                }
                assertEquals(setOf(source), models.files.pipeline.activeSources)
                val held = models.files.pipeline.snapshot.getValue(source)
                assertEquals(FilePipeline.Stage.timedOut, held.stage)
                assertTrue(held.waitingForWorker)
                assertNull(held.requestFinishedAt)
                assertEquals(reads, provider.reads.get())
                center.state.value
            }
        } finally {
            gate.countDown()
        }
        models.settle()
        onMain { center.refresh() }
        assertEquals(finished, center.state.value)
        val ended = models.files.pipeline.snapshot.getValue(source)
        assertEquals(FilePipeline.Stage.timedOut, ended.stage)
        assertNotNull(ended.requestFinishedAt)
        assertEquals(reads, provider.reads.get())
        if (!single) models.assertTimetable()
        models.assertExam()
    }

    @Test
    fun selectionRetrySatisfiesTheCheckAndALaterCheckReadsAgain() = overlappingSelection(succeeds = true)

    @Test
    fun exhaustedSelectionRetriesCheckTheRetainedFile() = overlappingSelection(succeeds = false)

    private fun overlappingSelection(succeeds: Boolean) {
        val models = open(limits = FilePipeline.Limits(retryDelay = 1.0, retries = 1))
        models.selectTimetable()
        val replacement = "content://example/replacement"
        provider.documents[replacement] = pdf("B")
        provider.failures[replacement] = MaterialError(MaterialError.Code.providerReadFailed)
        val source = Source.timetable
        val kind = MaterialKind.timetable
        val id = onMain {
            models.materials.selectFile(ScopedMaterialSelection(replacement), kind)
            assertNotNull(models.center.checkSelectedFiles())
        }
        waitFor("selection backoff") { models.files.pipeline.snapshot[source]?.stage == FilePipeline.Stage.queued }
        if (succeeds) provider.failures.remove(replacement)
        waitFor("poll during retry") { models.center.run(id)?.outcome(source) == Outcome.Running(FilePipeline.Stage.queued) }
        assertTrue(models.center.isRunning(id))
        waitFor("selection result") { !models.center.isRunning(id) }
        models.settle()
        assertEquals(if (succeeds) Outcome.Replaced else Outcome.Unchanged, models.center.run(id)?.outcome(source))
        assertEquals(if (succeeds) replacement else TIMETABLE, storedWorkbook().state.record(kind)?.source?.grant?.bookmark)
        val reads = if (succeeds) 3 else 4
        assertEquals(reads, provider.reads.get())
        assertEquals(Outcome.Unchanged, models.checkAll().outcome(source))
        assertEquals(reads + 1, provider.reads.get())
    }

    @Test
    fun reselectionBeforeReservationSkipsTheSupersededRead() = replaceStartingCheck(reserved = false)

    @Test
    fun reselectionBeforeTheProviderReturnsRejectsTheOldBytes() = replaceStartingCheck(reserved = true)

    private fun replaceStartingCheck(reserved: Boolean) {
        val period = SchoolDataPeriod.current()
        val calls = AtomicInteger(2)
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        fun hold() {
            entered.countDown()
            resume.await(10, TimeUnit.SECONDS)
        }
        val models = open(currentPeriod = {
            // The first call captures the control's period. The second is just before reservation.
            if (calls.incrementAndGet() == 2 && !reserved) hold()
            period
        })
        models.selectTimetable()
        val replacement = "content://example/replacement"
        provider.documents[replacement] = pdf("B")
        provider.documents[TIMETABLE] = pdf("late")
        if (reserved) provider.beforeRead = { if (it == TIMETABLE) hold() }
        val center = models.center
        val id = try {
            calls.set(0)
            val id = assertNotNull(onMain { center.checkSelectedFiles() })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(reserved, models.files.pipeline.isRecovering(Source.timetable))
            onMain { models.materials.selectFile(ScopedMaterialSelection(replacement), MaterialKind.timetable) }
            assertTrue(center.isRunning(id))
            id
        } finally {
            resume.countDown()
        }
        waitFor("superseding pick") { !center.isRunning(id) }
        models.settle()
        assertEquals(Outcome.Replaced, center.run(id)?.outcome(Source.timetable))
        assertEquals(if (reserved) 3 else 2, provider.reads.get())
        val saved = assertNotNull(storedWorkbook().state.record(MaterialKind.timetable))
        assertEquals(replacement, saved.source.grant?.bookmark)
        assertTrue(models.materials.state.value.pdfURLs.getValue(MaterialKind.timetable).readBytes().contentEquals(pdf("B")))
    }

    @Test
    fun stoppingAManualRetryDoesNotReportReselection() {
        val models = open(limits = FilePipeline.Limits(retryDelay = 3.0))
        models.selectTimetable()
        provider.failures[TIMETABLE] = MaterialError(MaterialError.Code.providerReadFailed)
        val center = models.center
        val id = assertNotNull(onMain { center.checkSelectedFiles() })
        waitFor("manual retry") { models.files.pipeline.snapshot[Source.timetable]?.stage == FilePipeline.Stage.queued }
        onMain { center.cancel(id) }
        waitFor("cancelled retry") { !center.isRunning(id) }
        models.settle()
        assertEquals(Outcome.Cancelled, center.run(id)?.outcome(Source.timetable))
        assertEquals(2, provider.reads.get())
    }

    @Test
    fun cancellingOnlyThePickChecksTheFileThatRemains() {
        val models = open()
        models.selectTimetable()
        val replacement = "content://example/replacement"
        provider.documents[replacement] = pdf("B")
        val gate = CountDownLatch(1)
        provider.blocked = gate
        val id = try {
            val id = onMain {
                models.materials.selectFile(ScopedMaterialSelection(replacement), MaterialKind.timetable)
                assertNotNull(models.center.checkSelectedFiles())
            }
            waitFor("selection started") { provider.reads.get() == 2 }
            onMain { models.files.pipeline.cancel(Source.timetable) }
            id
        } finally {
            gate.countDown()
        }
        waitFor("retained file") { !models.center.isRunning(id) }
        models.settle()
        assertEquals(Outcome.Unchanged, models.center.run(id)?.outcome(Source.timetable))
        assertEquals(TIMETABLE, storedWorkbook().state.record(MaterialKind.timetable)?.source?.grant?.bookmark)
        assertEquals(3, provider.reads.get())
    }

    @Test
    fun pickingDuringBackoffWaitsForTheOtherFileAndTheNewSelection() {
        val models = open(limits = FilePipeline.Limits(retryDelay = 3.0))
        models.selectTimetable()
        provider.documents[workbookUrl] = workbook(listOf(header, lessonA)).read { it.readBytes() }
        onMain { models.materials.selectFile(ScopedMaterialSelection(workbookUrl), MaterialKind.changes) }
        models.settle()
        val replacement = "content://example/replacement"
        provider.documents[replacement] = pdf("B")
        provider.failures[TIMETABLE] = MaterialError(MaterialError.Code.providerReadFailed)
        val workbook = CountDownLatch(1)
        val pick = CountDownLatch(1)
        provider.beforeRead = {
            if (it == workbookUrl) workbook.await(10, TimeUnit.SECONDS)
            if (it == replacement) pick.await(10, TimeUnit.SECONDS)
        }
        val center = models.center
        val id = assertNotNull(onMain { center.checkSelectedFiles() })
        try {
            waitFor("other file") { provider.reads.get() == 4 }
            onMain {
                models.materials.selectFile(ScopedMaterialSelection(replacement), MaterialKind.timetable)
                center.refresh() // Poll while the old ticket is cancelled and the pick has not started.
                assertFalse(assertNotNull(center.run(id)).outcome(Source.timetable).isFinished)
            }
            workbook.countDown()
            waitFor("replacement read") { provider.reads.get() == 5 }
            onMain { center.refresh() }
            assertTrue(center.isRunning(id))
            assertEquals(Outcome.Unchanged, center.run(id)?.outcome(Source.changes))
        } finally {
            workbook.countDown()
            pick.countDown()
        }
        waitFor("both files") { !center.isRunning(id) }
        models.settle()
        assertEquals(mapOf(Source.timetable to Outcome.Replaced, Source.changes to Outcome.Unchanged), center.run(id)?.outcomes)
        assertEquals(replacement, models.materials.state.value.record(MaterialKind.timetable)?.source?.grant?.bookmark)
        assertEquals(5, provider.reads.get())
    }

    @Test
    fun automaticWorkBetweenPollsKeepsTheManualAnswer() {
        val models = open()
        models.selectTimetable()
        val pipeline = models.files.pipeline
        val source = Source.timetable
        val read = CountDownLatch(1)
        provider.blocked = read
        val id = onMain {
            val run = assertNotNull(models.center.checkSelectedFiles())
            val request = models.materials.checkOperations.getValue(source).id
            read.countDown()
            // Keep the main thread between polls while both jobs finish on their owner queues.
            val replaced = CountDownLatch(1)
            OwnerQueue("test-refresh").async {
                val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (pipeline.observation.completed[source]?.requestID != request && System.nanoTime() < limit) Thread.sleep(5)
                pipeline.run(source, FilePipeline.Reason.automatic, models.files.currentPeriod(), {}, work = {}, cleanup = {}) { _, _ -> }
                replaced.countDown()
            }
            assertTrue(replaced.await(10, TimeUnit.SECONDS))
            run
        }
        waitFor("manual answer") { !models.center.isRunning(id) }
        assertEquals(FileCheckRun.Outcome.Unchanged, models.center.run(id)?.outcome(source))
    }

    @Test
    fun unreadableNewFileKeepsTheLastGoodResultAndItsOriginal() {
        val models = open()
        models.selectTimetable()
        val original = assertNotNull(models.materials.state.value.analysisPDFURLs[MaterialKind.timetable])

        provider.documents[TIMETABLE] = pdf("B")
        analyzer.failure = PDFParseError(PDFParseError.Code.unsupported)
        onMain { models.materials.refresh(MaterialKind.timetable) }
        models.settle()

        for (current in listOf(models, open())) {
            val state = current.materials.state.value
            assertEquals(1, state.library.pdfAnalyses.size)
            assertEquals(original, state.analysisPDFURLs[MaterialKind.timetable])
            assertTrue(original.isFile)
            assertFalse(original == state.pdfURLs[MaterialKind.timetable])
            assertEquals("解析失敗（前回結果あり）", current.timetableStatus().status.title)
        }
    }

    @Test
    fun unavailableOriginalKeepsTheSavedFile() {
        val models = open()
        models.selectTimetable()
        provider.failures[TIMETABLE] = MaterialError(MaterialError.Code.accessExpired)
        assertEquals("${MaterialKind.timetable.title}は確認できませんでした。", models.checkAll().resultMessage)

        val status = models.timetableStatus()
        assertEquals("取得失敗（前回結果あり）", status.status.title)
        assertEquals(DataUpdateState.failed, status.updateState)
        assertEquals(MaterialError.Code.accessExpired.localizedDescription, status.status.detail)
    }

    @Test
    fun workspaceReclaimsOnlyAbandonedJobCopies() {
        val jobs = File(root, FileServices.JOBS)
        val abandoned = PipelineWorkspace(jobs).Lease().create()
        File(abandoned, "copy.xlsx").writeText("old")
        val original = File(jobs, "unrelated.xlsx").apply { writeText("original") }
        val workspace = PipelineWorkspace(jobs)
        val active = workspace.Lease()
        val copy = File(active.create(), "copy.xlsx").apply { writeText("active") }
        assertFalse(abandoned.exists())
        val other = workspace.Lease()
        val finished = other.create()
        other.removeAll()
        assertFalse(finished.exists())
        assertEquals("active", copy.readText())
        active.removeAll()
        assertFalse(copy.exists())
        assertTrue(original.isFile)
        assertEquals("original", original.readText())
    }

    @Test
    fun differentFilesWaitForTheRefreshAndRunInSelectionOrder() {
        val models = open()
        models.selectTimetable()
        val model = models.materials
        val changes = "content://example/changes"
        val next = "content://example/next"
        provider.documents[changes] = workbook(exampleRows).read { it.readBytes() }
        provider.documents[next] = pdf("new")
        val reads = ConcurrentLinkedQueue<String>()
        provider.beforeRead = { reads.add(it) }
        val gate = CountDownLatch(1)
        provider.blocked = gate
        try {
            onMain { model.refresh(MaterialKind.timetable) }
            waitFor("the refresh starts") { reads.isNotEmpty() }
            onMain {
                model.selectFile(ScopedMaterialSelection(changes), MaterialKind.changes)
                model.selectFile(ScopedMaterialSelection(next), MaterialKind.timetable)
            }
            assertEquals(listOf(TIMETABLE), reads.toList())
        } finally {
            gate.countDown()
        }
        waitFor("both queued files are read") { reads.size >= 3 }
        models.settle()
        assertEquals(listOf(TIMETABLE, changes, next), reads.toList())
        assertFalse(model.state.value.busy || model.state.value.failed)
        assertEquals(changes, model.state.value.record(MaterialKind.changes)?.source?.grant?.bookmark)
        assertEquals(next, model.state.value.record(MaterialKind.timetable)?.source?.grant?.bookmark)
    }

    @Test
    fun cancellingARefreshDropsBothQueuedImportsAndLeavesTheModelUsable() {
        val models = open()
        models.selectTimetable()
        val model = models.materials
        val gate = CountDownLatch(1)
        provider.blocked = gate
        val finished = ConcurrentLinkedQueue<String>()
        try {
            onMain { model.refresh(MaterialKind.timetable) }
            waitFor("the refresh starts") { provider.reads.get() == 2 }
            onMain {
                for (kind in listOf(MaterialKind.changes, MaterialKind.timetable)) {
                    model.selectFile(ScopedMaterialSelection("content://example/${kind.rawValue}"), kind) {
                        finished.add(kind.rawValue)
                        null
                    }
                }
                model.cancelCurrentOperation()
            }
            waitFor("the cancelled refresh releases the owner") { !model.state.value.busy }
            assertTrue(model.state.value.operation.lastOperationWasCancelled)
            assertEquals(listOf(MaterialKind.changes.rawValue, MaterialKind.timetable.rawValue), finished.toList())
        } finally {
            gate.countDown()
        }
        waitFor("cancelled reader exits") { !models.files.pipeline.isRecovering(Source.timetable) }
        models.settle()
        assertEquals(2, provider.reads.get())
        models.selectTimetable("new")
        assertEquals(3, provider.reads.get())
        assertFalse(model.state.value.busy || model.state.value.failed)
        assertNull(model.state.value.record(MaterialKind.changes))
    }

    @Test
    fun aNewerPickReplacesAQueuedRetryWithoutChangingWorkbookIdentity() {
        val models = open()
        val url = "content://example/changes"
        val kind = MaterialKind.changes
        val model = models.materials
        provider.documents[url] = workbook(exampleRows).read { it.readBytes() }
        val finished = ConcurrentLinkedQueue<String>()
        fun pick(id: String) = model.selectFile(ScopedMaterialSelection(url, id), kind) {
            finished.add(id)
            null
        }
        onMain { pick("original") }
        models.settle()
        val original = assertNotNull(model.state.value.record(kind))
        val gate = CountDownLatch(1)
        provider.blocked = gate
        try {
            onMain { model.refresh(kind) }
            waitFor("the original is being read") { provider.reads.get() == 2 }
            onMain {
                pick("superseded")
                pick("latest")
            }
            assertEquals(listOf("original", "superseded"), finished.toList())
        } finally {
            gate.countDown()
        }
        waitFor("the latest pick finishes") { "latest" in finished }
        models.settle()
        assertEquals(listOf("original", "superseded", "latest"), finished.toList())
        assertEquals(3, provider.reads.get())
        val saved = assertNotNull(open().materials.state.value.record(kind))
        assertEquals("latest", saved.source.grant?.requestID)
        assertEquals(original.selectionIdentity, saved.selectionIdentity)
    }

    @Test
    fun cancellingAQueuedPickWaitsForRemovalAndLetsANewerPickProceedAfterFailure() {
        val models = open()
        val model = models.materials
        val kind = MaterialKind.timetable
        val removal = CompletableDeferred<Boolean>()
        val resume = CountDownLatch(1)
        provider.documents[TIMETABLE] = pdf("replacement")
        provider.blocked = resume
        try {
            onMain { model.selectFile(ScopedMaterialSelection(TIMETABLE), kind) }
            waitFor("the first read") { provider.reads.get() == 1 }
            onMain { model.cancelCurrentOperation() }
            waitFor("the owner stops waiting for the provider") { !model.state.value.busy }
            onMain {
                model.selectFile(ScopedMaterialSelection(TIMETABLE, "queued"), kind) { removal }
                assertFalse(model.state.value.busy)
                model.cancelCurrentOperation()
                val waiting = model.state.value.operation
                assertTrue(waiting.busy && waiting.cancellationRequested && !waiting.lastOperationWasCancelled)
                model.selectFile(ScopedMaterialSelection(TIMETABLE, "latest"), kind)
            }
        } finally {
            resume.countDown()
        }
        waitFor("the old provider exits") { !models.files.pipeline.isRecovering(Source.timetable) }
        assertEquals(1, provider.reads.get())
        removal.complete(false)
        waitFor("the newer pick starts") { model.state.value.record(kind)?.source?.grant?.requestID == "latest" }
        models.settle()
        assertEquals(2, provider.reads.get())
    }

    @Test
    fun cancellingAgainWaitsForTheFailedRemovalEvenWhenIdle() {
        val models = open()
        val model = models.materials
        val retry = CompletableDeferred<Boolean>()
        var attempts = 0
        onMain {
            model.selectFile(ScopedMaterialSelection(TIMETABLE, "pending"), MaterialKind.timetable) {
                if (++attempts == 1) CompletableDeferred(false) else retry
            }
            model.cancelCurrentOperation()
        }
        models.settle()
        assertTrue(model.state.value.failed && !model.state.value.operation.lastOperationWasCancelled)
        onMain {
            model.cancelCurrentOperation()
            assertEquals(2, attempts)
            assertTrue(model.state.value.busy && !model.state.value.operation.lastOperationWasCancelled)
        }
        retry.complete(true)
        models.settle()
        assertTrue(model.state.value.operation.lastOperationWasCancelled && !model.state.value.failed)
    }

    @Test
    fun aRemovalStillBeingSavedAtRetentionCanBeRetriedAfterReopening() {
        val models = open()
        val model = models.materials
        val removal = CompletableDeferred<Boolean>()
        var attempts = 0
        onMain {
            model.selectFile(ScopedMaterialSelection(TIMETABLE, "pending"), MaterialKind.timetable) {
                when (++attempts) {
                    1 -> CompletableDeferred(false)
                    2 -> removal
                    else -> CompletableDeferred(true)
                }
            }
            model.cancelCurrentOperation()
        }
        models.settle()
        onMain {
            model.cancelCurrentOperation()
            assertTrue(model.state.value.busy)
            model.closeForRetention()
            removal.complete(false)
            model.resumeAfterRetention()
            model.loadIfNeeded()
        }
        models.settle()
        onMain {
            assertTrue(model.state.value.failed)
            model.cancelCurrentOperation()
            assertEquals(3, attempts)
            assertTrue(model.state.value.operation.lastOperationWasCancelled)
        }
    }

    @Test
    fun temporaryProviderFailureIsRetriedTwice() {
        val models = open()
        onMain { models.specials.setFileMonitoring(true) }
        provider.failures[EXAM] = MaterialError(MaterialError.Code.providerReadFailed)
        val finished = ConcurrentLinkedQueue<Int>()
        onMain {
            models.specials.importPDF(ScopedMaterialSelection(EXAM), SpecialScheduleKind.exam) {
                finished.add(provider.reads.get())
                null
            }
        }
        waitFor("result of the retries") {
            val state = models.specials.state.value
            state.failed && SpecialScheduleKind.exam in state.acquisitionAttempts
        }
        assertEquals(3, provider.reads.get())
        assertEquals(listOf(3), finished.toList())
        val state = models.specials.state.value
        assertNull(state.sources[SpecialScheduleKind.exam])
        assertTrue(state.acquisitionAttempts.getValue(SpecialScheduleKind.exam).failedToAcquire)
    }

    @Test
    fun cleanupKeepsNewReservationsAndSelectionsWhileTheProviderIsBlocked() {
        val models = open()
        waitFor("initial cleanup") { provider.used != null }
        val pending = "content://example/pending"
        val expired = "content://example/expired"
        val releasing = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val reserved = CountDownLatch(1)
        provider.documents[TIMETABLE] = pdf("new")
        provider.beforeRelease = { url ->
            if (url == pending) {
                releasing.countDown()
                proceed.await(10, TimeUnit.SECONDS)
            }
        }
        provider.permissions.addAll(listOf(pending, TIMETABLE, expired))
        models.files.post { models.files.releaseUnusedGrants() }
        try {
            assertTrue(releasing.await(5, TimeUnit.SECONDS))
            models.files.post {
                models.files.reservedGrants = { setOf(pending) }
                models.materials.selectFile(ScopedMaterialSelection(TIMETABLE), MaterialKind.timetable)
                reserved.countDown()
            }
            assertTrue(reserved.await(5, TimeUnit.SECONDS))
        } finally {
            proceed.countDown()
        }
        models.settle()
        waitFor("obsolete permission released") { expired in provider.released }
        assertEquals(setOf(pending, TIMETABLE), provider.permissions.toSet())
        assertFalse(TIMETABLE in provider.released)
    }

    @Test
    fun rejectedRestoredWorkbookReleasesOnlyItsUnusedPermission() {
        val models = open(year = { "203" })
        waitFor("initial cleanup") { provider.used != null }
        val changes = "content://example/changes"
        val legacy = "content://example/legacy"
        onMain {
            models.files.reservedGrants = { setOf(changes, legacy) }
            provider.permissions.addAll(models.files.reservedGrants())
            models.materials.selectFile(ScopedMaterialSelection(changes), MaterialKind.changes) {
                models.files.reservedGrants = { setOf(legacy) }
                null
            }
        }
        assertTrue(models.materials.state.value.failed)
        assertNull(models.materials.state.value.record(MaterialKind.changes))
        assertEquals(0, provider.reads.get())
        waitFor("rejected permission released") { changes in provider.released }
        assertEquals(setOf(legacy), provider.permissions.toSet())
    }

    @Test
    fun aSelectionRetriedInTheBackgroundKeepsItsGrantDuringAnotherImport() {
        val models = open()
        waitFor("initial cleanup") { provider.used != null }
        val exam = CountDownLatch(1)
        val attempts = AtomicInteger()
        provider.documents[EXAM] = pdf("exam")
        provider.documents[TIMETABLE] = pdf("regular")
        provider.beforeRead = { url ->
            if (url == EXAM) exam.await(10, TimeUnit.SECONDS)
            if (url == TIMETABLE && attempts.incrementAndGet() == 1) throw MaterialError(MaterialError.Code.providerReadFailed)
        }
        val legacy = "content://example/pending"
        onMain {
            models.files.reservedGrants = { setOf(legacy) }
            provider.sweeps.clear()
            models.materials.setFileMonitoring(true)
            models.specials.importPDF(ScopedMaterialSelection(EXAM), SpecialScheduleKind.exam)
            models.materials.selectFile(ScopedMaterialSelection(TIMETABLE), MaterialKind.timetable)
            models.materials.setFileMonitoring(false)
        }
        try {
            waitFor("retry committed") {
                attempts.get() == 2 && !models.files.pipeline.isRecovering(Source.timetable)
            }
        } finally {
            exam.countDown()
        }
        models.settle()
        waitFor("grant release") { provider.sweeps.isNotEmpty() }
        assertTrue(provider.sweeps.all { it == setOf(TIMETABLE, EXAM, legacy) })
        assertEquals(TIMETABLE, models.materials.state.value.record(MaterialKind.timetable)?.source?.grant?.bookmark)
    }

    @Test
    fun positionsOfAReturnLessonAreKeptUntilTheNextOperation() {
        val models = open()
        val kind = SpecialScheduleKind.examReturn
        fun state() = models.specials.state.value
        models.selectExam(kind = kind)
        val lesson = state().records.getValue(kind).analysis.lessons.first()

        onMain { models.specials.diagnoseReturnLesson(lesson) }
        models.settle()
        assertEquals(ReturnPositionsReport(lesson, "positions of ${lesson.date}"), state().returnPositions)
        assertFalse(state().failed)

        analyzer.positionsAvailable = false
        onMain { models.specials.diagnoseReturnLesson(lesson) }
        models.settle()
        assertNull(state().returnPositions)
        assertTrue(state().failed)

        analyzer.positionsAvailable = true
        onMain { models.specials.diagnoseReturnLesson(lesson.copy(period = 6)) }
        models.settle()
        assertNull(state().returnPositions)
        assertTrue(state().failed)
        assertEquals(1, state().records.size)
    }

    @Test
    fun removingAnExamDeletesItsCopies() {
        val removed = mutableListOf<SpecialScheduleKind>()
        val models = open { removed += it }
        models.selectExam()
        waitFor("exam grant protected") { provider.used == setOf(EXAM) }
        val copy = assertNotNull(models.specials.state.value.urls[SpecialScheduleKind.exam])
        onMain { models.specials.removeSelection(SpecialScheduleKind.exam) }
        models.settle()

        assertEquals(listOf(SpecialScheduleKind.exam), removed)
        assertTrue(models.specials.state.value.sources.isEmpty() && models.specials.state.value.records.isEmpty())
        assertFalse(copy.exists())
        waitFor("exam grant released") { provider.used == emptySet<String>() }
        assertTrue(open().specials.state.value.sources.isEmpty())
    }

    @Test
    fun cancellingASingleFileCheckFinishesBeforeTheProviderReturns() {
        val models = open()
        models.selectTimetable()
        val source = Source.timetable
        val model = models.materials
        val before = assertNotNull(model.state.value.record(MaterialKind.timetable))
        provider.documents[TIMETABLE] = pdf("B")
        val gate = CountDownLatch(1)
        provider.beforeRead = { gate.await() }
        fun run() = models.center.state.value.singleFiles.getValue(source)
        try {
            onMain { models.center.check(source) }
            waitFor("running check") { provider.reads.get() == 2 && run().outcome(source) is FileCheckRun.Outcome.Running }
            onMain { model.cancelCurrentOperation() }
            waitFor("cancelled check") { run().isFinished && !model.state.value.busy }

            assertEquals(FileCheckRun.Outcome.Cancelled, run().outcome(source))
            val state = model.state.value
            val canRead = state.ready && !state.busy && state.record(MaterialKind.timetable) != null
            assertTrue(canRead && run().isFinished)
            assertTrue(source in models.files.pipeline.activeSources)
        } finally {
            gate.countDown()
        }
        models.settle()
        assertEquals(before.digest, model.state.value.record(MaterialKind.timetable)?.digest)
        assertEquals(before.digest, open().materials.state.value.record(MaterialKind.timetable)?.digest)
    }

    @Test
    fun clearingACancelledAnswerBetweenPollsKeepsTheNextCheckIndependent() {
        val models = open()
        models.selectTimetable()
        val source = Source.timetable
        val pipeline = models.files.pipeline
        val center = models.center
        provider.documents[TIMETABLE] = pdf("B")
        val gate = CountDownLatch(1)
        provider.blocked = gate
        val id = assertNotNull(onMain { center.checkSelectedFiles() })
        try {
            waitFor("running check") {
                provider.reads.get() == 2 && center.run(id)?.outcome(source) is FileCheckRun.Outcome.Running
            }
            onMain { models.materials.cancelCurrentOperation() }
            waitFor("model cancellation") { !models.materials.state.value.busy }
            onMain {
                // Let the worker exit and clear its answer before the center can poll again.
                assertTrue(center.isRunning(id))
                gate.countDown()
                val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (source in pipeline.activeSources && System.nanoTime() < limit) Thread.sleep(5)
                assertEquals(FilePipeline.Stage.cancelled, pipeline.observation.completed[source]?.stage)
                pipeline.clearTerminalStatus(source)
                center.check(source)
            }
        } finally {
            gate.countDown()
        }
        waitFor("both checks") { !center.isRunning(id) && center.state.value.singleFiles[source]?.isFinished == true }
        models.settle()
        assertEquals(FileCheckRun.Outcome.Cancelled, center.run(id)?.outcome(source))
        assertEquals(FileCheckRun.Outcome.Updated, center.state.value.singleFiles[source]?.outcome(source))
    }

    @Test
    fun cancellingKeepsTheSavedResultAndDropsTheLateAnswer() {
        val models = open()
        models.selectTimetable()
        val before = models.materials.state.value.record(MaterialKind.timetable)?.digest
        provider.documents[TIMETABLE] = pdf("B")
        val gate = CountDownLatch(1)
        provider.blocked = gate
        val run = assertNotNull(onMain { models.center.checkSelectedFiles() })
        waitFor("read") { provider.reads.get() == 2 }
        onMain { models.materials.cancelCurrentOperation() }
        gate.countDown()
        waitFor("check") { !models.center.isRunning(run) }
        models.settle()

        assertTrue(onMain { models.center.wasCancelledByUser(run) })
        assertTrue(models.materials.state.value.operation.lastOperationWasCancelled)
        assertFalse(models.materials.state.value.failed)
        assertEquals(before, models.materials.state.value.record(MaterialKind.timetable)?.digest)
    }

    @Test
    fun cancellingTheInitialTimetableUpgradeOffersARetryFromTheSavedCopy() {
        open().selectTimetable()
        val library = MaterialLibrary(root.resolve(FileServices.MATERIALS))
        val state = library.state
        library.persist(state.copy(pdfAnalyses = state.pdfAnalyses.mapValues { it.value.copy(version = 34) }))
        provider.documents.clear()
        val models = open(load = false)
        val parsing = CountDownLatch(1)
        val resume = CountDownLatch(1)
        analyzer.beforeTimetable = {
            parsing.countDown()
            check(resume.await(10, TimeUnit.SECONDS))
        }
        try {
            onMain { models.materials.loadIfNeeded() }
            assertTrue(parsing.await(5, TimeUnit.SECONDS))
            onMain { models.materials.cancelCurrentOperation() }
        } finally {
            resume.countDown()
        }
        models.settle()
        val stopped = models.materials.state.value.operation
        assertTrue(stopped.lastOperationWasCancelled)
        assertFalse(stopped.ready)
        assertTrue(stopped.failed && !stopped.busy)
        assertFalse(stopped.documentFailed)

        onMain { models.materials.loadIfNeeded() }
        models.settle()
        val loaded = models.materials.state.value
        assertTrue(loaded.ready && !loaded.failed)
        assertEquals(PDFAnalysis.parserVersion, loaded.library.pdfAnalyses.values.single().version)
    }

    @Test
    fun aBlockedWorkbookProviderDoesNotDelayReopeningCurrentFiles() = reopenWithBlockedWorkbook(upgrade = false)

    @Test
    fun aBlockedWorkbookUpgradeKeepsCountdownsLoadingWhileTheTimetableOpens() = reopenWithBlockedWorkbook(upgrade = true)

    @Test
    fun anInvalidSchoolYearOnlyPostponesABlockedWorkbookUpgrade() =
        reopenWithBlockedWorkbook(upgrade = true, invalidYear = InvalidYear.CorrectedWhileBlocked)

    @Test
    fun aWorkbookUpgradeSkippedForAnInvalidSchoolYearResumesWithTheCorrectedYear() =
        reopenWithBlockedWorkbook(upgrade = true, invalidYear = InvalidYear.CorrectedAfterwards)

    private enum class InvalidYear { CorrectedWhileBlocked, CorrectedAfterwards }

    private fun reopenWithBlockedWorkbook(upgrade: Boolean, invalidYear: InvalidYear? = null) {
        val year = AtomicReference("2032")
        val models = open(year = year::get)
        models.selectTimetable()
        val model = models.materials
        val url = "content://example/changes"
        provider.documents[url] = workbook(exampleRows).read { it.readBytes() }
        onMain { model.selectFile(ScopedMaterialSelection(url), MaterialKind.changes) }
        models.settle()
        val before = model.state.value.library
        val resume = CountDownLatch(1)
        val timetable = CountDownLatch(1)
        val unused = "content://example/unused"
        provider.beforeRead = { (if (it == url) resume else timetable).await(10, TimeUnit.SECONDS) }
        try {
            onMain { model.refresh(MaterialKind.changes) }
            waitFor("the workbook refresh starts") { provider.reads.get() == 3 }
            if (upgrade) {
                onMain { model.cancelCurrentOperation() }
                waitFor("the owner stops waiting") { !model.state.value.busy }
                onMain { model.refresh(MaterialKind.timetable) }
                waitFor("the timetable refresh starts") { provider.reads.get() == 4 }
            }
            onMain { model.closeForRetention() }
            if (upgrade) {
                val library = MaterialLibrary(root.resolve(FileServices.MATERIALS))
                library.persist(before.copy(
                    changeAnalysis = assertNotNull(before.changeAnalysis).copy(version = 17),
                    changeParseAttempt = before.changeParseAttempt?.copy(parserVersion = 17),
                ))
            }
            onMain {
                model.resumeAfterRetention()
                model.loadIfNeeded()
            }
            waitFor("the local files open") { !model.state.value.busy }
            val opened = model.state.value
            assertTrue(models.files.pipeline.isRecovering(Source.changes))
            assertTrue(opened.ready && !opened.failed)
            assertEquals(before.pdfAnalyses.getValue("timetable"), opened.library.pdfAnalyses["timetable"])
            assertEquals(!upgrade, opened.operation.countdownReady)
            if (!upgrade) {
                timetable.countDown()
                val id = assertNotNull(onMain { models.center.checkSelectedFiles(FileCheckCenter.Scope.statusCheck) })
                waitFor("the status check finishes") { !models.center.isRunning(id) }
                val run = assertNotNull(onMain { models.center.run(id) })
                assertEquals(FileCheckRun.Outcome.Unchanged, run.outcome(Source.timetable))
                assertEquals(FileCheckRun.Outcome.Failed, run.outcome(Source.changes))
                assertTrue(models.files.pipeline.isRecovering(Source.changes))
            }
            if (invalidYear != null) {
                val pipeline = models.files.pipeline
                year.set("2")
                onMain { model.analyzePDF(MaterialKind.timetable) }
                waitFor("the unrelated operation ends") { !model.state.value.busy }
                assertTrue(pipeline.isRecovering(Source.changes) && pipeline.isRecovering(Source.timetable))
                if (invalidYear == InvalidYear.CorrectedAfterwards) {
                    resume.countDown()
                    waitFor("the old refresh exits") { !pipeline.isRecovering(Source.changes) && !model.state.value.busy }
                    assertEquals(17, model.state.value.library.changeAnalysis?.version)
                }
                assertEquals(setOf(Source.changes), model.state.value.operation.pendingUpgrades)
                year.set("2032")
                if (invalidYear == InvalidYear.CorrectedAfterwards) onMain { model.resumePostponedUpgrade() }
            }
            provider.permissions.add(unused)
            resume.countDown()
            waitFor("the workbook is current") { model.state.value.library.changeAnalysis?.version == ChangeAnalysis.parserVersion }
            if (upgrade) assertTrue(models.files.pipeline.isRecovering(Source.timetable))
        } finally {
            resume.countDown()
            timetable.countDown()
        }
        models.settle()
        waitFor("the last provider exits and releases unused permissions") { unused in provider.released }
        assertTrue(model.state.value.operation.countdownReady)
        assertEquals(4, provider.reads.get())
    }

    @Test
    fun retentionClosesAndForgetsTheState() {
        val models = open()
        models.selectTimetable()
        onMain { models.materials.closeForRetention() }
        assertFalse(models.materials.state.value.ready)
        assertTrue(models.materials.state.value.library.records.isEmpty())
        assertNull(onMain { models.materials.checkForUpdates() })
    }

    @Test
    fun recoveryReopensBackgroundChecksUnlessTheUserPausedThem() {
        val models = open()
        models.selectTimetable()
        onMain {
            models.materials.closeForRetention()
            assertFalse(models.materials.refreshInBackground())
            models.materials.resumeAfterRetention()
            assertTrue(models.materials.refreshInBackground())
            models.materials.pauseAutomaticChecks()
            models.materials.closeForRetention()
            models.materials.resumeAfterRetention()
            assertFalse(models.materials.refreshInBackground())
        }
        assertEquals(2, provider.reads.get())
    }

    @Test
    fun explicitPauseSurvivesNewModelsUntilForegroundOrManualResume() {
        val first = open()
        first.selectTimetable()
        first.selectExam()
        onMain {
            first.materials.pauseAutomaticChecks()
            first.specials.pauseAutomaticChecks()
        }
        val second = open()
        onMain {
            assertFalse(second.materials.refreshInBackground())
            assertFalse(second.specials.refreshInBackground())
            second.materials.setFileMonitoring(true)
            second.materials.setFileMonitoring(false)
            second.specials.resumeAutomaticChecks()
        }
        assertEquals(2, provider.reads.get())
        val third = open()
        onMain {
            assertTrue(third.materials.refreshInBackground())
            assertTrue(third.specials.refreshInBackground())
        }
        assertEquals(4, provider.reads.get())
    }

    @Test
    fun oneDamagedDocumentDoesNotTakeTheOther() {
        val directory = File(root, "store")
        val store = SpecialScheduleStore(directory)
        SpecialScheduleKind.entries.forEach { store.select(it, "digest-${it.name}") }
        File(directory, "examReturn.json").writeText("{")
        val opened = SpecialScheduleStore(directory)
        assertTrue(opened.wasPartiallyRecovered)
        assertEquals(setOf(SpecialScheduleKind.exam), opened.sources.keys)
        assertTrue(File(directory, "damaged/examReturn.json").isFile)

        File(directory, "exam.json").writeText("{")
        assertFailsWith<MaterialError> { SpecialScheduleStore(directory) }
        assertTrue(File(directory, "exam.json").isFile)
    }

    @Test
    fun failedSaveKeepsThePreviousDocument() {
        var fails = false
        val store = SpecialScheduleStore(File(root, "store")) { file, bytes ->
            if (fails) throw IOException("full")
            SelectedFileStorage.replaceAtomically(file, bytes)
        }
        store.select(SpecialScheduleKind.exam, "first")
        fails = true
        assertFailsWith<IOException> { store.select(SpecialScheduleKind.exam, "second") }
        assertEquals("first", store.sources.getValue(SpecialScheduleKind.exam).digest)
        assertEquals(1, store.files.list()?.size)
    }

    private fun SpecialScheduleStore.select(kind: SpecialScheduleKind, digest: String) {
        val staged = newStagingURL().apply { writeBytes(pdf(digest)) }
        saveSelection(staged, kind, "架空資料.pdf", staged.length().toInt(), digest)
    }

    @Test
    fun readerRejectsOtherFormatsLargeFilesAndCancellation() {
        fun read(bytes: ByteArray, limit: Int = 100, check: () -> Unit = {}) =
            MaterialFileReader.copy(bytes.inputStream(), null, isWorkbook = false, check = check, maximumBytes = limit)
        assertEquals(6, read("%PDF-1".encodeToByteArray()).count)
        assertEquals(MaterialError.Code.invalidFile, assertFailsWith<MaterialError> { read("text".encodeToByteArray()) }.code)
        assertEquals(MaterialError.Code.tooLarge, assertFailsWith<MaterialError> { read(pdf("A"), limit = 3) }.code)
        val error = assertFailsWith<MaterialError> { read(pdf("A")) { throw MaterialError(MaterialError.Code.cancelled) } }
        assertEquals(MaterialError.Code.cancelled, error.code)
    }

    @Test
    fun changeGateReadsEachVersionOnceAndRetriesAfterAQuietSecond() {
        val gate = FileContentChangeGate()
        val version = FileContentVersion(1, 10)
        assertTrue(gate.shouldRefresh(version, now = 0.0))
        assertFalse(gate.shouldRefresh(version, now = 0.1))
        gate.readFailed(now = 0.2)
        assertFalse(gate.shouldRefresh(version, now = 0.5))
        assertTrue(gate.shouldRefresh(version, now = 2.0))
        gate.record(version)
        assertFalse(gate.shouldRefresh(version, now = 5.0))
        assertTrue(gate.shouldRefresh(FileContentVersion(2, 10), now = 6.0))
        assertTrue(gate.shouldRefresh(null, now = 6.1))
    }

    private companion object {
        const val TIMETABLE = "content://example/timetable"
        const val EXAM = "content://example/exam"

        fun pdf(text: String) = "%PDF-1.4 $text".encodeToByteArray()

        fun exam(digest: String, name: String): SpecialScheduleAnalysis {
            val date = "2032-06-07"
            val times = (1..6).associateWith { "%02d:00〜%02d:50".format(8 + it, 8 + it) }
            return SpecialScheduleAnalysis(
                kind = SpecialScheduleKind.exam, sourceDigest = digest, sourceName = name, parsedAt = Instant.now(), schoolYear = 2032,
                coveredDates = listOf(date), coveredClasses = listOf("3_1"), periodTimes = times,
                lessons = listOf(SpecialScheduleLesson(date, "3_1", 1, 1, 1, null, listOf("架空科目A"), 1)),
                scopes = listOf(SpecialScheduleScope(1, listOf("3_1"), listOf(date))), consecutiveTimes = emptyMap(),
            )
        }

        /** A return timetable always has five days and 17 classes. */
        fun examReturn(digest: String, name: String): SpecialScheduleAnalysis {
            val dates = (7..11).map { "2032-06-%02d".format(it) }
            val classes = (1..5).flatMap { year -> (1..3).map { "${year}_$it" } } + listOf("AI_1", "AI_2")
            return exam(digest, name).copy(
                kind = SpecialScheduleKind.examReturn, coveredDates = dates, coveredClasses = classes,
                periodTimes = (1..8).associateWith { "%02d:00〜%02d:50".format(8 + it, 8 + it) },
                scopes = listOf(SpecialScheduleScope(1, classes, dates)), dedicatedTimeDate = dates.first(),
            )
        }
    }
}
