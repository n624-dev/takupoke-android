package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.changes.changeKind
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.special.TimetableLessonNames
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChangeListRowTest {
    private val base = ChangeBaseCandidate(TimetableLessonNames("架空科目A", room = "架空教室A"), ChangeBaseCandidate.Source.examReturn)

    private fun comparison(change: ScheduleChange, candidates: Map<Int, List<ChangeBaseCandidate>> = emptyMap()) =
        ChangeComparison(change, ChangePresentation.source(change), candidates)

    private fun row(kind: String, subject: String, period: String = "5,6", className: String = "2_IT", note: String = "") = fictionalChange(
        after = if (kind == "休講") "" else subject, before = if (kind == "休講") subject else "",
        className = className, period = period, note = note, kind = kind,
    )

    private fun rows(records: List<ScheduleChange>) = ChangeListRow.rows(records) { comparison(it) }

    @Test fun comparisonReportsOnlyConfirmedDifferences() {
        val change = fictionalChange("架空科目A", room = "架空教室B", period = "1,3")
        val evidence = comparison(change, mapOf(1 to listOf(base), 3 to listOf(base)))
        assertEquals("変更　架空科目A", evidence.summary)
        assertEquals(listOf(1, 3), evidence.groups.single().periods)
        assertEquals(ChangeBaseCandidate.Source.examReturn, evidence.groups[0].pairs.single { it.changed }.source)
        val unknown = comparison(change.copy(afterSubject = "", room = ""), mapOf(1 to listOf(base, base))).groups[0]
        assertEquals(2, unknown.unresolved.size)
        assertTrue(unknown.pairs.all { it.after.isEmpty() && !it.changed })
        assertEquals("休講　架空科目A", comparison(row("休講", "", period = "1"), mapOf(1 to listOf(base))).summary)
        val unclassified = comparison(row("-", "架空科目A"))
        assertEquals("架空科目A", unclassified.summary)
        assertEquals("授業・行事", unclassified.heading)
    }

    @Test fun cancellationAndMakeupInTheSamePlaceShareOneListRow() {
        val cancelled = row("休講", "架空科目A", note = "架空備考A")
        val makeup = row("補講", "架空科目B", period = "5〜6", note = "架空備考B")
        for (records in listOf(listOf(cancelled, makeup), listOf(makeup, cancelled))) {
            val result = rows(records).single()
            assertEquals("休講・補講　架空科目A → 架空科目B", result.combinedParts?.let(ChangeComparison::text))
            assertEquals(listOf(makeup), result.group)
            assertEquals(cancelled, result.cancelled)
            assertEquals(listOf("架空備考A", "架空備考B"), result.notes)
        }
        for (records in listOf(
            listOf(cancelled, row("補講", "架空科目B", period = "5")),
            listOf(cancelled, row("補講", "架空科目B", className = "2_EM")),
            listOf(cancelled, row("変更", "架空科目B")),
            listOf(cancelled, makeup, row("補講", "架空科目C", period = "6")),
            listOf(row("休講", "架空科目ｶ"), row("補講", "架空科目カ")),
            listOf(row("休講", ""), makeup),
            listOf(row("休講", "架空科目A", period = "架空の時間"), row("補講", "架空科目B", period = "架空の時間")),
        )) {
            assertEquals(records, rows(records).flatMap { it.group })
            assertTrue(rows(records).all { it.combinedParts == null && it.cancelled == null })
        }
        val other = row("変更", "架空科目D", period = "1")
        assertEquals(listOf(listOf(makeup), listOf(other)), rows(listOf(cancelled, other, makeup)).map { it.group })
        // A lesson known for only one of the periods is not shown as the lesson of both.
        fun combined(second: List<ChangeBaseCandidate>) = ChangeListRow.rows(listOf(row("休講", ""), makeup)) {
            comparison(it, if (it.isCancellation) mapOf(5 to listOf(base), 6 to second) else emptyMap())
        }.size
        assertEquals(1, combined(listOf(base)))
        assertEquals(2, combined(listOf(base, base)))
    }

    @Test fun changesSortByFirstNumericPeriod() {
        val input = listOf("10", "2", "9,10", "1〜2").map { row("変更", "架空科目A", it) }
        assertEquals(listOf("1〜2", "2", "9,10", "10"), input.sortedBy { it.firstPeriodNumber }.map { it.period })
        assertEquals(Int.MAX_VALUE, row("変更", "架空科目A", "").firstPeriodNumber)
    }

    @Test fun onlyTheKindColumnDecidesTheLabelAndRepeatedNote() {
        for ((kind, expected, label) in listOf(
            Triple("休講", ScheduleChange.Kind.cancellation, "休講"), Triple("補講", ScheduleChange.Kind.makeup, "補講"),
            Triple("変更", ScheduleChange.Kind.change, "変更"), Triple("教室変更", ScheduleChange.Kind.roomChange, "教室変更"),
            Triple("-", ScheduleChange.Kind.unclassified, ""), Triple("－", ScheduleChange.Kind.unclassified, ""),
            Triple(null, ScheduleChange.Kind.change, "変更"),
        )) {
            val record = fictionalChange("架空科目A", kind = kind)
            assertEquals(expected, record.kind)
            assertEquals(label, TimetableDisplayText.changeKind(record))
        }
        assertEquals(ScheduleChange.Kind.roomChange, fictionalChange("架空科目A", note = "教室変更").kind)
        assertEquals("", row("教室変更", "架空科目A", note = "教室変更").displayedNote)
        assertEquals("", row("-", "架空科目A", note = "-").displayedNote)
        assertEquals("架空の備考", row("変更", "架空科目A", note = "架空の備考").displayedNote)
    }

    @Test fun onlyConfirmedDifferencesUseTheOriginalFullName() {
        val original = base.copy(names = TimetableLessonNames("架空略称", "架空教員A", "架空教室A", subjectFullName = "架空科目A"))
        val change = fictionalChange("架空科目A", teacher = "架空教員A", room = "架空教室B", period = "1,3")
        val candidates = mapOf(1 to listOf(original), 3 to listOf(original))
        val evidence = comparison(change, candidates)
        assertEquals("変更", evidence.heading)
        assertEquals("変更　架空科目A", evidence.summary)
        val group = evidence.groups.single()
        assertEquals(listOf(1, 3), group.periods)
        assertEquals(listOf(ChangeComparison.Pair(ChangeComparison.Field.room, "架空教室A", "架空教室B",
            ChangeBaseCandidate.Source.examReturn)), group.pairs.filter { it.changed })
        assertEquals("変更", comparison(change.copy(afterSubject = "架空科目C", teacher = "架空教員B"), candidates).heading)
        assertEquals("補講　架空補講A", comparison(row("補講", "架空補講A")).summary)
    }

    @Test fun combiningSharedRowsRequiresIdenticalPeriodsForEveryClass() {
        val cancelled = row("休講", "架空科目A")
        val makeup = row("補講", "架空科目B")
        for (records in listOf(
            listOf(cancelled, makeup.copy(changeDate = "2032-10-02")),
            listOf(cancelled, makeup, row("休講", "架空科目C", "5")),
            listOf(cancelled, row("補講", "架空科目A")), listOf(cancelled, row("補講", "")),
        )) {
            assertEquals(records.map { listOf(it) }, rows(records).map { it.group })
            assertTrue(rows(records).all { it.cancelled == null && it.combinedParts == null })
        }
        val classes = listOf("2_IT", "2_EM")
        fun shared(change: ScheduleChange, source: Int, second: Int) = classes.mapIndexed { index, cls ->
            change.copy(className = cls, sourceRow = source, explicitTargets = classes, retainedPeriods = listOf(if (index == 0) 5 else second))
        }
        val first = shared(cancelled, 1, 6)
        val same = shared(makeup, 2, 6)
        val different = shared(makeup, 2, 7)
        assertEquals(listOf(same), rows(first + same).map { it.group })
        assertEquals(listOf(first, different), rows(first + different).map { it.group })
    }
}
