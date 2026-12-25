package jp.n624.takupoke.core.status

import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.events.SchoolEventsModel
import jp.n624.takupoke.core.events.SchoolEventsSourcePresentation
import jp.n624.takupoke.core.events.SchoolEventsSourcePresentation.Evidence
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.DistributedDataState
import jp.n624.takupoke.core.status.StatusPresentation.Tone

/** The data sets that come from the school account. */
data class DistributedEvidence(
    val links: DistributedDataState<*>,
    val mappings: DistributedDataState<*>,
    val times: DistributedDataState<*>,
    val syllabus: DistributedDataState<*>,
) {
    /** In display order, with the displayed names. */
    val all: List<Pair<String, DistributedDataState<*>>>
        get() = listOf(
            tr("リンク一覧") to links, tr("名称データ") to mappings, tr("授業時刻") to times, tr("シラバス") to syllabus,
        )
}

/** The timetable files. [updates] has one item per kind of file, or per model while its saved data is not ready. */
data class FileStatusEvidence(val ready: Boolean, val failed: Boolean, val updates: List<DataStatusItem>)

/** The app's own state. [loadedSchoolYear] is the year of the opened saved data. */
data class DeviceStatusEvidence(
    val network: NetworkPathState?,
    val readyForCurrentPeriod: Boolean,
    val loadedSchoolYear: Int?,
    /** Set when the data of the previous period could not be deleted. */
    val retentionFailureMessage: String?,
)

