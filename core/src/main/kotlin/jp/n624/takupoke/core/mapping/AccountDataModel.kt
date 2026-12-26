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

/**
 * A single user-initiated authorization supplies the private data sets. Each validated data set is saved
 * independently. [scope] must run on one thread (the main thread in the app).
 */
class AccountDataModel(
    private val scope: CoroutineScope,
    browser: AuthorizationBrowser,
    private val network: HttpNetwork,
) {
    private val oidc = MappingOIDC(browser)
    private var task: Job? = null
    private val mutableBusy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = mutableBusy.asStateFlow()

    private class Update(val source: AccountDataSource, val revision: String)

    /** The returned job belongs to the app, not to the screen that started it. Null when nothing was started. */
    fun refresh(
        mappings: AccountDataSource,
        links: AccountDataSource,
        times: AccountDataSource,
        syllabus: AccountDataSource,
        selection: AccountDataSelection = AccountDataSelection.all,
    ): Job? {
        if (!selection.isValid || busy.value || mappings.busy || times.busy || syllabus.busy) return null
        val selected = listOf(
            AccountDataSelection.mappings to mappings,
            AccountDataSelection.links to links,
            AccountDataSelection.times to times,
            AccountDataSelection.syllabus to syllabus,
        ).filter { (item, _) -> item in selection }.map { (_, source) -> source }
        mutableBusy.value = true
        val operation = scope.launch(BoundedHTTPResponse.CommunicationBudget()) { fetch(selected, selection) }
        task = operation
        operation.invokeOnCompletion { mutableBusy.value = false }
        return operation
    }

    private suspend fun fetch(selected: List<AccountDataSource>, selection: AccountDataSelection) {
        val updates = selected.mapNotNull { source ->
            reporting(source) { (source.revision() as? MappingRevisionResult.Available)?.let { Update(source, it.revision) } }
        }
        if (updates.isEmpty()) return
        val token = try {
            oidc.accessToken(network, selection)
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            updates.forEach { it.source.report(error) }
            return
        }
        // Observe the status before each service translates it into its own authentication error.
        val downloads = object : HttpNetwork {
            override suspend fun read(request: HttpRequest, maximum: Int) = network.read(request, maximum).also {
                if ((it.statusCode == 401 || it.statusCode == 403) && request.headers["Authorization"] == "Bearer $token") {
                    oidc.reject(token)
                }
            }
        }
        for (update in updates) reporting(update.source) { update.source.download(token, update.revision, downloads) }
    }

    /** One data set's failure is shown there and does not stop the others; cancelling the operation does. */
    private suspend fun <T> reporting(source: AccountDataSource, block: suspend () -> T): T? {
        currentCoroutineContext().ensureActive()
        return try {
            block()
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            source.report(error)
            null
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
