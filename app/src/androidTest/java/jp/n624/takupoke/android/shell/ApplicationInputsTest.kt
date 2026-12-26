package jp.n624.takupoke.android.shell

import java.io.File
import java.time.Instant
import jp.n624.takupoke.android.testing.SampleData
import jp.n624.takupoke.android.testing.TestData
import jp.n624.takupoke.android.testing.TestFile
import jp.n624.takupoke.android.testing.fill
import jp.n624.takupoke.android.testing.onMain
import jp.n624.takupoke.android.testing.syntheticWorkbook
import jp.n624.takupoke.android.testing.waitUntil
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.dateInJapan
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.countdown.CountdownAutomatic
import jp.n624.takupoke.core.countdown.CountdownExamMode
import jp.n624.takupoke.core.countdown.CountdownLibrary
import jp.n624.takupoke.core.countdown.CountdownStore
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.ScopedMaterialSelection
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.widget.WidgetSnapshotBuilder
import jp.n624.takupoke.core.widget.WidgetSnapshotBuilder.Outcome
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ApplicationInputsTest {
    @Test fun unchangedWorkbookUsesTheNewYearOnRefreshReselectionAndAutomaticAnalysis() {
        TestData(SampleData.network()).use { test ->
            SampleData.fill(test, documents = false)
            val materials = test.data.materials
            val year = test.data.preferences.changeDefaultSchoolYear
            val kind = MaterialKind.changes
            val bytes = syntheticWorkbook(listOf(
                listOf("学 年", "学科・クラス", "月日", "時限", "変更内容", "科目(担当教員)"),
                listOf("1", "ZZ", "10/1", "1", "休講", "架空科目A"),
            ))
            val file = TestFile("year.xlsx", bytes)
            val selection = ScopedMaterialSelection(file.uri.toString())
            fun read(configured: String, operation: () -> Unit): String {
                onMain {
                    year.value = configured
                    operation()
                }
                val expected = configured.toIntOrNull() ?: SchoolDate.today().schoolYear
                // A refresh waits, without being busy, until the selected file is registered for changes.
                waitUntil("workbook analysis for $expected") {
                    val current = materials.state.value
                    !current.busy && test.data.picked.addresses().isEmpty() && current.library.changeAnalysis?.defaultYear == expected
                }
                val state = materials.state.value
                val digest = checkNotNull(state.record(kind)).digest
                val analysis = checkNotNull(state.library.changeAnalysis)
                assertEquals(digest, analysis.sourceDigest)
                assertEquals(expected, analysis.defaultYear)
                assertEquals("$expected-10-01", analysis.records.single().changeDate)
                return digest
            }
            val digest = read("2020") { test.data.selectDocument(Source.changes, selection, SchoolDataPeriod.current()) }
            assertTrue(test.context.contentResolver.persistedUriPermissions.any { it.uri == file.uri && it.isReadPermission })
            assertEquals(digest, read("2021") { materials.refresh(kind) })
            assertEquals(digest, read("2022") { test.data.selectDocument(Source.changes, selection, SchoolDataPeriod.current()) })
            assertEquals(digest, read("") { materials.analyzeChanges() })
            assertEquals("", year.value)
            runBlocking { test.data.preferences.flush() }
            val saved = File(test.context.noBackupFilesDir, "preferences.json")
            assertEquals("", Json.parseToJsonElement(saved.readText()).jsonObject.getValue(year.key).jsonPrimitive.content)
        }
    }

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
