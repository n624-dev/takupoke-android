package jp.n624.takupoke.core.recovery

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Tells the recovery screen when a recovery takes long, and when a cancelled one does not end. It never stops
 * anything: only the user decides whether to wait, cancel or reopen the app. Use it from one thread, that of [scope].
 */
class RecoveryWaitWatch<Kind>(
    private val scope: CoroutineScope,
    private val slowAfter: Int = RecoveryWaitLimits.slowAfter,
    private val endingLimit: Int = RecoveryWaitLimits.endingLimit,
    private val second: suspend () -> Unit = { delay(1_000) },
) {
    data class State<Kind>(
        /** The running recovery passed the limit and the user has not yet chosen to go on. */
        val takingLong: Boolean = false,
        /** Cancelled work of these documents is still running after the limit. */
        val notEnding: Set<Kind> = emptySet(),
    )

    private val states = MutableStateFlow(State<Kind>())
    val state: StateFlow<State<Kind>> = states.asStateFlow()
    private var slowTimer: Job? = null
    private val endingTimers = mutableMapOf<Kind, Job>()

    fun runningChanged(running: Boolean) {
        slowTimer?.cancel()
        slowTimer = null
        states.update { it.copy(takingLong = false) }
        if (running) slowTimer = timer(slowAfter) { states.update { it.copy(takingLong = true) } }
    }

    /** The user chose to go on. The cancel button stays; the question is not repeated. */
    fun continueWaiting() = states.update { it.copy(takingLong = false) }

    fun endingChanged(kinds: Set<Kind>) {
        (endingTimers.keys - kinds).forEach { endingTimers.remove(it)?.cancel() }
        states.update { it.copy(notEnding = it.notEnding intersect kinds) }
        for (kind in kinds - endingTimers.keys) {
            endingTimers[kind] = timer(endingLimit) { states.update { it.copy(notEnding = it.notEnding + kind) } }
        }
    }

    /** Counts seconds one by one: a suspended process continues neither the recovery nor the count. */
    private fun timer(seconds: Int, reached: () -> Unit): Job = scope.launch {
        repeat(seconds) { second() }
        reached()
    }
}

object RecoveryWaitLimits {
    const val slowAfter = 180
    const val endingLimit = 60
}
