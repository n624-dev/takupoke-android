package jp.n624.takupoke.android.widget

import android.os.StrictMode
import android.os.strictmode.Violation
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import jp.n624.takupoke.android.testing.onMain
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetSnapshotStoreTest {
    @Test fun calendarWithdrawalDoesNotTouchDiskOnMain() {
        val violations = CopyOnWriteArrayList<Violation>()
        val policy = StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites()
            .penaltyListener(Executor { it.run() }) { violations.add(it) }.build()
        onMain {
            val previous = StrictMode.getThreadPolicy()
            StrictMode.setThreadPolicy(policy)
            try {
                WidgetSnapshotStore.removePersonalEvents()
            } finally {
                StrictMode.setThreadPolicy(previous)
            }
        }
        onMain { Unit }
        assertTrue(violations.toString(), violations.isEmpty())
    }
}
