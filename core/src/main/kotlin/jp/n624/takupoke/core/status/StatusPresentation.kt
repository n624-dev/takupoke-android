package jp.n624.takupoke.core.status

import jp.n624.takupoke.core.events.SchoolEventsSourcePresentation
import jp.n624.takupoke.core.events.SchoolEventsSourcePresentation.Evidence
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.DistributedRevisionConfirmation
import jp.n624.takupoke.core.notifications.BackgroundRefreshState

enum class DataUpdateState {
    unused, unconfirmed, checking, confirmed, updateAvailable, updateWaiting, failed, unavailable;

    companion object {
        fun withoutLocalData(checking: Boolean, failed: Boolean): DataUpdateState = when {
            checking -> DataUpdateState.checking
            failed -> unavailable
            else -> unused
        }

        fun distributed(
            acquired: Boolean, updateAvailable: Boolean, failed: Boolean, busy: Boolean,
            confirmation: DistributedRevisionConfirmation?,
        ): DataUpdateState {
            val outcome = confirmation?.outcome
            return when {
                !acquired -> withoutLocalData(checking = busy, failed = failed)
                busy -> checking
                failed || outcome == DistributedRevisionConfirmation.Outcome.failed -> DataUpdateState.failed
                updateAvailable -> DataUpdateState.updateAvailable
                // A download is adopted only when it is the revision being distributed, so it is confirmed too.
                outcome == DistributedRevisionConfirmation.Outcome.unchanged ||
                    outcome == DistributedRevisionConfirmation.Outcome.adopted -> confirmed
                else -> unconfirmed
            }
        }
    }
}

/** One kind of data in a summary. */
data class DataStatusItem(val title: String, val state: DataUpdateState)

