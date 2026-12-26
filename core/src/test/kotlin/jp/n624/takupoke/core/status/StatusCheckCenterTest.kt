package jp.n624.takupoke.core.status

import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse
import jp.n624.takupoke.core.common.MemoryDocumentStore
import jp.n624.takupoke.core.common.MemoryPreferences
import jp.n624.takupoke.core.events.SchoolEventsFixture
import jp.n624.takupoke.core.links.LinksModel
import jp.n624.takupoke.core.mapping.DistributedDataState
import jp.n624.takupoke.core.mapping.MappingModel
import jp.n624.takupoke.core.status.StatusPresentation.Tone
import jp.n624.takupoke.core.syllabus.SyllabusModel
import jp.n624.takupoke.core.times.TimetableTimesModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class StatusCheckCenterTest {
    @TempDir
    lateinit var root: Path

    private val finished = Instant.parse("2032-05-01T03:05:00Z")

    private class Offline : HttpNetwork {
        val requests = mutableListOf<String>()
        override suspend fun read(request: HttpRequest, maximum: Int): HttpResponse {
            requests += request.url
            throw IOException("offline")
        }
    }

    private class FakeFiles(val selected: Boolean = true) : StatusFileChecks {
        val run: UUID = UUID.randomUUID()
        val end = CompletableDeferred<Unit>()
        val limits = mutableListOf<Duration?>()
        var cancelled = false

        override fun start() = run.takeIf { selected }
        override suspend fun waitUntilFinished(run: UUID, limit: Duration?) {
            limits += limit
            end.await()
        }
        override fun cancel(run: UUID) {
            cancelled = true
        }
        override fun result(run: UUID) = StatusFileChecks.Result("架空ファイルを確認しました。", false)
        override fun wasCancelledByUser(run: UUID) = cancelled
    }

    private inner class Setup(test: TestScope, val files: FakeFiles, canCheck: Boolean) {
        private val dispatcher = StandardTestDispatcher(test.testScheduler)
        private val scope = CoroutineScope(test.backgroundScope.coroutineContext + dispatcher)
        private val documents = MemoryDocumentStore()
        val network = Offline()
        val events = SchoolEventsFixture(test, root)
        val center = StatusCheckCenter(
            events.model, LinksModel(documents, MemoryPreferences(), scope, network, dispatcher),
            MappingModel(documents, scope, network, storage = dispatcher),
            TimetableTimesModel(documents, scope, network, storage = dispatcher),
            SyllabusModel(documents, scope, network, dispatcher),
            ServiceStatusModel(network, MemoryPreferences(), scope), files, { canCheck }, scope, { finished },
        )
        val state get() = center.state.value
    }

    @Test
    fun checksTheSavedYearAndWaitsForTheFiles() = runTest {
        val setup = Setup(this, FakeFiles(), canCheck = false)
        setup.center.start(2032)
        runCurrent()
        assertTrue(setup.state.running)
        assertEquals(setup.files.run, setup.state.files)
        assertEquals(1, setup.events.network.bodies(2032))
        assertEquals(0, setup.events.network.bodies(2033))
        assertTrue(setup.network.requests.isEmpty(), "Distributed data is skipped while it cannot be checked")

        setup.files.end.complete(Unit)
        runCurrent()
        assertFalse(setup.state.running)
        assertEquals(finished, setup.state.finishedAt)
        assertEquals("確認が完了しました。", setup.state.headline)
        assertEquals(listOf("架空ファイルを確認しました。", "学校行事を確認しました。"), setup.state.details)
        assertEquals(Tone.good, setup.state.tone)
    }

    @Test
    fun aYearThatIsNotSavedIsNotDownloaded() = runTest {
        val setup = Setup(this, FakeFiles(selected = false), canCheck = false)
        for (year in listOf(2031, null)) {
            setup.center.start(year)
            runCurrent()
            assertFalse(setup.state.running)
            assertNull(setup.state.files)
            assertTrue(setup.state.details.isEmpty())
        }
        assertEquals(0, setup.events.network.unexpected)
    }

    @Test
    fun failedDistributedChecksNeedAttention() = runTest {
        val setup = Setup(this, FakeFiles(selected = false), canCheck = true)
        setup.center.start(null)
        runCurrent()
        assertFalse(setup.state.running)
        assertEquals(4, setup.network.requests.size)
        assertEquals("確認が必要なデータがあります。", setup.state.headline)
        assertEquals(listOf("リンク一覧、名称データ、授業時刻、シラバスの更新状況を確認できませんでした。"), setup.state.details)
        assertEquals(Tone.attention, setup.state.tone)
    }

    @Test
    fun cancelStopsOwnWorkAndWaitsForRunningFiles() = runTest {
        val setup = Setup(this, FakeFiles(), canCheck = false)
        setup.events.network.holdBody = true
        setup.center.start(2032)
        runCurrent()
        assertTrue(setup.events.model.isChecking(2032))
        setup.center.cancel()
        runCurrent()
        assertTrue(setup.files.cancelled)
        assertFalse(setup.events.model.isChecking(2032))
        assertTrue(setup.state.running, "A running file still reports how it ended")
        assertEquals(Duration.ofSeconds(60), setup.files.limits.last())

        setup.files.end.complete(Unit)
        runCurrent()
        assertFalse(setup.state.running)
        assertEquals("更新状況の確認を中止しました。", setup.state.headline)
        assertEquals(listOf("架空ファイルを確認しました。"), setup.state.details)
        assertEquals(Tone.neutral, setup.state.tone)
        assertEquals(finished, setup.state.finishedAt)
    }

    @Test
    fun filesStoppedOnAnotherScreenCancelTheResult() = runTest {
        val setup = Setup(this, FakeFiles(), canCheck = false)
        setup.center.start(null)
        runCurrent()
        setup.files.cancelled = true
        setup.files.end.complete(Unit)
        runCurrent()
        assertEquals("更新状況の確認を中止しました。", setup.state.headline)
        assertFalse(setup.state.cancelled)
    }

    @Test
    fun publicRevisionsWithoutInstalledDataAreNotUpdates() {
        val missing = DistributedDataState<String>(ready = true, updateAvailable = true)
        val result = StatusCheckResult.make(
            cancelled = false, files = null, distributed = DistributedEvidence(missing, missing, missing, missing), events = null,
        )
        assertTrue(result.details.isEmpty())
        assertEquals(Tone.good, result.tone)
    }

    @Test
    fun resultListsUpdatesFailuresAndEvents() {
        val current = DistributedDataState(current = "saved", ready = true)
        val updated = current.copy(updateAvailable = true)
        val result = StatusCheckResult.make(
            cancelled = false, files = null,
            distributed = DistributedEvidence(updated, current, updated, current.copy(failed = true)),
            events = StatusCheckResult.events(failed = false, checking = true, source = null),
        )
        assertEquals(
            listOf(
                "リンク一覧、授業時刻に更新があります。学校アカウントで更新できます。",
                "シラバスの更新状況を確認できませんでした。",
                "学校行事を確認しました。元PDFは配信元で確認中です。",
            ),
            result.details,
        )
        assertEquals(Tone.attention, result.tone)
        assertTrue(StatusCheckResult.events(failed = true, checking = false, source = null).needsAttention)
    }
}