/** Both the settings summary and the status screen read this. [year] is null when the entered school year is invalid. */
class AppStatusEvidence(
    private val events: SchoolEventsModel,
    private val distributed: DistributedEvidence,
    val services: ServiceStatusState,
    private val files: FileStatusEvidence,
    private val device: DeviceStatusEvidence,
    val year: Int?,
    private val now: Instant = Instant.now(),
) {
    private fun format(year: Int): String = events.saved[year]?.payload?.format?.name ?: "v2"

    private fun source(year: Int): SchoolEventsSourcePresentation? =
        services.eventsPresentation(year, format(year), events.sourcePresentation(year), now)

    /**
     * A version check that succeeded stays until a newer observation or a different saved version
     * replaces it; the service information expiring alone does not remove it.
     */
    private fun currentEventsVersion(year: Int) = services.recordedEventVersion(year, format(year), now)

    /**
     * Only a valid current observation can show that the publisher has a newer version. An older
     * record that differs from the saved data just leaves the check unconfirmed.
     */
    private fun observesCurrentEventsVersion(year: Int) = services.onlineEventVersion(year, format(year), now) != null

    val eventsStatus: StatusPresentation
        get() {
            val year = year ?: return StatusPresentation(tr("学校年度を確認してください"), Tone.attention)
            val source = source(year)
            if (source?.updateWaiting == true) {
                return StatusPresentation(tr("更新待ち"), Tone.attention, source.warningMessage, DataUpdateState.updateWaiting)
            }
            return StatusPresentation.schoolEvents(
                ready = events.ready, failed = events.failed, checking = events.busy || events.isChecking(year),
                cacheFailed = year in events.failedCacheYears, acquired = events.saved[year] != null, source = source,
            )
        }

    val eventsReview: StatusPresentation
        get() {
            val year = year ?: return FunctionalStatusSnapshot.unknown
            val version = currentEventsVersion(year) ?: return FunctionalStatusSnapshot.unknown
            if (version.dataVersion != events.saved[year]?.dataVersion || !isReviewed(version)) return FunctionalStatusSnapshot.unknown
            return StatusPresentation(tr("確認済み"), Tone.good)
        }

    val eventsLastReviewedAt: Instant?
        get() {
            val year = year ?: return null
            val saved = events.saved[year] ?: return null
            val version = services.eventPublisher.observation(year, format(year))?.version ?: return null
            return version.reviewCheckedAt.takeIf { version.dataVersion == saved.dataVersion && isReviewed(version) }
        }

    private fun isReviewed(version: FunctionalStatusSnapshot.EventVersion): Boolean =
        version.reviewState == "reviewed" && version.reviewCheckedAt?.let { it <= now } == true

    val eventsRevision: StatusPresentation
        get() {
            val saved = year?.let { events.saved[it] } ?: return StatusPresentation(tr("未取得"), Tone.neutral)
            val version = currentEventsVersion(year) ?: return FunctionalStatusSnapshot.unknown
            val savedVersion = saved.dataVersion ?: return FunctionalStatusSnapshot.unknown
            return when {
                savedVersion == version.dataVersion -> StatusPresentation(tr("配信版と一致"), Tone.good)
                !observesCurrentEventsVersion(year) -> FunctionalStatusSnapshot.unknown
                source(year)?.updateWaiting == true -> StatusPresentation(tr("保存済み"), Tone.neutral)
                else -> StatusPresentation(tr("更新あり"), Tone.attention)
            }
        }

    /** The data in use: this school year's events, the distributed data and the timetable files. */
    val summary: StatusPresentation
        get() = StatusPresentation.dataSummary(
            listOf(DataStatusItem(tr("学校行事"), eventsUpdateState)) +
                distributed.all.map { (title, state) -> DataStatusItem(title, updateState(state)) } + files.updates,
        )

    private fun updateState(state: DistributedDataState<*>) = DataUpdateState.distributed(
        acquired = state.current != null, updateAvailable = state.updateAvailable, failed = state.failed,
        busy = state.busy || !state.ready && !state.failed, confirmation = state.revisionConfirmation,
    )

    internal val eventsUpdateState: DataUpdateState
        get() {
            if (!events.ready) return if (events.failed) DataUpdateState.unavailable else DataUpdateState.checking
            val year = device.loadedSchoolYear ?: SchoolDate.today().schoolYear
            if (year in events.failedCacheYears) return DataUpdateState.unavailable
            val checkFailed = events.didFailBodyCheck(year) || events.sourceErrors[year] != null
            val saved = events.saved[year]
                ?: return DataUpdateState.withoutLocalData(checking = events.isChecking(year), failed = checkFailed)
            val source = source(year)
            if (source?.updateWaiting == true || source?.evidence == Evidence.differs) return DataUpdateState.updateWaiting
            if (events.isChecking(year) || source?.evidence == Evidence.checking) return DataUpdateState.checking
            if (checkFailed) return DataUpdateState.failed
            val version = currentEventsVersion(year) ?: return DataUpdateState.unconfirmed
            val savedVersion = saved.dataVersion ?: return DataUpdateState.unconfirmed
            if (version.dataVersion != savedVersion) {
                return if (observesCurrentEventsVersion(year)) DataUpdateState.updateAvailable else DataUpdateState.unconfirmed
            }
            val stored = events.sourcePresentation(year)
            val confirmed = stored?.evidence == Evidence.matched && stored.warningMessage == null && isReviewed(version)
            return if (confirmed) DataUpdateState.confirmed else DataUpdateState.unconfirmed
        }

    /** The status screen's one row for all timetable files: which file needs attention, if any. */
    val fileSummary: StatusPresentation get() = StatusPresentation.dataSummary(files.updates)

    val serviceWarnings: List<MonitoredService>
        get() = MonitoredService.entries.filter { service ->
            services.cache.presentation(service, now).needsAttention ||
                service.featureIDs.any { services.featureStatus(it, service, now).needsAttention }
        }

    val networkStatus: StatusPresentation get() = StatusPresentation.network(device.network)

    val storageStatus: StatusPresentation
        get() {
            device.retentionFailureMessage?.let {
                return StatusPresentation(tr("保存データを利用できません"), Tone.unavailable, it)
            }
            val states = distributed.all.map { it.second }
            val unreadable = !files.ready && files.failed || !events.ready && events.failed || states.any { !it.ready && it.failed }
            if (unreadable) return StatusPresentation(tr("保存データを読み込めません"), Tone.unavailable)
            val ready = device.readyForCurrentPeriod && files.ready && events.ready && states.all { it.ready }
            return if (ready) StatusPresentation(tr("保存先を利用可能"), Tone.good)
            else StatusPresentation(tr("保存データを確認中"), Tone.checking)
        }

    companion object {
        /** The school year of the events setting. Empty means the current one; null means that it is not a year. */
        fun selectedYear(value: String, today: LocalDate): Int? {
            val text = value.trim()
            if (text.isEmpty()) return today.schoolYear
            if (text.length != 4) return null
            return text.toIntOrNull()?.takeIf { it in 1900..9998 }
        }
    }
}
