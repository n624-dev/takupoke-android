package jp.n624.takupoke.core.materials

import java.util.UUID
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Step
import jp.n624.takupoke.core.status.StatusPresentation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** One registration for a document's change notifications. */
interface SelectedFileObserving {
    fun start()
    fun stop()

    /** An operation ended, with or without reading this document. */
    fun refreshCompleted()

    /** Release any version waiting for a read that was discarded. */
    fun discardPendingChanges() {}
}

/** The three callbacks of an observation. They may come from any thread. */
class ObservationEvents(
    private val scope: CoroutineScope,
    private val onChange: () -> Unit,
    private val onRegistered: (success: Boolean, current: Boolean) -> Unit,
    /** The registering call has really returned, also after a stop. */
    val registrationEnded: () -> Unit,
) {
    /** Capture at notification arrival, before querying the provider. Retries keep the same callback. */
    @Volatile
    var changed = Change()
        private set

    inner class Change internal constructor() : () -> Unit {
        override fun invoke() {
            scope.launch {
                if (changed === this@Change) onChange()
            }
        }
    }

    fun registered(success: Boolean) {
        val captured = changed
        scope.launch { onRegistered(success, captured === changed) }
    }

    @Synchronized
    internal fun discardChanges(observer: SelectedFileObserving) {
        changed = Change()
        observer.discardPendingChanges()
    }
}

typealias SelectedFileObservationFactory = (SelectedFileSource, ObservationEvents) -> SelectedFileObserving

