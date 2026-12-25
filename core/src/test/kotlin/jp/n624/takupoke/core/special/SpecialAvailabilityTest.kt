package jp.n624.takupoke.core.special

import java.time.Instant
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.materials.AcquisitionAttempt
import jp.n624.takupoke.core.materials.AcquisitionProblem
import jp.n624.takupoke.core.materials.MaterialError
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.materials.MaterialRecord
import jp.n624.takupoke.core.materials.MaterialSource
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.special.SpecialScheduleAvailability.State
import jp.n624.takupoke.core.timetable.TimetableDaySchedule.DocumentNotice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpecialAvailabilityTest {
    private val now = Instant.parse("2032-04-01T00:00:00Z")

    @Test
    fun homeKeepsLoadedLessonsWhenIndependentStoresAreUnavailable() {
        for (materials in ScheduleLoadState.entries) {
            for (specials in ScheduleLoadState.entries) {
                for (events in ScheduleLoadState.entries) {
                    val value = HomeScheduleAvailability(materials, specials, events)
                    assertEquals(materials == ScheduleLoadState.ready, value.ready)
                    assertEquals(materials == ScheduleLoadState.failed, value.loadFailed)
                }
            }
        }
        assertEquals(ScheduleLoadState.ready, ScheduleLoadState(ready = true, busy = true, failed = true))
        assertEquals(ScheduleLoadState.loading, ScheduleLoadState(ready = false, busy = true, failed = true))
    }

    @Test
    fun loadingFailureAndUnselectedAreDistinctForBothKinds() {
        for (kind in SpecialScheduleKind.entries) {
            for (busy in listOf(false, true)) {
                for (failed in listOf(false, true)) {
                    val value = SpecialScheduleAvailability(false, busy, failed, emptyMap(), emptyMap())
                    assertEquals(if (failed && !busy) State.loadFailed else State.loading, value.state(kind))
                    assertEquals(failed && !busy, value.loadFailed)
                }
            }
            assertEquals(State.unselected, SpecialScheduleAvailability(true, false, false, emptyMap(), emptyMap()).state(kind))
        }
    }

    @Test
    fun firstFailedAnalysisAndPreviousSuccessUseDifferentWarnings() {
        for (kind in SpecialScheduleKind.entries) {
            val name = "fictional.pdf"
            val source = SpecialScheduleSource(kind, name, name, byteCount = 1, digest = "new", acquiredAt = now)
            val analysis = SpecialScheduleAnalysis(
                kind = kind, sourceDigest = "new", sourceName = name, parsedAt = now, schoolYear = 2032,
                coveredDates = listOf("2032-04-05"), coveredClasses = listOf("1_ZZ"),
                periodTimes = emptyMap(), lessons = emptyList(),
            )
            fun state(record: SpecialScheduleRecord?, selected: SpecialScheduleSource = source) = SpecialScheduleAvailability(
                ready = true, busy = false, failed = true, sources = mapOf(kind to selected),
                records = if (record == null) emptyMap() else mapOf(kind to record),
            )
            fun summary(value: SpecialScheduleAvailability, uncovered: Boolean = false) =
                DocumentNotice.special(value, kind)?.weekSummary(kind.title, busy = false, hasUncoveredScope = uncovered)

            assertEquals(State.unanalysed, state(null).state(kind))
            assertFalse("前回" in assertNotNull(state(null).message(kind)))
            val current = SpecialScheduleRecord(kind, name, name, 1, "new", now, analysis)
            assertEquals(State.current, state(current).state(kind))
            assertNull(state(current).message(kind))
            val failed = source.copy(failure = PDFParseError(PDFParseError.Code.unsupported))
            assertEquals(State.current, state(current, failed).state(kind))
            assertEquals(
                "${kind.title}の資料を解析できませんでした。適用できる範囲には保存済みの正常な解析結果を表示しています。",
                state(current, failed).message(kind),
            )
            assertEquals("${kind.title}を解析できません", summary(state(null, failed)))
            assertEquals("${kind.title}は前回の結果を保持", summary(state(current, failed)))
            assertEquals("${kind.title}の一部は未反映", summary(state(current, failed), uncovered = true))
            val previous = current.copy(digest = "old", analysis = analysis.copy(version = analysis.version - 1))
            assertEquals(State.previous, state(previous).state(kind))
            assertTrue("保存済みの正常な解析結果" in assertNotNull(state(previous).message(kind)))
            val orphan = SpecialScheduleAvailability(true, false, false, emptyMap(), mapOf(kind to previous))
            assertEquals(State.previous, orphan.state(kind))
        }
    }

    private val retainedText = "適用できる範囲には保存済みの正常な解析結果を表示しています。"

    private fun record(kind: MaterialKind) = MaterialRecord(
        kind = kind, source = MaterialSource(), originalName = "fixture", storedName = kind.rawValue,
        byteCount = 1, digest = "current", acquiredAt = now,
    )

    private fun timetable(digest: String) = mapOf(
        MaterialKind.timetable.rawValue to PDFAnalysis(
            kind = MaterialKind.timetable, sourceDigest = digest, sourceName = "fixture", parsedAt = now,
            schoolYear = 2032, lessons = emptyList(), events = emptyList(), notices = emptyList(),
        ),
    )

    private fun changes(digest: String) =
        ChangeAnalysis(sourceDigest = digest, sourceName = "fixture", defaultYear = 2032, parsedAt = now, records = emptyList())

    @Test
    fun homeWarningsUseTheRetainedResultForEachSelectedMaterial() {
        val kinds = listOf(MaterialKind.timetable, MaterialKind.changes)
        val selected = MaterialLibraryState(records = kinds.map(::record))
        for (kind in kinds) {
            assertNull(MaterialLibraryState().scheduleWarning(kind, 2032))
            assertEquals(
                "${kind.title}の選択した資料はまだ反映されていません。正常な解析結果がありません。",
                selected.scheduleWarning(kind, 2032),
            )
            val pending = assertNotNull(DocumentNotice.material(selected, kind, 2032))
            assertNull(pending.weekSummary(kind.title, busy = true))
            assertEquals("${kind.title}は未反映", pending.weekSummary(kind.title, busy = false))
        }
        val outdated = selected.copy(changeAnalysis = changes("current"), pdfAnalyses = timetable("old"))
        assertNull(outdated.scheduleWarning(MaterialKind.changes, 2032))
        assertEquals(
            "通常時間割の新しい資料はまだ反映されていません。$retainedText",
            outdated.scheduleWarning(MaterialKind.timetable, 2032),
        )
        assertEquals(
            "時間割変更の新しい資料はまだ反映されていません。$retainedText",
            outdated.scheduleWarning(MaterialKind.changes, 2033),
        )
        val current = outdated.copy(pdfAnalyses = timetable("current"))
        assertNull(current.scheduleWarning(MaterialKind.timetable, 2032))
        val failed = current.copy(attempts = kinds.associate { it.rawValue to AcquisitionAttempt(now, "架空の取得失敗") })
        for (kind in kinds) {
            assertEquals("${kind.title}の資料を取得できませんでした。$retainedText", failed.scheduleWarning(kind, 2032))
        }
    }

    @Test
    fun firstAcquisitionFailureWithNoSelectionIsDistinctFromCancellation() {
        for (kind in listOf(MaterialKind.timetable, MaterialKind.changes)) {
            fun state(attempt: AcquisitionAttempt) = MaterialLibraryState(attempts = mapOf(kind.rawValue to attempt))
            val failed = state(AcquisitionAttempt(now, "架空の取得失敗", problem = AcquisitionProblem.permission))
            assertEquals("${kind.title}を取得できませんでした。ファイルを選び直してください。", failed.scheduleWarning(kind, 2032))
            val cancelled = state(AcquisitionAttempt(now, MaterialError.Code.cancelled.diagnosticMessage))
            assertEquals(
                "${kind.title}の資料の処理を中止しました。正常な解析結果がありません。",
                cancelled.scheduleWarning(kind, 2032),
            )
            assertNull(DocumentNotice.material(cancelled, kind, 2032)?.weekSummary(kind.title, busy = false))
        }
    }

    @Test
    fun previousPendingOnlyChangeNoticeDoesNotClaimConfirmedEmptyResult() {
        val resolution = ChangeNormalizer.resolve(
            listOf(
                listOf("学 年", "学科・クラス", "月日", "時限", "変更内容", "変更後"),
                listOf("3", "全", "2032/4/5", "1", "補講", "架空科目A"),
            ),
            defaultYear = 2032,
        )
        assertTrue(resolution.records.isEmpty())
        assertEquals(1, resolution.unresolved.size)
        val kind = MaterialKind.changes
        val base = MaterialLibraryState(
            records = listOf(record(kind)),
            attempts = mapOf(kind.rawValue to AcquisitionAttempt(now, "架空の取得失敗")),
        )
        val unresolved = base.copy(changeAnalysis = ChangeAnalysis("old", "架空資料.xlsx", 2032, now, resolution))
        val pending = assertNotNull(DocumentNotice.material(unresolved, kind, 2032))
        assertFalse(pending.hasPrevious)
        assertEquals(
            "時間割変更の資料を取得できませんでした。前回の結果にも対象クラスの確認が残っています。利用できる変更を確認できません。",
            unresolved.scheduleWarning(kind, 2032),
        )
        val empty = assertNotNull(DocumentNotice.material(base.copy(changeAnalysis = changes("old")), kind, 2032))
        assertTrue(empty.hasPrevious)
        assertFalse(empty.previousTargetsUnknown)
    }
}
