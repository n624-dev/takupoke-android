package jp.n624.takupoke.core.status

import java.time.Duration
import java.time.Instant
import java.util.UUID
import jp.n624.takupoke.core.events.SchoolEventsModel
import jp.n624.takupoke.core.events.SchoolEventsSourcePresentation
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.links.LinksModel
import jp.n624.takupoke.core.mapping.MappingModel
import jp.n624.takupoke.core.status.StatusPresentation.Tone
import jp.n624.takupoke.core.syllabus.SyllabusModel
import jp.n624.takupoke.core.times.TimetableTimesModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The timetable files' part of the status check. It is a run of its own, apart from the Timetable Files screen's. */
interface StatusFileChecks {
    /** One sentence per result, for example 「4ファイルを確認しました。変更はありません。」. */
    data class Result(val message: String, val needsAttention: Boolean)

    /** Starts checking the selected files. Null when no file can be checked. */
    fun start(): UUID?

    suspend fun waitUntilFinished(run: UUID, limit: Duration? = null)

    /** Stops only this run's own work. */
    fun cancel(run: UUID)

    fun result(run: UUID): Result?

    /** The user stopped the files of this run, on any screen. */
    fun wasCancelledByUser(run: UUID): Boolean
}

data class StatusCheckState(
    val running: Boolean = false,
    val cancelled: Boolean = false,
    /** The run of the timetable files. */
    val files: UUID? = null,
    val finishedAt: Instant? = null,
    /** The first sentence of the result, for example 「確認が完了しました。」. */
    val headline: String = "",
    /** One line per kind of data that has something to tell. */
    val details: List<String> = emptyList(),
    val tone: Tone = Tone.good,
)

/**
 * 「更新状況を確認」 on the status screen: the files, the distributed data, the saved school events and
 * the services in one operation. It never signs in, opens a file picker or starts a first download.
 * There is one instance, so progress and result survive leaving the screen. Use it on the thread of [scope].
 */
class StatusCheckCenter(
    private val events: SchoolEventsModel,
    private val links: LinksModel,
    private val mappings: MappingModel,
    private val times: TimetableTimesModel,
    private val syllabus: SyllabusModel,
    private val services: ServiceStatusModel,
    private val files: StatusFileChecks,
    /** The saved data is open and no account operation is running. */
    private val canCheckDistributedData: () -> Boolean,
    private val scope: CoroutineScope,
    private val now: () -> Instant = Instant::now,
) {
    private val mutableState = MutableStateFlow(StatusCheckState())
    val state: StateFlow<StatusCheckState> = mutableState.asStateFlow()

    private var work: Job? = null

    /** The year whose events this check asked for. */
    private var eventsYear: Int? = null

    /** This check's own school events request is still running. */
    private var eventsRunning = false

    /** The distributed data was really checked, not skipped. */
    private var distributedChecked = false

    /** [year] is the selected school year of the events. */
    fun start(year: Int?) {
        if (state.value.running) return
        eventsYear = null
        eventsRunning = false
        distributedChecked = false
        mutableState.value = StatusCheckState(running = true)
        val run = files.start()
        mutableState.update { it.copy(files = run) }
        scope.launch {
            val job = launch { check(year, run) }
            work = job
            job.join()
            // Files that were running when the check was stopped still report how they ended, so the result can count them.
            if (state.value.cancelled && run != null) files.waitUntilFinished(run, CANCEL_WAIT)
            finish(run)
        }
    }

    private suspend fun check(year: Int?, run: UUID?) = coroutineScope {
        launch { services.refresh() }
        if (canCheckDistributedData()) {
            events.reevaluate()
            coroutineScope {
                launch { links.refresh(force = true) }
                launch { mappings.check() }
                launch { times.check() }
                launch { syllabus.check() }
            }
            distributedChecked = true
        }
        // Only a year that is already saved; a first download stays an explicit operation.
        val request = year?.takeIf { it in events.saved }?.let(events::fetch)
        if (request != null) {
            eventsYear = year
            eventsRunning = true
            try {
                request.join()
            } finally {
                eventsRunning = false
            }
        }
        if (run != null) files.waitUntilFinished(run)
    }

    /** Stops only what this check started. Other operations are left alone. */
    fun cancel() {
        val current = state.value
        if (!current.running || current.cancelled) return
        mutableState.update { it.copy(cancelled = true) }
        if (eventsRunning) events.cancel()
        current.files?.let(files::cancel)
        work?.cancel()
    }

    private fun finish(run: UUID?) {
        val cancelled = state.value.cancelled
        val result = StatusCheckResult.make(
            cancelled = cancelled || run != null && files.wasCancelledByUser(run),
            files = run?.let(files::result),
            distributed = if (!cancelled && distributedChecked) distributed() else null,
            events = eventsYear?.takeIf { !cancelled }?.let(::eventsLine),
        )
        work = null
        mutableState.update {
            it.copy(
                running = false, finishedAt = now(), headline = result.headline, details = result.details, tone = result.tone,
            )
        }
    }

    private fun distributed() =
        DistributedEvidence(links.state.value, mappings.state.value, times.state.value, syllabus.state.value)

    private fun eventsLine(year: Int): StatusFileChecks.Result {
        val format = events.saved[year]?.payload?.format?.name ?: "v2"
        val source = services.state.value.eventsPresentation(year, format, events.sourcePresentation(year), now())
        return StatusCheckResult.events(events.didFailCheck(year), events.isChecking(year), source)
    }

    private companion object {
        /** After a cancel, how long to wait for running files to report their end. */
        val CANCEL_WAIT: Duration = Duration.ofSeconds(60)
    }
}

