package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.common.BoundedHTTPResponse
import jp.n624.takupoke.core.common.DocumentStore
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.read
import jp.n624.takupoke.core.common.write
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.DistributedRevisionConfirmation.Installation
import jp.n624.takupoke.core.status.StatusPresentation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import java.time.Instant

/** What one sign-in needs from a data set. */
interface AccountDataSource {
    val busy: Boolean

    suspend fun revision(): MappingRevisionResult

    /** Validates and saves [revision]; on failure the saved data stays. */
    suspend fun download(token: String, revision: String, network: HttpNetwork)

    /** Shows the error. A [CancellationException] is ignored. */
    fun report(error: Throwable)
}

data class DistributedDataState<Value>(
    val current: Value? = null,
    val updateAvailable: Boolean = false,
    val ready: Boolean = false,
    val busy: Boolean = false,
    val failed: Boolean = false,
    val message: String? = null,
    val revisionConfirmation: DistributedRevisionConfirmation? = null,
) {
    val acquisitionStatus: StatusPresentation
        get() = StatusPresentation.downloaded(
            acquired = current != null,
            updateAvailable = updateAvailable,
            failed = failed,
            busy = busy,
            confirmation = revisionConfirmation,
        )
}

/**
 * One distributed data set: the saved value, its public revision and its download.
 * [scope] must run on one thread (the main thread in the app); [documents] is used on [storage].
 */
