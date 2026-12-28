package jp.n624.takupoke.core.mapping

import java.util.UUID
import jp.n624.takupoke.core.pdf.RoomLegend
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.syllabus.SyllabusData
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest

class MappingModelTest {
    private val lesson = fictionalLesson("2_CN", "架工").copy(names = TimetableLessonNames("架工", "見本", "室A"))
    private val key = MappingModel.Key(UUID.randomUUID(), UUID.randomUUID(), null, 2032)

    private fun source(room: String, teacher: String? = null): MappingModel.Source {
        val table = fictionalTimetable(listOf(lesson), 2026).copy(legend = RoomLegend(listOf(RoomLegend.Room("室A", room))))
        val data = teacher?.let {
            val subject = SyllabusData.Subject("S1", "subject_code", "架空工学", "架空", "必修", listOf(2), emptyList(), 2026, listOf(it))
            SyllabusData(2, 1, listOf(SyllabusData.Department("35", 2026, listOf(subject))))
        }
        return MappingModel.Source(key.copy(materials = UUID.randomUUID(), syllabus = teacher), table, null, emptyList(), data)
    }

    @Test fun aNewFileOrSyllabusReplacesOnlyTheCompletedResult() = runTest {
        val model = MappingModel(backgroundScope, StandardTestDispatcher(testScheduler))
        val first = source("架空室甲")
        model.update(first)
        model.waitUntilCurrent()
        assertTrue(model.state.value.ready)
        assertEquals("架空室甲", model.names(lesson).detailRoom)
        assertEquals("架工", model.names(lesson).detailSubject)
        val next = source("架空室乙")
        model.update(source("架空室丙"))
        model.update(next)
        assertEquals("架空室甲", model.names(lesson).detailRoom)
        model.waitUntilCurrent()
        assertEquals("架空室乙", model.names(lesson).detailRoom)
        val data = source("架空室乙", "見本　甲").syllabus
        model.update(MappingModel.Source(next.key.copy(syllabus = "v2"), next.timetable, null, emptyList(), data))
        model.waitUntilCurrent()
        assertEquals("架空工学", model.names(lesson).detailSubject)
        assertEquals("見本　甲", model.names(lesson).detailTeacher)
    }

    @Test fun resetDuringRebuildDiscardsTheSnapshotAndBlocksLateUpdatesUntilResumed() = runTest {
        val model = MappingModel(backgroundScope, StandardTestDispatcher(testScheduler))
        model.update(source("架空室甲"))
        model.resetForRetention()
        model.update(source("架空室乙"))
        model.waitUntilCurrent()
        assertFalse(model.state.value.ready)
        assertNull(model.current)
        model.resumeAfterRetention()
        model.update(source("架空室丙"))
        model.waitUntilCurrent()
        assertTrue(model.state.value.ready)
        assertEquals("架空室丙", model.names(lesson).detailRoom)
    }
}
