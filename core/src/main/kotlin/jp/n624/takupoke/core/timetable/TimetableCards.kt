package jp.n624.takupoke.core.timetable

import jp.n624.takupoke.core.changes.ChangeEditionProvenance
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.timetable.TimetableSchedule.DayCard
import jp.n624.takupoke.core.timetable.TimetableSchedule.DayChangePlan
import jp.n624.takupoke.core.timetable.TimetableSchedule.DayChangePlan.Lesson
import jp.n624.takupoke.core.timetable.TimetableSchedule.ExpandedBlock
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock.Content
import jp.n624.takupoke.core.timetable.TimetableSchedule.Slot
import jp.n624.takupoke.core.timetable.TimetableSchedule.shouldDisplay

/** Turns the lessons and changes of a day into cards, and joins the cards two classes share. */
internal object TimetableCards {
    private data class LessonSlot(val period: Int, val lesson: Lesson)

    private data class SharedEffect(val row: Int, val previous: ChangeEditionProvenance?, val slot: LessonSlot)

    private class Candidate(val className: String, val slot: LessonSlot, val change: ScheduleChange)

    private class MutableApplication(val slot: LessonSlot, val memberships: MutableMap<String, ScheduleChange>)

    fun changePlan(slotsByClass: Map<String, Map<Int, Slot>>, visibility: LessonVisibility): DayChangePlan {
        val candidates = mutableListOf<Candidate>()
        val confirmed = HashMap<LessonSlot, MutableSet<String>>()
        for ((className, slots) in slotsByClass) {
            for ((period, slot) in slots) {
                val change = TimetableSchedule.effectiveChange(slot.changes) ?: continue
                for (lesson in slot.applicationLessons) {
                    val key = LessonSlot(period, lesson)
                    candidates.add(Candidate(className, key, change))
                    if (change.retainedFrom == null && lesson != Lesson.Unoccupied) {
                        confirmed.getOrPut(key) { mutableSetOf() }.add(className)
                    }
                }
            }
        }

        val applications = mutableListOf<MutableApplication>()
        val shared = HashMap<SharedEffect, Int>()
        val indices = HashMap<String, MutableMap<Int, MutableList<Int>>>()
        val counterparts = HashMap<String, MutableMap<Int, MutableSet<Lesson>>>()
        for (candidate in candidates) {
            val className = candidate.className
            val slot = candidate.slot
            val change = candidate.change
            // A confirmed change of the other first-year class replaces a kept previous one of the same lesson.
            val superseded = change.retainedFrom != null &&
                confirmed[slot].orEmpty().any { TimetableSchedule.compatibleAdditionalClass(it, className) }
            if (superseded) {
                counterparts.getOrPut(className) { HashMap() }.getOrPut(slot.period) { mutableSetOf() }.add(slot.lesson)
                continue
            }
            val row = if (change.hasMultipleTargets) change.sourceRow else null
            val key = row?.let { SharedEffect(it, change.retainedFrom, slot) }
            val index = key?.let { shared[it] } ?: applications.size
            if (index == applications.size) {
                applications.add(MutableApplication(slot, mutableMapOf()))
                if (key != null) shared[key] = index
            }
            applications[index].memberships[className] = change
            indices.getOrPut(className) { HashMap() }.getOrPut(slot.period) { mutableListOf() }.add(index)
        }
        return DayChangePlan(
            applications = applications.map { DayChangePlan.Application(it.slot.period, it.slot.lesson, it.memberships) },
            slotsByClass = slotsByClass,
            visibility = visibility,
            applicationIndicesByClass = indices,
            confirmedCounterpartLessons = counterparts,
        )
    }

