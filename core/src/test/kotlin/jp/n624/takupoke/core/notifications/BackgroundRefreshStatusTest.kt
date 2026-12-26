package jp.n624.takupoke.core.notifications

import java.time.Instant
import jp.n624.takupoke.core.notifications.BackgroundRefreshDiagnostics.Execution
import jp.n624.takupoke.core.notifications.BackgroundRefreshDiagnostics.Reservation
import kotlin.test.Test
import kotlin.test.assertEquals

class BackgroundRefreshStatusTest {
    private fun derive(reservation: Reservation?, pending: Boolean?, denied: Boolean = false) =
        BackgroundRefreshState.derive(BackgroundRefreshDiagnostics(reservation = reservation), denied, pending)

    @Test fun onlyWorkHeldByTheSystemCountsAsScheduled() {
        assertEquals(BackgroundRefreshState.scheduled, derive(Reservation.scheduled, true))
        assertEquals(BackgroundRefreshState.unknown, derive(Reservation.scheduled, false))
        assertEquals(BackgroundRefreshState.unknown, derive(Reservation.scheduled, null))
        assertEquals(BackgroundRefreshState.scheduled, derive(null, true))
    }

    @Test fun anInterruptedCheckDoesNotClaimATimeout() {
        val record = BackgroundRefreshDiagnostics(lastExecutionAt = Instant.EPOCH, lastExecutionResult = Execution.cancelled)
        assertEquals("中断しました", record.executionTitle)
    }

    @Test fun theDeviceSettingAndFailuresComeFirst() {
        assertEquals(BackgroundRefreshState.disabled, derive(Reservation.scheduled, true, denied = true))
        assertEquals(BackgroundRefreshState.unavailable, derive(Reservation.unavailable, true))
        assertEquals(BackgroundRefreshState.otherFailure, derive(Reservation.otherFailure, true))
    }
}
