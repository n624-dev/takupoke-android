package jp.n624.takupoke.core.status

import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.core.events.SchoolEventsFixture
import jp.n624.takupoke.core.events.SourceStatusScenario
import jp.n624.takupoke.core.events.selectedEventsYear
import jp.n624.takupoke.core.mapping.DistributedDataState
import jp.n624.takupoke.core.mapping.DistributedRevisionConfirmation
import jp.n624.takupoke.core.status.StatusPresentation.Tone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir

private const val VALID = "\"checkedAt\":\"2032-05-01T03:04:00Z\",\"validUntil\":\"2032-05-01T03:07:00Z\""

class AppStatusEvidenceTest {
    @TempDir
    lateinit var root: Path

    private val now = Instant.parse("2032-05-01T03:05:00Z")
    private val installed = DistributedRevisionConfirmation.Installation(acquiredAt = now)
    private val confirmed = DistributedDataState(
        current = "saved", ready = true,
        revisionConfirmation = DistributedRevisionConfirmation(
            installed, lastAttemptAt = now, outcome = DistributedRevisionConfirmation.Outcome.adopted,
        ),
    )
    private val distributed = DistributedEvidence(confirmed, confirmed, confirmed, confirmed)
    private val files =
        FileStatusEvidence(ready = true, failed = false, updates = listOf(DataStatusItem("架空資料", DataUpdateState.confirmed)))
    private val device = DeviceStatusEvidence(NetworkPathState.satisfied, true, 2032, null)

    private fun services(data: ByteArray, reviewed: Boolean = true): ServiceStatusState {
        val review = if (reviewed) "\"reviewed\",\"reviewCheckedAt\":\"2032-05-01T03:00:00Z\"" else "\"unknown\",\"reviewCheckedAt\":null"
        val version = """{"schoolYear":2032,"format":"v1","dataVersion":"sha256-${SourceStatusScenario.hash(data)}",
            "sourceState":"matched","sourceCheckedAt":"2032-05-01T03:03:00Z","reviewState":$review}"""
        val bytes = functionalStatus(period = VALID, events = "{$VALID,\"versions\":[$version]}")
        val snapshot = FunctionalStatusSnapshot.decode(bytes, MonitoredService.api)
        return ServiceStatusState(
            functional = mapOf(MonitoredService.api to snapshot), eventPublisher = EventPublisherStatus(null).accept(snapshot, now),
        )
    }

    private fun SchoolEventsFixture.evidence(
        services: ServiceStatusState,
        distributed: DistributedEvidence = this@AppStatusEvidenceTest.distributed,
        files: FileStatusEvidence = this@AppStatusEvidenceTest.files,
        device: DeviceStatusEvidence = this@AppStatusEvidenceTest.device,
        year: Int? = 2032,
        at: Instant = this@AppStatusEvidenceTest.now,
    ) = AppStatusEvidence(model, distributed, services, files, device, year, at)

    @Test
    fun selectedYearAcceptsOnlyFourDigitYears() {
        val today = LocalDate.of(2033, 3, 31)
        for (text in listOf("", " ", " 2031 ", "1900", "9998", "２０３１", "20３1")) {
            assertEquals(selectedEventsYear(text, 2032), AppStatusEvidence.selectedYear(text, today), text)
        }
        assertEquals(2032, AppStatusEvidence.selectedYear(" ", today))
        assertEquals(2031, AppStatusEvidence.selectedYear(" 2031 ", today))
        for (value in listOf("1899", "9999", "203", "+203", "02032", "年度")) {
            assertNull(AppStatusEvidence.selectedYear(value, today), value)
        }
    }

    @Test
    fun manualResultsAndFailuresBelongToTheRequestedYear() = runTest {
        val fixture = SchoolEventsFixture(this, root)
        val model = fixture.model
        val services = services(SourceStatusScenario.events(2032))
        model.fetch(2032)!!.join()
        val healthy = fixture.evidence(services).eventsStatus
        assertEquals(Tone.good, healthy.tone)
        assertNull(model.state.value.messageFor(2033))

        fixture.network.bodyHTTP = 404
        model.fetch(2033)!!.join()
        assertEquals(Tone.attention, fixture.evidence(services, year = 2033).eventsStatus.tone)
        assertEquals(model.message, model.state.value.messageFor(2033))
        assertNull(model.state.value.messageFor(2032))
        assertEquals(healthy, fixture.evidence(services).eventsStatus)

        model.fetch(2031)!!.join()
        assertEquals(Tone.attention, fixture.evidence(services, year = 2031).eventsStatus.tone)
        assertEquals(healthy, fixture.evidence(services).eventsStatus)
    }

