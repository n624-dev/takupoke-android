package jp.n624.takupoke.core.links

import jp.n624.takupoke.core.common.InstantSerializer
import jp.n624.takupoke.core.l10n.tr
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.URISyntaxException
import java.text.BreakIterator
import java.text.Collator
import java.time.Instant
import java.util.Locale

object SyllabusLinkPolicy {
    const val storageKey = "syllabusDepartmentID"

    data class Department(val id: String, val name: String)

    val departments = listOf(
        Department("49", "通信ネットワーク工学科（2026年度以降入学者）"),
        Department("50", "電子システム工学科（2026年度以降入学者）"),
        Department("51", "情報工学科（2026年度以降入学者）"),
        Department("35", "通信ネットワーク工学科（2019〜2025年度入学者）"),
        Department("36", "電子システム工学科（2019〜2025年度入学者）"),
        Department("37", "情報工学科（2019〜2025年度入学者）"),
        Department("38", "電子情報通信工学専攻（2024年度以降入学者）"),
        Department("27", "電子情報通信工学専攻（2023年度以前入学者）"),
        Department("17", "通信ネットワーク工学科（2018年度以前入学者）"),
        Department("18", "電子システム工学科（2018年度以前入学者）"),
        Department("19", "情報工学科（2018年度以前入学者）"),
    )

    /** The syllabus short URL comes from the distributed links data. */
    const val linkID = "legacy-280"

    /** Adds the department and calendar year to the syllabus link only; anything else opens as delivered. */
    fun resolve(item: LinkItem, original: URI, departmentID: String, year: Int): URI {
        if (item.id != linkID || departments.none { it.id == departmentID } || year !in 1900..9999) return original
        return withDepartment(original, departmentID, year) ?: original
    }

    /** Only an https `l.n624.jp` URL without credentials, port or fragment is accepted. */
    fun withDepartment(url: URI, departmentID: String, year: Int): URI? {
        val path = url.rawPath.orEmpty()
        if (url.scheme != "https" || url.rawAuthority != "l.n624.jp" || url.rawFragment != null || path.length <= 1) return null
        val replaced = setOf("department_id", "year")
        val kept = url.rawQuery.orEmpty().split('&').filter { part ->
            part.isNotEmpty() && URI("?" + part.substringBefore('=')).query !in replaced
        }
        val query = (kept + "department_id=$departmentID" + "year=$year").joinToString("&")
        return URI("https://l.n624.jp$path?$query")
    }
}

enum class LinkOpeningMode {
    external, inApp;

    val rawValue: String get() = name

    /** Only https pages can be shown in the app; `opposite` is the one-time choice of the long-press menu. */
    fun destination(url: URI, opposite: Boolean = false): LinkOpeningMode = when {
        !url.scheme.equals("https", ignoreCase = true) -> external
        opposite -> if (this == external) inApp else external
        else -> this
    }

    companion object {
        const val storageKey = "linkOpeningMode"
        fun of(rawValue: String?) = entries.firstOrNull { it.rawValue == rawValue } ?: inApp
    }
}

class LinksError(val code: Code, cause: Throwable? = null) : Exception(code.name, cause) {
    enum class Code { invalidResponse, unavailable, storage, outsideSchoolNetwork }

    val localizedDescription: String
        get() = when (code) {
            Code.invalidResponse -> tr("一覧のデータを確認できませんでした。")
            Code.unavailable -> tr("一覧を取得できませんでした。通信状態を確認して再試行してください。")
            Code.outsideSchoolNetwork -> tr("学内ネットワークに接続すると、学内限定のリンクを自動で取得します。")
            Code.storage -> tr("一覧を保存できませんでした。")
        }

    override fun equals(other: Any?) = other is LinksError && other.code == code
    override fun hashCode() = code.hashCode()
}

@Serializable
data class LinkItem(
    val id: String,
    val categoryId: String,
    val label: String,
    val href: String,
    val color: String,
    val visible: Boolean,
    val sortOrder: Int,
    val recommended: Boolean,
    val recommendationOrder: Int,
    val searchAliases: List<String>,
    val searchTerms: String,
    val note: String? = null,
) {
    val url: URI? get() = LinkText.url(href)
    val displayColor: String get() = if (color in LinksPayload.colors) color else "gray"
}

