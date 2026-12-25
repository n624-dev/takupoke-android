package jp.n624.takupoke.core.recovery

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import jp.n624.takupoke.core.common.MemoryPreferences
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext

class PDFRecoveryCoordinatorTest {
    private val kind = RecoveryDocumentKind.timetable
    private val period = SchoolDataPeriod(2026, 1)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val file: File = Files.createTempFile("recovery", null).toFile().apply { writeText("架空") }
    private val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(Locale.ROOT, it) }
    private val setting = MemoryPreferences().boolean("useAiFeatures")
    private var reads = 0

    private val target = object : RecoveryTarget {
        var source: RecoverySelectedSource? = RecoverySelectedSource(kind, file, digest, "架空.pdf", "saved", period)
        var current = true
        var result = RecoveryAdoptionResult.saved
        var gate: CompletableDeferred<Unit>? = null
        val adopted = mutableListOf<RecoveryPreview>()

        override suspend fun recoverySource(kind: RecoveryDocumentKind): RecoverySelectedSource? {
            gate?.let { withContext(NonCancellable) { it.await() } }
            return source
        }

        override suspend fun adoptRecovery(preview: RecoveryPreview): RecoveryAdoptionResult = result.also { adopted += preview }
        override fun isCurrent(source: RecoverySelectedSource) = current
        override val timetable: PDFAnalysis? = null
        override fun special(kind: SpecialScheduleKind): SpecialScheduleAnalysis? = null
    }

    private val coordinator = PDFRecoveryCoordinator(
        scope, setting, target,
        read = { _, _ -> RecoveryFixtures.pages("week-plain").also { reads++ } },
        worker = Dispatchers.Unconfined, currentPeriod = { period },
    )
    private val state get() = coordinator.state.value

    @AfterTest
    fun end() {
        scope.cancel()
        file.delete()
    }

    @Test
    fun nothingIsReadWhileTheSettingIsOff() {
        coordinator.start(kind)
        assertEquals(0, reads)
        assertFalse(state.running)
        assertNull(state.preview)
    }

    @Test
    fun aResultIsSavedOnlyAfterTheUserAcceptsIt() {
        setting.value = true
        coordinator.start(kind)
        assertNull(state.failure)
        val preview = assertNotNull(state.preview)
        assertEquals(false, state.comparison?.available)
        assertTrue(target.adopted.isEmpty())

        target.result = RecoveryAdoptionResult.retryableFailure
        coordinator.adopt()
        assertEquals(preview, state.preview)
        assertEquals(RecoveryFailure.AdoptionStorageFailure, state.failure)

        target.result = RecoveryAdoptionResult.saved
        coordinator.adopt()
        assertEquals(listOf(preview, preview), target.adopted)
        assertNull(state.preview)
        assertNull(state.failure)
        assertFalse(state.running)
    }

    @Test
    fun aChangedSelectionRemovesTheResult() {
        setting.value = true
        coordinator.start(kind)
        target.current = false
        coordinator.adopt()
        assertTrue(target.adopted.isEmpty())
        assertEquals(RecoveryFailure.AdoptionCancelled, state.failure)
        coordinator.invalidateIfSourceChanged()
        assertNull(state.preview)
        assertEquals(RecoveryFailure.SelectionChanged, state.failure)
    }

    @Test
    fun turningTheSettingOffRemovesTheResult() {
        setting.value = true
        coordinator.start(kind)
        assertNotNull(state.preview)
        setting.value = false
        assertNull(state.preview)
        coordinator.adopt()
        assertTrue(target.adopted.isEmpty())
    }

    @Test
    fun failuresAreShownWithoutAResult() {
        setting.value = true
        val source = target.source
        target.source = null
        coordinator.start(kind)
        assertEquals(RecoveryFailure.SourceNeedsAnalysis, state.failure)
        target.source = source?.copy(digest = "b".repeat(64))
        coordinator.start(kind)
        assertEquals(RecoveryFailure.Storage, state.failure)
        assertEquals(0, reads)
        assertNull(state.preview)
    }

    @Test
    fun cancelledWorkMustEndBeforeTheSameDocumentStartsAgain() {
        setting.value = true
        val gate = CompletableDeferred<Unit>()
        target.gate = gate
        coordinator.start(kind)
        assertTrue(state.running)
        coordinator.cancel()
        assertFalse(state.running)
        assertEquals(setOf(kind), state.endingRecovery)
        coordinator.start(kind)
        assertFalse(state.running)

        gate.complete(Unit)
        assertEquals(emptySet(), state.endingRecovery)
        assertNull(state.preview)
        assertNull(state.failure)
        coordinator.start(kind)
        assertNotNull(state.preview)
    }
}
