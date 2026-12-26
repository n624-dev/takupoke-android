package jp.n624.takupoke.core.changes

import java.time.Instant
import jp.n624.takupoke.core.changes.ChangeParseError.Code
import jp.n624.takupoke.core.changes.ChangeUnresolvedTargets.Scope
import jp.n624.takupoke.core.common.storageJson
import jp.n624.takupoke.core.timetable.TimetableSchedule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.Serializable

class ChangeNormalizerTest {
    @Serializable
    private data class Reference(val cases: List<Case>) {
        @Serializable
        data class Case(
            val id: String,
            val defaultYear: Int,
            val iosDisposition: String,
            val sheetRows: List<List<String>>,
            val expectedRecords: List<ScheduleChange>,
            val iosClassAliases: Map<String, String>? = null,
        ) {
            /** The pinned reference is older than the class names, header aliases and merged duplicates of the app. */
            fun expected(): List<ScheduleChange> {
                val records = expectedRecords.map(::adjusted)
                if (id != "empty-rows-and-duplicates") return records
                assertEquals(3, records.size)
                assertEquals(records[0], records[1])
                return listOf(records[0], records[2])
            }

            private fun adjusted(record: ScheduleChange): ScheduleChange {
                if (id == "alias-header-order") {
                    return record.copy(
                        period = "2", teacher = "架空教員A",
                        canonicalText = "2032-07-10 | 1_ZZ | 2 | 架空教員A | 架空教室A | 架空備考A | " + record.rawText,
                    )
                }
                val alias = iosClassAliases?.get(record.className) ?: return record
                val prefix = record.changeDate + " | " + record.className
                assertTrue(record.canonicalText.startsWith("$prefix | "))
                val rest = record.canonicalText.removePrefix(prefix)
                return record.copy(className = alias, canonicalText = record.changeDate + " | " + alias + rest)
            }
        }
    }

    @Test
    fun referenceFixturesThroughCompressedXLSX() {
        val pending = mapOf(
            "all-known-classes-excludes-ai" to ("2" to listOf("2_ZZ", "AI_2", "2_YY", "3_XX")),
            "all-without-known-classes" to ("4" to emptyList()),
            "literal-ai-grade" to ("AI" to listOf("AI_3", "AI_2", "2_ZZ")),
        )
        for (item in storageJson.decodeFromString<Reference>(fixture("normalization.json")).cases) {
            for (shared in listOf(false, true)) {
                val rows = workbook(item.sheetRows, shared).read { XLSXReader.read(it) }
                val expectedPending = pending[item.id]
                if (expectedPending != null) {
                    val partial = ChangeNormalizer.resolve(rows, item.defaultYear)
                    assertEquals(listOf(listOf(expectedPending.first)), partial.unresolved.map { it.scope.grades }, item.id)
                    assertEquals(listOf(Scope.Reason.undefinedSchoolYear), partial.unresolved.map { it.scope.reason }, item.id)
                    assertEquals(expectedPending.second, partial.records.map { it.className }, item.id)
                } else if (item.iosDisposition == "compare") {
                    // The reference has no change kind, source row or repetition number.
                    val actual = ChangeNormalizer.parse(rows, item.defaultYear).map {
                        it.copy(
                            changeKind = null, readableOriginal = null, sourceRow = null, notificationOccurrence = null,
                            explicitTargets = null,
                        )
                    }
                    assertEquals(item.expected(), actual, item.id)
                } else {
                    assertCode(Code.date, item.id) { ChangeNormalizer.parse(rows, item.defaultYear) }
                }
            }
        }
    }

    @Test
    fun aiClassNamesHaveOneForm() {
        for (year in 1..9) {
            assertEquals("AI_$year", ChangeNormalizer.canonicalClassName("${year}_AI"))
            assertEquals("AI_$year", ChangeNormalizer.canonicalClassName("AI_$year"))
        }
        for (name in listOf("1_ZZ", "AI_ZZ", "1_AIX", "0_AI", "10_AI", "ZZ_AI", "1_AI_ZZ")) {
            assertEquals(name, ChangeNormalizer.canonicalClassName(name))
        }
    }