/** The text of a finished status check. */
internal data class StatusCheckResult(val headline: String, val details: List<String>, val tone: Tone) {
    companion object {
        /** [distributed] is null when that data was not checked. A cancelled file run may still have a [files] result. */
        fun make(
            cancelled: Boolean, files: StatusFileChecks.Result?, distributed: DistributedEvidence?, events: StatusFileChecks.Result?,
        ): StatusCheckResult {
            val lines = mutableListOf<String>()
            var attention = false
            if (files != null) {
                lines += files.message
                attention = files.needsAttention
            }
            if (distributed != null) {
                val updates = distributed.all.filter { it.second.current != null && it.second.updateAvailable }.map { it.first }
                val failures = distributed.all.filter { it.second.failed }.map { it.first }
                val separator = tr("、")
                if (updates.isNotEmpty()) {
                    lines += tr("%@に更新があります。学校アカウントで更新できます。", updates.joinToString(separator))
                }
                if (failures.isNotEmpty()) lines += tr("%@の更新状況を確認できませんでした。", failures.joinToString(separator))
                attention = attention || updates.isNotEmpty() || failures.isNotEmpty()
            }
            if (events != null) {
                lines += events.message
                attention = attention || events.needsAttention
            }
            return when {
                cancelled -> StatusCheckResult(tr("更新状況の確認を中止しました。"), lines, Tone.neutral)
                attention -> StatusCheckResult(tr("確認が必要なデータがあります。"), lines, Tone.attention)
                else -> StatusCheckResult(tr("確認が完了しました。"), lines, Tone.good)
            }
        }

        fun events(failed: Boolean, checking: Boolean, source: SchoolEventsSourcePresentation?): StatusFileChecks.Result = when {
            failed -> StatusFileChecks.Result(tr("学校行事を確認できませんでした。"), true)
            source?.updateWaiting == true -> StatusFileChecks.Result(tr("学校行事は配信元の更新待ちです。"), true)
            checking || source?.evidence == SchoolEventsSourcePresentation.Evidence.checking ->
                StatusFileChecks.Result(tr("学校行事を確認しました。元PDFは配信元で確認中です。"), false)
            else -> StatusFileChecks.Result(tr("学校行事を確認しました。"), false)
        }
    }
}
