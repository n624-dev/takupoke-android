package jp.n624.takupoke.core.home

import java.time.Duration
import java.time.Instant
import jp.n624.takupoke.core.timetable.ScheduledAction
import jp.n624.takupoke.core.timetable.TimetableBoundaryClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Tells Home when a lesson starts or ends and when the Japanese date changes, without periodic ticks. Screens
 * collect [epoch] and then read [currentDate]. Use it from the thread of [scope].
 */
class HomeScheduleClock(private val scope: CoroutineScope, private val now: () -> Instant = Instant::now) {
    private val mutableEpoch = MutableStateFlow(0)
    val epoch: StateFlow<Int> = mutableEpoch.asStateFlow()

    /** False until the saved data of the current school year may be shown. */
    var acceptsPlans = false
        private set

    private val driver = TimetableBoundaryClock(now, ::schedule) { mutableEpoch.update { it + 1 } }

    val currentDate: Instant get() = driver.currentDate

    fun allow() {
        acceptsPlans = true
    }

    fun configure(intervals: List<TimetableBoundaryClock.Interval>) {
        if (acceptsPlans) driver.configure(intervals)
    }

    fun start() {
        if (acceptsPlans) driver.start()
    }

    fun pause() = driver.stop()

    fun refresh() {
        if (acceptsPlans) driver.refresh()
    }

    fun suspend() {
        acceptsPlans = false
        driver.clear()
    }

    private fun schedule(date: Instant, action: () -> Unit): ScheduledAction {
        val job = scope.launch {
            // Rounded up: a wake-up just before the boundary would only have to wait again.
            delay(Duration.between(now(), date).toMillis().coerceAtLeast(0) + 1)
            action()
        }
        return ScheduledAction { job.cancel() }
    }
}
