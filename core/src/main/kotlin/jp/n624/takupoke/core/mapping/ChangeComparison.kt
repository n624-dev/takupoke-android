package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.changes.changeKind
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.special.TimetableLessonNames

/** A candidate belongs to one period of the selected row, even when that row also changes a nonadjacent period. */
data class ChangeBaseCandidate(val names: TimetableLessonNames, val source: Source) {
    enum class Source(private val key: String) {
        regular("通常時間割"), exam("試験時間割"), examReturn("試験返却時間割");

        val title: String get() = tr(key)
    }
}

class ChangeComparison(
    val change: ScheduleChange,
    names: ChangePresentation,
    candidates: Map<Int, List<ChangeBaseCandidate>>,
) {
    enum class Field(private val key: String) {
        subject("科目"), teacher("教員"), room("教室");

        val title: String get() = tr(key)

        fun value(names: TimetableLessonNames): String = when (this) {
            subject -> names.detailSubject
            teacher -> names.detailTeacher
            room -> names.detailRoom
        }
    }

    data class Pair(val field: Field, val before: String, val after: String, val source: ChangeBaseCandidate.Source?) {
        val changed: Boolean get() = before.isNotEmpty() && after.isNotEmpty() && before != after
    }

    data class Group(val periods: List<Int>, val pairs: List<Pair>, val unresolved: List<ChangeBaseCandidate>)

    /**
     * One piece of a list row; [emphasized] marks what the row is about (the lesson after a change, the new room).
     * A part with [leadsToNext] ends with 「→」 and the next one follows it after a normal space.
     */
    data class Part(val text: String, val emphasized: Boolean = false, val leadsToNext: Boolean = false)

    val groups: List<Group> = buildList {
        for (period in change.detailPeriods.orEmpty().ifEmpty { listOf(0) }) {
            val group = group(period, names, candidates[period].orEmpty())
            val index = indexOfFirst { it.pairs == group.pairs && it.unresolved == group.unresolved }
            if (index < 0) add(group) else this[index] = this[index].copy(periods = this[index].periods + period)
        }
    }

    private fun group(period: Int, names: ChangePresentation, available: List<ChangeBaseCandidate>): Group {
        val original = available.filter { base ->
            Field.entries.all { field ->
                val explicit = field.value(names.before)
                val candidate = field.value(base.names)
                explicit.isEmpty() || candidate.isEmpty() || explicit == candidate
            }
        }.singleOrNull()
        val pairs = Field.entries.map { field ->
            val printed = field.value(names.before)
            val inferred = original.takeIf { printed.isEmpty() }
            val before = inferred?.let { field.value(it.names) } ?: printed
            // A room change keeps the lesson's subject and teacher.
            val written = field.value(names.after)
            val after = if (change.isRoomChange && field != Field.room && written.isEmpty()) before else written
            Pair(field, before, after, inferred?.source.takeIf { before.isNotEmpty() })
        }
        return Group(
            periods = if (period == 0) emptyList() else listOf(period),
            pairs = pairs,
            unresolved = if (original == null) available else emptyList(),
        )
    }

    /** The workbook's kind; a 「-」 row has no kind name. */
    val heading: String
        get() = if (change.kind == ScheduleChange.Kind.unclassified) tr("授業・行事") else TimetableDisplayText.changeKind(change)

    private fun value(field: Field, after: Boolean): String = groups
        .mapNotNull { group -> group.pairs.firstOrNull { it.field == field } }
        .map { if (after) it.after else it.before }
        .filter { it.isNotEmpty() }
        .distinct()
        .joinToString(if (english) " · " else "　")

    /**
     * The list row by kind: 休講 = the cancelled lesson, 補講 = the lesson held, 変更 = the lesson after the
     * change (and before it when known), 教室変更 = the lesson and its new room, 「-」 = the name only.
     */
    val summaryParts: List<Part>
        get() {
            val label = parts(TimetableDisplayText.changeKind(change))
            return when (change.kind) {
                ScheduleChange.Kind.cancellation -> label + parts(value(Field.subject, after = false))
                ScheduleChange.Kind.makeup -> label + parts(value(Field.subject, after = true))
                ScheduleChange.Kind.roomChange -> {
                    val room = value(Field.room, after = true)
                    label + parts(value(Field.subject, after = true)) +
                        if (room.isEmpty()) emptyList() else listOf(Part(tr("教室：%@", room), emphasized = true))
                }
                ScheduleChange.Kind.unclassified -> {
                    val text = value(Field.subject, after = true)
                        .ifEmpty { value(Field.subject, after = false) }
                        .ifEmpty { change.afterSubject }
                        .ifEmpty { change.beforeSubject }
                    listOf(Part(text.ifEmpty { heading }))
                }
                ScheduleChange.Kind.change -> {
                    val before = value(Field.subject, after = false)
                    val after = value(Field.subject, after = true)
                    label + when {
                        after.isEmpty() -> parts(before)
                        before.isEmpty() || before == after -> listOf(Part(after, emphasized = true))
                        else -> replacement(before, after)
                    }
                }
            }
        }

    val summary: String get() = text(summaryParts)

    companion object {
        private val english: Boolean get() = L10n.language == AppLanguage.ENGLISH

        private fun parts(text: String): List<Part> = if (text.isEmpty()) emptyList() else listOf(Part(text))

        private fun replacement(before: String, after: String): List<Part> =
            listOf(Part(tr("%@ →", before), leadsToNext = true), Part(after, emphasized = true))

        /**
         * One list row for a cancelled lesson and the make-up lesson held in its place: 「休講・補講　A → B」.
         * Null when either lesson is unknown or differs between the periods or classes, or when both are the same
         * lesson (probably a mistake in the source, which one row would hide); the two then keep their own rows.
         */
        fun replacementParts(cancelled: List<ChangeComparison>, makeup: List<ChangeComparison>): List<Part>? {
            fun subject(comparisons: List<ChangeComparison>, after: Boolean): String? = comparisons
                .flatMap { it.groups }
                .map { group -> group.pairs.first { it.field == Field.subject }.let { if (after) it.after else it.before } }
                .distinct().singleOrNull()?.ifEmpty { null }
            val before = subject(cancelled, after = false) ?: return null
            val after = subject(makeup, after = true) ?: return null
            if (TimetableDisplayText.kana(before) == TimetableDisplayText.kana(after)) return null
            return listOf(Part(tr("休講・補講"))) + replacement(before, after)
        }

        /** The space after a part: a normal one after 「→」, otherwise the wide one between the kind and the lesson. */
        fun separator(part: Part): String = if (part.leadsToNext || english) " " else "　"

        fun text(parts: List<Part>): String = buildString {
            parts.forEachIndexed { index, part ->
                append(part.text)
                if (index < parts.lastIndex) append(separator(part))
            }
        }
    }
}

