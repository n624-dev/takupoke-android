package jp.n624.takupoke.android.materials

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import jp.n624.takupoke.android.testing.SampleData
import jp.n624.takupoke.android.testing.TestData
import jp.n624.takupoke.android.testing.TestFile
import jp.n624.takupoke.android.testing.onMain
import jp.n624.takupoke.android.testing.ownerQueue
import jp.n624.takupoke.android.testing.waitUntil
import jp.n624.takupoke.core.changes.ChangeRowEdit
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.SchoolDataRetention
import jp.n624.takupoke.core.common.storageJson
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Step
import jp.n624.takupoke.core.materials.FilePipeline
import jp.n624.takupoke.core.materials.MaterialFileReader
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.ScopedMaterialSelection
import jp.n624.takupoke.core.materials.SourceGrant
import jp.n624.takupoke.core.materials.SpecialScheduleStore
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.special.SpecialScheduleKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The system's picker is replaced: requests are recorded and answered by the test. */
class MaterialDocumentPickerTest {
    @get:Rule val compose = createComposeRule()

    private val requests = mutableListOf<Pair<Int, Any?>>()
    private val registry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            requests += requestCode to input
        }
    }
    private val selected = mutableListOf<Pair<Source, ScopedMaterialSelection>>()
    private val restoration = StateRestorationTester(compose)
    private var showingFiles by mutableStateOf(true)
    private var period = SchoolDataPeriod.current()
    private var deliver: (Source, ScopedMaterialSelection, SchoolDataPeriod) -> Unit = { _, _, _ -> }

    @Before fun show() {
        L10n.language = AppLanguage.JAPANESE
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = registry
        }
        restoration.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                MaterialDocumentPickerHost({ period }, selected = { source, selection, origin ->
                    selected += source to selection
                    deliver(source, selection, origin)
                }) {
                    if (showingFiles) Column {
                        val choose = LocalMaterialDocumentPicker.current
                        Source.entries.forEach { source ->
                            TextButton({ choose(FileSelectionRequest(source)) }) { Text(source.rawValue) }
                        }
                    }
                }
            }
        }
    }

    private fun answer(address: String?) = compose.runOnUiThread {
        val result = if (address == null) Activity.RESULT_CANCELED else Activity.RESULT_OK
        registry.dispatchResult(requests.last().first, result, address?.let { Intent().setData(Uri.parse(it)) })
    }

    private fun requestedTypes() = requests.map { (_, input) -> (input as Array<*>).toList() }

    private fun TestData.pending(source: Source) =
        File(context.noBackupFilesDir, "PickedDocuments/${period.schoolYear}-${period.half}/${source.rawValue}")

    private fun TestData.pendingExam() = pending(Source.exam)

    private fun TestData.examSelections() = data.files.diagnostics.snapshot.entries.filter {
        it.source == Source.exam && it.step == Step.pipelineFinished && it.reason == FilePipeline.Reason.selection
    }

    @Test fun cancellingABlockedFirstExamPickReleasesItsGrantAndDoesNotReplay() {
        val first = TestData()
        val file = TestFile("cancel.pdf", SampleData.examPdf())
        val address = file.uri.toString()
        val data = first.data
        onMain { data.enterForeground() }
        waitUntil("both file models open") {
            data.state.value.readyForCurrentPeriod && data.materials.state.value.ready && data.specialSchedules.state.value.ready
        }
        // The provider takes this lock to check the lasting permission after reading the bytes.
        synchronized(data.files.provider) {
            onMain { data.selectDocument(Source.exam, ScopedMaterialSelection(address), period) }
            waitUntil("the pick is saved and the provider is blocked") {
                first.pendingExam().isFile && data.files.diagnostics.snapshot.entries.any {
                    it.source == Source.exam && it.step == Step.pipelineStage && it.stage == FilePipeline.Stage.access
                }
            }
            assertTrue(address in data.files.provider.persistedGrants())
            onMain { data.specialSchedules.cancelCurrentOperation() }
            waitUntil("the cancelled request is forgotten") {
                !data.specialSchedules.state.value.busy && data.files.reservedGrants().isEmpty() && !first.pendingExam().exists()
            }
            assertTrue(data.files.pipeline.isRecovering(Source.exam))
        }
        waitUntil("the unused permission is returned") {
            !data.files.pipeline.isRecovering(Source.exam) && address !in data.files.provider.persistedGrants()
        }
        first.relaunched().use { next ->
            runBlocking(Dispatchers.Main) { next.data.refreshInBackground() }
            assertTrue(next.data.specialSchedules.state.value.ready)
            assertTrue(next.data.specialSchedules.state.value.sources.isEmpty())
            assertTrue(next.examSelections().isEmpty())
        }
    }

    @Test fun cancellingAWorkbookReplacementWaitsForRemovalBeforeAcknowledgingIt() = cancelWorkbookReplacement()

    @Test fun cancellingAgainRetriesAFailedWorkbookRemovalBeforeAcknowledgingIt() = cancelWorkbookReplacement(retry = true)

    private fun cancelWorkbookReplacement(retry: Boolean = false) {
        val first = TestData()
        val data = first.data
        val model = data.materials
        val original = TestFile("original.xlsx", SampleData.changesXlsx())
        val replacement = TestFile("replacement.xlsx", SampleData.changesXlsx(replacement = "架空変更科目"))
        val pending = first.pending(Source.changes)
        runBlocking(Dispatchers.Main) { data.refreshInBackground() }
        onMain { data.selectDocument(Source.changes, ScopedMaterialSelection(original.uri.toString()), period) }
        waitUntil("the original workbook is saved") {
            !model.state.value.busy && model.state.value.library.changeAnalysis != null && !pending.exists()
        }
        onMain { model.openChangeEditor() }
        waitUntil("the worksheet opens") { !model.state.value.busy && model.state.value.changePreview?.editor != null }
        val preview = checkNotNull(model.state.value.changePreview)
        val edit = ChangeRowEdit(values = mapOf(0 to "3"))
        assertNull(onMain { model.savePersonalChanges(preview, checkNotNull(preview.editor), mapOf(2 to edit)) })
        waitUntil("the correction is saved") {
            !model.state.value.busy && model.state.value.record(MaterialKind.changes)?.source?.personalChanges != null
        }
        val before = checkNotNull(model.state.value.record(MaterialKind.changes)).source
        assertEquals(edit.values, before.personalChanges?.rows?.entries?.single()?.edit?.values)
        data.files.diagnostics.clear()
        val next = synchronized(data.files.provider) {
            onMain { data.selectDocument(Source.changes, ScopedMaterialSelection(replacement.uri.toString()), period) }
            waitUntil("the replacement is persisted and waiting for its grant") {
                pending.isFile && data.files.diagnostics.snapshot.entries.any {
                    it.source == Source.changes && it.step == Step.pipelineStage && it.stage == FilePipeline.Stage.access
                }
            }
            if (retry) {
                val saved = File(pending.parentFile, "saved")
                check(pending.renameTo(saved) && pending.mkdir())
                val obstacle = File(pending, "obstacle").apply { writeText("blocked") }
                onMain { model.cancelCurrentOperation() }
                waitUntil("the failed removal ends") { !model.state.value.busy }
                val failed = model.state.value.operation
                assertTrue(failed.failed && !failed.lastOperationWasCancelled)
                check(obstacle.delete() && pending.delete() && saved.renameTo(pending))
                val marker = File(first.context.noBackupFilesDir, "school-data-period.json")
                val backup = File(marker.parentFile, "saved-period")
                check(marker.renameTo(backup) && marker.mkdir())
                runBlocking(Dispatchers.Main) { data.refreshInBackground() }
                assertTrue(data.state.value.retentionFailure && !model.state.value.ready)
                check(marker.delete() && backup.renameTo(marker))
                runBlocking(Dispatchers.Main) { data.refreshInBackground() }
                assertTrue(model.state.value.ready && pending.isFile)
            }
            synchronized(data.picked.disk) {
                onMain { model.cancelCurrentOperation() }
                val finished = CountDownLatch(1)
                model.ownerQueue.async { finished.countDown() }
                assertTrue(finished.await(5, TimeUnit.SECONDS))
                val waiting = onMain { model.state.value.operation }
                assertTrue(waiting.busy && waiting.cancellationRequested && !waiting.lastOperationWasCancelled)
                assertTrue(pending.isFile)
            }
            waitUntil("the model acknowledges cancellation") { !model.state.value.busy }
            assertTrue(model.state.value.operation.lastOperationWasCancelled)
            assertFalse(pending.exists())
            assertTrue(data.files.pipeline.isRecovering(Source.changes))
            first.relaunched()
        }
        next.use {
            runBlocking(Dispatchers.Main) { it.data.refreshInBackground() }
            assertEquals(before, it.data.materials.state.value.record(MaterialKind.changes)?.source)
            assertTrue(original.uri.toString() in it.data.files.provider.persistedGrants())
        }
    }

    @Test fun aFailedCancellationWriteDoesNotBlockTheNextSelection() = TestData().use { test ->
        val data = test.data
        runBlocking(Dispatchers.Main) { data.refreshInBackground() }
        val first = TestFile("first.pdf", SampleData.examPdf())
        val next = TestFile("next.pdf", SampleData.examPdf())
        val pending = test.pendingExam()
        synchronized(data.files.provider) {
            onMain { data.selectDocument(Source.exam, ScopedMaterialSelection(first.uri.toString()), period) }
            waitUntil("the first pick waits for its grant") {
                pending.isFile && data.files.diagnostics.snapshot.entries.any {
                    it.source == Source.exam && it.step == Step.pipelineStage && it.stage == FilePipeline.Stage.access
                }
            }
            check(pending.delete() && pending.mkdir())
            File(pending, "obstacle").writeText("blocked")
            onMain { data.specialSchedules.cancelCurrentOperation() }
            waitUntil("the failed removal ends") { !data.specialSchedules.state.value.busy }
            val failed = data.specialSchedules.state.value.operation
            assertTrue(failed.failed && !failed.lastOperationWasCancelled && failed.message != null)
            check(pending.deleteRecursively())
            onMain { data.selectDocument(Source.exam, ScopedMaterialSelection(next.uri.toString()), period) }
        }
        waitUntil("the next exam is saved") {
            val state = data.specialSchedules.state.value
            !state.busy && state.sources[SpecialScheduleKind.exam]?.grant?.bookmark == next.uri.toString() && !pending.exists()
        }
    }

    @Test fun aDamagedPendingExamDoesNotHideSavedFilesOrThePendingTimetable() {
        val first = TestData()
        val exam = TestFile("accepted.pdf", SampleData.examPdf())
        runBlocking(Dispatchers.Main) { first.data.refreshInBackground() }
        onMain { first.data.selectDocument(Source.exam, ScopedMaterialSelection(exam.uri.toString()), period) }
        waitUntil("the accepted exam is saved") {
            val state = first.data.specialSchedules.state.value
            !state.busy && SpecialScheduleKind.exam in state.records && !first.pendingExam().exists()
        }
        first.relaunched().use { next ->
            val data = next.data
            val pending = next.pendingExam()
            check(pending.mkdirs())
            runBlocking(Dispatchers.Main) { data.refreshInBackground() }
            assertTrue(data.state.value.retentionFailure)
            check(pending.delete())
            val broken = """{"url":"""
            pending.writeText(broken)
            val file = TestFile("intact.pdf", SampleData.timetablePdf())
            val address = file.uri.toString()
            next.context.contentResolver.takePersistableUriPermission(file.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            next.pending(Source.timetable).writeText(address)
            onMain { data.enterForeground() }
            waitUntil("the valid timetable is delivered alongside the saved exam") {
                data.state.value.readyForCurrentPeriod && SpecialScheduleKind.exam in data.specialSchedules.state.value.records &&
                    data.materials.state.value.record(MaterialKind.timetable)?.source?.grant?.bookmark == address
            }
            assertEquals(broken, pending.readText())
            assertTrue(next.examSelections().isEmpty())
        }
    }

    @Test fun aLegacyPendingAddressKeepsItsNewIdentityAcrossRestarts() = TestData().use { test ->
        val address = "content://example.invalid/document/legacy"
        val file = test.pendingExam()
        file.parentFile!!.mkdirs()
        file.writeText(address)
        fun restore(): ScopedMaterialSelection {
            val picked = PickedDocuments(test.context, test.data.scope)
            picked.restore(period)
            assertEquals(listOf(address), picked.addresses())
            return storageJson.decodeFromString(ScopedMaterialSelection.serializer(), file.readText())
        }
        val migrated = restore()
        assertFalse(migrated.requestID.isNullOrEmpty())
        assertEquals(migrated, restore())
    }

    @Test fun aRestoredRetryOfTheSameExamIsAppliedExactlyOnce() {
        val first = TestData()
        val bytes = SampleData.examPdf()
        val file = TestFile("retry.pdf", bytes)
        val address = file.uri.toString()
        val kind = SpecialScheduleKind.exam
        val root = first.context.noBackupFilesDir
        SchoolDataRetention(root).replace(period)
        val store = SpecialScheduleStore(File(root, "SpecialSchedules"))
        val staged = store.newStagingURL()
        val copy = MaterialFileReader.copy(bytes.inputStream(), staged, isWorkbook = false, check = {})
        store.saveSelection(staged, kind, file.name, copy.count, copy.digest, SourceGrant(address, file.name, "previous"))
        store.recordFailure(PDFParseError(PDFParseError.Code.unreadable), kind)
        onMain { first.data.selectDocument(Source.exam, ScopedMaterialSelection(address), period) }
        waitUntil("the explicit retry is saved before opening") { first.pendingExam().isFile }
        val pending = first.pendingExam().readBytes()

        val second = first.relaunched()
        onMain { second.data.enterForeground() }
        waitUntil("the same bytes are analyzed again") {
            val state = second.data.specialSchedules.state.value
            kind in state.records && state.sources[kind]?.failure == null && !state.busy &&
                second.data.files.reservedGrants().isEmpty() && !second.pendingExam().exists()
        }
        assertEquals(FilePipeline.Stage.succeeded, second.examSelections().single().stage)
        val saved = second.data.specialSchedules.state.value.sources.getValue(kind).storedName

        second.relaunched().use { third ->
            // Recreate a process exit after the source was committed but before the pending file was deleted.
            third.pendingExam().writeBytes(pending)
            onMain { third.data.enterForeground() }
            waitUntil("the committed request is acknowledged") {
                val state = third.data.specialSchedules.state.value
                state.ready && !state.busy && third.data.files.reservedGrants().isEmpty() && !third.pendingExam().exists()
            }
            assertTrue(third.examSelections().isEmpty())
            assertEquals(saved, third.data.specialSchedules.state.value.sources.getValue(kind).storedName)
        }
    }

    @Test fun restoredResultWaitsForStorageWithoutTheOriginalScreen() = TestData().use { test ->
        val file = TestFile("restored.pdf", SampleData.timetablePdf())
        compose.onNodeWithText("timetable").performClick()
        compose.runOnIdle { showingFiles = false }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { deliver = test.data::selectDocument }
        answer(file.uri.toString())
        onMain {
            assertEquals(setOf(file.uri.toString()), test.data.files.reservedGrants())
            test.data.enterForeground()
        }
        waitUntil("the restored selection is saved") {
            test.data.materials.state.value.record(MaterialKind.timetable)?.source?.grant?.bookmark == file.uri.toString() &&
                test.data.files.reservedGrants().isEmpty()
        }
        compose.runOnIdle {
            assertEquals(listOf(Source.timetable), selected.map { it.first })
            assertEquals(emptySet<String>(), test.data.files.reservedGrants())
        }
    }

    @Test fun aRestoredSelectionSurvivesProcessDeathWhileThePeriodIsUnreadable() {
        val first = TestData()
        val file = TestFile("pending.pdf", SampleData.timetablePdf())
        val address = file.uri.toString()
        check(File(first.context.noBackupFilesDir, "school-data-period.json").mkdir())
        compose.onNodeWithText("timetable").performClick()
        compose.runOnIdle { showingFiles = false }
        restoration.emulateSavedInstanceStateRestore()
        onMain { first.data.enterForeground() }
        waitUntil("the marker is unreadable") { first.data.state.value.retentionFailure }
        compose.runOnIdle { deliver = first.data::selectDocument }
        answer(address)
        fun pending(test: TestData) = File(test.context.noBackupFilesDir, "PickedDocuments").walkTopDown().any { it.name == "timetable" }
        waitUntil("the selection is saved for recovery") { pending(first) }

        first.relaunched().use { second ->
            val data = second.data
            val expired = File(second.context.noBackupFilesDir, "PickedDocuments/${period.schoolYear - 1}-1/exam")
            check(expired.parentFile!!.mkdirs())
            expired.writeText("content://example.invalid/document/old")
            runBlocking(Dispatchers.Main) { data.refreshInBackground() }
            assertTrue(data.state.value.retentionFailure)
            assertFalse(expired.exists())
            assertEquals(setOf(address), data.files.reservedGrants())
            check(File(second.context.noBackupFilesDir, "school-data-period.json").delete())
            onMain { data.enterForeground() }
            waitUntil("the grant survives cleanup and the selection is acknowledged") {
                data.materials.state.value.record(MaterialKind.timetable)?.source?.grant?.bookmark == address &&
                    data.files.reservedGrants().isEmpty() && !pending(second)
            }
            assertTrue(second.context.contentResolver.persistedUriPermissions.any { it.uri == file.uri && it.isReadPermission })
            assertEquals(1, data.files.diagnostics.snapshot.entries.count {
                it.source == Source.timetable && it.step == Step.pipelineFinished && it.reason == FilePipeline.Reason.selection
            })
        }
    }

    @Test fun aResultFromAnEarlierPeriodIsDiscarded() {
        compose.onNodeWithText("examReturn").performClick()
        compose.runOnIdle { period = SchoolDataPeriod(period.schoolYear + 1, 1) }
        answer("content://example.invalid/document/3")
        compose.runOnIdle { assertEquals(emptyList<Any>(), selected) }
    }

    @Test fun pickedDocumentGoesToTheRequestedFile() {
        compose.onNodeWithText("exam").performClick()
        // No provider answers for this address: a missing lasting permission must not lose the choice.
        answer("content://example.invalid/document/1")
        compose.onNodeWithText("changes").performClick()
        answer("content://example.invalid/document/2")
        compose.runOnIdle {
            assertEquals(
                listOf(
                    listOf("application/pdf"),
                    listOf("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
                ),
                requestedTypes(),
            )
            assertEquals(
                listOf(
                    Source.exam to ScopedMaterialSelection("content://example.invalid/document/1"),
                    Source.changes to ScopedMaterialSelection("content://example.invalid/document/2"),
                ),
                selected,
            )
        }
    }

    @Test fun closingThePickerKeepsEverythingAndAllowsAnotherRequest() {
        compose.onNodeWithText("timetable").performClick()
        compose.onNodeWithText("timetable").performClick()
        compose.runOnIdle { assertEquals(1, requests.size) }
        answer(null)
        compose.runOnIdle { assertEquals(emptyList<Any>(), selected) }
        compose.onNodeWithText("examReturn").performClick()
        compose.runOnIdle { assertEquals(2, requests.size) }
    }

    @Test fun instructionNamesTheFile() {
        assertEquals("時間割変更のExcelファイルを選んでください", FileSelectionRequest(Source.changes).instruction)
        assertEquals("通常時間割のPDFを選んでください", FileSelectionRequest(Source.timetable).instruction)
        assertEquals("試験時間割のPDFを選んでください", FileSelectionRequest(Source.exam).instruction)
    }
}