/** Watches the originals while the app is open. Main thread only. */
class SelectedFileMonitor(
    private val scope: CoroutineScope,
    private val diagnostics: FileRefreshDiagnostics,
    private val factory: SelectedFileObservationFactory,
    private val waitForRegistration: suspend (Source) -> Unit = { delay(30_000) },
    private val notificationDelay: Long = 500,
    private val registrationChanged: () -> Unit = {},
    private val changed: (Source) -> Unit,
) {
    @Suppress("EnumEntryName")
    enum class Registration { registering, registered, failed, timedOut, stopped }

    private class Observation(val observer: SelectedFileObserving, val events: ObservationEvents)

    private var foreground = false
    private var suspended = false
    private var sources = mapOf<Source, SelectedFileSource>()
    private val observations = mutableMapOf<Source, Observation>()
    private val notifications = mutableMapOf<Source, Job>()
    private val generations = mutableMapOf<Source, UUID>()
    private val registering = mutableMapOf<Source, UUID>()
    private val deadlines = mutableMapOf<Source, Job>()
    private val restartAfterRegistration = mutableMapOf<Source, Boolean>()
    private val checkAfterTimeout = mutableSetOf<Source>()
    private val states = MutableStateFlow(emptyMap<Source, Registration>())

    val registrations: StateFlow<Map<Source, Registration>> = states.asStateFlow()
    val blockedSources: Set<Source> get() = registering.keys.toSet()
    fun isRegistering(source: Source): Boolean = source in registering

    private fun setState(source: Source, state: Registration) {
        states.value += source to state
    }

    fun timeoutStatus(source: Source): StatusPresentation? {
        if (states.value[source] != Registration.timedOut) return null
        if (isRegistering(source)) {
            return StatusPresentation(
                tr("監視登録が期限切れ・終了待ち"), StatusPresentation.Tone.attention, tr("先の登録が終わると、このファイルを再確認できます。"),
            )
        }
        return StatusPresentation(
            tr("監視登録が期限切れ"), StatusPresentation.Tone.attention, tr("前回の結果を表示しています。更新を確認できます。"),
        )
    }

    fun setForeground(value: Boolean) {
        if (foreground == value) return
        diagnostics.record(if (value) Step.foreground else Step.background)
        foreground = value
        if (value) {
            suspended = false
            sources.values.forEach { start(it) }
        } else {
            stopAll()
        }
    }

    fun suspend() {
        suspended = true
        stopAll()
    }

    fun resume() {
        if (!suspended) return
        suspended = false
        if (foreground) sources.values.forEach { start(it) }
    }

    private fun stopAll() {
        restartAfterRegistration.clear()
        checkAfterTimeout.clear()
        generations.keys.toList().forEach { stop(it) }
    }

    fun discardPendingRefreshes() {
        sources.keys.forEach { discardPendingRefreshes(it) }
    }

    internal fun discardPendingRefreshes(id: Source) {
        observations[id]?.let { it.events.discardChanges(it.observer) }
        checkAfterTimeout -= id
        restartAfterRegistration.replace(id, false)
        notifications.remove(id)?.cancel()
    }

    fun update(selected: List<SelectedFileSource>, retryFailedFor: Set<Source> = emptySet()) {
        observations.values.forEach { it.observer.refreshCompleted() }
        val previous = sources
        sources = selected.associateBy { it.id }
        for (id in previous.keys.filter { previous[it] != sources[it] }) {
            checkAfterTimeout -= id
            restartAfterRegistration.remove(id)
            stop(id)
        }
        if (!foreground || suspended) return
        for (source in selected) {
            val state = states.value[source.id]
            if (previous[source.id] != source) {
                start(source, initialRefresh = source.id !in retryFailedFor)
            } else if (source.id in retryFailedFor && (state == Registration.failed || state == Registration.timedOut)) {
                stop(source.id)
                start(source, initialRefresh = false)
            }
        }
    }

    private fun start(source: SelectedFileSource, initialRefresh: Boolean = true) {
        val id = source.id
        if (isRegistering(id)) {
            restartAfterRegistration[id] = initialRefresh || restartAfterRegistration[id] == true
            return
        }
        diagnostics.record(Step.observationStart, id)
        val generation = UUID.randomUUID()
        generations[id] = generation
        setState(id, Registration.registering)
        if (source.bookmark == null) {
            setState(id, Registration.stopped)
            if (initialRefresh) schedule(id, generation)
            return
        }
        val events = ObservationEvents(
            scope = scope,
            onChange = { schedule(id, generation) },
            onRegistered = { success, current ->
                if (foreground && !suspended && generations[id] == generation) {
                    setState(id, if (success) Registration.registered else Registration.failed)
                    // Size and modification time can stay the same while the app is away.
                    if (initialRefresh && current) schedule(id, generation)
                }
            },
            registrationEnded = { scope.launch { registrationFinished(id, generation) } },
        )
        val observation = factory(source, events)
        observations[id] = Observation(observation, events)
        registering[id] = generation
        deadlines[id] = scope.launch {
            waitForRegistration(id)
            val current = registering[id] == generation && generations[id] == generation &&
                states.value[id] == Registration.registering
            if (!current) return@launch
            if (initialRefresh) checkAfterTimeout += id
            deadlines.remove(id)
            stop(id, Registration.timedOut)
            diagnostics.record(Step.registrationTimedOut, id, generation)
            registrationChanged()
        }
        observation.start()
    }

    private fun registrationFinished(id: Source, generation: UUID) {
        if (registering[id] != generation) return
        registering.remove(id)
        deadlines.remove(id)?.cancel()
        val restart = restartAfterRegistration.remove(id)
        val needsCheck = checkAfterTimeout.remove(id)
        val source = sources[id].takeIf { foreground && !suspended }
        if (restart != null && source != null) start(source, initialRefresh = restart)
        registrationChanged()
        if (needsCheck && restart == null && source != null) changed(id)
    }

    private fun schedule(id: Source, generation: UUID) {
        if (!foreground || suspended || generations[id] != generation) return
        diagnostics.record(Step.scheduled, id)
        notifications[id]?.cancel()
        // Notifications about metadata and content often arrive together.
        notifications[id] = scope.launch {
            delay(notificationDelay)
            if (!foreground || generations[id] != generation) return@launch
            notifications.remove(id)
            diagnostics.record(Step.delivered, id)
            changed(id)
        }
    }

    private fun stop(id: Source, state: Registration = Registration.stopped) {
        diagnostics.record(Step.observationStop, id)
        generations.remove(id)
        setState(id, state)
        deadlines.remove(id)?.cancel()
        notifications.remove(id)?.cancel()
        observations.remove(id)?.observer?.stop()
    }
}
