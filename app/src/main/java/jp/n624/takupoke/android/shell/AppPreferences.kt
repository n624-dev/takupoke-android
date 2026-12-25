package jp.n624.takupoke.android.shell

import android.content.Context
import android.util.Log
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import jp.n624.takupoke.core.common.LegacySettings
import jp.n624.takupoke.core.common.MainColor
import jp.n624.takupoke.core.common.Preference
import jp.n624.takupoke.core.common.PreferenceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * The app's settings with the iOS keys. A change is visible at once and written in the background.
 * Other areas can read further keys with `preferences.string("key")`.
 */
class AppPreferences internal constructor(private val store: DataStore<JsonObject>) : PreferenceStore() {
    constructor(context: Context) : this(dataStore(context.noBackupFilesDir))

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var values: Map<String, JsonElement> = runBlocking(Dispatchers.IO) { store.data.first() }

    /** Class names joined with `|`. */
    val timetableSelectedClasses: Preference<String> = string("timetableSelectedClasses")
    val timetableChangeClasses: Preference<String> = string("timetableChangeClasses")
    val timetableInternationalStudent: Preference<Boolean> = boolean("timetableInternationalStudent")
    val timetableIncludesChanges: Preference<Boolean> = boolean("timetableIncludesChanges", true)
    val timetableChangeRange: Preference<String> = string("timetableChangeRange", "今日以降")
    val changeDefaultSchoolYear: Preference<String> = string("changeDefaultSchoolYear")
    val changeAnalysisSelectedClass: Preference<String> = string("changeAnalysisSelectedClass")
    val pdfAnalysisSelectedClass: Preference<String> = string("pdfAnalysisSelectedClass")
    val pdfAnalysisSelectedWeekday: Preference<Int> = int("pdfAnalysisSelectedWeekday")
    val eventsSelectedSchoolYear: Preference<String> = string("eventsSelectedSchoolYear")
    /** `inApp` or `external`. */
    val linkOpeningMode: Preference<String> = string("linkOpeningMode", "inApp")
    val syllabusDepartmentID: Preference<String> = string("syllabusDepartmentID")
    val setupPresented: Preference<Boolean> = boolean("setupPresented")
    val notificationsSetupCompleted: Preference<Boolean> = boolean("notificationsSetupCompleted")
    val notifyScheduleChanges: Preference<Boolean> = boolean("notifyScheduleChanges")
    val notifySpecialSchedules: Preference<Boolean> = boolean("notifySpecialSchedules")
    /** [MainColor.rawValue]; not stored for the default colour. */
    val mainColor: Preference<String?> = optionalString(MainColor.storageKey)

    @Synchronized override fun element(key: String): JsonElement? = values[key]

    override fun put(key: String, value: JsonElement?) {
        synchronized(this) {
            values = if (value == null) values - key else values + (key to value)
        }
        // Each write stores the newest state, so the order of the jobs does not matter.
        scope.launch {
            try {
                store.updateData { synchronized(this@AppPreferences) { JsonObject(values) } }
            } catch (error: IOException) {
                Log.w("Preferences", "Could not save settings", error)
            }
        }
    }

    /** Waits until every earlier change is on disk. */
    suspend fun flush() {
        store.updateData { synchronized(this) { JsonObject(values) } }
    }

    private object JsonSerializer : Serializer<JsonObject> {
        override val defaultValue = JsonObject(emptyMap())
        override suspend fun readFrom(input: InputStream): JsonObject = try {
            Json.parseToJsonElement(input.readBytes().decodeToString()).jsonObject
        } catch (error: SerializationException) {
            throw CorruptionException("Unreadable settings", error)
        } catch (error: IllegalArgumentException) {
            throw CorruptionException("Unreadable settings", error)
        }

        override suspend fun writeTo(t: JsonObject, output: OutputStream) = output.write(t.toString().encodeToByteArray())
    }

    private companion object {
        fun dataStore(directory: File): DataStore<JsonObject> {
            val file = File(directory, "preferences.json")
            // The settings of 0.1.1 are taken over once; the old file is kept until that succeeded.
            val legacy = File(directory, "settings.json")
            val migration = object : DataMigration<JsonObject> {
                override suspend fun shouldMigrate(currentData: JsonObject) = legacy.exists()
                override suspend fun migrate(currentData: JsonObject) = try {
                    JsonObject(LegacySettings.decode(legacy.readBytes()).preferences() + currentData)
                } catch (error: IllegalArgumentException) {
                    Log.w("Preferences", "Unreadable settings of the earlier version", error)
                    legacy.copyTo(File(legacy.path + ".damaged"), overwrite = true)
                    currentData
                }
                override suspend fun cleanUp() {
                    legacy.delete()
                }
            }
            return create(file, listOf(migration))
        }

        private fun create(file: File, migrations: List<DataMigration<JsonObject>>) = DataStoreFactory.create(
            serializer = JsonSerializer,
            corruptionHandler = ReplaceFileCorruptionHandler {
                // Keep the unreadable file for inspection; start with the defaults.
                file.takeIf(File::exists)?.copyTo(File(file.path + ".damaged"), overwrite = true)
                JsonObject(emptyMap())
            },
            migrations = migrations,
            produceFile = { file },
        )
    }
}
