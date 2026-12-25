package jp.n624.takupoke.core.settings

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** The newest published version, from the GitHub Releases API. */
data class AppRelease(val version: String, val pageUrl: String) {
    /** False when either version cannot be compared. */
    fun isNewerThan(installed: String): Boolean {
        val own = numbers(version) ?: return false
        val other = numbers(installed) ?: return false
        for (index in 0 until maxOf(own.size, other.size)) {
            val difference = own.getOrElse(index) { 0 }.compareTo(other.getOrElse(index) { 0 })
            if (difference != 0) return difference > 0
        }
        return false
    }

    companion object {
        const val PROJECT_URL = "https://github.com/n624-dev/takupoke-android"
        const val LATEST_PAGE_URL = "$PROJECT_URL/releases/latest"
        const val API_URL = "https://api.github.com/repos/n624-dev/takupoke-android/releases/latest"
        const val MAXIMUM_BYTES = 1_000_000

        /** Throws [IllegalArgumentException] for anything other than a release of this project. */
        fun parse(body: String): AppRelease {
            val release = Json.parseToJsonElement(body).jsonObject
            fun text(name: String) = requireNotNull(release[name] as? JsonPrimitive) { "Missing $name" }
                .also { require(it.isString) { "$name is not a string" } }.content
            val tag = text("tag_name")
            val version = tag.removePrefix("v")
            requireNotNull(numbers(version)) { "Unknown version format" }
            val page = text("html_url")
            require(page == "$PROJECT_URL/releases/tag/$tag") { "Unknown release page" }
            return AppRelease(version, page)
        }

        private fun numbers(version: String): List<Int>? {
            if (!Regex("\\d{1,6}(\\.\\d{1,6}){1,3}").matches(version)) return null
            return version.split('.').map(String::toInt)
        }
    }
}