@Serializable
data class LinkCategory(val id: String, val label: String, val sortOrder: Int, val buttons: List<LinkItem>)

@Serializable
enum class LinkAccess { `public`, campus }

@Serializable
data class LinksPayload(
    val version: String, val linksVersion: String, val categories: List<LinkCategory>, val access: LinkAccess? = null,
) {
    fun recommendations(hiddenIDs: Set<String>): List<LinkItem> {
        val names = Collator.getInstance(Locale.JAPANESE)
        val order = compareBy<LinkItem> { it.recommendationOrder }.thenBy { it.sortOrder }
            .thenComparator { a, b -> names.compare(a.label, b.label) }
        return categories.flatMap { it.buttons }
            .filter { it.visible && it.recommended && it.id !in hiddenIDs }
            .sortedWith(order)
    }

    fun validated(): LinksPayload = if (isValid()) this else throw LinksError(LinksError.Code.invalidResponse)

    private fun isValid(): Boolean {
        if (access == null && (version != "v1" || categories.isEmpty())) return false
        if (access != null && version != "v2") return false
        if (!versionPattern.matches(linksVersion) || categories.size > 100) return false
        val categoryIDs = mutableSetOf<String>()
        val linkIDs = mutableSetOf<String>()
        return categories.all { category ->
            LinkText.isID(category.id, 100) && categoryIDs.add(category.id) && LinkText.isText(category.label, 80) &&
                category.buttons.all { linkIDs.add(it.id) && isValid(it, category.id) }
        } && linkIDs.size <= 800
    }

    /** An unknown colour is accepted and shown in the standard one. */
    private fun isValid(item: LinkItem, categoryID: String) =
        LinkText.isID(item.id, 100) && item.categoryId == categoryID && LinkText.isText(item.label, 80) &&
            (item.note == null || (LinkText.isText(item.note, 60) && item.note.none { it.category == CharCategory.CONTROL })) &&
            isValidURL(item.href) && LinkText.trim(item.color).isNotEmpty() &&
            item.searchAliases.size <= 20 && item.searchAliases.all { LinkText.isText(it, 80) } &&
            item.searchTerms.isNotEmpty() && LinkText.isWithin(item.searchTerms, 5_000)

    private fun isValidURL(value: String): Boolean {
        if (value.encodeToByteArray().size > 2048) return false
        if (value.any { LinkText.isSpace(it) || LinkText.isControl(it) || it == '\\' }) return false
        if (value.startsWith("jrshikoku:", ignoreCase = true)) return true
        if (!value.startsWith("https://", ignoreCase = true)) return false
        val authority = LinkText.url(value)?.rawAuthority ?: return false
        return '@' !in authority && !authority.startsWith(":")
    }

    companion object {
        const val maximumBytes = 3_000_000
        val colors = setOf(
            "sky", "blue", "emerald", "green", "amber", "yellow", "orange", "rose",
            "red", "indigo", "purple", "pink", "teal", "slate", "gray",
        )
        private val versionPattern = Regex("sha256-[0-9a-f]{64}")

        /** Keep the first occurrence of each ID, including when a campus link becomes public. */
        fun merged(lists: List<LinksPayload>): List<LinkCategory> {
            val seen = mutableSetOf<String>()
            return lists.flatMap { it.categories }.map { category ->
                category.copy(buttons = category.buttons.filter { seen.add(it.id) })
            }.groupBy { it.id }.values.mapNotNull { group ->
                val buttons = group.flatMap { it.buttons }.sortedBy { it.sortOrder }
                if (buttons.isEmpty()) null else group.first().copy(buttons = buttons)
            }.sortedBy { it.sortOrder }
        }

        fun decode(data: ByteArray): LinksPayload {
            if (data.size > maximumBytes) throw LinksError(LinksError.Code.invalidResponse)
            val payload = try {
                LinkText.json.decodeFromString<LinksPayload>(LinkText.utf8(data))
            } catch (error: IllegalArgumentException) {
                throw LinksError(LinksError.Code.invalidResponse, error)
            }
            return payload.validated()
        }
    }
}

