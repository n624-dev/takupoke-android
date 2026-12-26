package jp.n624.takupoke.core.materials

import java.time.Instant
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeColumnLayout
import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.changes.ChangeParseAttempt
import jp.n624.takupoke.core.changes.ChangeParseError
import jp.n624.takupoke.core.changes.PersonalChangeSettings
import jp.n624.takupoke.core.changes.personalChangeIdentity
import jp.n624.takupoke.core.status.DataUpdateState
import jp.n624.takupoke.core.status.StatusPresentation.Tone
import jp.n624.takupoke.core.timetable.TimetableDaySchedule.DocumentNotice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WorkbookStatusTest {
    private val now = Instant.ofEpochSecond(200)
    private val name = "fictional.xlsx"
    private val record = MaterialRecord(MaterialKind.changes, MaterialSource(), name, name, 1, "current", acquiredAt = now)
    private val analysis = ChangeAnalysis(sourceDigest = record.digest, sourceName = name, defaultYear = 2032, parsedAt = now, records = emptyList())
    private val saved = MaterialLibraryState(records = listOf(record), changeAnalysis = analysis)
    private fun status(state: MaterialLibraryState) = FileStatusPresentation.material(state, MaterialKind.changes, 2032)

    @Test fun onlyAnActualCheckConfirmsTheSavedResultAndCancellationKeepsIt() {
        assertEquals(DataUpdateState.unconfirmed, status(saved).updateState)
        val checked = saved.replacing(record.copy(lastCheckedAt = now.plusSeconds(60)))
        assertEquals(DataUpdateState.confirmed, status(checked).updateState)
        for (flag in listOf(null, true)) {
            val attempt = AcquisitionAttempt(now.plusSeconds(120), MaterialError.Code.cancelled.diagnosticMessage, flag)
            val shown = status(checked.copy(attempts = mapOf("changes" to attempt)))
            assertEquals(DataUpdateState.confirmed, shown.updateState)
            assertEquals(Tone.neutral, shown.status.tone)
            assertFalse(shown.status.needsAttention)
            assertTrue(shown.hasSavedAnalysis)
        }
        val message = MaterialError.Code.accessExpired.localizedDescription
        val stored = MaterialError.Code.accessExpired.diagnosticMessage
        val failed = checked.copy(attempts = mapOf("changes" to AcquisitionAttempt(now, stored)))
        assertEquals(DataUpdateState.failed, status(failed).updateState)
        assertEquals(message, status(failed).status.detail)
        assertTrue(status(failed).status.needsAttention)
        assertTrue(status(failed).hasSavedAnalysis)
        val missing = failed.copy(records = emptyList(), changeAnalysis = null)
        assertEquals(message, status(missing).status.detail)
        assertFalse(status(missing).hasSavedAnalysis)
        val unknown = AcquisitionAttempt(now, "架空の診断情報")
        assertEquals(MaterialError.Code.unavailable.localizedDescription, status(missing.copy(attempts = mapOf("changes" to unknown))).status.detail)
        assertEquals("架空の診断情報", unknown.failure)
        assertEquals(message, unknown.copy(cancelled = false, problem = AcquisitionProblem.permission).userFailure)
    }

    @Test fun unresolvedTargetsAndAnExplicitlyEmptyWorkbookHaveDifferentEvidence() {
        val headers = listOf("学 年", "学科・クラス", "月日", "時限", "変更内容", "変更後")
        val resolution = ChangeNormalizer.resolve(listOf(headers, listOf("3", "全", "2032/4/5", "1", "補講", "架空科目A")), 2032)
        assertEquals(1, resolution.unresolved.size)
        assertTrue(resolution.records.isEmpty())
        val previous = ChangeAnalysis("previous", name, 2032, now, resolution)
        val pending = saved.copy(changeAnalysis = previous)
        fun verify(state: MaterialLibraryState, title: String) {
            val shown = status(state)
            assertEquals(title, shown.status.title)
            assertFalse(shown.hasSavedAnalysis)
            assertEquals(DataUpdateState.unavailable, shown.updateState)
            val notice = DocumentNotice.material(state, MaterialKind.changes, 2032)
            assertEquals(true, notice?.previousTargetsUnknown)
            assertEquals(false, notice?.hasPrevious)
        }
        verify(pending, "未解析（前回も対象クラス確認待ち）")
        val message = MaterialError.Code.accessExpired.localizedDescription
        val stored = MaterialError.Code.accessExpired.diagnosticMessage
        val failed = pending.copy(attempts = mapOf("changes" to AcquisitionAttempt(now, stored)))
        verify(failed, "取得失敗（前回も対象クラス確認待ち）")
        assertEquals(message, status(failed).status.detail)
        val attempt = ChangeParseAttempt(now, "current", 2032, ChangeParseError(ChangeParseError.Code.invalidArchive), ChangeAnalysis.parserVersion)
        verify(pending.copy(changeParseAttempt = attempt), "解析失敗（前回も対象クラス確認待ち）")
        val current = status(saved.copy(changeAnalysis = previous.copy(sourceDigest = "current")))
        assertEquals("一部確認待ち", current.status.title)
        assertFalse(current.hasSavedAnalysis)
        assertEquals(DataUpdateState.unconfirmed, current.updateState)

        val settings = PersonalChangeSettings(2032, ChangeColumnLayout("架空シート", 1, headers, headers), history = emptyList())
        val selected = record.copy(source = MaterialSource(personalChanges = settings), lastCheckedAt = now)
        val empty = analysis.copy(personalSourceIdentity = selected.personalChangeIdentity(2032), excludedSourceRowCount = 1)
        assertTrue(empty.hasValidRecordCount)
        val state = saved.replacing(selected).copy(changeAnalysis = empty)
        assertEquals("解析済み", status(state).status.title)
        assertEquals(DataUpdateState.confirmed, status(state).updateState)
        assertTrue(status(state).hasSavedAnalysis)
        val replacement = status(state.replacing(selected.copy(digest = "replacement")))
        assertEquals("未解析（前回結果あり）", replacement.status.title)
        assertEquals(DataUpdateState.failed, replacement.updateState)
        assertTrue(replacement.hasSavedAnalysis)
    }
}