    @Test
    fun eventsAreConfirmedOnlyWithMatchedSourceAndReviewedVersion() = runTest {
        val fixture = SchoolEventsFixture(this, root)
        val saved = SourceStatusScenario.events(2032)
        assertEquals(DataUpdateState.unconfirmed, fixture.evidence(services(saved)).eventsUpdateState)
        fixture.check(2032)

        val confirmed = fixture.evidence(services(saved))
        assertEquals(DataUpdateState.confirmed, confirmed.eventsUpdateState)
        assertEquals("更新確認済み", confirmed.summary.title)
        assertEquals(Tone.good, confirmed.eventsReview.tone)
        assertEquals(Tone.good, confirmed.eventsRevision.tone)
        assertEquals(Instant.parse("2032-05-01T03:00:00Z"), confirmed.eventsLastReviewedAt)

        val unreviewed = fixture.evidence(services(saved, reviewed = false))
        assertEquals(DataUpdateState.unconfirmed, unreviewed.eventsUpdateState)
        assertEquals(Tone.unknown, unreviewed.eventsReview.tone)
        assertNull(unreviewed.eventsLastReviewedAt)
    }

    @Test
    fun onlyACurrentObservationShowsANewerVersion() = runTest {
        val fixture = SchoolEventsFixture(this, root)
        fixture.check(2032)
        val newer = services(SourceStatusScenario.events(2032, updated = true))
        val current = fixture.evidence(newer)
        assertEquals(DataUpdateState.updateAvailable, current.eventsUpdateState)
        assertEquals("更新あり", current.eventsRevision.title)

        val expired = fixture.evidence(newer, at = now.plusSeconds(600))
        assertEquals(DataUpdateState.unconfirmed, expired.eventsUpdateState)
        assertEquals(FunctionalStatusSnapshot.unknown, expired.eventsRevision)

        // The record of a check that succeeded outlives the service information.
        val same = fixture.evidence(services(SourceStatusScenario.events(2032)), at = now.plusSeconds(600))
        assertEquals(DataUpdateState.confirmed, same.eventsUpdateState)
    }

    @Test
    fun invalidYearAndUnsavedYearAreNotConfirmed() = runTest {
        val fixture = SchoolEventsFixture(this, root)
        val none = ServiceStatusState()
        assertEquals(Tone.attention, fixture.evidence(none, year = null).eventsStatus.tone)
        assertEquals("未取得", fixture.evidence(none, year = 2031).eventsRevision.title)
        assertEquals("未取得", fixture.evidence(none, year = 2031).eventsStatus.title)
        assertEquals(DataUpdateState.unused, fixture.evidence(none, device = device.copy(loadedSchoolYear = 2031)).eventsUpdateState)
    }

    @Test
    fun summaryNamesTheDataThatNeedsAttention() = runTest {
        val fixture = SchoolEventsFixture(this, root)
        val updated = fixture.evidence(
            ServiceStatusState(), distributed = distributed.copy(times = confirmed.copy(updateAvailable = true)),
        )
        assertEquals("授業時刻に更新があります", updated.summary.title)
        val loading = fixture.evidence(ServiceStatusState(), distributed = distributed.copy(links = DistributedDataState<String>()))
        assertEquals("更新を確認中", loading.summary.title)
        val broken = fixture.evidence(
            ServiceStatusState(), files = files.copy(updates = listOf(DataStatusItem("架空資料", DataUpdateState.unavailable))),
        )
        assertEquals("架空資料を利用できません", broken.summary.title)
        assertEquals(broken.summary, broken.fileSummary)
    }

    @Test
    fun storageStateSeparatesFailureLoadingAndRetention() = runTest {
        val fixture = SchoolEventsFixture(this, root)
        val none = ServiceStatusState()
        assertEquals(Tone.good, fixture.evidence(none).storageStatus.tone)
        assertEquals(Tone.checking, fixture.evidence(none, device = device.copy(readyForCurrentPeriod = false)).storageStatus.tone)
        val loading = distributed.copy(syllabus = DistributedDataState<String>())
        assertEquals(Tone.checking, fixture.evidence(none, distributed = loading).storageStatus.tone)
        val failed = distributed.copy(syllabus = DistributedDataState<String>(failed = true))
        assertEquals("保存データを読み込めません", fixture.evidence(none, distributed = failed).storageStatus.title)
        // A failed check of data that could be read is not a storage problem.
        val checked = distributed.copy(syllabus = confirmed.copy(failed = true))
        assertEquals(Tone.good, fixture.evidence(none, distributed = checked).storageStatus.tone)
        val retention = fixture.evidence(none, device = device.copy(retentionFailureMessage = "架空の理由")).storageStatus
        assertEquals("架空の理由", retention.detail)
        assertEquals(Tone.unavailable, retention.tone)
    }
}
