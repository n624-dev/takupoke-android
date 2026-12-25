package jp.n624.takupoke.android.status

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Duration
import java.util.UUID
import jp.n624.takupoke.android.shell.ApplicationData
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.status.AppStatusEvidence
import jp.n624.takupoke.core.status.DataStatusItem
import jp.n624.takupoke.core.status.DataUpdateState
import jp.n624.takupoke.core.status.DeviceStatusEvidence
import jp.n624.takupoke.core.status.DistributedEvidence
import jp.n624.takupoke.core.status.FileStatusEvidence
import jp.n624.takupoke.core.status.NetworkPathState
import jp.n624.takupoke.core.status.StatusCheckCenter
import jp.n624.takupoke.core.status.StatusFileChecks
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** What the status screens need from the timetable files. */
interface StatusScreenFiles : StatusFileChecks {
    /** Reads the files' current state and recomposes when it changes. */
    @Composable
    fun evidence(): FileStatusEvidence

    /** Progress of the status check's own file run. */
    @Composable
    fun Progress(run: UUID)

    /** The Timetable Files screen; null while there is none. */
    val screen: (@Composable () -> Unit)?

    /** The record of file updates, without file names, contents or addresses. */
    fun diagnosticsReport(): String
}

/** Stands in until the timetable file models are connected: the files stay "checking" and are never reported as good. */
object UnconnectedStatusFiles : StatusScreenFiles {
    @Composable
    override fun evidence() = FileStatusEvidence(
        ready = false, failed = false, updates = listOf(DataStatusItem(tr("時間割ファイル"), DataUpdateState.checking)),
    )

    @Composable
    override fun Progress(run: UUID) = Unit
    override val screen: (@Composable () -> Unit)? = null
    override fun diagnosticsReport() = ""
    override fun start(): UUID? = null
    override suspend fun waitUntilFinished(run: UUID, limit: Duration?) = Unit
    override fun cancel(run: UUID) = Unit
    override fun result(run: UUID): StatusFileChecks.Result? = null
    override fun wasCancelledByUser(run: UUID) = false
}

/** One instance in [ApplicationData], so that the check's progress and result survive leaving the screen. */
class AppStatusSources(private val application: ApplicationData, val files: StatusScreenFiles = UnconnectedStatusFiles) {
    /** The owner of the saved data reports here when it is open, and when deleting the old period failed. */
    val device = MutableStateFlow(DeviceStatusEvidence(null, readyForCurrentPeriod = false, loadedSchoolYear = null, null))

    val check = StatusCheckCenter(
        application.schoolEvents, application.links, application.mappings, application.times, application.syllabus,
        application.serviceStatus, files,
        canCheckDistributedData = { device.value.readyForCurrentPeriod && !application.account.busy.value }, application.scope,
    )

    init {
        observeNetwork()
    }

    /** The device's own network state. No request is sent for it. */
    private fun observeNetwork() {
        val manager = application.context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        fun report(state: NetworkPathState) = device.update { it.copy(network = state) }
        if (manager.activeNetwork == null) report(NetworkPathState.unsatisfied)
        manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = report(NetworkPathState.satisfied)
            override fun onLost(network: Network) = report(NetworkPathState.unsatisfied)
        })
    }

    /** Recomposes with every model that the status depends on. */
    @Composable
    fun evidence(): AppStatusEvidence {
        val events by application.schoolEvents.state.collectAsStateWithLifecycle()
        val links by application.links.state.collectAsStateWithLifecycle()
        val mappings by application.mappings.state.collectAsStateWithLifecycle()
        val times by application.times.state.collectAsStateWithLifecycle()
        val syllabus by application.syllabus.state.collectAsStateWithLifecycle()
        val services by application.serviceStatus.state.collectAsStateWithLifecycle()
        val deviceState by device.collectAsStateWithLifecycle()
        val year by application.preferences.eventsSelectedSchoolYear.flow.collectAsStateWithLifecycle()
        // The evidence reads the events from their model; this read makes a change of them recompose.
        events.sourcePresentationRevision
        return AppStatusEvidence(
            application.schoolEvents, DistributedEvidence(links, mappings, times, syllabus), services, files.evidence(),
            deviceState, AppStatusEvidence.selectedYear(year, SchoolDate.today()),
        )
    }
}
