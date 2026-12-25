package jp.n624.takupoke.android.notifications

import android.app.ActivityManager
import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import jp.n624.takupoke.core.notifications.BackgroundRefreshDiagnostics
import jp.n624.takupoke.core.notifications.BackgroundRefreshState
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Implemented by the Application. The run records its own start and end with [BackgroundRefresh]. */
interface BackgroundRefreshHost {
    suspend fun refreshInBackground()
}

class BackgroundRefreshWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        // Failed checks keep the last good data and are repeated by the next run.
        (applicationContext as? BackgroundRefreshHost)?.refreshInBackground()
        return Result.success()
    }
}

/** The hourly background check. The system chooses the time; hourly runs are not guaranteed. */
class BackgroundRefresh(context: Context) {
    private val context = context.applicationContext
    private val preferences = this.context.getSharedPreferences("background-refresh", Context.MODE_PRIVATE)

    /** Whether the work was already requested since the app was last in the foreground. */
    private var requestedInThisBackground = false

    suspend fun scheduleOnEnteringBackground() {
        if (!requestedInThisBackground) schedule()
    }

    fun noteForeground() { requestedInThisBackground = false }

    suspend fun schedule(at: Instant = Instant.now()) {
        requestedInThisBackground = true
        val reservation = try {
            val request = PeriodicWorkRequestBuilder<BackgroundRefreshWorker>(1, TimeUnit.HOURS)
                .setInitialDelay(1, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build())
                .build()
            val manager = WorkManager.getInstance(context)
            // The old app version's work used another name.
            manager.cancelUniqueWork("material-refresh")
            // Work that is already waiting keeps its time, so opening the app often does not postpone it.
            manager.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request).await()
            BackgroundRefreshDiagnostics.Reservation.SCHEDULED
        } catch (error: CancellationException) {
            throw error
        } catch (_: IllegalStateException) {
            BackgroundRefreshDiagnostics.Reservation.UNAVAILABLE
        } catch (_: Exception) {
            BackgroundRefreshDiagnostics.Reservation.OTHER_FAILURE
        }
        val state = diagnostics().copy(reservation = reservation, lastAttemptAt = at, lastErrorCode = null)
        save(if (reservation == BackgroundRefreshDiagnostics.Reservation.SCHEDULED) state.copy(lastScheduledAt = at) else state)
    }

    /** Whether the system holds the work now; null when it could not be read. */
    suspend fun pendingRequestExists(): Boolean? = try {
        WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(NAME).first()
            .any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING }
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    fun deniedInSettings(): Boolean =
        context.getSystemService(ActivityManager::class.java).isBackgroundRestricted

    fun state(pending: Boolean?): BackgroundRefreshState =
        BackgroundRefreshState.derive(diagnostics(), deniedInSettings(), pending)

    fun recordExecution(at: Instant = Instant.now()) =
        save(diagnostics().copy(lastExecutionAt = at, lastExecutionFinishedAt = null, lastExecutionResult = null))

    fun recordExecutionEnd(result: BackgroundRefreshDiagnostics.Execution, at: Instant = Instant.now()) =
        save(diagnostics().copy(lastExecutionFinishedAt = at, lastExecutionResult = result))

    fun diagnostics(): BackgroundRefreshDiagnostics = preferences.getString(KEY, null)
        ?.let { runCatching { json.decodeFromString<BackgroundRefreshDiagnostics>(it) }.getOrNull() }
        ?: BackgroundRefreshDiagnostics()

    private fun save(state: BackgroundRefreshDiagnostics) =
        preferences.edit().putString(KEY, json.encodeToString(state)).apply()

    private companion object {
        const val NAME = "background-refresh"
        const val KEY = "backgroundRefreshDiagnostics"
        val json = Json { ignoreUnknownKeys = true }
    }
}
