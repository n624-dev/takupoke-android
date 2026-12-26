package jp.n624.takupoke.core.recovery

import jp.n624.takupoke.core.recovery.RecoveryManualComparison.Change
import jp.n624.takupoke.core.recovery.RecoveryManualComparison.Lesson
import jp.n624.takupoke.core.recovery.RecoveryManualComparison.Result
import jp.n624.takupoke.core.recovery.RecoveryManualComparison.Scope
import jp.n624.takupoke.core.recovery.RecoveryManualComparison.Slot
import jp.n624.takupoke.core.recovery.RecoveryManualComparison.Snapshot
import jp.n624.takupoke.core.recovery.RecoveryManualComparison.compare
import kotlin.test.Test
import kotlin.test.assertEquals

class RecoveryManualComparisonTest {
    private val slot = Slot("架空組", "1", 1)
    private val lesson = Lesson("架空科", "架空師", "架空室", 1, 1, "09:00〜09:45")
    private val unavailable = Result(false, emptyList())
    private val unchanged = Result(true, emptyList())

    private fun snapshot(vararg lessons: Lesson, at: Slot = slot) = Snapshot(
        Scope("timetable", 2030, "前期", listOf(at.className), listOf(at.day), listOf(at)),
        mapOf(at to lessons.toList()),
    )

    private fun changed(before: List<Lesson>, after: List<Lesson>) {
        assertEquals(Result(true, listOf(Change(slot, before, after))), compare(snapshot(*after.toTypedArray()), snapshot(*before.toTypedArray())))
    }

    @Test
    fun parallelChangesKeepBothListsAndMultiplicity() {
        val shared = lesson.copy(subject = "並記架空科")
        changed(listOf(shared, lesson.copy(subject = "旧架空科")), listOf(shared, lesson.copy(subject = "新架空科")))
        val a = lesson.copy(subject = "架空甲")
        val b = lesson.copy(subject = "架空乙")
        assertEquals(unchanged, compare(snapshot(a, b), snapshot(b, a)))
        changed(listOf(a), listOf(a, a))
    }

    @Test
    fun everyLiteralFieldAndClockMatters() {
        changed(listOf(lesson.copy(subject = "Aé")), listOf(lesson.copy(subject = "Ae\u0301")))
        for (other in listOf(
            lesson.copy(subject = "架空科 "), lesson.copy(teacher = "別架空師"), lesson.copy(room = "別架空室"),
            lesson.copy(spanEnd = 2), lesson.copy(time = "10:00〜10:45"), lesson.copy(time = null),
        )) changed(listOf(lesson), listOf(other))
    }

    @Test
    fun blanksNeedExplicitEvidenceAndTheSameCompleteScope() {
        val present = snapshot(lesson)
        val scope = present.scope
        changed(listOf(lesson), emptyList())
        assertEquals(unchanged, compare(snapshot(), snapshot()))
        assertEquals(unavailable, compare(present, null))
        for (other in listOf(scope.copy(schoolYear = 2031), scope.copy(kind = "return"), scope.copy(term = "後期"))) {
            assertEquals(unavailable, compare(present, present.copy(scope = other)))
        }
        val extra = slot.copy(className = "別架空組")
        for (other in listOf(extra, slot.copy(day = "2"), slot.copy(period = 2))) {
            assertEquals(unavailable, compare(present, snapshot(lesson, at = other)))
        }
        for (broken in listOf(
            present.copy(entries = emptyMap()), present.copy(scope = scope.copy(slots = listOf(slot, slot))),
            present.copy(entries = present.entries + (extra to emptyList())),
        )) {
            assertEquals(unavailable, compare(broken, present))
            assertEquals(unavailable, compare(present, broken))
        }
    }
}