@Serializable
data class SavedLinks(
    val payload: LinksPayload,
    val apiETag: String,
    @Serializable(with = InstantSerializer::class) val checkedAt: Instant,
    val revision: String? = null,
) {
    /** Lives only as long as this particular list. */
    @Transient internal var searchIndex: LinkSearch.Index? = null

    fun validated(): SavedLinks {
        if (!LinksResponse.validETag(apiETag)) throw LinksError(LinksError.Code.invalidResponse)
        payload.validated()
        return this
    }
}

object LinksResponse {
    const val refusalMaximum = 4096

    @Serializable
    private data class Refusal(val error: Detail) {
        @Serializable data class Detail(val code: String)
    }

    fun failure(access: LinkAccess, status: Int, data: ByteArray): LinksError {
        if (access == LinkAccess.campus && status == 403 && data.size <= refusalMaximum) {
            val refusal = runCatching { LinkText.json.decodeFromString<Refusal>(LinkText.utf8(data)) }.getOrNull()
            if (refusal?.error?.code == "OUTSIDE_SCHOOL_NETWORK") return LinksError(LinksError.Code.outsideSchoolNetwork)
        }
        return LinksError(LinksError.Code.unavailable)
    }

    private val etagPattern = Regex("(W/)?\"[\\x20\\x21\\x23-\\x7E]{1,254}\"")

    fun validETag(value: String) = etagPattern.matches(value)

    fun decode(
        status: Int, data: ByteArray, receivedETag: String?, saved: SavedLinks?, checkedAt: Instant = Instant.now(),
    ): SavedLinks {
        if (status != 200 && status != 304) throw LinksError(LinksError.Code.unavailable)
        if (receivedETag == null || !validETag(receivedETag)) throw LinksError(LinksError.Code.invalidResponse)
        if (status == 200) return SavedLinks(LinksPayload.decode(data), receivedETag, checkedAt)
        if (data.isNotEmpty() || saved == null || receivedETag.removePrefix("W/") != saved.apiETag.removePrefix("W/")) {
            throw LinksError(LinksError.Code.invalidResponse)
        }
        return SavedLinks(saved.payload, receivedETag, checkedAt)
    }
}

/** Text checks shared by the links and syllabus data. */
internal object LinkText {
    val json = Json { ignoreUnknownKeys = true }

    /** Throws an IllegalArgumentException for broken UTF-8, like the JSON decoder does for broken JSON. */
    fun utf8(data: ByteArray): String = try {
        data.decodeToString(throwOnInvalidSequence = true)
    } catch (error: java.nio.charset.CharacterCodingException) {
        throw IllegalArgumentException(error)
    }

    fun isSpace(char: Char) = char == '\u0085' || (char.isWhitespace() && char !in '\u001C'..'\u001F')
    fun isControl(char: Char) = char.category == CharCategory.CONTROL || char.category == CharCategory.FORMAT
    fun trim(value: String) = value.trim { isSpace(it) }

    /** Counts what a reader sees as characters, so an emoji sequence does not reject the whole list. */
    fun isWithin(value: String, maximum: Int): Boolean {
        if (value.length <= maximum) return true
        val characters = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(value) }
        var count = 0
        while (characters.next() != BreakIterator.DONE) if (++count > maximum) return false
        return true
    }

    fun isText(value: String, maximum: Int) = value.isNotEmpty() && trim(value) == value && isWithin(value, maximum)

    fun isID(value: String, maximum: Int) =
        value.length in 1..maximum && value.all { it in '0'..'9' || it in 'A'..'Z' || it in 'a'..'z' || it == '-' || it == '_' }

    private val invalidURLCharacter = Regex("%(?![0-9A-Fa-f]{2})|[\"<>^`{|}]")

    /** `java.net.URI` refuses characters that browsers percent-encode by themselves. */
    fun url(value: String): URI? = try {
        URI(value.replace(invalidURLCharacter) { "%%%02X".format(it.value[0].code) })
    } catch (_: URISyntaxException) {
        null
    }
}