    @Test
    fun datesAndExplicitYear() {
        val valid = mapOf(
            "2032年2月29日" to "2032-02-29", "1/2" to "2034-01-02", "4/1" to "2033-04-01", "2033/1/2" to "2033-01-02",
            "46119.75" to "2026-04-07",
            // Excel's first system has a 29 February 1900 that never existed.
            "1" to "1900-01-01", "59" to "1900-02-28", "61" to "1900-03-01",
        )
        for ((written, day) in valid) assertEquals(day, ChangeNormalizer.date(written, defaultYear = 2033), written)
        for (value in listOf("2031/2/29", "2032/13/1", "2032/0/1", "2032/4/31", "7/10", "99999999999999999999", "0", "60")) {
            assertCode(Code.date, value) { ChangeNormalizer.date(value, defaultYear = null) }
        }
    }

    @Test
    fun timestampsNeedACompleteDate() {
        assertEquals(false, ChangeTimestamp.parse("2026年11月17日")?.hasTime)
        assertEquals("2026/11/16 08:05", ChangeTimestamp.parse("2026-11-15T23:05:00Z")?.display)
        for (value in listOf("46343", "11/17", "2026/02/30", "2026-11-17T25:04:00")) assertEquals(null, ChangeTimestamp.parse(value), value)
    }

    @Test
    fun tableFailuresAndBounds() {
        fun parse(vararg rows: List<String>) = ChangeNormalizer.parse(rows.toList(), defaultYear = null)
        assertCode(Code.headers) { parse(listOf("架空見出し")) }
        assertCode(Code.headers) { parse(changeHeaders + "月日", exampleRows[1]) }
        // A file without rows is an error, never 「no changes」.
        assertCode(Code.empty) { parse(changeHeaders) }
        for (grade in listOf("", "0", "10", "架空学年", "AI-2", "1,", ",3", "1,,3", "1,2-4", "1,10", "1,1", "1～99999")) {
            assertCode(Code.year, grade) { parse(changeHeaders, listOf(grade, "ZZ", "2032/7/10")) }
        }
        for (classes in listOf("", "ES•?", "・ES", "ES･", "ES··IT")) {
            assertCode(Code.classes, classes) { parse(changeHeaders, listOf("1", classes, "2032/7/10")) }
        }
        assertCode(Code.limit) { ChangeNormalizer.parse(List(10_001) { emptyList() }, defaultYear = null) }
        assertCode(Code.limit) { ChangeNormalizer.parse(exampleRows.replacing(1, 5, "架空".repeat(4097)), defaultYear = null) }
        assertEquals(listOf("1", "2", "3"), ChangeNormalizer.years("01～03"))
        assertEquals(listOf("3", "2", "1"), ChangeNormalizer.years("０３～01"))
    }
}

class ChangeRetentionTest {
    private val headers = listOf("学 年", "学科・クラス", "月日", "時限", "変更後")

    private fun version(digest: String, vararg rows: List<String>) =
        ChangeAnalysis(digest, "架空資料.xlsx", 2026, Instant.now(), ChangeNormalizer.resolve(listOf(headers) + rows, 2026))

    @Test
    fun unresolvedRowsDiscardOnlyObsoleteAutomaticAssignmentsOfThisWorkbook() {
        val lesson = listOf("3", "ZZ", "2032/6/4", "1", "架空科目A")
        val pending = version("same", listOf("3", "全", "2032/6/4", "1", "架空科目B"))
        val parsed = version("same", lesson)
        val row = parsed.records.single().copy(sourceRow = 2)
        val old = parsed.copy(version = 18, records = listOf(row))
        val edited = row.copy(personallyEdited = true, afterSubject = "架空科目C")
        val other = row.copy(sourceRow = 3, afterSubject = "架空科目D")
        val legacy = row.copy(sourceRow = null, afterSubject = "架空科目E")
        val previous = old.copy(records = listOf(row, edited, other, legacy), personalSourceIdentity = "selection")
        val current = pending.copy(personalSourceIdentity = "selection")
        val result = current.retainLastKnown(previous)
        assertEquals(listOf(edited, other), result.retainedRecords.single().records)
        assertEquals(listOf(other), current.retainLastKnown(previous, excludedRows = setOf(2)).retainedRecords.single().records)
        assertEquals(listOf(other), current.retainLastKnown(previous, undoneTargetRows = setOf(2)).retainedRecords.single().records)

        val earlier = old.copy(sourceDigest = "earlier")
        val nested = pending.copy(version = 18).retainLastKnown(old)
        assertTrue(pending.retainLastKnown(nested).hasOnlyUnresolvedTargets)
        val combined = nested.copy(retainedEditions = nested.retainedRecords + pending.retainLastKnown(earlier).retainedRecords)
        val retained = pending.retainLastKnown(combined)
        assertEquals("earlier", retained.retainedRecords.single().sourceDigest)
        assertEquals(retained.scheduleRecords, pending.retainLastKnown(retained).scheduleRecords)
    }

