package jp.n624.takupoke.core.common

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** The settings file of Android versions up to 0.1.1, converted to the iOS keys. */
@Serializable
data class LegacySettings(
    val primaryClass: String = "",
    val additionalClass: String = "",
    val international: Boolean = false,
    val color: Int? = null,
    val inAppBrowser: Boolean = true,
    val favorites: Set<String> = emptySet(),
    val hidden: Set<String> = emptySet(),
    val linkColors: Map<String, String> = emptyMap(),
    val changeNotifications: Boolean = false,
    val examNotifications: Boolean = false,
    val setupComplete: Boolean = false,
    val notificationsSetupComplete: Boolean = false,
    val includesChanges: Boolean = true,
    val changeRange: String = "今日以降",
    val changeClasses: Set<String> = emptySet(),
    val useTimetableClasses: Boolean = true,
    val timetableFilter: String = "",
    val changesFilter: String = "",
    val timetableWeekdayFilter: Int = 0,
    val defaultSchoolYear: String = "",
) {
    /** Only values that differ from the defaults, so that later default changes still apply. */
    fun preferences(): Map<String, JsonElement> = buildMap {
        fun text(key: String, value: String) {
            if (value.isNotEmpty()) put(key, JsonPrimitive(value))
        }
        fun flag(key: String, value: Boolean) {
            if (value) put(key, JsonPrimitive(true))
        }
        text("timetableSelectedClasses", listOf(primaryClass, additionalClass).filter(String::isNotEmpty).distinct().joinToString("|"))
        if (!useTimetableClasses) text("timetableChangeClasses", changeClasses.joinToString("|"))
        flag("timetableInternationalStudent", international)
        if (!includesChanges) put("timetableIncludesChanges", JsonPrimitive(false))
        if (changeRange in changeRanges) put("timetableChangeRange", JsonPrimitive(changeRange))
        text("changeDefaultSchoolYear", defaultSchoolYear)
        text("pdfAnalysisSelectedClass", timetableFilter)
        text("changeAnalysisSelectedClass", changesFilter)
        if (timetableWeekdayFilter in 1..5) put("pdfAnalysisSelectedWeekday", JsonPrimitive(timetableWeekdayFilter))
        color?.let(colors::getOrNull)?.let { text(MainColor.storageKey, it.rawValue) }
        if (!inAppBrowser) put("linkOpeningMode", JsonPrimitive("external"))
        flag("notifyScheduleChanges", changeNotifications)
        flag("notifySpecialSchedules", examNotifications)
        flag("notificationsSetupCompleted", notificationsSetupComplete)
        flag("setupPresented", setupComplete)
        if (favorites.isNotEmpty() || hidden.isNotEmpty() || linkColors.isNotEmpty()) {
            val links = buildJsonObject {
                putJsonArray("favoriteIDs") { favorites.forEach { add(it) } }
                putJsonArray("hiddenIDs") { hidden.forEach { add(it) } }
                putJsonObject("colorOverrides") { linkColors.forEach { (id, color) -> put(id, color) } }
            }
            put("linkPreferences.v1", links)
        }
    }

    companion object {
        private val changeRanges = listOf("この週", "全件")

        /** The colour menu of 0.1.1, by index. */
        private val colors = MainColor.entries - MainColor.systemDefault

        fun decode(bytes: ByteArray): LegacySettings =
            Json { ignoreUnknownKeys = true }.decodeFromString(serializer(), bytes.decodeToString(throwOnInvalidSequence = true))
    }
}
