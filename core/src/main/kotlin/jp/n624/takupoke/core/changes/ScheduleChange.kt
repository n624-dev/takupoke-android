package jp.n624.takupoke.core.changes

import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.timetable.TimetablePeriods
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Ported from denpa-schedule-csv (MIT).
@Serializable
data class ScheduleChange(
    @SerialName("change_date") val changeDate: String,
    @SerialName("class_name") val className: String,
    val period: String,
    @SerialName("before_subject") val beforeSubject: String,
    @SerialName("after_subject") val afterSubject: String,
    val teacher: String,
    val room: String,
    val note: String,
    @SerialName("raw_text") val rawText: String,
    @SerialName("canonical_text") val canonicalText: String,
    @SerialName("change_kind") val changeKind: String? = null,
    val readableOriginal: String? = null,
    val sourceRow: Int? = null,
    val allTargets: AllTargets? = null,
    val explicitTargets: List<String>? = null,
    val retainedFrom: ChangeEditionProvenance? = null,
    val retainedPeriods: List<Int>? = null,
    /** Only repeat occurrences are stored; single rows keep the original notification fingerprint. */
    val notificationOccurrence: Int? = null,
    val reasonSource: String? = null,
    val reason: String? = null,
    val remainingNote: String? = null,
    val updated: ChangeTimestamp? = null,
    val personallyEdited: Boolean? = null,
    val personalReason: Boolean? = null,
    val personalUpdate: Boolean? = null,
    val originalRowFingerprint: String? = null,
) {
    @Serializable
    data class AllTargets(
        val classes: List<String>,
        val catalogVersion: Int,
        val pending: ChangeUnresolvedTargets.Scope? = null,
    )

    /** The workbook's 「変更内容」. Never derived from comparing subjects, teachers or rooms. */
    enum class Kind { cancellation, makeup, change, roomChange, unclassified }

    val sourceClasses: List<String> get() = allTargets?.classes ?: explicitTargets ?: listOf(displayClassName)
    val hasMultipleTargets: Boolean get() = allTargets != null || explicitTargets != null

    val displayDate: String get() = ChangeNormalizer.readableDate(changeDate, defaultYear = null) ?: UNKNOWN_DATE

    val originalForDisplay: String
        get() = readableOriginal ?: rawText.split(" | ").joinToString(" | ") { field ->
            // Older rows only kept the labelled string, so only its date field is converted.
            if (field.startsWith("月日:")) "月日:" + readableDateField(field.removePrefix("月日:")) else field
        }

    private fun readableDateField(value: String): String {
        val year = SchoolDate(iso8601 = changeDate)?.schoolYear
        if (ChangeNormalizer.isSerial(value)) {
            val options = listOf(false, true).mapNotNull { ChangeNormalizer.readableDate(value, year, uses1904 = it) }
            return if (displayDate in options) displayDate else UNKNOWN_DATE
        }
        val day = if ("T" in value && ChangeTimestamp.parse(value) != null) value.take(10) else value
        return ChangeNormalizer.readableDate(day, year) ?: UNKNOWN_DATE
    }

    /** Old saved results use the same class identity as new ones without being rewritten. */
    val displayClassName: String get() = ChangeNormalizer.canonicalClassName(className)

    val kind: Kind
        get() = when (plainToken(changeKind ?: note)) {
            "休講" -> Kind.cancellation
            "補講" -> Kind.makeup
            "教室変更" -> Kind.roomChange
            in DASHES -> Kind.unclassified
            else -> Kind.change
        }

    val isCancellation: Boolean get() = kind == Kind.cancellation
    val isMakeup: Boolean get() = kind == Kind.makeup
    val isRoomChange: Boolean get() = kind == Kind.roomChange

    /** A note that only repeats the kind is not shown again. */
    val displayedNote: String
        get() {
            val shown = remainingNote ?: note
            val token = plainToken(shown)
            val repeatsKind = token == plainToken(changeKind.orEmpty()) || token in KIND_NAMES || token in DASHES
            return if (repeatsKind) "" else shown
        }

    /** The first period number, for ordering a day's changes numerically. */
    val firstPeriodNumber: Int get() = detailPeriods?.min() ?: Int.MAX_VALUE

    val cardKindLabel: String get() = if (isCancellation) "休講" else if (isMakeup) "補講" else "変更"

    /** Every period with 「・」 and 「限」; a value that cannot be read stays as in the source. */
    val displayPeriod: String
        get() {
            detailPeriods?.let { return it.sorted().joinToString("・") + "限" }
            val value = period.trimSpaces()
            return when {
                value.isEmpty() -> "記載なし"
                ChangeNormalizer.matches(value, "^[0-9]+$") -> value + "限"
                else -> period
            }
        }

    /** The affected periods of one saved change; null when they cannot be determined. */
    val detailPeriods: List<Int>?
        get() = if (retainedPeriods != null) retainedPeriods.ifEmpty { null } else periods(period)

    companion object {
        private const val UNKNOWN_DATE = "月日を確認"
        private val DASHES = setOf("-", "ー", "−", "―", "‐", "－")
        private val KIND_NAMES = setOf("休講", "補講", "変更", "教室変更")

        private fun plainToken(value: String) = value.nfkc().trimSpaces()

        fun notificationPeriod(period: String): String {
            val newNotation = period.nfkc().any { it in "・、限" }
            return if (newNotation) period else periods(period)?.joinToString(",") ?: period
        }

        fun sourceRowGroups(records: List<ScheduleChange>): List<List<ScheduleChange>> {
            val groups = mutableListOf<MutableList<ScheduleChange>>()
            val bySource = mutableMapOf<Pair<Int, ChangeEditionProvenance?>, MutableList<ScheduleChange>>()
            for (record in records) {
                val row = record.sourceRow
                val key = if (row != null && record.hasMultipleTargets) row to record.retainedFrom else null
                val existing = key?.let(bySource::get)
                if (existing != null) {
                    existing += record
                } else {
                    val group = mutableListOf(record)
                    groups += group
                    if (key != null) bySource[key] = group
                }
            }
            return groups
        }

        fun distinctSourceRows(records: List<ScheduleChange>): List<ScheduleChange> =
            sourceRowGroups(records).map { it.first() }

        fun periods(period: String): List<Int>? {
            val value = period.nfkc().replace("〜", "~").replace("・", ",").replace("、", ",").filterNot(::isSpace)
            if ("," !in value && "~" in value) {
                val bounds = value.split("~").map { it.asciiInt() }
                if (bounds.size != 2) return null
                val first = bounds[0] ?: return null
                val last = bounds[1] ?: return null
                return if (first in TimetablePeriods.all && last in TimetablePeriods.all && first < last) (first..last).toList() else null
            }
            val periods = value.split(",").map { part ->
                val number = ChangeNormalizer.replace(part, "(時限|限目|限)$", "")
                val parsed = if (ChangeNormalizer.matches(number, "^[0-9]+$")) number.asciiInt() else null
                parsed?.takeIf { it in TimetablePeriods.all } ?: return null
            }
            return periods.takeIf { it.distinct().size == it.size }
        }
    }
}
