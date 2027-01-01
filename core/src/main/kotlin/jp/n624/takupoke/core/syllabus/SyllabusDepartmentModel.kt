package jp.n624.takupoke.core.syllabus

import jp.n624.takupoke.core.common.BoundedHTTPResponse
import jp.n624.takupoke.core.common.DocumentStore
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.storageJson
import jp.n624.takupoke.core.common.write
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.API_BASE_URL
import jp.n624.takupoke.core.mapping.DistributedDataState
import jp.n624.takupoke.core.mapping.DistributedRevisionConfirmation
import jp.n624.takupoke.core.mapping.DistributedRevisionConfirmation.Installation
import jp.n624.takupoke.core.mapping.DistributedRevisionCoordinator
import jp.n624.takupoke.core.mapping.MappingRevisionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant

/**
 * Keeps the syllabus of the one department in use, as `PublicDataModel` does for data without a choice. The saved
 * data of another department or school year stays until the new one has arrived, but is never given out for it.
 */
class SyllabusDepartmentModel(
    private val documents: DocumentStore,
    private val scope: CoroutineScope,
    network: HttpNetwork,
    private val storage: CoroutineDispatcher = Dispatchers.IO,
    baseURL: String = API_BASE_URL,
    private val now: () -> Double = { System.nanoTime() / 1e9 },
    /** What the settings and the day say now. */
    private val currentScope: () -> SyllabusScope,
) {
    /** A new object for every change, so that an answer for an earlier one is recognized. */
    private class Target(val departmentID: String?, val schoolYear: Int)

    private class Loaded(val library: SyllabusLibrary?, val confirmation: DistributedRevisionConfirmation?, val damaged: Boolean)

    private val service = SyllabusDepartmentService(network, baseURL)
    private val mutableState = MutableStateFlow(DistributedDataState<SavedSyllabusDepartment>())

    /** `current` is set only for the department and school year in use. For Settings; the other screens use [library]. */
    val state: StateFlow<DistributedDataState<SavedSyllabusDepartment>> = mutableState.asStateFlow()
    private val mutableHasData = MutableStateFlow(false)

    /** Whether there is a syllabus to show, or to lead to by choosing a class. */
    val hasData: StateFlow<Boolean> = mutableHasData.asStateFlow()

    private val requests = DistributedRevisionCoordinator(scope)
    private var stored: SyllabusLibrary? = null
    private var confirmation: DistributedRevisionConfirmation? = null
    private var distributed = false
    private var storedReadWarning: String? = null
    private var loading: Job? = null
    private var nextCheck = Double.NEGATIVE_INFINITY
    private var active: Any? = null
    @Volatile private var target: Target? = null
    @Volatile private var generation: Any? = Any()

    /** The syllabus to show, or null when this department and school year have none on the device. */
    fun library(scope: SyllabusScope): SyllabusLibrary? = stored?.takeIf { it.belongs(scope.departmentID, scope.schoolYear) }

    private fun inUse(): SyllabusLibrary? = target?.let { used -> stored?.takeIf { it.belongs(used.departmentID, used.schoolYear) } }

    private fun publish(
        ready: Boolean = state.value.ready, busy: Boolean = state.value.busy,
        failed: Boolean = state.value.failed, message: String? = state.value.message,
    ) {
        val library = inUse()
        mutableState.value = DistributedDataState(
            current = library?.saved, ready = ready, busy = busy, failed = failed, message = message,
            revisionConfirmation = confirmation.takeIf { library != null },
        )
        val undecided = target?.takeIf { it.departmentID == null }
        mutableHasData.value = library != null ||
            (undecided != null && (distributed || stored?.openingYear == undecided.schoolYear))
    }

    fun loadIfNeeded() {
        val owner = generation ?: return
        if (state.value.ready || loading?.isActive == true) return
        loading = scope.launch {
            val result = runCatching { withContext(storage) { read() } }
            if (generation !== owner) return@launch
            result.onSuccess {
                stored = it.library
                confirmation = it.confirmation
                storedReadWarning =
                    if (it.damaged) tr("保存済みのシラバスの科目データを読み込めませんでした。自動で取得し直します。") else null
                follow(currentScope())
                publish(ready = true, failed = it.damaged, message = storedReadWarning)
            }.onFailure {
                publish(failed = true, message = SyllabusError(SyllabusError.Code.storage).localizedDescription)
            }
        }
    }

    private fun read(): Loaded {
        val bytes = documents.read(SAVED) ?: return Loaded(null, null, damaged = false)
        val library = runCatching {
            require(bytes.size <= MAXIMUM_SAVED_BYTES)
            val saved = storageJson.decodeFromString(
                SavedSyllabusDepartment.serializer(), bytes.decodeToString(throwOnInvalidSequence = true),
            )
            require(MappingRevisionResult.isValidRevision(saved.revision))
            saved.data.validated()
            SyllabusLibrary(saved)
        }.getOrNull() ?: return Loaded(null, null, damaged = true)
        val checked = DistributedRevisionConfirmation.load(documents, CONFIRMATION, installation(library.saved))
        return Loaded(library, checked, damaged = false)
    }

    suspend fun waitForLoad() {
        loading?.join()
    }

    /**
     * Checks the department in use and saves a newer syllabus, at most once per interval unless [force] is set.
     * A changed class, department or school year is checked at once.
     */
    suspend fun refresh(force: Boolean = false) = withContext(scope.coroutineContext.minusKey(Job)) {
        val owner = generation ?: return@withContext
        loadIfNeeded()
        waitForLoad()
        if (owner !== generation || !state.value.ready) return@withContext
        val followed = follow(currentScope())
        if (!force && now() < nextCheck && requests.pendingWaiterCount == 0) return@withContext
        try {
            requests.value(null, force = true) {
                update(owner, followed)
                MappingRevisionResult.Unchanged
            }
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
        }
        Unit
    }

    /** Drops the running request for an earlier target. */
    private fun follow(next: SyllabusScope): Target {
        target?.takeIf { it.departmentID == next.departmentID && it.schoolYear == next.schoolYear }?.let { return it }
        val started = Target(next.departmentID, next.schoolYear)
        target = started
        active = null
        requests.reset()
        nextCheck = Double.NEGATIVE_INFINITY
        distributed = false
        publish(busy = false, failed = storedReadWarning != null, message = storedReadWarning)
        return started
    }

    private fun isCurrent(owner: Any, target: Target) = owner === generation && target === this.target

    private suspend fun checkCurrent(owner: Any, target: Target) {
        currentCoroutineContext().ensureActive()
        if (!isCurrent(owner, target)) throw CancellationException()
    }

    private suspend fun update(owner: Any, target: Target) {
        checkCurrent(owner, target)
        val operation = Any()
        active = operation
        publish(busy = true)
        try {
            val departmentID = target.departmentID
            if (departmentID == null) ask(owner, target) else obtain(owner, target, departmentID)
        } catch (_: SyllabusDepartmentService.NotDistributed) {
            checkCurrent(owner, target)
            distributed = false
            finish()
        } catch (error: Exception) {
            checkCurrent(owner, target)
            if (error is CancellationException) throw error
            report(owner, target, error)
        } finally {
            if (active === operation) {
                active = null
                publish(busy = false)
            }
        }
    }

    /** Without a department only the existence of a syllabus is asked. */
    private suspend fun ask(owner: Any, target: Target) {
        val answer = SyllabusScope.sampleDepartmentID(target.schoolYear)?.let { service.revision(it, null) }
        checkCurrent(owner, target)
        distributed = answer?.openingYear == target.schoolYear
        finish()
    }

    private suspend fun obtain(owner: Any, target: Target, departmentID: String) {
        val installed = inUse()?.let { installation(it.saved) }
        val answer = service.revision(departmentID, installed?.revision)
        checkCurrent(owner, target)
        // The syllabus of another school year is not used, so its text is not obtained either.
        if (answer.openingYear != target.schoolYear) {
            finish()
            return
        }
        val available = answer.result as? MappingRevisionResult.Available
        val replacement = available?.let { service.download(departmentID, target.schoolYear, it.revision) }
        checkCurrent(owner, target)
        val checked = if (replacement != null) {
            DistributedRevisionConfirmation.adopted(installation(replacement), replacement.fetchedAt)
        } else {
            DistributedRevisionConfirmation.checked(requireNotNull(installed), MappingRevisionResult.Unchanged, Instant.now())
        }
        // Once started, the replacement finishes, so that the store and the screens hold the same value.
        withContext(NonCancellable) {
            persist(owner, target, replacement, checked)
            if (!isCurrent(owner, target)) throw CancellationException()
            confirmation = checked
            if (replacement != null) {
                stored = SyllabusLibrary(replacement)
                storedReadWarning = null
            }
            finish(if (replacement != null) tr("シラバスの科目データを更新しました。") else tr("シラバスの科目データは最新です。"))
        }
    }

    private fun finish(message: String? = null) {
        nextCheck = now() + 300
        publish(failed = storedReadWarning != null, message = storedReadWarning ?: message)
    }

    private suspend fun report(owner: Any, target: Target, error: Exception) {
        nextCheck = now() + 60
        // Without a department nothing was to be obtained, so there is no failure to show.
        if (target.departmentID == null) return
        val installed = inUse()
        if (installed != null) {
            val failure = DistributedRevisionConfirmation.failed(installation(installed.saved), confirmation, Instant.now())
            persist(owner, target, null, failure)
            checkCurrent(owner, target)
            confirmation = failure
        }
        val text = (error as? BoundedHTTPResponse.Failure)?.errorDescription
            ?: (error as? SyllabusError ?: SyllabusError(SyllabusError.Code.unavailable)).localizedDescription
        publish(failed = true, message = storedReadWarning?.let { tr("%1$@\n%2$@", it, text) } ?: text)
    }

    private suspend fun persist(
        owner: Any, target: Target, saved: SavedSyllabusDepartment?, checked: DistributedRevisionConfirmation,
    ) = withContext(storage) {
        // Recheck ownership on the storage dispatcher: the half year or the department may have changed.
        try {
            documents.transaction {
                if (!isCurrent(owner, target)) throw CancellationException()
                if (saved != null) documents.write(SAVED, SavedSyllabusDepartment.serializer(), saved)
                checked.save(documents, CONFIRMATION)
                if (!isCurrent(owner, target)) throw CancellationException()
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (saved != null) throw SyllabusError(SyllabusError.Code.storage)
        }
    }

    private fun installation(saved: SavedSyllabusDepartment) = Installation(saved.revision, saved.fetchedAt)

    /** Forgets everything; the caller deletes the saved documents. Nothing is read until [resumeAfterRetention]. */
    fun resetForRetention() {
        generation = null
        target = null
        active = null
        requests.reset()
        loading?.cancel()
        loading = null
        nextCheck = Double.NEGATIVE_INFINITY
        stored = null
        confirmation = null
        distributed = false
        storedReadWarning = null
        publish(ready = false, busy = false, failed = false, message = null)
    }

    fun resumeAfterRetention() {
        if (generation == null) generation = Any()
    }

    private companion object {
        const val SAVED = "syllabus/department/saved"
        const val CONFIRMATION = "syllabus/department/revision-check"

        /** The saved form can name fields that the answer left out. */
        const val MAXIMUM_SAVED_BYTES = SyllabusDepartmentData.maximumBytes + 256 * 1024
    }
}
