package jp.n624.takupoke.android.timetable

import org.junit.Assert.assertEquals
import org.junit.Test

class TimetableClassSelectionTest {
    @Test
    fun groupsFollowTheYearAndTheAdvancedCourseIsLast() {
        assertEquals(
            listOf(1 to listOf("1_YY", "1_ZZ"), 2 to listOf("2_ZZ"), null to listOf("架空専攻")),
            classGroups(listOf("架空専攻", "2_ZZ", "1_ZZ", "1_YY")),
        )
    }

    @Test
    fun groupStopsAtTheLimitAndClearsWhenComplete() {
        val chosen = (1..29).map { "1_$it" }.toSet()
        val next = togglingGroup(chosen, listOf("2_A", "2_B"))
        assertEquals(MAXIMUM_CHANGE_CLASSES, next.size)
        assertEquals(setOf("1_1"), togglingGroup(setOf("1_1", "2_A", "2_B"), listOf("2_A", "2_B")))
    }
}
