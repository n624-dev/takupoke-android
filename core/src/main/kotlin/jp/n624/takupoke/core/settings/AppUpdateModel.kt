package jp.n624.takupoke.core.settings

import jp.n624.takupoke.core.common.BoundedHTTPResponse
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Looks for a newer version on GitHub Releases when the user asks. Never downloads or installs anything. */
class AppUpdateModel(private val installedVersion: String, private val network: HttpNetwork) {
    sealed interface State {
        data object Unchecked : State
        data object Checking : State
        data object Latest : State
        data class Available(val release: AppRelease) : State
        data object NotPublished : State
        data object Failed : State
    }

    private val mutableState = MutableStateFlow<State>(State.Unchecked)
    val state: StateFlow<State> = mutableState.asStateFlow()

    suspend fun check() {
        val previous = mutableState.value
        if (previous == State.Checking) return
        mutableState.value = State.Checking
        mutableState.value = try {
            result()
        } catch (cancelled: CancellationException) {
            mutableState.value = previous
            throw cancelled
        } catch (_: Exception) {
            State.Failed
        }
    }

    private suspend fun result(): State {
        val headers = mapOf("Accept" to "application/vnd.github+json")
        val response = BoundedHTTPResponse.read(HttpRequest(AppRelease.API_URL, headers), network, AppRelease.MAXIMUM_BYTES)
        return when (response.statusCode) {
            200 -> {
                val release = AppRelease.parse(response.body.decodeToString())
                if (release.isNewerThan(installedVersion)) State.Available(release) else State.Latest
            }
            404 -> State.NotPublished
            else -> State.Failed
        }
    }
}
