package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.common.BoundedHTTPResponse
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** User-initiated lesson time updates run on the app's scope. */
class AccountDataModel(
    private val scope: CoroutineScope,
    browser: AuthorizationBrowser,
    private val network: HttpNetwork,
) {
    private val oidc = MappingOIDC(browser)
    private var task: Job? = null
    private val mutableBusy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = mutableBusy.asStateFlow()

    fun refresh(times: AccountDataSource): Job? {
        if (busy.value || times.busy) return null
        mutableBusy.value = true
        val operation = scope.launch(BoundedHTTPResponse.CommunicationBudget()) {
            try {
                val update = times.revision() as? MappingRevisionResult.Available ?: return@launch
                val token = oidc.accessToken(network)
                times.download(token, update.revision, downloads(token))
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                times.report(error)
            }
        }
        task = operation
        operation.invokeOnCompletion { mutableBusy.value = false }
        return operation
    }

    // Only a refusal of a request carrying this token invalidates the cache.
    private fun downloads(token: String) = object : HttpNetwork {
        override suspend fun read(request: HttpRequest, maximum: Int) = network.read(request, maximum).also {
            if ((it.statusCode == 401 || it.statusCode == 403) && request.headers["Authorization"] == "Bearer $token") {
                oidc.reject(token)
            }
        }
    }

    suspend fun stopForRetention() {
        val running = task
        cancel()
        running?.join()
    }

    fun cancel() {
        task?.cancel()
        oidc.cancel()
    }
}
