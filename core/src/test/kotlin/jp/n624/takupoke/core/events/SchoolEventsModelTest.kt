package jp.n624.takupoke.core.events

import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.deleteExisting
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SchoolEventsModelTest {
    @TempDir
    lateinit var root: Path

    private fun TestScope.fixture(dispatcher: TestDispatcher = StandardTestDispatcher(testScheduler)) =
        SchoolEventsFixture(this, Files.createTempDirectory(root, "case"), dispatcher)

    @Test fun unknownUpdatesSurvive304AndIdentical200UntilContentChanges() = runTest {
        val f = fixture()
        val original = f.store.loadAll().mapValues { it.value.copy(fetchedAt = null) }
        original.values.forEach { f.store.save(it) }
        f.model = f.loaded()
        val analysis = assertNotNull(f.model.analysis)
        assertEquals(Instant.EPOCH, analysis.parsedAt)
        assertEquals(2032, analysis.schoolYear)
        assertEquals(original.values.flatMap { it.payload.projectedEvents }, analysis.events)
        assertTrue(analysis.lessons.isEmpty())
        val generation = f.model.scheduleGeneration
        for (forceBody in listOf(false, true)) {
            f.network.bypassNotModified = forceBody
            f.advanceTime(3600)
            f.fetch(2032)
            assertEquals(original.getValue(2032).apiETag, f.network.bodyValidators.last())
            val saved = f.store.loadAll()
            assertNull(saved.getValue(2032).fetchedAt)
            assertEquals(f.now, saved.getValue(2032).lastEventsCheckedAt)
            assertEquals(original.getValue(2032).payload, saved.getValue(2032).payload)
            assertEquals(original.getValue(2033), saved.getValue(2033))
            assertEquals(saved, f.model.saved)
            assertEquals(generation, f.model.scheduleGeneration)
            assertEquals(analysis, f.model.analysis)
        }
        f.network.updated = true
        f.advanceTime(3600)
        f.fetch(2032)
        val reopened = f.loaded()
        assertEquals(f.now, reopened.saved.getValue(2032).fetchedAt)
        assertEquals(original.getValue(2033), reopened.saved.getValue(2033))
        val updated = assertNotNull(reopened.analysis)
        assertEquals(f.now, updated.parsedAt)
        assertEquals(listOf("架空更新行事", "架空保存行事"), updated.events.map { it.title })
        assertTrue(updated.lessons.isEmpty())
    }

    @Test fun protectedDataLostBeforePublicationAllowsRetry() = runTest {
        var unlocked = true
        val dispatcher = StandardTestDispatcher(testScheduler)
        val model = SchoolEventsModel(
            root, SourceStatusScenario(), CoroutineScope(backgroundScope.coroutineContext + dispatcher), io = dispatcher,
            canAccessData = { unlocked }, startsActive = false,
        )
        model.beginLoading()
        unlocked = false
        model.waitForLoad()
        assertFalse(model.ready)
        assertFalse(model.failed)
        unlocked = true
        model.beginLoading()
        model.resetForRetention()
        runCurrent()
        assertFalse(model.ready)
        model.beginLoading()
        model.waitForLoad()
        assertTrue(model.ready)
        model.resetForRetention()
        assertTrue(model.ready)
    }

    private class ProjectionNetwork : HttpNetwork {
        var mode = "cached"
        val responses: MutableMap<Int, List<Int>> = mutableMapOf(2032 to emptyList(), 2033 to emptyList())

        fun payload(year: Int, updated: Boolean = false) = SchoolEventsPayload(
            "v1", year, (if (updated) "b" else "a").repeat(64), null,
            listOf(
                SchoolEventsPayload.Event("$year-04-01", "$year-04-01", if (updated) "架空更新行事" else "架空保存行事$year", "行事"),
            ),
        )

        override suspend fun read(request: HttpRequest, maximum: Int): HttpResponse {
            val year = request.url.substringAfter("schoolYear=").toInt()
            val updated = year == 2032 && mode != "cached"
            val body = payload(year, updated).encoded()
            if ("/source-status" in request.url) {
                val observed = savedAt.plusSeconds(if (updated) 3_600 else 0).toString()
                val matched = SchoolEventsSourceStatus.Status.matched
                val status = SchoolEventsSourceStatus(
                    "v1", year, "sha256-" + SourceStatusScenario.hash(body), payload(year, updated).sourcePdfSha256,
                    matched, matched, observed, observed, null, checking = false, stale = false,
                )
                return HttpResponse(200, body = status.encoded())
            }
            val validator = if (year == 2032 && mode == "failure") "\"next-2032\"" else "\"initial-$year\""
            if (request.headers["If-None-Match"] != validator) throw IOException("Unexpected validator")
            val response = when {
                !updated -> HttpResponse(304, mapOf("ETag" to validator))
                mode == "updated" -> HttpResponse(200, mapOf("ETag" to "\"next-2032\""), body)
                else -> HttpResponse(503)
            }
            responses[year] = responses.getValue(year) + response.statusCode
            return response
        }

        companion object {
            val savedAt: Instant = Instant.ofEpochSecond(1_965_000_000)
        }
    }

    @Test fun projectionIsCachedAcrossReadsUnchangedChecksFailureAndStoreReload() = runTest {
        val network = ProjectionNetwork()
        val store = SchoolEventsStore(root.resolve(SchoolEventsStore.directoryName))
        val savedAt = ProjectionNetwork.savedAt
        var now = savedAt
        for (year in listOf(2032, 2033)) {
            val payload = network.payload(year)
            store.save(
                payload, "\"initial-$year\"", savedAt,
                responseDataVersion = "sha256-" + SourceStatusScenario.hash(payload.encoded()),
            )
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        fun model() = SchoolEventsModel(
            root, network, CoroutineScope(backgroundScope.coroutineContext + dispatcher), "https://events.example.invalid/events",
            SchoolEventsFormat.v1, io = dispatcher, now = { now }, startsActive = false,
        )
        val model = model()
        model.loadIfNeeded()
        model.waitForLoad()
        assertTrue(model.ready)
        assertEquals(1, model.projectionBuildCount)
        val generation = model.scheduleGeneration
        assertTrue(model.refreshInBackground())
        assertEquals(1, model.projectionBuildCount)
        assertEquals(generation, model.scheduleGeneration)
        assertEquals(listOf(304), network.responses[2032])
        assertEquals(now, model.saved[2032]?.lastEventsCheckedAt)
        now = now.plusSeconds(3_599)
        assertTrue(model.refreshInBackground())
        assertEquals(listOf(304), network.responses[2032])
        assertEquals(listOf(304), network.responses[2033])
        now = now.plusSeconds(1)
        network.mode = "updated"
        assertTrue(model.refreshInBackground())
        assertEquals(2, model.projectionBuildCount)
        assertNotEquals(generation, model.scheduleGeneration)
        assertEquals(listOf(304, 200), network.responses[2032])
        assertEquals(listOf("架空更新行事", "架空保存行事2033"), model.analysis?.events?.map { it.title })
        val current = model.analysis
        val currentGeneration = model.scheduleGeneration
        val confirmedAt = now
        now = now.plusSeconds(3_600)
        network.mode = "failure"
        assertFalse(model.refreshInBackground())
        assertFalse(model.failed)
        assertEquals(2, model.projectionBuildCount)
        assertEquals(listOf(304, 200, 503), network.responses[2032])
        assertEquals(listOf(304, 304, 304), network.responses[2033])
        assertNull(model.sourceCheckMessage)
        assertEquals(confirmedAt, model.saved[2032]?.lastEventsCheckedAt)
        assertEquals(currentGeneration, model.scheduleGeneration)
        assertEquals(current, model.analysis)
        runCurrent()
        val reopened = model()
        reopened.beginLoading()
        reopened.waitForLoad()
        assertEquals(current?.events, reopened.analysis?.events)
        assertEquals(savedAt, reopened.saved[2033]?.fetchedAt)
    }

    @Test fun newSchoolYearStopsAutomaticChecksButKeepsSavedEventsAndManualRefresh() = runTest {
        val f = fixture()
        val prior = assertNotNull(f.model.saved[2032])
        f.now = Instant.parse("2033-03-31T14:59:59Z")
        assertTrue(f.model.isAutomaticRefreshEnabled(2032))
        f.advanceTime(1)
        assertFalse(f.model.isAutomaticRefreshEnabled(2032))
        assertTrue(f.model.isAutomaticRefreshEnabled(2033))
        assertNull(f.model.checkSource(2032))
        f.model.refreshInBackground()
        assertEquals(0, f.network.bodies(2032))
        assertEquals(0, f.network.statuses(2032))
        assertEquals(prior, f.model.saved[2032])
        f.fetch(2032)
        assertEquals(1, f.network.bodies(2032))
        assertEquals(1, f.network.statuses(2032))
        assertEquals(prior.payload, f.model.saved[2032]?.payload)
        assertNull(f.model.checkSource(2032))
        assertEquals(0, f.network.unexpected)
    }

    @Test fun endedComparisonClearsTheWaitWithoutRetriesOrLosingEvents() = runTest {
        val f = fixture()
        f.network.sourceDifference = true
        f.check(2032, force = true)
        assertTrue(f.presentation().updateWaiting)
        val events = f.model.saved[2032]?.payload
        f.network.ended = true
        f.advanceTime(1)
        assertEquals(true, f.check(2032, force = true))
        val shown = f.presentation()
        assertTrue(shown.comparisonEnded)
        assertFalse(shown.updateWaiting)
        assertFalse(shown.warning)
        assertNull(shown.officialSourceURL)
        assertEquals(events, f.model.saved[2032]?.payload)
        assertNull(f.store.loadRefreshState(2032)?.source?.retryAt, "An ended comparison is not a failure to retry")
        // The regular interval still applies, so a comparison that starts again is noticed.
        f.advanceTime(11 * 3_600)
        assertNull(f.check(2032))
        assertEquals(2, f.network.statuses(2032))
        f.advanceTime(3_600)
        f.check(2032)
        assertEquals(3, f.network.statuses(2032))
        assertEquals(0, f.network.unexpected)
    }

    @Test fun checkingAutomaticallyBecomesMatchedWithoutFetchingEventsAgain() = runTest {
        val f = fixture()
        val clock = ManualClock()
        f.model = f.loaded(retry = clock)
        val data = f.model.saved[2032]?.payload
        val generation = f.model.scheduleGeneration
        f.network.checking = true
        f.check(2032)
        f.assertRetryPending(clock)
        assertNull(f.model.checkSource(2032))
        f.network.checking = false
        f.finishRetry(clock)
        assertEquals(2, f.network.statuses(2032))
        assertEquals(0, f.network.bodies(2032))
        assertEquals(1, clock.scheduled)
        assertTrue(clock.pending.isEmpty())
        assertFalse(f.presentation().warning)
        assertEquals(data, f.model.saved[2032]?.payload)
        assertEquals(generation, f.model.scheduleGeneration)
        assertFalse(f.model.busy)
        assertEquals(0, f.network.unexpected)
    }

    /** The first request a day after the last check returns the old result and starts the check. */
    @Test fun checkingWithAnOldResultIsAskedAgainAfterAMinuteWithoutAWarning() = runTest {
        val f = fixture()
        val clock = ManualClock()
        f.model = f.loaded(retry = clock)
        f.network.checking = true
        f.network.stale = true
        f.check(2032)
        f.assertRetryPending(clock)
        assertFalse(f.presentation().warning)
        f.network.checking = false
        f.network.stale = false
        f.finishRetry(clock)
        assertEquals(2, f.network.statuses(2032))
        assertFalse(f.presentation().warning)
        assertEquals(0, f.network.unexpected)
    }

    @Test fun manualCheckingFollowsUpWithinSixtySecondsDuringEachPriorFailureBackoff() = runTest {
        for (failures in 1..3) {
            val f = fixture()
            val clock = ManualClock()
            f.model = f.loaded(retry = clock)
            f.network.successAt = "2032-05-01T03:00:00Z"
            f.check(2032, force = true)
            val lastSuccess = assertNotNull(f.presentation().lastSuccessAt)
            f.network.statusHTTP = 503
            repeat(failures) {
                f.advanceTime(1)
                assertEquals(false, f.check(2032, force = true))
            }
            val oldRetry = assertNotNull(f.store.loadRefreshState(2032)).source
            assertEquals(f.now.plusSeconds(listOf(900L, 1_800, 3_600)[failures - 1]), oldRetry.retryAt)
            f.advanceTime(1)
            f.network.statusHTTP = 200
            f.network.checking = true
            f.fetch(2032)
            assertEquals(oldRetry.firstFailureAt, f.store.loadRefreshState(2032)?.source?.firstFailureAt)
            assertEquals(f.now.plusSeconds(60), f.store.loadRefreshState(2032)?.followUpAt)
            assertEquals(lastSuccess, f.presentation().lastSuccessAt)
            assertTrue("確認中" in f.presentation().message)
            assertEquals(failures + 2, f.network.statuses(2032))
            f.finishRetry(clock)
            assertEquals(failures + 3, f.network.statuses(2032))
            assertEquals(2, f.store.loadRefreshState(2032)?.followUpsRemaining)
            assertEquals(lastSuccess, f.presentation().lastSuccessAt)
            assertEquals(0, f.network.unexpected)
        }
    }

    @Test fun manualCancellationDoesNotImmediatelyRestartExpiredAutomaticBodyRequest() = runTest {
        for (expired in listOf(false, true)) {
            val f = fixture()
            for ((year, age) in listOf(2032 to if (expired) 3_601L else 60L, 2033 to 60L)) {
                val bytes = SourceStatusScenario.events(year)
                val checkedAt = f.now.minusSeconds(age)
                f.store.save(
                    SchoolEventsPayload.decode(bytes, year), "W/\"" + SourceStatusScenario.hash(bytes) + "\"",
                    fetchedAt = checkedAt, lastEventsCheckedAt = checkedAt,
                )
            }
            f.model = f.loaded()
            f.check(2032)
            f.check(2033)
            f.network.holdBody = true
            f.model.refreshAtStartup()
            f.settle()
            assertEquals(if (expired) 1 else 0, f.network.bodies(2032))
            f.model.fetch(2032)
            f.settle()
            assertEquals(1, f.network.bodies(2032))
            assertTrue(f.model.busy)
            f.model.cancel()
            f.network.holdBody = false
            f.network.updated = true
            f.network.release()
            f.settle()
            assertFalse(f.model.busy)
            f.model.reevaluate()
            assertFalse(f.model.isChecking(2032))
            assertEquals(1, f.network.bodies(2032))
            assertEquals("架空保存行事", f.title(2032))
            assertEquals("学校行事の取得を中止しました。", f.model.message)
            assertTrue(f.model.lastOperationWasCancelled)

            f.advanceTime(3_600)
            f.model.reevaluate()
            assertTrue(f.model.isChecking(2033))
            f.settle()
            assertEquals(1, f.network.bodies(2033))
            assertFalse(f.model.isChecking(2032))
            f.model.setSourceChecksActive(false)
            f.model.setSourceChecksActive(true)
            assertNotNull(f.check(2032))
            assertEquals(2, f.network.bodies(2032))
            assertEquals("架空更新行事", f.title(2032))
            assertEquals(0, f.network.unexpected)
        }
    }

    @Test fun manualCancellationAfterJoiningStatusAlsoStopsTheBodyRequest() = runTest {
        // The second dispatcher resumes at once, like the main thread does.
        for (dispatcher in listOf(StandardTestDispatcher(testScheduler), UnconfinedTestDispatcher(testScheduler))) {
            val f = fixture(dispatcher)
            f.network.holdStatus = true
            val source = assertNotNull(f.model.checkSource(2032))
            f.settle()
            f.model.fetch(2032)
            f.settle()
            assertEquals(0, f.network.bodies(2032))
            f.network.holdStatus = false
            f.network.holdBody = true
            f.network.release()
            f.settle()
            assertTrue(source.await())
            assertEquals(1, f.network.bodies(2032))
            f.model.cancel()
            f.network.holdBody = false
            f.network.updated = true
            f.network.release()
            f.settle()
            assertFalse(f.model.busy)
            assertEquals(1, f.network.bodies(2032))
            assertEquals(1, f.network.statuses(2032))
            assertEquals("架空保存行事", f.title(2032))
            assertEquals("学校行事の取得を中止しました。", f.model.message)
            assertFalse(f.model.isChecking(2032))
            assertEquals(0, f.network.unexpected)
        }
    }

    @Test fun checkingStopsAfterExactlyThreeAdditionalRequestsAndRestartsAfterPersistentDelay() = runTest {
        val f = fixture()
        val clock = ManualClock()
        f.model = f.loaded(retry = clock)
        f.network.checking = true
        f.check(2032)
        for (expected in 2..4) {
            f.finishRetry(clock)
            assertEquals(expected, f.network.statuses(2032))
        }
        assertEquals(3, clock.scheduled)
        assertTrue(clock.pending.isEmpty())
        repeat(5) { assertNull(f.model.checkSource(2032)) }
        f.model.setSourceChecksActive(false)
        f.model.setSourceChecksActive(true)
        assertNull(f.model.checkSource(2032))
        f.settle()
        assertEquals(3, clock.scheduled)
        assertTrue("後で自動確認" in f.presentation().message)
        f.advanceTime(60)
        val display = f.presentation()
        assertTrue("後で自動確認" in display.message)
        assertFalse(display.warning)
        assertNotNull(display.lastSuccessAt)
        assertTrue("一致" in assertNotNull(display.lastSuccessfulMessage))
        assertEquals(0, f.network.bodies(2032))
        f.model.cancel()
        f.model = f.loaded()
        f.advanceTime(839)
        assertNull(f.model.checkSource(2032))
        f.advanceTime(1)
        f.network.checking = false
        f.network.successAt = "2032-05-01T03:20:00Z"
        assertNotNull(f.check(2032))
        assertEquals(5, f.network.statuses(2032))
        assertNull(f.model.sourceErrors[2032])
        assertEquals(0, f.network.unexpected)
    }

    @Test fun failedFollowUpStopsAndPreservesSavedEventsAndSuccessfulEvidence() = runTest {
        val f = fixture()
        val clock = ManualClock()
        f.model = f.loaded(retry = clock)
        f.network.checking = true
        f.check(2032)
        val data = f.model.saved[2032]?.payload
        val previous = f.model.sourceStatuses[2032]
        f.network.statusHTTP = 503
        f.finishRetry(clock)
        assertNotNull(f.model.sourceErrors[2032])
        f.model.setSourceChecksActive(false)
        f.settle()
        assertEquals(previous, f.model.sourceStatuses[2032])
        assertEquals(data, f.model.saved[2032]?.payload)
        assertFalse(f.model.failed)
        assertEquals(1, clock.scheduled)
        assertTrue(clock.pending.isEmpty())
        assertEquals(2, f.network.statuses(2032))
    }

    @Test fun backgroundSuspensionCancelsPendingAndInFlightFollowUps() = runTest {
        val f = fixture()
        val clock = ManualClock()
        f.model = f.loaded(retry = clock)
        f.network.checking = true
        f.check(2032)
        f.assertRetryPending(clock)
        f.model.setSourceChecksActive(false)
        clock.advance()
        f.settle()
        assertNull(f.model.checkSource(2032, force = true))
        assertEquals(1, f.network.statuses(2032))
        f.model.setSourceChecksActive(true)
        f.check(2032, force = true)
        f.assertRetryPending(clock)
        val previous = f.model.sourceStatuses[2032]
        f.network.holdStatus = true
        f.advanceTime(60)
        clock.advance()
        f.settle()
        val running = assertNotNull(f.model.checkSource(2032, force = true))
        f.model.setSourceChecksActive(false)
        f.settle()
        assertFalse(running.await())
        f.network.release()
        f.settle()
        assertEquals(previous, f.model.sourceStatuses[2032])
        assertNull(f.model.sourceErrors[2032])
        assertTrue(clock.pending.isEmpty())
        assertEquals(3, f.network.statuses(2032))
    }

    @Test fun changedSavedVersionCancelsPendingFollowUpAndMismatchedReplyCannotScheduleOne() = runTest {
        val f = fixture()
        val clock = ManualClock()
        f.model = f.loaded(retry = clock)
        f.network.checking = true
        f.check(2032)
        f.assertRetryPending(clock)
        f.model.setSourceChecksActive(false)
        f.network.updated = true
        f.network.checking = false
        assertTrue(f.model.refreshInBackground())
        clock.advance()
        f.settle()
        assertEquals(2, f.network.statuses(2032))
        assertEquals("架空更新行事", f.title(2032))
        f.model.setSourceChecksActive(true)
        f.network.oldStatusVersion = true
        f.check(2032, force = true)
        assertEquals(1, clock.scheduled)
        assertTrue(clock.pending.isEmpty())
        assertTrue("配信版または元PDFが一致しません" in f.presentation().message)
        assertEquals(2, f.network.bodies(2032))
        assertEquals(4, f.network.statuses(2032))
        assertEquals(0, f.network.unexpected)
    }

    @Test fun manualCheckSupersedesPendingFollowUpWithoutAnExtraRequest() = runTest {
        val f = fixture()
        val clock = ManualClock()
        f.model = f.loaded(retry = clock)
        f.network.checking = true
        f.check(2032)
        f.assertRetryPending(clock)
        f.network.checking = false
        f.check(2032, force = true)
        clock.advance()
        f.settle()
        assertEquals(2, f.network.statuses(2032))
        assertEquals(1, clock.scheduled)
        assertTrue(clock.pending.isEmpty())
        assertFalse(f.presentation().warning)
    }

    @Test fun foregroundResumesTheRemainingBudgetWithoutRepeatingTheInitialRequest() = runTest {
        for (backgroundSeconds in listOf(0L, 120L)) {
            val f = fixture()
            val clock = ManualClock()
            f.model = f.loaded(retry = clock)
            f.network.checking = true
            f.check(2032)
            f.finishRetry(clock)
            f.assertRetryPending(clock)
            f.model.setSourceChecksActive(false)
            clock.advance()
            f.settle()
            f.advanceTime(backgroundSeconds)
            f.model.setSourceChecksActive(true)
            val resumed = f.model.checkSource(2032)
            f.settle()
            if (backgroundSeconds == 0L) {
                assertNull(resumed)
                assertEquals(2, f.network.statuses(2032))
                f.finishRetry(clock)
            }
            assertEquals(3, f.network.statuses(2032))
            f.finishRetry(clock)
            assertEquals(4, f.network.statuses(2032))
            f.advanceTime(120)
            assertNull(f.model.checkSource(2032))
            assertTrue(clock.pending.isEmpty())
        }
    }

    @Test fun checkingBoundaryIsSixtySecondsAndCoalescesInFlightResponses() = runTest {
        val f = fixture()
        val clock = ManualClock()
        f.model = f.loaded(retry = clock)
        f.network.checking = true
        f.check(2032)
        f.assertRetryPending(clock)
        f.advanceTime(59)
        assertNull(f.model.checkSource(2032))
        assertEquals(1, f.network.statuses(2032))
        f.network.checking = false
        f.advanceTime(1)
        val first = assertNotNull(f.model.checkSource(2032))
        val second = assertNotNull(f.model.checkSource(2032))
        f.settle()
        assertTrue(first.await())
        assertTrue(second.await())
        assertEquals(2, f.network.statuses(2032))
        assertNull(f.model.checkSource(2032))
        assertFalse(f.presentation().warning)
    }

    @Test fun dailyExpiryStartsAutomaticRequestBeforeTwelveHourCacheExpires() = runTest {
        val f = fixture()
        val clock = ManualClock()
        f.advanceTime(23 * 3_600)
        f.root.resolve(SchoolEventsStore.directoryName).resolve("events-2033.json").deleteExisting()
        val value = assertNotNull(f.store.loadAll()[2032])
        f.advanceTime(1)
        f.store.save(value.copy(lastEventsCheckedAt = f.now))
        f.model = f.loaded(expiry = clock)
        f.model.refreshAtStartup()
        f.settle()
        assertEquals(1, f.network.statuses(2032))
        assertEquals(0, f.network.bodies(2032))
        assertFalse(f.presentation().warning)
        assertEquals(listOf(Duration.ofSeconds(3_599)), clock.pending.map { it.first })
        f.advanceTime(3_599)
        f.network.stale = true
        clock.advance()
        f.settle()
        assertEquals(2, f.network.statuses(2032))
        assertEquals(Instant.parse(f.network.successAt), f.presentation().lastSuccessAt)
        assertFalse(f.presentation().warning)
        assertNull(f.model.checkSource(2032))
    }

    @Test fun offlineCacheExpiryPublishesPresentationWithoutRequestingData() = runTest {
        val f = fixture()
        val clock = ManualClock()
        f.model = f.loaded(expiry = clock)
        f.check(2032)
        f.model.setNetworkReachable(false)
        f.settle()
        val lastSuccess = assertNotNull(f.presentation().lastSuccessAt)
        assertTrue("一致" in f.presentation().message)
        assertEquals(listOf(Duration.ofSeconds(43_200)), clock.pending.map { it.first })
        val revision = f.model.state.value.sourcePresentationRevision
        f.advanceTime(43_200)
        clock.advance()
        f.settle()
        assertTrue(f.model.state.value.sourcePresentationRevision > revision)
        val presentation = f.presentation()
        assertTrue("古く" in presentation.message)
        assertEquals(lastSuccess, presentation.lastSuccessAt)
        assertFalse(presentation.warning)
        assertEquals(1, f.model.projectionBuildCount)
        assertEquals(0, f.network.bodies(2032))
        assertEquals(1, f.network.statuses(2032))
    }

    @Test fun metadataRequestIsCoalescedCachedPersistedAndFailureRetainsEvents() = runTest {
        val f = fixture()
        val generation = f.model.scheduleGeneration
        val original = f.model.saved[2032]?.payload
        f.network.holdStatus = true
        val first = assertNotNull(f.model.checkSource(2032))
        val second = assertNotNull(f.model.checkSource(2032, force = true))
        f.settle()
        assertFalse(f.model.busy)
        assertTrue(f.model.ready)
        assertEquals(1, f.network.statuses(2032))
        f.network.holdStatus = false
        f.network.release()
        f.settle()
        assertTrue(first.await() && second.await())
        assertNull(f.model.checkSource(2032))
        assertFalse(f.presentation().warning)
        assertEquals(generation, f.model.scheduleGeneration)
        assertEquals(1, f.model.projectionBuildCount)
        assertNull(f.loaded().checkSource(2032))
        f.advanceTime(43_199)
        assertNull(f.model.checkSource(2032))
        f.advanceTime(1)
        assertNotNull(f.check(2032))
        assertEquals(2, f.network.statuses(2032))
        val previous = f.model.sourceStatuses[2032]
        f.network.statusHTTP = 503
        assertEquals(false, f.check(2032, force = true))
        assertEquals(previous, f.model.sourceStatuses[2032])
        assertNotNull(f.model.sourceErrors[2032])
        assertEquals(original, f.model.saved[2032]?.payload)
        assertFalse(f.model.failed)
        assertEquals(0, f.network.unexpected)
    }

    @Test fun startupForegroundManualUnchangedAndNewResponsesBindEachYearAndVersion() = runTest {
        val f = fixture()
        val firstAdopted = f.model.saved[2032]?.fetchedAt
        f.model.refreshAtStartup()
        f.settle()
        assertEquals(f.now, f.model.saved[2032]?.lastEventsCheckedAt)
        assertEquals(firstAdopted, f.model.saved[2032]?.fetchedAt)
        assertNull(f.model.sourceCheckMessage)
        for (year in listOf(2032, 2033)) {
            assertEquals(1, f.network.bodies(year))
            assertEquals(1, f.network.statuses(year))
        }
        f.advanceTime(43_200)
        f.model.refreshAtStartup()
        f.settle()
        assertEquals(2, f.network.bodies(2032))
        assertEquals(2, f.network.statuses(2032))
        f.fetch(2032)
        assertEquals("2032年度の学校行事に更新はありません。", f.model.message)
        assertEquals(3, f.network.statuses(2032))
        val healthy2033 = f.model.saved[2033]?.payload
        f.network.updated = true
        f.network.oldStatusVersion = true
        f.fetch(2032)
        assertEquals("2032年度の学校行事を取得しました。", f.model.message)
        assertEquals("架空更新行事", f.title(2032))
        assertEquals(
            "sha256-" + SourceStatusScenario.hash(SourceStatusScenario.events(2032, updated = true)),
            f.model.saved[2032]?.dataVersion,
        )
        assertTrue("配信版または元PDFが一致しません" in f.presentation().message)
        assertEquals(healthy2033, f.model.saved[2033]?.payload)
        f.network.oldStatusVersion = false
        f.check(2032, force = true)
        assertFalse(f.presentation().warning)
        assertEquals(f.model.saved[2032]?.dataVersion, f.loaded().saved[2032]?.dataVersion)
        assertEquals(0, f.network.unexpected)
    }

    @Test fun oldInflightSnapshotAndCancellationCannotPublishMetadataIntoNewData() = runTest {
        val f = fixture()
        f.network.holdStatus = true
        val old = assertNotNull(f.model.checkSource(2032))
        f.settle()
        f.model.setSourceChecksActive(false)
        assertFalse(f.model.isChecking(2032))
        assertNull(f.model.sourceStatuses[2032])
        f.network.updated = true
        f.network.holdStatus = false
        // Start the next phase before awaiting the cancelled foreground owner.
        assertTrue(f.model.refreshInBackground())
        assertEquals("架空更新行事", f.title(2032))
        assertEquals(2, f.network.statuses(2032))
        val adopted = f.model.sourceStatuses[2032]
        f.network.oldStatusVersion = true
        f.network.release()
        f.settle()
        assertFalse(old.await())
        assertEquals(adopted, f.model.sourceStatuses[2032])
        f.network.holdStatus = true
        f.model.setSourceChecksActive(true)
        val cancelled = assertNotNull(f.model.checkSource(2032, force = true))
        f.settle()
        f.model.cancel()
        f.settle()
        assertFalse(cancelled.await())
        assertEquals(adopted, f.model.sourceStatuses[2032])
        assertFalse(f.model.busy)
        f.network.holdStatus = false
        f.network.oldStatusVersion = false
        f.network.release()
        f.check(2032)
        assertFalse(f.presentation().warning)
        assertEquals(0, f.network.unexpected)
    }

    @Test fun v2MigrationUsesAnIndependentValidatorAndPreservesV1UntilValidatedSave() = runTest {
        val f = fixture()
        f.model = f.loaded(format = SchoolEventsFormat.v2)
        val old = assertNotNull(f.model.saved[2032])
        f.network.bodyHTTP = 503
        f.fetch(2032)
        assertTrue(f.model.failed)
        assertEquals(old, f.model.saved[2032])
        assertNull(f.model.saved[2032]?.lastEventsCheckedAt)
        assertEquals(old.payload, f.loaded(format = SchoolEventsFormat.v2).saved[2032]?.payload)

        f.network.bodyHTTP = 200
        f.fetch(2032)
        val adopted = assertNotNull(f.model.saved[2032])
        assertEquals(SchoolEventsFormat.v2, adopted.payload.format)
        assertEquals("stable-fixture", adopted.payload.identifiedEvents?.first()?.eventId)
        assertEquals(f.now, adopted.lastEventsCheckedAt)
        assertEquals(SchoolEventsFormat.v2, f.model.sourceStatuses[2032]?.requestedTarget?.format)
        assertTrue(assertNotNull(f.model.sourceStatuses[2032]).matches(adopted))
        assertEquals(listOf<String?>(null, null), f.network.bodyValidators)

        f.advanceTime(3_600)
        f.fetch(2032)
        assertEquals(adopted.fetchedAt, f.model.saved[2032]?.fetchedAt)
        assertEquals(f.now, f.model.saved[2032]?.lastEventsCheckedAt)
        assertEquals(adopted.apiETag, f.network.bodyValidators.last())
        assertEquals(0, f.network.unexpected)
    }

    @Test fun bodyTimeoutBackoffAndRepeated200RespectPersistedConfirmation() = runTest {
        val f = fixture()
        f.model.refreshAtStartup()
        f.settle()
        val original = assertNotNull(f.model.saved[2032])
        f.advanceTime(3_599)
        f.model.reevaluate()
        f.settle()
        assertEquals(1, f.network.bodies(2032))
        f.network.bypassNotModified = true
        f.network.bodyHTTP = 503
        f.advanceTime(1)
        f.model.reevaluate()
        f.settle()
        assertEquals(2, f.network.bodies(2032))
        assertEquals(original.lastEventsCheckedAt, f.model.saved[2032]?.lastEventsCheckedAt)

        f.advanceTime(899)
        f.model.setNetworkReachable(false)
        f.model.reevaluate()
        f.settle()
        assertEquals(2, f.network.bodies(2032))
        f.network.bodyHTTP = 200
        f.advanceTime(1)
        f.model.setNetworkReachable(true)
        f.settle()
        assertEquals(3, f.network.bodies(2032))
        assertEquals(f.now, f.model.saved[2032]?.lastEventsCheckedAt)
        assertEquals(original.fetchedAt, f.model.saved[2032]?.fetchedAt)
        assertEquals(original.payload, f.model.saved[2032]?.payload)
        assertEquals(0, f.network.unexpected)
    }

    @Test fun anInvalidBodyKeepsTheSavedEvents() = runTest {
        val f = fixture()
        val network = object : HttpNetwork {
            override suspend fun read(request: HttpRequest, maximum: Int) =
                HttpResponse(200, mapOf("ETag" to "\"wrong\""), SourceStatusScenario.events(2032, updated = true, format = "v2"))
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val model = SchoolEventsModel(
            f.root, network, CoroutineScope(backgroundScope.coroutineContext + dispatcher), SourceStatusScenario.endpoint,
            io = dispatcher, now = { f.now }, waitForSourceExpiry = ManualClock()::wait, waitForSourceRetry = ManualClock()::wait,
        )
        model.loadIfNeeded()
        f.settle()
        val before = model.saved
        model.fetch(2032)
        f.settle()
        assertTrue(model.failed)
        assertEquals("学校行事APIの内容を確認できません。", model.message)
        assertEquals(before, model.saved)
        assertEquals(before[2032], f.store.loadAll()[2032])
    }

    @Test fun repeatedLoadsJoinAndDiscardedLoadsCannotPublish() = runTest {
        val network = ProjectionNetwork()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = SchoolEventsStore(root.resolve(SchoolEventsStore.directoryName))
        val saved = network.payload(2032)
        store.save(saved)
        fun model() = SchoolEventsModel(
            root, network, CoroutineScope(backgroundScope.coroutineContext + dispatcher), "https://events.example.invalid/events",
            SchoolEventsFormat.v1, io = dispatcher, startsActive = false,
        )
        val first = model()
        first.loadIfNeeded()
        first.loadIfNeeded()
        first.waitForLoad()
        assertEquals(1, first.projectionBuildCount)
        assertEquals(saved, first.saved[2032]?.payload)
        val second = model()
        second.loadIfNeeded()
        second.resetForRetention()
        val latest = network.payload(2032, updated = true)
        store.save(latest)
        second.loadIfNeeded()
        second.waitForLoad()
        runCurrent()
        assertEquals(1, second.projectionBuildCount)
        assertEquals(setOf(2032), second.saved.keys)
        assertEquals(latest, second.saved[2032]?.payload)
    }
}