    /** Joins the same lesson of adjacent periods into one card. */
    fun blocks(
        slots: List<Pair<Int, Slot>>,
        isInternationalStudent: Boolean,
        matchedByRule: InternationalStudentRule?,
    ): List<GridBlock> {
        val result = mutableListOf<GridBlock>()
        fun add(period: Int, content: Content, continues: (Content) -> Boolean) {
            val previous = result.indexOfLast { it.endPeriod == period - 1 && continues(it.content) }
            if (previous < 0) {
                result.add(GridBlock(period, period, content))
                return
            }
            val block = result[previous]
            // A change is one record for all of its periods, so it has nothing to continue with.
            val continuation = if (content is Content.Change) block.continuation else block.continuation + content
            result[previous] = block.copy(endPeriod = period, continuation = continuation)
        }
        for ((period, slot) in slots) {
            for (lesson in slot.baseLessons) {
                if (!shouldDisplay(lesson, isInternationalStudent, matchedByRule)) continue
                val names = Lesson.of(lesson)
                add(period, Content.Normal(lesson)) { it is Content.Normal && Lesson.of(it.lesson) == names }
            }
            for (item in slot.specialLessons) {
                if (!shouldDisplay(item, isInternationalStudent, matchedByRule)) continue
                val names = Lesson.of(item)
                add(period, Content.Special(item)) { it is Content.Special && Lesson.of(it.item) == names }
            }
            slot.changes.firstOrNull()?.let { change ->
                val content = Content.Change(change)
                add(period, content) { it == content }
            }
        }
        return result
    }

    fun shared(candidates: List<DayCard>): List<DayCard> {
        val used = mutableSetOf<Int>()
        return candidates.indices.mapNotNull { index ->
            if (index in used) return@mapNotNull null
            val candidate = candidates[index]
            val sameSource = candidates.indices.filter { sameSourceBlock(candidate.block, candidates[it].block) }
            val group = sameSource.map { candidates[it] }
            val classes = group.flatMap { it.classNames }
            // A source is shared only if the match is unambiguous in every class. Repeated parallel records stay.
            if (classes.size <= 1 || classes.distinct().size != classes.size) return@mapNotNull candidate
            used.addAll(sameSource)
            DayCard(group.flatMap { it.blocks }, classes, isInternational = group.all { it.isInternational })
        }
    }

    private fun sameSourceBlock(lhs: GridBlock, rhs: GridBlock): Boolean {
        if (lhs.startPeriod != rhs.startPeriod || lhs.endPeriod != rhs.endPeriod) return false
        val left = lhs.content
        val right = rhs.content
        if (left is Content.Change && right is Content.Change) {
            val identity = ExpandedBlock(lhs) ?: return false
            if (identity != ExpandedBlock(rhs)) return false
            val a = left.change
            val b = right.change
            if (a.displayClassName !in a.sourceClasses || b.displayClassName !in a.sourceClasses) return false
            // These fields are filled in separately for each class of one row.
            return a.copy(className = b.className, canonicalText = "", retainedPeriods = null) ==
                b.copy(canonicalText = "", retainedPeriods = null)
        }
        val a = listOf(left) + lhs.continuation
        val b = listOf(right) + rhs.continuation
        return a.size == lhs.span && a.size == b.size && a.zip(b).all { (x, y) -> sameSourceLesson(x, y) }
    }

    private fun sameSourceLesson(lhs: Content, rhs: Content): Boolean {
        if (lhs is Content.Normal && rhs is Content.Normal) {
            val a = lhs.lesson
            val b = rhs.lesson
            return (a.sourceClassName ?: a.className) == (b.sourceClassName ?: b.className) &&
                a.page == b.page && a.weekday == b.weekday && a.period == b.period &&
                a.sourceText.isNotEmpty() && a.sourceText == b.sourceText && a.names == b.names
        }
        if (lhs is Content.Special && rhs is Content.Special) {
            val a = lhs.item.lesson
            val b = rhs.item.lesson
            return lhs.item.kind == rhs.item.kind &&
                lhs.item.sourceDigest != null && lhs.item.sourceDigest == rhs.item.sourceDigest &&
                (a.sourceClassName ?: a.className) == (b.sourceClassName ?: b.className) &&
                a.page == b.page && a.date == b.date && a.period == b.period &&
                a.spanStart == b.spanStart && a.spanEnd == b.spanEnd &&
                lhs.item.timeRange == rhs.item.timeRange && a.timeRange == b.timeRange && a.lines == b.lines
        }
        return false
    }
}
