package jp.n624.takupoke.core.materials

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
import jp.n624.takupoke.core.common.MemoryPreferences
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleLesson
import jp.n624.takupoke.core.special.SpecialScheduleScope
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.status.DataUpdateState
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking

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

        override fun timetable(file: File, digest: String, name: String, check: () -> Unit): PDFAnalysis {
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

    private class Models(val files: FileServices, val materials: MaterialsModel, val specials: SpecialSchedulesModel) {
        val center = FileCheckCenter(files, materials, specials)
    }

    private fun <T> onMain(body: suspend () -> T): T = runBlocking(main) { body() }

    private fun open(
        year: String = "2032",
        limits: FilePipeline.Limits = FilePipeline.Limits(retryDelay = 0.02),
        removed: (SpecialScheduleKind) -> Unit = {},
    ): Models {
        val models = onMain {
            val files = FileServices(
                root, provider, analyzer, observe = { _, events -> QuietDocument(events) }, main = main,
                limits = limits, preferences = preferences,
            )
            Models(files, MaterialsModel(files) { year }, SpecialSchedulesModel(files, removed)).also {
                it.materials.loadIfNeeded()
                it.specials.loadIfNeeded()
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

    @Test
    fun storedWorkbookRecoveryDoesNotConfirmALegacyHeaderMismatch() {
        val library = MaterialLibrary(File(root, FileServices.MATERIALS))
        val year = 2032
        val rows = exampleRows.replacing(1, 3, "3") + exampleRows
        val first = library.acquire(workbook(rows), "first")
        val view = library.changeEditor(year, headerRow = 3)
        val edits = mapOf(4 to ChangeRowEdit(values = mapOf(3 to "4")))
        library.saveChangeEditor(view.copy(requiresLayoutConfirmation = false), year, first.selectionIdentity, first.digest, edits, true)
        val accepted = assertNotNull(library.state.changeAnalysis).copy(version = 17)

        library.acquire(workbook(rows.replacing(1, 3, "5")), "next")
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

        val model = open().materials
        val recovered = model.state.value.library
        assertEquals(ChangeAnalysis.parserVersion, recovered.changeParseAttempt?.parserVersion)
        assertEquals(stale, recovered.changeParseAttempt?.failure)
        assertEquals(accepted, recovered.changeAnalysis)
        assertEquals(legacy, recovered.record(MaterialKind.changes)?.source?.personalChanges)
        val reopened = MaterialLibrary(File(root, FileServices.MATERIALS)).changeEditor(year)
        assertTrue(reopened.requiresLayoutConfirmation)
        assertEquals(edits, reopened.edits)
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
    fun temporaryProviderFailureIsRetriedTwice() {
        val models = open()
        onMain { models.specials.setFileMonitoring(true) }
        provider.failures[EXAM] = MaterialError(MaterialError.Code.providerReadFailed)
        models.selectExam()
        waitFor("result of the retries") { models.specials.state.value.failed }
        assertEquals(3, provider.reads.get())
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
        val models = open(year = "203")
        waitFor("initial cleanup") { provider.used != null }
        val changes = "content://example/changes"
        val legacy = "content://example/legacy"
        onMain {
            models.files.reservedGrants = { setOf(changes, legacy) }
            provider.permissions.addAll(models.files.reservedGrants())
            models.files.reservedGrants = { setOf(legacy) }
            models.materials.selectFile(ScopedMaterialSelection(changes), MaterialKind.changes)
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