    @Test
    fun retainedLessonsStayNewestFirstAcrossReanalysisAndParserUpgrade() {
        val lesson = listOf("3", "ZZ", "2032/6/4", "1", "架空科目A")
        val pending = listOf("3", "全", "2032/6/4", "1", "架空科目C")
        val a = version("a", lesson).copy(version = 17, parsedAt = Instant.EPOCH)
        val b = version("b", lesson.dropLast(1) + "架空科目B", pending)
            .copy(version = 17, parsedAt = Instant.ofEpochSecond(1)).retainLastKnown(a)
        val c = version("c", pending).copy(parsedAt = Instant.ofEpochSecond(2))
        var current = c.retainLastKnown(b)
        repeat(3) {
            assertEquals(listOf("b", "a"), current.retainedRecords.map { it.sourceDigest })
            assertEquals(listOf("架空科目A", "架空科目B"), current.scheduleRecords.map { it.afterSubject })
            assertEquals("架空科目B", TimetableSchedule.effectiveChange(current.scheduleRecords)?.afterSubject)
            current = c.retainLastKnown(current)
        }

        val reversed = current.retainedRecords.reversed()
        val legacy = current.copy(version = 17, retainedEditions = reversed)
        assertEquals(current.scheduleRecords, legacy.scheduleRecords)
        assertEquals(current.retainedRecords, c.retainLastKnown(legacy).retainedRecords)
        val tied = reversed.map { it.copy(parsedAt = Instant.EPOCH) }
        assertEquals(tied, legacy.copy(retainedEditions = tied).retainedRecords)
        assertEquals(reversed, legacy.copy(parsedAt = Instant.EPOCH).retainedRecords)
    }

    @Test
    fun retainedPeriodsFollowUnknownTimesAndCannotReturnAfterWithdrawal() {
        val known = listOf("6", "IT", "2026/6/4", "1,3", "架空科目A")
        val prior = version("fictional-prior", known, known)
        val old = RetainedChangeEdition("fictional-old", "架空資料.xlsx", 17, 2026, Instant.now(), records = prior.records)
        val original = prior.copy(retainedEditions = listOf(old, old.copy(sourceDigest = "fictional-older")))
        for (period in listOf("", "架空時限")) {
            val unknownTime = version("fictional-unbounded", listOf("6", "全", "2026/6/4", period, "架空科目B")).retainLastKnown(original)
            assertEquals(listOf("fictional-prior"), unknownTime.retainedRecords.map { it.sourceDigest })
            assertEquals(listOf(listOf(1, 3), listOf(1, 3)), unknownTime.scheduleRecords.mapNotNull { it.detailPeriods })
        }
        val first = version("fictional-first", listOf("6", "全", "2026/6/4", "1", "架空科目C")).retainLastKnown(original)
        val firstPeriods = first.retainedRecords.flatMap { edition -> edition.records.mapNotNull { it.detailPeriods } }
        assertEquals(listOf(listOf(1), listOf(1)), firstPeriods)
        val second = version("fictional-second", listOf("6", "全", "2026/6/4", "3", "架空科目D")).retainLastKnown(first)
        assertTrue(second.scheduleRecords.isEmpty())
    }

    @Test
    fun onlyThePendingSlotKeepsEarlierResultsAndOneRowIsOneChange() {
        val previous = version(
            "fictional-prior",
            listOf("6", "IT", "2026/6/4", "1", "架空科目A"),
            listOf("6", "IT", "2026/6/5", "1", "架空科目B"),
            listOf("3", "IT", "2026/6/4", "1", "架空科目C"),
        )
        val next = version("fictional-next", listOf("5〜6", "全", "2026/6/4", "1", "架空科目D")).retainLastKnown(previous)
        assertEquals(listOf("架空科目A"), next.retainedRecords.flatMap { it.records }.map { it.afterSubject })
        assertEquals(listOf(3), ScheduleChange.sourceRowGroups(next.records).map { it.size })
        assertTrue(next.hasValidRecordCount)
        assertEquals(listOf(2), next.pendingTargets(listOf("6_IT")).map { it.sourceRow })
        assertTrue(next.pendingTargets(listOf("3_IT")).isEmpty())
    }
}
