package jp.n624.takupoke.core.changes

import java.util.Locale
import java.util.UUID
import kotlinx.serialization.Serializable

@Serializable
data class ChangeColumnLayout(
    val sheet: String,
    val headerRow: Int,
    val original: List<String>,
    val headers: List<String>,
    val physicalWidth: Int? = null,
    val headerSources: Map<Int, String>? = null,
)

@Serializable
data class ChangeLayoutConfirmation(val digest: String, val sheet: String, val headerRow: Int)

@Serializable
data class PersonalChangeSettings(
    val year: Int,
    val layout: ChangeColumnLayout,
    val rows: ChangeEdits? = null,
    val history: List<ChangeEdits.Entry>,
    val reviewedDigest: String? = null,
    val ambiguousRows: List<Int>? = null,
    val ambiguousOriginals: List<ChangeEdits.Original>? = null,
    val ambiguousLayout: ChangeColumnLayout? = null,
    val confirmation: ChangeLayoutConfirmation? = null,
)

/** Column indexes are zero-based. Row numbers are the physical one-based XLSX numbers. */
@Serializable
data class ChangeRowEdit(
    val values: Map<Int, String> = emptyMap(),
    val excluded: Boolean = false,
    val deriveWeekday: Boolean = false,
    /** Null for decisions that were saved before the weekday control could be turned off. */
    val keepPrintedWeekday: Boolean? = null,
) {
    val isEmpty: Boolean get() = values.isEmpty() && !excluded && !deriveWeekday && keepPrintedWeekday != true
    val isExclusionOnly: Boolean get() = excluded && values.isEmpty() && !deriveWeekday && keepPrintedWeekday != true

    fun chooseDateDerivedWeekday(derive: Boolean): ChangeRowEdit =
        copy(deriveWeekday = derive, keepPrintedWeekday = if (derive) null else true)
}

@Serializable
data class ChangeEdits(
    val sourceIdentity: String,
    val digest: String,
    val defaultYear: Int,
    val sheet: String,
    val headers: List<String>,
    val entries: List<Entry>,
    val originalHeaders: List<String>? = null,
    val headerSources: Map<Int, String>? = null,
    val reviewedHeaderRow: Int? = null,
    val physicalWidth: Int? = null,
) {
    /** One source row as written. Canonically equivalent texts are equal. */
    @Serializable
    data class Original(
        val values: List<String>,
        val issues: Map<Int, ChangeParseError.Code>,
        val sources: Map<Int, String>,
        val date1904: Boolean? = null,
    ) {
        private val identity by lazy {
            listOf(values.map { it.canonical() }, issues, sources.mapValues { it.value.canonical() }, date1904)
        }

        override fun equals(other: Any?): Boolean = this === other || (other is Original && identity == other.identity)
        override fun hashCode(): Int = identity.hashCode()
    }

    @Serializable
    data class Entry(
        val row: Int,
        val original: Original,
        val occurrences: Int,
        val edit: ChangeRowEdit,
        val valueLabels: Map<Int, String>? = null,
        val editedSerialUses1904: Boolean? = null,
        val dateColumn: Int? = null,
        val dateSchoolYear: Int? = null,
    ) {
        fun withDateContext(headers: List<String>, year: Int): Entry = copy(
            dateSchoolYear = dateSchoolYear ?: year,
            dateColumn = dateColumn ?: dateHeaderColumn(headers),
        )

        fun displayValue(
            column: Int,
            edited: Boolean,
            dateFallback: String = "月日を確認",
            displayLocale: Locale? = null,
        ): String {
            val value = (if (edited) edit.values[column] else original.values.getOrNull(column)).orEmpty()
            // Source positions stay with their row, but an edited column can move when a later workbook adds one.
            val label = valueLabels?.get(column)
            val isDate = if (edited && label != null) {
                ChangeNormalizer.text(label) == ChangeNormalizer.dateHeader
            } else {
                column == dateColumn || (dateColumn == null && label == ChangeNormalizer.dateHeader)
            }
            if (!isDate) return value
            if (!edited && column in original.issues) return dateFallback
            val typed = !edited && original.sources[column]?.startsWith("/type/d/") == true
            val originalEpoch = original.date1904 == true
            return ChangeNormalizer.readableDate(
                if (typed) value.take(10) else value,
                defaultYear = dateSchoolYear,
                uses1904 = if (edited) editedSerialUses1904 ?: originalEpoch else originalEpoch,
                displayLocale = if (edited) displayLocale else null,
            ) ?: dateFallback
        }
    }

    /** Readable originals for old records that only kept the joined source text. Ambiguous texts are left out. */
    fun readableOriginals(): Map<String, String> {
        val labels = originalHeaders ?: headers
        val matches = mutableMapOf<String, MutableSet<String>>()
        for (old in entries) {
            val entry = old.withDateContext(headers, defaultYear)
            val original = ChangeNormalizer.originalText(entry.original.values, labels)
            val readable = ChangeNormalizer.labelled(entry.original.values, labels) { column, _ -> entry.displayValue(column, edited = false) }
            matches.getOrPut(original) { mutableSetOf() }.add(readable)
        }
        return matches.filterValues { it.size == 1 }.mapValues { it.value.single() }
    }
}

internal fun dateHeaderColumn(headers: List<String>): Int? =
    headers.indexOfFirst { ChangeNormalizer.text(it) == ChangeNormalizer.dateHeader }.takeIf { it >= 0 }

/** What was saved when an editor was opened. A later save by another editor makes it stale. */
data class ChangeEditBaseline(
    val personal: PersonalChangeSettings?,
    val weekday: ChangeWeekdayConsent?,
    val skipped: ChangeRowSkipConsent?,
)

data class ChangeWorkbookReview(
    val id: UUID = UUID.randomUUID(),
    val baseline: ChangeEditBaseline? = null,
    val sheets: List<String>,
    val table: ChangeEditTable,
    val layout: ChangeColumnLayout,
    val requiresLayoutConfirmation: Boolean,
    val edits: Map<Int, ChangeRowEdit> = emptyMap(),
    val conflicts: Set<Int> = emptySet(),
    val previous: List<ChangeEdits.Entry> = emptyList(),
)
