package jp.n624.takupoke.core.status

import java.time.Instant
import jp.n624.takupoke.core.common.MemoryDocumentStore
import jp.n624.takupoke.core.mapping.DistributedRevisionConfirmation
import jp.n624.takupoke.core.mapping.DistributedRevisionConfirmation.Installation
import jp.n624.takupoke.core.mapping.MappingRevisionResult
import jp.n624.takupoke.core.notifications.BackgroundRefreshState
import jp.n624.takupoke.core.status.StatusPresentation.Tone
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StatusPresentationTest {
    private fun item(title: String, state: DataUpdateState) = DataStatusItem(title, state)

    @Test
    fun unknownAndUnselectedDoNotBecomeAllNormal() {
        val mixed = listOf(StatusPresentation("未確認", Tone.unknown), StatusPresentation("正常", Tone.good))
        assertEquals(Tone.unknown, StatusPresentation.summary(mixed).tone)
        val unselected = StatusPresentation.summary(listOf(StatusPresentation("未選択", Tone.neutral)))
        assertEquals(Tone.neutral, unselected.tone)
        assertEquals("各項目の状態を確認できます", unselected.title)
        assertEquals(Tone.unknown, StatusPresentation.summary(emptyList()).tone)
    }

    @Test
    fun usingOnlyConfirmedDataReachesGreenAndNamesAffectedData() {
        val confirmed = listOf(item("リンク一覧", DataUpdateState.confirmed), item("試験時間割", DataUpdateState.unused))
        val ready = StatusPresentation.dataSummary(confirmed)
        assertEquals("更新確認済み", ready.title)
        assertEquals(Tone.good, ready.tone)
        val pending = StatusPresentation.dataSummary(confirmed + item("名称データ", DataUpdateState.unconfirmed))
        assertEquals("名称データの更新が未確認", pending.title)
        assertEquals(Tone.unknown, pending.tone)
        val unused = StatusPresentation.dataSummary(listOf(item("試験時間割", DataUpdateState.unused)))
        assertEquals("データを設定してください", unused.title)
        val failedFirstFetch = DataUpdateState.withoutLocalData(checking = false, failed = true)
        assertEquals(Tone.unavailable, StatusPresentation.dataSummary(confirmed + item("学校行事", failedFirstFetch)).tone)
        val available = StatusPresentation.dataSummary(confirmed + item("授業時刻", DataUpdateState.updateAvailable))
        assertEquals("授業時刻に更新があります", available.title)
        val waiting = StatusPresentation.dataSummary(confirmed + item("学校行事", DataUpdateState.updateWaiting))
        assertEquals("更新待ち", waiting.title)
        assertTrue("学校行事" in waiting.detail.orEmpty())
        val broken = confirmed + item("通常時間割", DataUpdateState.unavailable) + item("名称データ", DataUpdateState.failed)
        assertEquals(Tone.unavailable, StatusPresentation.dataSummary(broken).tone)
    }

    @Test
    fun homeUpdateNoticeJoinsEveryUpdatedDataName() {
        assertNull(StatusPresentation.updateNotice(emptyList()))
        assertEquals("シラバスに更新があります", StatusPresentation.updateNotice(listOf("シラバス")))
        assertEquals("一覧・シラバスに更新があります", StatusPresentation.updateNotice(listOf("一覧", "シラバス")))
        assertEquals(
            "一覧・名称データ・授業時刻・シラバスに更新があります",
            StatusPresentation.updateNotice(listOf("一覧", "名称データ", "授業時刻", "シラバス")),
        )
    }

    @Test
    fun summaryCountsAttentionWithoutCountingNeutralCancellation() {
        val result = StatusPresentation.summary(
            listOf(
                StatusPresentation("停止", Tone.unavailable), StatusPresentation("更新", Tone.attention),
                StatusPresentation("中止", Tone.neutral), StatusPresentation("未選択", Tone.neutral),
            ),
        )
        assertEquals("要確認 2件", result.title)
        val translated = StatusPresentation(
            "Awaiting Publisher Update", Tone.attention, updateState = DataUpdateState.updateWaiting,
        )
        val unrelated = StatusPresentation("更新待ち", Tone.attention)
        assertEquals(DataUpdateState.updateWaiting, StatusPresentation.summary(listOf(translated)).updateState)
        assertNull(StatusPresentation.summary(listOf(unrelated)).updateState)
        assertNull(StatusPresentation.summary(listOf(translated, unrelated)).updateState)
        val normal = listOf(StatusPresentation("正常", Tone.good))
        assertEquals(Tone.neutral, StatusPresentation.summary(normal, paused = true).tone)
        assertEquals(Tone.checking, StatusPresentation.summary(normal, checking = true).tone)
    }

    @Test
    fun deviceStatesUseTheAgreedColors() {
        val network = listOf(
            Triple(NetworkPathState.satisfied, "ネットワーク接続あり", Tone.good),
            Triple(NetworkPathState.unsatisfied, "ネットワーク接続なし", Tone.unavailable),
            Triple(NetworkPathState.requiresConnection, "接続の確立が必要", Tone.attention),
            Triple(null, "未確認", Tone.unknown),
        )
        for ((path, title, tone) in network) {
            assertEquals(title, StatusPresentation.network(path).title)
            assertEquals(tone, StatusPresentation.network(path).tone)
        }
        val checks = listOf(
            Triple(false to false, "有効", Tone.good), Triple(true to false, "一部一時停止中", Tone.neutral),
            Triple(false to true, "一部一時停止中", Tone.neutral), Triple(true to true, "一時停止中", Tone.neutral),
        )
        for ((paused, title, tone) in checks) {
            val value = StatusPresentation.automaticFileChecks(paused.first, paused.second)
            assertEquals(title, value.title)
            assertEquals(tone, value.tone)
            assertFalse(value.needsAttention, "A pause the user chose is not a fault")
        }
    }

    @Test
    fun backgroundStatesUseTheAgreedColors() {
        val states = mapOf(
            BackgroundRefreshState.scheduled to ("更新予約済み" to Tone.good),
            BackgroundRefreshState.disabled to ("バックグラウンド更新が無効" to Tone.neutral),
            BackgroundRefreshState.unavailable to ("バックグラウンド更新を利用できません" to Tone.attention),
            BackgroundRefreshState.notPermitted to ("バックグラウンド更新が許可されていません" to Tone.attention),
            BackgroundRefreshState.pendingLimit to ("更新予約数の上限に達しました" to Tone.attention),
            BackgroundRefreshState.otherFailure to ("更新を予約できませんでした" to Tone.attention),
            BackgroundRefreshState.unknown to ("未確認" to Tone.unknown),
        )
        for (state in BackgroundRefreshState.entries) {
            val value = StatusPresentation.backgroundRefresh(state)
            assertEquals(states[state], value.title to value.tone)
        }
    }

    @Test fun revisionEvidenceBelongsToOneInstallationAndFailureKeepsTheLastSuccess() {
        val checkedAt = Instant.ofEpochSecond(200)
        val installation = Installation("A".repeat(43), Instant.EPOCH)
        val adopted = DistributedRevisionConfirmation.adopted(installation, Instant.EPOCH)
        val confirmed = DistributedRevisionConfirmation.checked(installation, MappingRevisionResult.Unchanged, checkedAt)
        val newer = DistributedRevisionConfirmation.checked(installation, MappingRevisionResult.Available("B".repeat(43)), checkedAt)
        val failure = DistributedRevisionConfirmation.failed(installation, confirmed, checkedAt.plusSeconds(1))
        fun status(record: DistributedRevisionConfirmation?, busy: Boolean = false, failed: Boolean = false) =
            StatusPresentation.downloaded(true, record?.hasNewerRevision == true, failed, busy, record)
        val unknown = status(null)
        assertEquals("保存済み・更新未確認", unknown.title)
        assertEquals(Tone.unknown, unknown.tone)
        assertEquals(Tone.unknown, StatusPresentation.summary(listOf(unknown, StatusPresentation("接続あり", Tone.neutral))).tone)
        assertEquals(Tone.neutral, StatusPresentation.downloaded(false, true, false, false).tone)
        assertEquals(Tone.attention, StatusPresentation.downloaded(true, true, false, false).tone)
        assertEquals(Tone.attention, StatusPresentation.downloaded(true, false, true, false).tone)
        assertEquals(Tone.checking, status(null, busy = true).tone)
        assertEquals(Tone.checking, status(adopted, busy = true).tone)
        assertEquals("取得済み", status(adopted).title)
        assertEquals(Tone.good, status(adopted).tone)
        assertNull(adopted.lastSuccess)
        assertEquals("更新確認済み", status(confirmed).title)
        assertEquals(Tone.good, status(confirmed).tone)
        assertEquals("更新あり", status(newer).title)
        assertEquals(Tone.attention, status(failure).tone)
        assertEquals(confirmed.lastSuccess, failure.lastSuccess)
        assertEquals(checkedAt, failure.lastSuccess?.checkedAt)
        assertTrue(failure.lastAttemptAt > checkedAt)
        assertEquals(Tone.attention, status(confirmed, failed = true).tone)

        val documents = MemoryDocumentStore()
        val bytes = "fictional payload".encodeToByteArray()
        documents.write("mapping/saved", bytes)
        val key = "mapping/revision-check"
        assertNull(DistributedRevisionConfirmation.load(documents, key, installation))
        confirmed.save(documents, key)
        assertEquals(confirmed, DistributedRevisionConfirmation.load(documents, key, installation))
        assertNull(DistributedRevisionConfirmation.load(documents, key, installation.copy(acquiredAt = checkedAt)))
        documents.write(key, "{".encodeToByteArray())
        assertNull(DistributedRevisionConfirmation.load(documents, key, installation))
        assertContentEquals(bytes, documents.read("mapping/saved"))
    }
}
