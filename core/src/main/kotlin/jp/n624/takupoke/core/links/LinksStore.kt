package jp.n624.takupoke.core.links

import jp.n624.takupoke.core.common.DocumentStore
import jp.n624.takupoke.core.common.PreferenceStore
import jp.n624.takupoke.core.common.storageJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import java.util.UUID

class LinksStore(private val documents: DocumentStore) {
    /** Null when nothing was saved; throws when the saved list cannot be read or is not valid. */
    fun load(): SavedLinks? {
        val data = documents.read(key) ?: return null
        if (data.size > maximumSavedBytes) throw LinksError(LinksError.Code.invalidResponse)
        val saved = try {
            LinkText.json.decodeFromString(SavedLinks.serializer(), LinkText.utf8(data))
        } catch (error: IllegalArgumentException) {
            throw LinksError(LinksError.Code.invalidResponse, error)
        }
        check(saved)
        return saved
    }

    fun save(saved: SavedLinks) {
        check(saved)
        val data = LinkText.json.encodeToString(SavedLinks.serializer(), saved).encodeToByteArray()
        if (data.size > maximumSavedBytes) throw LinksError(LinksError.Code.invalidResponse)
        documents.write(key, data)
    }

    private fun check(saved: SavedLinks) {
        if (!LinksResponse.validETag(saved.apiETag)) throw LinksError(LinksError.Code.invalidResponse)
        LinksPayload.decode(LinkText.json.encodeToString(LinksPayload.serializer(), saved.payload).encodeToByteArray())
    }

    companion object {
        const val key = "links/saved"
        private const val maximumSavedBytes = LinksPayload.maximumBytes + 100_000
    }
}

@Serializable
data class LinkPreferences(
    val favoriteIDs: Set<String> = emptySet(),
    val hiddenIDs: Set<String> = emptySet(),
    val colorOverrides: Map<String, String> = emptyMap(),
)

class LinkPreferencesStore(private val defaults: PreferenceStore) {
    fun load(): LinkPreferences {
        val saved = defaults.element(key) ?: return LinkPreferences()
        val read = Readable(saved)
        if ((saved as JsonObject).keys != knownKeys || !read.isComplete) throw LinksError(LinksError.Code.invalidResponse)
        return read.preferences
    }

    /** Keeps every readable part of damaged settings, after storing the original beside them. */
    fun recoverReadableValues(): LinkPreferences? {
        val original = defaults.element(key) ?: return null
        if (runCatching { load() }.isSuccess) return null
        val read = Readable(original)
        if (!read.isRecognized) return null
        val retained = "$key.retained.${UUID.randomUUID()}"
        defaults.put(retained, original)
        if (defaults.element(retained) != original || defaults.element(key) != original) {
            throw LinksError(LinksError.Code.invalidResponse)
        }
        write(read.preferences)
        return read.preferences
    }

    fun save(preferences: LinkPreferences) {
        val original = load().colorOverrides
        // A saved colour this version does not know is carried forward; a new one is refused.
        val unsupported = preferences.colorOverrides.filterValues { it !in LinksPayload.colors }
        if (unsupported.any { (id, color) -> original[id] != color }) throw LinksError(LinksError.Code.invalidResponse)
        write(preferences)
    }

    private fun write(preferences: LinkPreferences) = defaults.put(key, storageJson.encodeToJsonElement(preferences))

    /** The readable parts of saved settings; an unknown field means another format and is refused. */
    private class Readable(saved: JsonElement) {
        private val fields = (saved as? JsonObject)?.takeIf { knownKeys.containsAll(it.keys) }
            ?: throw LinksError(LinksError.Code.invalidResponse)
        private val favorites = fields["favoriteIDs"] as? JsonArray
        private val hidden = fields["hiddenIDs"] as? JsonArray
        private val colors = fields["colorOverrides"] as? JsonObject

        val isRecognized = favorites != null || hidden != null || colors != null
        val isComplete = favorites != null && hidden != null && colors != null &&
            (favorites + hidden + colors.values).all { text(it) != null }
        val preferences = LinkPreferences(
            favorites.orEmpty().mapNotNull(::text).toSet(),
            hidden.orEmpty().mapNotNull(::text).toSet(),
            colors.orEmpty().mapNotNull { (id, color) -> text(color)?.let { id to it } }.toMap(),
        )

        private fun text(element: JsonElement) = (element as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

    companion object {
        const val key = "linkPreferences.v1"
        private val knownKeys = setOf("favoriteIDs", "hiddenIDs", "colorOverrides")
    }
}
