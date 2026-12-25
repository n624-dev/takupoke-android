package jp.n624.takupoke.core.l10n

import kotlinx.serialization.json.*

enum class AppLanguage(val tag: String) { JAPANESE("ja"), ENGLISH("en") }

/**
 * Display text. Keys are the Japanese strings of the iOS catalog, with its `%@` / `%lld` placeholders.
 * A key without a translation is shown as it is. School data must never pass through here.
 */
object L10n {
    /** Android-only strings: `l10n/en-<area>.json`. */
    val areas = listOf("shell", "changes", "materials", "timetable", "events", "account", "links", "countdown", "personal", "notifications", "status", "settings", "widget", "recovery")

    @Volatile var language: AppLanguage = AppLanguage.JAPANESE

    private val japanese by lazy { table("ja") }
    private val english by lazy { areas.fold(table("en")) { all, area -> all + table("en-$area") } }
    private val placeholder = Regex("%(?:(\\d+)\\$)?(#@(\\w+)@|@|lld|ld|d|%)")

    /** The first supported language of the user's preferences, otherwise Japanese. */
    fun preferred(tags: List<String>): AppLanguage =
        tags.firstNotNullOfOrNull { tag -> AppLanguage.entries.firstOrNull { it.tag == tag.substringBefore('-').lowercase() } } ?: AppLanguage.JAPANESE

    fun text(key: String, args: List<Any>, language: AppLanguage = this.language): String {
        val entry = (if (language == AppLanguage.ENGLISH) english else japanese)[key]
        return when (entry) {
            null -> format(key, args)
            is JsonPrimitive -> format(entry.content, args)
            is JsonObject -> {
                val parts = entry["parts"]?.jsonObject
                if (parts == null) format(plural(entry, args.firstOrNull { it is Number }), args)
                else format(entry.getValue("value").jsonPrimitive.content, args, parts)
            }
            else -> error("Invalid translation: $key")
        }
    }

    private fun plural(forms: JsonObject, count: Any?): String {
        val form = if ((count as? Number)?.toLong() == 1L && "one" in forms) "one" else "other"
        return forms.getValue(form).jsonPrimitive.content
    }

    private fun format(template: String, args: List<Any>, parts: JsonObject? = null): String {
        var next = 0
        return placeholder.replace(template) { match ->
            val part = match.groupValues[3]
            val value = when {
                match.groupValues[2] == "%" -> "%"
                part.isNotEmpty() -> {
                    val forms = requireNotNull(parts).getValue(part).jsonObject
                    val value = args[forms.getValue("arg").jsonPrimitive.int - 1]
                    format(plural(forms, value), listOf(value))
                }
                match.groupValues[1].isNotEmpty() -> args[match.groupValues[1].toInt() - 1].toString()
                else -> args[next++].toString()
            }
            value
        }
    }

    private fun table(name: String): Map<String, JsonElement> {
        val stream = requireNotNull(L10n::class.java.getResourceAsStream("/l10n/$name.json")) { "Missing l10n table: $name" }
        return Json.parseToJsonElement(stream.use { it.readBytes().decodeToString() }).jsonObject
    }
}

/** Text in the current display language. */
fun tr(key: String, vararg args: Any): String = L10n.text(key, args.toList())
