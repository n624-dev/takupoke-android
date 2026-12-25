package jp.n624.takupoke.core.common

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

class LegacySettingsTest {
    @Test fun everySettingOfTheOldVersionIsTakenOver() {
        val old = """{"primaryClass":"1_1","additionalClass":"1_XY","international":true,"color":1,"inAppBrowser":false,
            "favorites":["fictional-a"],"hidden":["fictional-b"],"linkColors":{"fictional-a":"teal"},"changeNotifications":true,
            "examNotifications":true,"setupComplete":true,"notificationsSetupComplete":true,"includesChanges":false,
            "changeRange":"この週","changeClasses":["2_XY"],"useTimetableClasses":false,"timetableFilter":"3_XY",
            "changesFilter":"4_XY","timetableWeekdayFilter":2,"defaultSchoolYear":"2032","unknown":1}"""
        val store = MemoryPreferences(LegacySettings.decode(old.encodeToByteArray()).preferences())
        assertEquals("1_1|1_XY", store.string("timetableSelectedClasses").value)
        assertEquals("2_XY", store.string("timetableChangeClasses").value)
        assertTrue(store.boolean("timetableInternationalStudent").value)
        assertFalse(store.boolean("timetableIncludesChanges", true).value)
        assertEquals("この週", store.string("timetableChangeRange").value)
        assertEquals("2032", store.string("changeDefaultSchoolYear").value)
        assertEquals("3_XY", store.string("pdfAnalysisSelectedClass").value)
        assertEquals("4_XY", store.string("changeAnalysisSelectedClass").value)
        assertEquals(2, store.int("pdfAnalysisSelectedWeekday").value)
        assertEquals("green", store.optionalString("mainColor").value)
        assertEquals("external", store.string("linkOpeningMode").value)
        for (key in listOf("notifyScheduleChanges", "notifySpecialSchedules", "notificationsSetupCompleted", "setupPresented")) {
            assertTrue(store.boolean(key).value, key)
        }
        assertEquals(
            Json.parseToJsonElement("""{"favoriteIDs":["fictional-a"],"hiddenIDs":["fictional-b"],"colorOverrides":{"fictional-a":"teal"}}"""),
            Json.parseToJsonElement(store.string("linkPreferences.v1").value),
        )
    }

    @Test fun defaultsAreNotStored() {
        assertEquals(emptyMap(), LegacySettings.decode("{}".encodeToByteArray()).preferences())
        // The list of classes was kept, but not used, while the timetable's classes were chosen.
        assertEquals(emptyMap(), LegacySettings(changeClasses = setOf("2_XY"), color = 99).preferences())
    }
}
