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
    private val session = RecoverySession(kind)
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
        coordinator.start(session)
        assertEquals(0, reads)
        assertFalse(state.running)
        assertNull(state.preview)
    }

    @Test
    fun aResultIsSavedOnlyAfterTheUserAcceptsIt() {
        setting.value = true
        coordinator.start(session)
        assertNull(state.failure)
        val preview = assertNotNull(state.preview)
        assertEquals(false, state.comparison?.available)
        assertTrue(target.adopted.isEmpty())

        target.result = RecoveryAdoptionResult.retryableFailure
        coordinator.adopt(session, preview.id)
        assertEquals(preview, state.preview)
        assertEquals(RecoveryFailure.AdoptionStorageFailure, state.failure)

        target.result = RecoveryAdoptionResult.saved
        coordinator.adopt(session, preview.id)
        assertEquals(listOf(preview, preview), target.adopted)
        assertNull(state.preview)
        assertNull(state.failure)
        assertFalse(state.running)
    }

    @Test
    fun onlyTheOwningScreenCanShowOrAdoptTheExactPreview() {
        setting.value = true
        coordinator.start(session)
        val original = state.forSession(session)
        val preview = assertNotNull(original.preview)
        assertTrue(coordinator.canShowOriginal(session, original))
        for (other in listOf(RecoverySession(RecoveryDocumentKind.exam), RecoverySession(kind))) {
            assertNull(state.forSession(other).preview)
            assertFalse(coordinator.canShowOriginal(other, original))
            coordinator.adopt(other, preview.id)
            coordinator.cancel(other)
            assertEquals(preview, state.preview)
        }
        coordinator.start(session)
        val next = assertNotNull(state.preview)
        assertFalse(coordinator.canShowOriginal(session, original))
        coordinator.adopt(session, preview.id)
        assertTrue(target.adopted.isEmpty())
        assertEquals(next, state.preview)
        coordinator.cancel(session)
        assertNull(state.preview)
        coordinator.adopt(session, next.id)
        assertTrue(target.adopted.isEmpty())
    }

    @Test
    fun aChangedSelectionRemovesTheResult() {
        setting.value = true
        coordinator.start(session)
        val preview = assertNotNull(state.preview)
        target.current = false
        coordinator.adopt(session, preview.id)
        assertTrue(target.adopted.isEmpty())
        assertEquals(RecoveryFailure.AdoptionCancelled, state.failure)
        coordinator.invalidateIfSourceChanged()
        assertNull(state.preview)
        assertEquals(RecoveryFailure.SelectionChanged, state.failure)
    }

    @Test
    fun turningTheSettingOffRemovesTheResult() {
        setting.value = true
        coordinator.start(session)
        val preview = assertNotNull(state.preview)
        setting.value = false
        assertNull(state.preview)
        coordinator.adopt(session, preview.id)
        assertTrue(target.adopted.isEmpty())
    }

    @Test
    fun failuresAreShownWithoutAResult() {
        setting.value = true
        val source = target.source
        target.source = null
        coordinator.start(session)
        assertEquals(RecoveryFailure.SourceNeedsAnalysis, state.failure)
        target.source = source?.copy(digest = "b".repeat(64))
        coordinator.start(session)
        assertEquals(RecoveryFailure.Storage, state.failure)
        assertEquals(0, reads)
        assertNull(state.preview)
    }

    @Test
    fun aFailedOriginalIsRecheckedOnReplacementAndAtOpen() {
        setting.value = true
        target.source = target.source?.copy(digest = "b".repeat(64))
        for (observed in listOf(true, false)) {
            target.current = true
            coordinator.start(session)
            val failed = state
            assertEquals(RecoveryFailure.Storage, failed.failure)
            assertTrue(coordinator.canShowOriginal(session, failed))
            target.current = false
            if (observed) {
                coordinator.invalidateIfSourceChanged()
                assertNull(state.failedSource)
            }
            assertFalse(coordinator.canShowOriginal(session, failed))
            assertNull(state.original)
            assertEquals(RecoveryFailure.SelectionChanged, state.forSession(session).failure)
        }
        target.source = null
        coordinator.start(session)
        coordinator.invalidateIfSourceChanged()
        assertEquals(RecoveryFailure.SourceNeedsAnalysis, state.failure)
    }

    @Test
    fun cancelledWorkMustEndBeforeTheSameDocumentStartsAgain() {
        setting.value = true
        val gate = CompletableDeferred<Unit>()
        target.gate = gate
        coordinator.start(session)
        assertTrue(state.running)
        coordinator.cancel()
        assertFalse(state.running)
        assertEquals(setOf(kind), state.endingRecovery)
        coordinator.start(session)
        assertFalse(state.running)

        gate.complete(Unit)
        assertEquals(emptySet(), state.endingRecovery)
        assertNull(state.preview)
        assertNull(state.failure)
        coordinator.start(session)
        assertNotNull(state.preview)
    }
}
