package jp.n624.takupoke.android.shell

import java.time.Instant
import jp.n624.takupoke.android.testing.SampleData
import jp.n624.takupoke.android.testing.TestData
import jp.n624.takupoke.android.testing.TestFile
import jp.n624.takupoke.android.testing.fill
import jp.n624.takupoke.android.testing.onMain
import jp.n624.takupoke.android.testing.waitUntil
import jp.n624.takupoke.core.common.dateInJapan
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.countdown.CountdownAutomatic
import jp.n624.takupoke.core.countdown.CountdownExamMode
import jp.n624.takupoke.core.countdown.CountdownLibrary
import jp.n624.takupoke.core.countdown.CountdownStore
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.widget.WidgetSnapshotBuilder
import jp.n624.takupoke.core.widget.WidgetSnapshotBuilder.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ApplicationInputsTest {
    @Test fun widgetsReceiveTheExamAfterTheDisplayedOne() {
        TestData(SampleData.network()).use { test ->
            val data = test.data
            val automatic = CountdownAutomatic(enabled = true, mode = CountdownExamMode.selectedClass)
            CountdownStore(data.database.personal, data.database.school).save(CountdownLibrary(automatic = automatic))
            SampleData.fill(test)
            onMain { data.specialSchedules.setFileMonitoring(false) }
            TestFile("exam.pdf") // The provider no longer has the original.
            onMain { data.specialSchedules.refresh(SpecialScheduleKind.exam) }
            waitUntil("the refresh fails") { data.specialSchedules.state.value.let { it.failed && !it.busy } }
            val first = SampleData.examMonday
            val next = first.plusDays(1)
            val sources = onMain { data.widgetSources() }
            assertEquals(first, sources.countdowns.single { it.id == automatic.id }.dates?.start)
            val input = (WidgetSnapshotBuilder.capture(sources, Instant.now()) as Outcome.Ready).input
            val cards = checkNotNull(input.build().countdowns(checkNotNull(next.dateInJapan())))
            assertTrue(cards.any { it.countdown.title == automatic.mode.label && it.countdown.start == next.iso8601 })
        }
    }

    @Test fun failedManualEventCheckStillPublishesTheNewClass() {
        TestData(SampleData.network()).use { test ->
            SampleData.fill(test, documents = false)
            val data = test.data
            val year = SampleData.today.schoolYear
            onMain {
                data.schoolEvents.setNetworkReachable(false)
                data.schoolEvents.fetch(year + 1)
                assertTrue(data.schoolEvents.failed)
                data.preferences.timetableSelectedClasses.value = SampleData.longNameClass
                val input = (WidgetSnapshotBuilder.capture(data.widgetSources(), Instant.now()) as Outcome.Ready).input
                assertEquals(listOf(SampleData.longNameClass), input.classes)
                assertTrue(year in input.payloads)
                data.preferences.timetableSelectedClasses.value = ""
                assertEquals(Outcome.NoClass, WidgetSnapshotBuilder.capture(data.widgetSources(), Instant.now()))
            }
        }
    }
}