abstract class DistributedDataModel<Value : Any>(
    private val documents: DocumentStore,
    private val scope: CoroutineScope,
    private val network: HttpNetwork,
    key: String,
    private val serializer: KSerializer<Value>,
    private val storage: CoroutineDispatcher,
) : AccountDataSource {
    protected abstract val readWarning: String
    protected abstract val currentMessage: String
    protected abstract val updatedMessage: String

    /** Shown when a check finds a newer revision. */
    protected open val updateAvailableMessage: String? get() = null

    /** Shown instead of the storage error when the saved data cannot be read at all. */
    protected open val openFailureMessage: String? get() = null

    /** Adds to the text of an error, for example that the saved data stays in use. */
    protected open fun failureMessage(text: String): String = text

    protected abstract fun installation(value: Value): Installation

    /** Throws when a saved value cannot be used. */
    protected abstract fun validate(value: Value)
    protected abstract suspend fun fetchRevision(installed: String?, network: HttpNetwork): MappingRevisionResult
    protected abstract suspend fun fetch(token: String, revision: String, network: HttpNetwork): Value
    protected abstract fun storageError(): Exception
    protected abstract fun description(error: Throwable, checkingRevision: Boolean): String

    /** A failure of the connection itself has its own words. */
    protected open fun cause(error: Throwable, checkingRevision: Boolean): String =
        (error as? BoundedHTTPResponse.Failure)?.errorDescription ?: description(error, checkingRevision)

    private class Snapshot<Value>(val value: Value?, val confirmation: DistributedRevisionConfirmation?, val invalid: Boolean)

    private val mutableState = MutableStateFlow(DistributedDataState<Value>())
    val state: StateFlow<DistributedDataState<Value>> = mutableState.asStateFlow()

    val current: Value? get() = state.value.current
    override val busy: Boolean get() = state.value.busy

    private val savedKey = "$key/saved"
    private val confirmationKey = "$key/revision-check"
    private val revisions = DistributedRevisionCoordinator(scope)
    private var revisionBusyOwner: Any? = null
    private var loading: Job? = null
    private var storedReadFailed = false

    /** Set while saved data exists but cannot be read, which is not the same as data never downloaded. */
    val storedReadWarning: String? get() = if (storedReadFailed) readWarning else null
    private var retired = false

    /** Replaced whenever the data is dropped, so that older work cannot publish anything. */
    private var generation = Any()

    /** Starts reading the saved value. A failed read is retried by the next call. */
    open fun loadIfNeeded() {
        if (state.value.ready || retired || loading?.isActive == true) return
        val operation = generation
        loading = scope.launch {
            val result = withContext(storage) { runCatching { read() } }
            if (operation !== generation) return@launch
            result.onSuccess(::publish).onFailure {
                val message = openFailureMessage
                if (message == null) report(storageError()) else mutableState.update { it.copy(failed = true, message = message) }
            }
        }
    }

    private fun publish(snapshot: Snapshot<Value>) {
        storedReadFailed = snapshot.invalid
        mutableState.update {
            DistributedDataState(
                current = snapshot.value,
                updateAvailable = snapshot.confirmation?.hasNewerRevision == true,
                ready = true,
                busy = it.busy,
                failed = snapshot.invalid,
                message = if (snapshot.invalid) readWarning else null,
                revisionConfirmation = snapshot.confirmation,
            )
        }
    }

    suspend fun waitForLoad() {
        loading?.join()
    }

    /** An unreadable value can be replaced by a new download; an unusable store cannot. */
    private fun read(): Snapshot<Value> {
        documents.read(savedKey) ?: return Snapshot(null, null, invalid = false)
        val saved = runCatching { documents.read(savedKey, serializer)?.also(::validate) }.getOrNull()
            ?: return Snapshot(null, null, invalid = true)
        val confirmation = DistributedRevisionConfirmation.load(documents, confirmationKey, installation(saved))
        return Snapshot(saved, confirmation, invalid = false)
    }

    override suspend fun revision(): MappingRevisionResult = revision(force = true)

    /** Without [force], a check of the last five minutes is used again. */
    protected suspend fun revision(force: Boolean): MappingRevisionResult = onOwnThread {
        val operation = generation
        if (!state.value.ready) {
            loadIfNeeded()
            waitForLoad()
        }
        if (operation !== generation || retired) throw CancellationException("Data was dropped")
        if (!state.value.ready) throw storageError()
        val inspected = current?.let(::installation)
        revisions.value(inspected?.revision, force) { requestRevision(operation, inspected) }
    }

    private suspend fun requestRevision(operation: Any, inspected: Installation?): MappingRevisionResult {
        fun checkOwner() {
            if (operation !== generation || current?.let(::installation) != inspected) throw CancellationException("Data changed")
        }
        checkOwner()
        val owner = Any()
        revisionBusyOwner = owner
        mutableState.update { it.copy(busy = true) }
        try {
            val result = fetchRevision(inspected?.revision, network)
            currentCoroutineContext().ensureActive()
            checkOwner()
            mutableState.update {
                it.copy(
                    updateAvailable = result != MappingRevisionResult.Unchanged,
                    failed = storedReadFailed,
                    message = when {
                        storedReadFailed -> readWarning
                        result == MappingRevisionResult.Unchanged -> currentMessage
                        else -> updateAvailableMessage
                    },
                )
            }
            if (inspected != null) record(DistributedRevisionConfirmation.checked(inspected, result, Instant.now()))
            return result
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (error is CancellationException) throw error
            checkOwner()
            if (inspected != null) {
                record(DistributedRevisionConfirmation.failed(inspected, state.value.revisionConfirmation, Instant.now()))
            }
            throw error
        } finally {
            if (revisionBusyOwner === owner) {
                revisionBusyOwner = null
                mutableState.update { it.copy(busy = false) }
            }
        }
    }

    private suspend fun record(confirmation: DistributedRevisionConfirmation) {
        mutableState.update { it.copy(revisionConfirmation = confirmation) }
        withContext(storage) { confirmation.save(documents, confirmationKey) }
    }

    /** Checks for an update and keeps the error for display. */
    suspend fun check() = onOwnThread {
        val operation = generation
        try {
            revision()
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (operation === generation) report(error, checkingRevision = true)
        }
    }

    override suspend fun download(token: String, revision: String, network: HttpNetwork) = onOwnThread {
        if (!state.value.ready) throw storageError()
        val operation = generation
        val saved = fetch(token, revision, network)
        currentCoroutineContext().ensureActive()
        if (operation !== generation) throw CancellationException("Data was dropped")
        val confirmation = installation(saved).let { DistributedRevisionConfirmation.adopted(it, it.acquiredAt) }
        // Once started, the replacement finishes, so that the store and the screen show the same value.
        withContext(NonCancellable) {
            withContext(storage) {
                try {
                    documents.write(savedKey, serializer, saved)
                } catch (_: Exception) {
                    throw storageError()
                }
                confirmation.save(documents, confirmationKey)
            }
            if (operation !== generation) throw CancellationException("Data was dropped")
            storedReadFailed = false
            revisions.reset()
            mutableState.update {
                it.copy(
                    current = saved,
                    updateAvailable = false,
                    failed = false,
                    message = updatedMessage,
                    revisionConfirmation = confirmation,
                )
            }
        }
    }

    override fun report(error: Throwable) = report(error, checkingRevision = false)

    private fun report(error: Throwable, checkingRevision: Boolean) {
        if (error is CancellationException) return
        val text = failureMessage(cause(error, checkingRevision))
        val message = storedReadWarning?.let { tr("%1$@\n%2$@", it, text) } ?: text
        mutableState.update { it.copy(failed = true, message = message) }
    }

    /**
     * Forgets everything; the caller deletes the saved documents afterwards. A running download must be
     * stopped first (`AccountDataModel.stopForRetention`). Nothing is read until [resumeAfterRetention].
     */
    open fun resetForRetention() {
        retired = true
        generation = Any()
        loading?.cancel()
        loading = null
        revisions.reset()
        revisionBusyOwner = null
        storedReadFailed = false
        mutableState.value = DistributedDataState()
    }

    fun resumeAfterRetention() {
        retired = false
    }

    private suspend fun <T> onOwnThread(block: suspend () -> T): T =
        withContext(scope.coroutineContext.minusKey(Job)) { block() }
}