/** Evidence shown to the user, independent of the color or screen presenting it. */
data class StatusPresentation(
    val title: String,
    val tone: Tone,
    val detail: String? = null,
    val updateState: DataUpdateState? = null,
) {
    enum class Tone { good, checking, neutral, unknown, attention, unavailable }

    val needsAttention: Boolean get() = tone == Tone.attention || tone == Tone.unavailable

    fun omittingRepeatedDetail(message: String?): StatusPresentation =
        if (message != null && detail == message) copy(detail = null) else this

    companion object {
        fun summary(values: List<StatusPresentation>, checking: Boolean = false, paused: Boolean = false): StatusPresentation {
            val attention = values.filter { it.needsAttention }
            if (attention.isNotEmpty()) {
                if (attention.all { it.updateState == DataUpdateState.updateWaiting }) {
                    return StatusPresentation(
                        tr("更新待ち"), Tone.attention, attention.first().detail, DataUpdateState.updateWaiting,
                    )
                }
                return StatusPresentation(
                    tr("要確認 %lld件", attention.size), Tone.attention,
                    if (checking) tr("更新状況も確認しています。") else tr("詳しい状態と対処方法を確認できます。"),
                )
            }
            return when {
                checking || values.any { it.tone == Tone.checking } -> StatusPresentation(tr("確認中"), Tone.checking)
                paused -> StatusPresentation(tr("自動確認を一時停止中"), Tone.neutral, tr("次にアプリを開き直すと再開します。"))
                values.isEmpty() || values.any { it.tone == Tone.unknown } ->
                    StatusPresentation(tr("未確認の項目があります"), Tone.unknown)
                values.any { it.tone == Tone.neutral } -> StatusPresentation(tr("各項目の状態を確認できます"), Tone.neutral)
                else -> StatusPresentation(tr("確認した項目は正常です"), Tone.good)
            }
        }

        fun downloaded(
            acquired: Boolean, updateAvailable: Boolean, failed: Boolean, busy: Boolean,
            confirmation: DistributedRevisionConfirmation? = null,
        ): StatusPresentation = when (DataUpdateState.distributed(acquired, updateAvailable, failed, busy, confirmation)) {
            DataUpdateState.checking -> StatusPresentation(tr("確認・取得中"), Tone.checking)
            DataUpdateState.failed, DataUpdateState.unavailable -> StatusPresentation(
                tr("要確認"), Tone.attention,
                if (acquired) tr("前回取得したデータは保持しています。") else tr("データを取得できていません。"),
            )
            DataUpdateState.unused -> StatusPresentation(tr("未取得"), Tone.neutral)
            DataUpdateState.updateAvailable -> StatusPresentation(tr("更新あり"), Tone.attention)
            DataUpdateState.confirmed ->
                if (confirmation?.outcome == DistributedRevisionConfirmation.Outcome.adopted) {
                    StatusPresentation(tr("取得済み"), Tone.good, tr("配信版を検証して保存しました。"))
                } else {
                    StatusPresentation(tr("更新確認済み"), Tone.good)
                }
            DataUpdateState.unconfirmed, DataUpdateState.updateWaiting ->
                StatusPresentation(tr("保存済み・更新未確認"), Tone.unknown)
        }

        /** Home notice for distributed data with a newer version. */
        fun updateNotice(names: List<String>): String? =
            if (names.isEmpty()) null else tr("%@に更新があります", joinedNames(names))

        fun joinedNames(names: List<String>): String = when (names.size) {
            0 -> ""
            1 -> names[0]
            2 -> names[0] + tr("home.updateNotice.pairSeparator") + names[1]
            else -> names.dropLast(1).joinToString(tr("home.updateNotice.separator")) +
                tr("home.updateNotice.lastSeparator") + names.last()
        }

        fun dataSummary(values: List<DataStatusItem>): StatusPresentation {
            val issues = values.filter { it.state in issueStates }
            val checking = values.any { it.state == DataUpdateState.checking }
            val checkingDetail = if (checking) tr("他のデータの更新を確認中です。") else null
            val unavailable = issues.filter { it.state == DataUpdateState.unavailable }
            if (unavailable.isNotEmpty()) {
                val title = if (unavailable.size == 1) tr("%@を利用できません", unavailable[0].title)
                else tr("%lld件のデータを利用できません", unavailable.size)
                return StatusPresentation(title, Tone.unavailable, checkingDetail)
            }
            if (issues.size > 1) return StatusPresentation(tr("要確認 %lld件", issues.size), Tone.attention, checkingDetail)
            issues.firstOrNull()?.let { issue ->
                return when (issue.state) {
                    DataUpdateState.updateWaiting -> StatusPresentation(
                        tr("更新待ち"), Tone.attention, tr("%@は配信元の更新待ちです。", issue.title), DataUpdateState.updateWaiting,
                    )
                    DataUpdateState.updateAvailable -> StatusPresentation(tr("%@に更新があります", issue.title), Tone.attention)
                    else -> StatusPresentation(tr("%@の更新を確認できません", issue.title), Tone.attention)
                }
            }
            if (checking) return StatusPresentation(tr("更新を確認中"), Tone.checking)
            val unknown = values.filter { it.state == DataUpdateState.unconfirmed }
            if (unknown.isNotEmpty()) {
                val title = if (unknown.size == 1) tr("%@の更新が未確認", unknown[0].title)
                else tr("%lld件のデータの更新が未確認", unknown.size)
                return StatusPresentation(title, Tone.unknown)
            }
            if (values.any { it.state == DataUpdateState.confirmed }) return StatusPresentation(tr("更新確認済み"), Tone.good)
            return StatusPresentation(tr("データを設定してください"), Tone.neutral)
        }

        private val issueStates = setOf(
            DataUpdateState.unavailable, DataUpdateState.failed, DataUpdateState.updateAvailable, DataUpdateState.updateWaiting,
        )

        fun network(path: NetworkPathState?): StatusPresentation {
            val detail = tr("端末の接続状況です。APIの応答を保証するものではありません。")
            return when (path) {
                NetworkPathState.satisfied -> StatusPresentation(tr("ネットワーク接続あり"), Tone.good, detail)
                NetworkPathState.unsatisfied -> StatusPresentation(tr("ネットワーク接続なし"), Tone.unavailable, detail)
                NetworkPathState.requiresConnection -> StatusPresentation(tr("接続の確立が必要"), Tone.attention, detail)
                null -> StatusPresentation(tr("未確認"), Tone.unknown)
            }
        }

        /** The Timetable Files screen's automatic checks. A pause the user chose is not a fault. */
        fun automaticFileChecks(materialsPaused: Boolean, specialsPaused: Boolean): StatusPresentation = when {
            !materialsPaused && !specialsPaused -> StatusPresentation(tr("有効"), Tone.good)
            materialsPaused && specialsPaused -> StatusPresentation(tr("一時停止中"), Tone.neutral)
            else -> StatusPresentation(tr("一部一時停止中"), Tone.neutral)
        }

        fun backgroundRefresh(state: BackgroundRefreshState): StatusPresentation {
            val whileOpen = tr("アプリを開いている間は更新を確認します。")
            val retry = tr("次にアプリを閉じたときに、もう一度予約します。")
            return when (state) {
                BackgroundRefreshState.scheduled ->
                    StatusPresentation(tr("更新予約済み"), Tone.good, tr("実行する時刻はAndroidが決めます。"))
                BackgroundRefreshState.disabled -> StatusPresentation(tr("バックグラウンド更新が無効"), Tone.neutral, whileOpen)
                BackgroundRefreshState.unavailable ->
                    StatusPresentation(tr("バックグラウンド更新を利用できません"), Tone.attention, whileOpen)
                BackgroundRefreshState.notPermitted ->
                    StatusPresentation(tr("バックグラウンド更新が許可されていません"), Tone.attention, whileOpen)
                BackgroundRefreshState.pendingLimit -> StatusPresentation(tr("更新予約数の上限に達しました"), Tone.attention, retry)
                BackgroundRefreshState.otherFailure -> StatusPresentation(tr("更新を予約できませんでした"), Tone.attention, retry)
                BackgroundRefreshState.unknown -> StatusPresentation(tr("未確認"), Tone.unknown)
            }
        }

        fun schoolEvents(
            ready: Boolean, failed: Boolean, checking: Boolean, cacheFailed: Boolean, acquired: Boolean,
            source: SchoolEventsSourcePresentation?,
        ): StatusPresentation {
            if (!ready) {
                return if (failed) StatusPresentation(tr("保存データを読み込めません"), Tone.unavailable)
                else StatusPresentation(tr("保存データを確認中"), Tone.checking)
            }
            if (cacheFailed) return StatusPresentation(tr("再取得が必要"), Tone.attention)
            if (acquired && source != null && (source.updateWaiting || source.evidence == Evidence.differs)) {
                return StatusPresentation(
                    tr("更新待ち"), Tone.attention, source.warningMessage ?: source.message, DataUpdateState.updateWaiting,
                )
            }
            if (checking) return StatusPresentation(if (acquired) tr("行事データを確認中") else tr("行事データを取得中"), Tone.checking)
            if (failed) {
                return StatusPresentation(
                    tr("取得状況の確認が必要"), Tone.attention, if (acquired) tr("前回取得した行事データは保持しています。") else null,
                )
            }
            if (!acquired) return StatusPresentation(tr("未取得"), Tone.neutral)
            if (source == null) return StatusPresentation(tr("元PDFは未確認"), Tone.unknown)
            source.warningMessage?.let { return StatusPresentation(tr("内容・更新状況の確認が必要"), Tone.attention, it) }
            return when (source.evidence) {
                Evidence.matched ->
                    StatusPresentation(tr("元PDFの一致を確認"), Tone.good, tr("行事内容の正確さを保証する判定ではありません。"))
                Evidence.differs ->
                    StatusPresentation(tr("更新待ち"), Tone.attention, source.message, DataUpdateState.updateWaiting)
                Evidence.checking -> StatusPresentation(tr("元PDFを確認中"), Tone.checking)
                Evidence.unknown -> StatusPresentation(tr("元PDFは未確認"), Tone.unknown, source.message)
            }
        }
    }
}

/** The device's network path. It says nothing about whether a service answers, and no request is sent only to find out. */
enum class NetworkPathState { satisfied, unsatisfied, requiresConnection }

/** The sentence shown where a source that can change the day is missing, so only the regular timetable is shown. */
object ReferenceTimetableNotice {
    enum class Source { schoolEvents, specialSchedules }

    /** The saved source could not be read. */
    fun unavailable(source: Source): String = when (source) {
        Source.schoolEvents -> tr("学校行事を確認できないため、通常の時間割を表示しています。")
        Source.specialSchedules -> tr("試験・返却資料を確認できないため、通常の時間割を表示しています。")
    }

    /** The saved source is still being read. */
    fun checking(source: Source): String = when (source) {
        Source.schoolEvents -> tr("学校行事を確認中のため、通常の時間割を表示しています。")
        Source.specialSchedules -> tr("試験・返却資料を確認中のため、通常の時間割を表示しています。")
    }
}
