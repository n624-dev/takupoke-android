package jp.n624.takupoke.core.changes

import jp.n624.takupoke.core.l10n.tr

data class ChangeReviewField(val title: String, val value: String)

data class ChangeReviewRow(val id: Int, val warning: ChangeParseError, val fields: List<ChangeReviewField>) {
    val canSkip: Boolean
        get() = warning.code == ChangeParseError.Code.weekdayMismatch || warning.code == ChangeParseError.Code.weekdayOnly
}

data class ChangeReviewGroup(val rows: List<ChangeReviewRow>) {
    val id: Int get() = rows.first().id
    val rowIDs: Set<Int> get() = rows.map { it.id }.toSet()
    val rangeLabel: String get() = rangeLabel(rows.map { it.id })
    val accessibilityID: String
        get() = if (rows.size == 1) "change-skip-row-$id" else "change-skip-group-$id-${rows.last().id}"

    companion object {
        /** Joins only consecutive weekday-only rows with the same contents. */
        fun group(rows: List<ChangeReviewRow>): List<ChangeReviewGroup> {
            val groups = mutableListOf<MutableList<ChangeReviewRow>>()
            for (row in rows) {
                val previous = groups.lastOrNull()?.last()
                val joins = previous != null && row.id - 1 == previous.id && placeholder(previous) && placeholder(row) &&
                    previous.fields == row.fields && previous.warning.printedWeekday == row.warning.printedWeekday
                if (joins) groups.last().add(row) else groups.add(mutableListOf(row))
            }
            return groups.map(::ChangeReviewGroup)
        }

        private fun placeholder(row: ChangeReviewRow): Boolean =
            row.warning.code == ChangeParseError.Code.weekdayOnly && row.fields.size <= 1 &&
                row.fields.all { ChangeNormalizer.isWeekdayHeader(it.title) }

        fun rangeLabel(rowIDs: Collection<Int>): String {
            val ranges = mutableListOf<IntRange>()
            for (row in rowIDs.toSortedSet()) {
                val last = ranges.lastOrNull()
                if (last != null && last.last == row - 1) ranges[ranges.size - 1] = last.first..row else ranges.add(row..row)
            }
            return ranges.joinToString(tr("、")) {
                if (it.first == it.last) tr("%lld行目", it.first) else tr("%lld〜%lld行目", it.first, it.last)
            }
        }
    }
}

/** What a failed weekday check shows. Deliberately separate from the saved, successful ChangeAnalysis. */
data class ChangePreview(
    val sourceName: String,
    val defaultYear: Int?,
    val records: List<ScheduleChange>,
    val warnings: List<ChangeParseError>,
    val unresolvedTargets: List<ChangeUnresolvedTargets> = emptyList(),
    val sourceIdentity: String? = null,
    val sourceDigest: String? = null,
    val parserVersion: Int = ChangeAnalysis.parserVersion,
    val reviewRows: List<ChangeReviewRow> = emptyList(),
    val excludedRows: Set<Int> = emptySet(),
    val editor: ChangeWorkbookReview? = null,
    val usesDateDerivedWeekdays: Boolean = false,
) {
    val reviewGroups: List<ChangeReviewGroup> get() = ChangeReviewGroup.group(reviewRows)
    val canCorrectWeekdays: Boolean
        get() = sourceIdentity != null && sourceDigest != null && warnings.isNotEmpty() && warnings.all { it.canCorrectWeekday }
    val canSkipRows: Boolean
        get() = sourceIdentity != null && sourceDigest != null && reviewRows.any { it.canSkip }
}
