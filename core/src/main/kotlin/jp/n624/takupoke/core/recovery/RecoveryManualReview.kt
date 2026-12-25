package jp.n624.takupoke.core.recovery

/**
 * Compares a recovered document with the previous one. It uses complete slot identities and literal
 * lesson multisets, never the position of parallel lessons, and never infers missing previous cells.
 */
object RecoveryManualComparison {
    data class Slot(val className: String, val day: String, val period: Int) : Comparable<Slot> {
        override fun compareTo(other: Slot): Int = compareValuesBy(this, other, Slot::className, Slot::day, Slot::period)
    }

    /** The comparison looks at the original PDF cell even if its lesson has moved to a department. */
    fun sourceSlot(className: String, sourceClassName: String?, day: String, period: Int): Slot =
        Slot(sourceClassName ?: className, day, period)

    data class Scope(
        val kind: String,
        val schoolYear: Int,
        val term: String?,
        val classes: List<String>,
        val days: List<String>,
        val slots: List<Slot>,
    )

    data class Lesson(
        val subject: String,
        val teacher: String,
        val room: String,
        val spanStart: Int,
        val spanEnd: Int,
        val time: String?,
    )

    /** An empty list in [entries] proves a blank cell; a missing key does not. */
    data class Snapshot(val scope: Scope, val entries: Map<Slot, List<Lesson>>) {
        val complete: Boolean
            get() = scope.slots.isNotEmpty() && scope.slots.toSet().size == scope.slots.size &&
                entries.keys == scope.slots.toSet() &&
                scope.classes.toSet().size == scope.classes.size && scope.days.toSet().size == scope.days.size &&
                scope.slots.map { it.className }.toSet() == scope.classes.toSet() &&
                scope.slots.map { it.day }.toSet() == scope.days.toSet()
    }

    data class Change(val slot: Slot, val before: List<Lesson>, val after: List<Lesson>)
    data class Result(val available: Boolean, val changes: List<Change>)

    private val literalOrder =
        compareBy<Lesson>({ it.subject }, { it.teacher }, { it.room }, { it.spanStart }, { it.spanEnd }, { it.time })

    fun compare(current: Snapshot, previous: Snapshot?): Result {
        val comparable = previous != null && current.complete && previous.complete &&
            current.scope.kind == previous.scope.kind && current.scope.schoolYear == previous.scope.schoolYear &&
            current.scope.term == previous.scope.term && current.scope.classes.toSet() == previous.scope.classes.toSet() &&
            current.scope.days.toSet() == previous.scope.days.toSet() && current.scope.slots.toSet() == previous.scope.slots.toSet()
        if (previous == null || !comparable) return Result(false, emptyList())
        val changes = current.scope.slots.sorted().mapNotNull { slot ->
            val before = previous.entries.getValue(slot).sortedWith(literalOrder)
            val after = current.entries.getValue(slot).sortedWith(literalOrder)
            if (before == after) null else Change(slot, before, after)
        }
        return Result(true, changes)
    }
}
