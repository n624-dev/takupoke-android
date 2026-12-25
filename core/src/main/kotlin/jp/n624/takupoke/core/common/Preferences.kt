package jp.n624.takupoke.core.common

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/** One setting: read and change [value], observe [flow]. [clear] (or null) returns to the default. */
class Preference<T> internal constructor(
    val key: String,
    private val default: T,
    private val store: PreferenceStore,
    private val decode: (JsonPrimitive) -> T?,
    private val encode: (T) -> JsonPrimitive?,
) {
    private val state = MutableStateFlow(load())
    val flow: StateFlow<T> = state.asStateFlow()

    /** Whether a value is stored (iOS: `object(forKey:) != nil`). */
    val isSet: Boolean get() = store.element(key) != null

    var value: T
        get() = state.value
        set(value) {
            store.put(key, encode(value))
            state.value = value
        }

    fun clear() {
        store.put(key, null)
        state.value = default
    }

    private fun load(): T = (store.element(key) as? JsonPrimitive)?.let(decode) ?: default
}

/** The app's settings (iOS: `UserDefaults`), with the iOS keys. They survive April and October. */
abstract class PreferenceStore {
    private val preferences = mutableMapOf<String, Preference<*>>()

    abstract fun element(key: String): JsonElement?
    abstract fun put(key: String, value: JsonElement?)

    fun string(key: String, default: String = ""): Preference<String> = preference(key) {
        Preference(key, default, this, { if (it.isString) it.content else null }, { JsonPrimitive(it) })
    }

    fun optionalString(key: String): Preference<String?> = preference(key) {
        Preference<String?>(key, null, this, { if (it.isString) it.content else null }, { value -> value?.let { JsonPrimitive(it) } })
    }

    fun boolean(key: String, default: Boolean = false): Preference<Boolean> = preference(key) {
        Preference(key, default, this, { it.booleanOrNull }, { JsonPrimitive(it) })
    }

    fun int(key: String, default: Int = 0): Preference<Int> = preference(key) {
        Preference(key, default, this, { it.intOrNull }, { JsonPrimitive(it) })
    }

    /** One object per key, so every reader observes the same flow. */
    @Suppress("UNCHECKED_CAST")
    @Synchronized
    private fun <T> preference(key: String, create: () -> Preference<T>): Preference<T> =
        preferences.getOrPut(key) { create() } as Preference<T>
}

/** For tests. */
class MemoryPreferences(initial: Map<String, JsonElement> = emptyMap()) : PreferenceStore() {
    private val values = initial.toMutableMap()

    @Synchronized override fun element(key: String): JsonElement? = values[key]

    @Synchronized override fun put(key: String, value: JsonElement?) {
        if (value == null) values.remove(key) else values[key] = value
    }
}
