package jp.n624.takupoke.core.mapping

import java.time.Instant
import jp.n624.takupoke.core.common.BoundedHTTPResponse
import jp.n624.takupoke.core.common.DocumentStore
import jp.n624.takupoke.core.common.storageJson
import jp.n624.takupoke.core.common.write
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.DistributedRevisionConfirmation.Installation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer

/** One public resource. The revision check and any replacement share one operation and one retry deadline. */
abstract class PublicDataModel<Value : Any>(
    private val documents: DocumentStore,
    private val scope: CoroutineScope,
    private val storage: CoroutineDispatcher,
    key: String,
    private val serializer: KSerializer<Value>,
    private val maximumSavedBytes: Int,
    private val now: () -> Double,
    private val changed: () -> Unit = {},
) {
    private val savedKey = "$key/saved"
    private val confirmationKey = "$key/revision-check"
    protected abstract val readWarning: String
    protected abstract val currentMessage: String
    protected abstract val updatedMessage: String
    protected abstract fun storageError(): Exception
    protected abstract fun description(error: Throwable): String
    protected abstract fun validate(value: Value)
    protected abstract fun installation(value: Value): Installation
    protected abstract suspend fun revision(installed: String): MappingRevisionResult
    protected abstract suspend fun download(expected: String?): Value
    protected open fun outsideSchool(error: Throwable) = false
    protected open fun obsolete(bytes: ByteArray) = false
    protected open val openFailureMessage get() = description(storageError())

    private val mutableState = MutableStateFlow(DistributedDataState<Value>())
    val state = mutableState.asStateFlow()
    val current get() = state.value.current
    val busy get() = state.value.busy
    var storedReadWarning: String? = null
        private set
    var outsideSchoolNetwork = false
        private set
    private val requests = DistributedRevisionCoordinator(scope)
    private var loading: Job? = null
    private var nextCheck = Double.NEGATIVE_INFINITY
    private var active: Any? = null
    @Volatile private var generation: Any? = Any()

    private fun publish(value: DistributedDataState<Value>) {
        mutableState.value = value
        changed()
    }

    fun loadIfNeeded() {
        val owner = generation ?: return
        if (state.value.ready || loading?.isActive == true) return
        loading = scope.launch {
            val result = runCatching {
                withContext(storage) {
                    val bytes = documents.read(savedKey)?.takeUnless { data ->
                        if (!obsolete(data)) return@takeUnless false
                        documents.transaction {
                            if (generation !== owner) throw CancellationException()
                            documents.remove(savedKey)
                            documents.remove(confirmationKey)
                        }
                        true
                    }
                    val saved = bytes?.let {
                        runCatching {
                            require(it.size <= maximumSavedBytes)
                            storageJson.decodeFromString(serializer, it.decodeToString(throwOnInvalidSequence = true)).also(::validate)
                        }.getOrNull()
                    }
                    val warning = if (bytes != null && saved == null) readWarning else null
                    DistributedDataState(
                        current = saved, ready = true, failed = warning != null, message = warning,
                        revisionConfirmation = saved?.let {
                            DistributedRevisionConfirmation.load(documents, confirmationKey, installation(it))
                        },
                    )
                }
            }
            if (generation !== owner) return@launch
            storedReadWarning = result.getOrNull()?.message
            publish(result.getOrElse { DistributedDataState(failed = true, message = openFailureMessage) })
        }
    }

    suspend fun waitForLoad() {
        loading?.join()
    }

    suspend fun refresh(force: Boolean = false) = withContext(scope.coroutineContext.minusKey(Job)) {
        val owner = generation ?: return@withContext
        loadIfNeeded()
        waitForLoad()
        if (owner !== generation || !state.value.ready) return@withContext
        if (!force && now() < nextCheck && requests.pendingWaiterCount == 0) return@withContext
        val installed = current?.let(::installation)
        try {
            requests.value(installed?.revision, force = true) {
                val operation = Any()
                active = operation
                publish(state.value.copy(busy = true))
                try {
                    val check = installed?.revision?.let { revision(it) }
                    currentCoroutineContext().ensureActive()
                    val replacement = if (check == MappingRevisionResult.Unchanged) null
                    else download((check as? MappingRevisionResult.Available)?.revision)
                    currentCoroutineContext().ensureActive()
                    if (owner !== generation) throw CancellationException()
                    val confirmation = replacement?.let {
                        val adopted = installation(it)
                        DistributedRevisionConfirmation.adopted(adopted, adopted.acquiredAt)
                    } ?: DistributedRevisionConfirmation.checked(requireNotNull(installed), MappingRevisionResult.Unchanged, Instant.now())
                    withContext(NonCancellable) {
                        persist(owner, replacement, confirmation)
                        if (owner !== generation) throw CancellationException()
                        nextCheck = now() + 300
                        storedReadWarning = null
                        outsideSchoolNetwork = false
                        publish(DistributedDataState(
                            current = replacement ?: current, ready = true, busy = true, revisionConfirmation = confirmation,
                            message = if (replacement == null) currentMessage else updatedMessage,
                        ))
                    }
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (owner !== generation || error is CancellationException) throw CancellationException()
                    nextCheck = now() + 60
                    outsideSchoolNetwork = outsideSchool(error)
                    val warning = storedReadWarning
                    if (outsideSchoolNetwork) {
                        publish(state.value.copy(failed = warning != null, message = warning ?: description(error)))
                    } else {
                        val confirmation = installed?.let {
                            DistributedRevisionConfirmation.failed(it, state.value.revisionConfirmation, Instant.now())
                        }
                        if (confirmation != null) persist(owner, null, confirmation)
                        if (owner !== generation) throw CancellationException()
                        val text = (error as? BoundedHTTPResponse.Failure)?.errorDescription ?: description(error)
                        val message = failureMessage(text)
                        publish(state.value.copy(
                            failed = true, revisionConfirmation = confirmation,
                            message = warning?.let { tr("%1$@\n%2$@", it, message) } ?: message,
                        ))
                    }
                } finally {
                    if (active === operation) {
                        active = null
                        publish(state.value.copy(busy = false))
                    }
                }
                MappingRevisionResult.Unchanged
            }
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
        }
        Unit
    }

    protected open fun failureMessage(text: String) = text

    private suspend fun persist(owner: Any, saved: Value?, confirmation: DistributedRevisionConfirmation) = withContext(storage) {
        // Recheck ownership on the storage dispatcher, including for queued writes.
        try {
            documents.transaction {
                if (generation !== owner) throw CancellationException()
                if (saved != null) documents.write(savedKey, serializer, saved)
                confirmation.save(documents, confirmationKey)
                if (generation !== owner) throw CancellationException()
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (saved != null) throw storageError()
        }
    }

    fun resetForRetention() {
        generation = null
        active = null
        requests.reset()
        loading?.cancel()
        loading = null
        nextCheck = Double.NEGATIVE_INFINITY
        outsideSchoolNetwork = false
        storedReadWarning = null
        publish(DistributedDataState())
    }

    fun resumeAfterRetention() {
        if (generation == null) generation = Any()
    }
}
