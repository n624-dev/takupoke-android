package jp.n624.takupoke.android.shell

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.SchoolDataRetention
import jp.n624.takupoke.core.status.NetworkPathState
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/** Whether the saved school data may be shown. */
data class ApplicationState(
    val ready: Boolean = false,
    val loadedPeriod: SchoolDataPeriod? = null,
    val foregroundPeriodVerified: Boolean = false,
    val retentionFailureReason: SchoolDataRetention.Failure? = null,
    /** The period changed and saved data was deleted. */
    val retentionNotice: Boolean = false,
    /** Message after the retention record was restored. */
    val recoveredRetention: String? = null,
    /** Null before the first report. */
    val networkPath: NetworkPathState? = null,
    /** Changes when the private models and any screens holding copies of their data must be discarded. */
    val schoolDataGeneration: Int = 0,
) {
    val readyForCurrentPeriod: Boolean get() = ready && loadedPeriod == SchoolDataPeriod.current()
    val retentionFailure: Boolean get() = retentionFailureReason != null
    val retentionFailureMessage: String? get() = retentionFailureReason?.errorDescription
}

/** The default network of the device. */
fun networkPaths(context: Context): Flow<NetworkPathState> = callbackFlow {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            // Not VALIDATED: some networks block Android's own connectivity check and still work.
            val online = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
            trySend(if (online) NetworkPathState.satisfied else NetworkPathState.requiresConnection)
        }

        override fun onLost(network: Network) {
            trySend(NetworkPathState.unsatisfied)
        }
    }
    // Without any network the callback stays silent.
    if (manager.activeNetwork == null) trySend(NetworkPathState.unsatisfied)
    manager.registerDefaultNetworkCallback(callback)
    awaitClose { manager.unregisterNetworkCallback(callback) }
}