/**
 * A row of the timetable changes list: one change of the source for its classes, or a cancelled lesson
 * together with the make-up lesson in the same place. The changes themselves are kept as in the source.
 *
 * [group] is the change the row opens, once per class (the make-up lesson of a combined row).
 * [cancelled] and [combinedParts] are set only for a combined row.
 */
data class ChangeListRow(
    val group: List<ScheduleChange>,
    val cancelled: ScheduleChange? = null,
    val combinedParts: List<ChangeComparison.Part>? = null,
) {
    val notes: List<String>
        get() = listOfNotNull(cancelled, group.firstOrNull()).map { it.displayedNote }.filter { it.isNotEmpty() }.distinct()

    /** Retained results can keep different [periods] for each class. */
    private class Place(val index: Int, val change: ScheduleChange, val periods: Map<String, Set<Int>>) {
        fun touches(other: Place): Boolean =
            periods.any { (className, own) -> other.periods[className].orEmpty().any { it in own } }
    }

    companion object {
        /**
         * Combines a cancellation and a make-up lesson only when they have the same classes, date and periods and
         * no other cancellation or make-up lesson touches them, so that a pair is never guessed.
         */
        fun rows(records: List<ScheduleChange>, comparison: (ScheduleChange) -> ChangeComparison): List<ChangeListRow> {
            val groups = ScheduleChange.sourceRowGroups(records)
            val places = groups.mapIndexedNotNull { index, group ->
                val change = group.firstOrNull()?.takeIf { it.isCancellation || it.isMakeup } ?: return@mapIndexedNotNull null
                val periods = group.groupBy({ it.displayClassName }, { it.detailPeriods.orEmpty() })
                    .mapValues { (_, values) -> values.flatten().toSet() }
                Place(index, change, periods)
            }
            val combined = mutableMapOf<Int, ChangeListRow>()
            val hidden = mutableSetOf<Int>()
            for (day in places.groupBy { it.change.changeDate }.values) {
                for (cancelled in day.filter { it.change.isCancellation }) {
                    val makeup = partner(cancelled, day) ?: continue
                    val parts = ChangeComparison.replacementParts(
                        cancelled = groups[cancelled.index].map(comparison),
                        makeup = groups[makeup.index].map(comparison),
                    ) ?: continue
                    combined[minOf(cancelled.index, makeup.index)] =
                        ChangeListRow(groups[makeup.index], cancelled.change, parts)
                    hidden += maxOf(cancelled.index, makeup.index)
                }
            }
            return groups.indices.filter { it !in hidden }.map { combined[it] ?: ChangeListRow(groups[it]) }
        }

        private fun partner(cancelled: Place, day: List<Place>): Place? {
            fun touching(place: Place) = day.filter { it.index != place.index && it.touches(place) }
            val makeup = touching(cancelled).singleOrNull() ?: return null
            return makeup.takeIf {
                it.change.isMakeup && it.periods == cancelled.periods && it.periods.values.none(Set<Int>::isEmpty) &&
                    it.change.retainedFrom == cancelled.change.retainedFrom && touching(it).size == 1
            }
        }
    }
}
