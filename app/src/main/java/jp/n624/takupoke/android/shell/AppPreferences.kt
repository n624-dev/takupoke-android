package jp.n624.takupoke.android.shell

import android.util.Log
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.util.UUID
import jp.n624.takupoke.core.common.LegacySettings
import jp.n624.takupoke.core.common.MainColor
import jp.n624.takupoke.core.common.Preference
import jp.n624.takupoke.core.common.PreferenceStore
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.writeAtomically
import jp.n624.takupoke.core.timetable.ArtElective
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

internal fun clearedWidgetClass(directory: File) = File(directory, "widget-class-cleared")

/**
 * The app's settings with the iOS keys. A change is visible at once and written in the background.
 * Other areas can read further keys with `preferences.string("key")`.
 */
class AppPreferences private constructor(
    private val store: DataStore<JsonObject>, initial: JsonObject, private val clearedClass: File,
) : PreferenceStore() {
    /** A retry must use the same DataStore, even if migration failed. */
    class Loader(directory: () -> File) {
        private val root by lazy(directory)
        private val store by lazy { dataStore(root) }

        suspend fun load(): AppPreferences = withContext(Dispatchers.IO) {
            AppPreferences(store, store.data.first(), clearedWidgetClass(root))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var values: Map<String, JsonElement> = initial
    private val writer = Mutex()
    private val mutableSaveFailed = MutableStateFlow(false)
    val saveFailed = mutableSaveFailed.asStateFlow()

    /** Class names joined with `|`. */
    val timetableSelectedClasses: Preference<String> = string("timetableSelectedClasses")
    val timetableChangeClasses: Preference<String> = string("timetableChangeClasses")
    val timetableArtElective: Preference<String> = string(ArtElective.STORAGE_KEY)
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
    /** The reached page of a setup that is still open; see [setupOpen]. */
    val setupStep: Preference<Int> = int("setupStep")
    private val setupPeriod: Preference<String> = string("setupPeriod")
    private val SchoolDataPeriod.key get() = "$schoolYear-$half"
    /** A setup left open in an earlier half year ended with the data of that time. */
    val setupOpen: Boolean get() = setupStep.isSet && setupPeriod.value == SchoolDataPeriod.current().key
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
        save()
    }

    fun openSetup(step: Int = 0, period: SchoolDataPeriod = SchoolDataPeriod.current()) {
        setupStep.value = step
        setupPeriod.value = period.key
    }

    fun save() {
        scope.launch {
            try {
                flush()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("Preferences", "Could not save settings", error)
            }
        }
    }

    /** Waits until every earlier change is on disk. */
    suspend fun flush() = writer.withLock {
        // Serialize the outcome too, so an older failure cannot hide a successful retry.
        try {
            val key = timetableSelectedClasses.key
            var selected = false
            store.updateData { previous ->
                val next = synchronized(this) { JsonObject(values) }
                if (next[key] != previous[key]) {
                    // Until settings load, a widget must know about a clear even if deletion was still queued at exit.
                    selected = !(next[key] as? JsonPrimitive)?.content.isNullOrEmpty()
                    if (!selected) clearedClass.createNewFile()
                }
                next
            }
            if (selected) clearedClass.delete()
            mutableSaveFailed.value = false
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            mutableSaveFailed.value = true
            throw error
        }
    }

    private object JsonSerializer : Serializer<JsonObject> {
        override val defaultValue = JsonObject(emptyMap())
        override suspend fun readFrom(input: InputStream): JsonObject = decode(input.readBytes()) {
            Json.parseToJsonElement(it.decodeToString(throwOnInvalidSequence = true)).jsonObject
        }

        override suspend fun writeTo(t: JsonObject, output: OutputStream) = output.write(t.toString().encodeToByteArray())
    }

    private companion object {
        // Read outside the decoder so a storage failure never triggers replacement.
        fun <T> decode(bytes: ByteArray, parse: (ByteArray) -> T): T = try {
            parse(bytes)
        } catch (error: CharacterCodingException) {
            throw CorruptionException("Unreadable settings", error)
        } catch (error: IllegalArgumentException) {
            throw CorruptionException("Unreadable settings", error)
        }

        fun preserve(file: File, bytes: ByteArray) {
            File(file.parentFile, "${file.name}.${UUID.randomUUID()}.damaged").writeAtomically(bytes)
        }

        fun dataStore(directory: File): DataStore<JsonObject> {
            val file = File(directory, "preferences.json")
            // The settings of 0.1.1 are taken over once; the old file is kept until that succeeded.
            val legacy = File(directory, "settings.json")
            val migration = object : DataMigration<JsonObject> {
                // Skip migration only when the old file is known to be absent.
                override suspend fun shouldMigrate(currentData: JsonObject) = !Files.notExists(legacy.toPath())
                override suspend fun migrate(currentData: JsonObject): JsonObject {
                    val bytes = legacy.readBytes()
                    val settings = try {
                        decode(bytes) { LegacySettings.decode(it) }
                    } catch (_: CorruptionException) {
                        preserve(legacy, bytes)
                        return currentData
                    }
                    return JsonObject(settings.preferences() + currentData)
                }

                override suspend fun cleanUp() {
                    legacy.delete()
                }
            }
            return DataStoreFactory.create(
                serializer = JsonSerializer,
                corruptionHandler = ReplaceFileCorruptionHandler {
                    preserve(file, file.readBytes())
                    JsonSerializer.defaultValue
                },
                migrations = listOf(migration),
                produceFile = { file },
            )
        }
    }
}
