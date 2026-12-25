package jp.n624.takupoke.core.status

import jp.n624.takupoke.core.l10n.tr

enum class DataUpdateState {
    UNUSED, UNCONFIRMED, CHECKING, CONFIRMED, UPDATE_AVAILABLE, UPDATE_WAITING, FAILED, UNAVAILABLE;

    companion object {
        fun withoutLocalData(checking: Boolean, failed: Boolean): DataUpdateState = when {
            checking -> CHECKING
            failed -> UNAVAILABLE
            else -> UNUSED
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
    enum class Tone { GOOD, CHECKING, NEUTRAL, UNKNOWN, ATTENTION, UNAVAILABLE }

    val needsAttention: Boolean get() = tone == Tone.ATTENTION || tone == Tone.UNAVAILABLE

    fun omittingRepeatedDetail(message: String?): StatusPresentation =
        if (message != null && detail == message) copy(detail = null) else this

    companion object {
        fun summary(values: List<StatusPresentation>, checking: Boolean = false, paused: Boolean = false): StatusPresentation {
            val attention = values.filter { it.needsAttention }
            if (attention.isNotEmpty()) {
                if (attention.all { it.updateState == DataUpdateState.UPDATE_WAITING }) {
                    return StatusPresentation(
                        tr("更新待ち"), Tone.ATTENTION, attention.first().detail, DataUpdateState.UPDATE_WAITING,
                    )
                }
                return StatusPresentation(
                    tr("要確認 %lld件", attention.size), Tone.ATTENTION,
                    if (checking) tr("更新状況も確認しています。") else tr("詳しい状態と対処方法を確認できます。"),
                )
            }
            return when {
                checking || values.any { it.tone == Tone.CHECKING } -> StatusPresentation(tr("確認中"), Tone.CHECKING)
                paused -> StatusPresentation(tr("自動確認を一時停止中"), Tone.NEUTRAL, tr("次にアプリを開き直すと再開します。"))
                values.isEmpty() || values.any { it.tone == Tone.UNKNOWN } ->
                    StatusPresentation(tr("未確認の項目があります"), Tone.UNKNOWN)
                values.any { it.tone == Tone.NEUTRAL } -> StatusPresentation(tr("各項目の状態を確認できます"), Tone.NEUTRAL)
                else -> StatusPresentation(tr("確認した項目は正常です"), Tone.GOOD)
            }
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
            val checking = values.any { it.state == DataUpdateState.CHECKING }
            val checkingDetail = if (checking) tr("他のデータの更新を確認中です。") else null
            val unavailable = issues.filter { it.state == DataUpdateState.UNAVAILABLE }
            if (unavailable.isNotEmpty()) {
                val title = if (unavailable.size == 1) tr("%@を利用できません", unavailable[0].title)
                else tr("%lld件のデータを利用できません", unavailable.size)
                return StatusPresentation(title, Tone.UNAVAILABLE, checkingDetail)
            }
            if (issues.size > 1) return StatusPresentation(tr("要確認 %lld件", issues.size), Tone.ATTENTION, checkingDetail)
            issues.firstOrNull()?.let { issue ->
                return when (issue.state) {
                    DataUpdateState.UPDATE_WAITING -> StatusPresentation(
                        tr("更新待ち"), Tone.ATTENTION, tr("%@は配信元の更新待ちです。", issue.title), DataUpdateState.UPDATE_WAITING,
                    )
                    DataUpdateState.UPDATE_AVAILABLE -> StatusPresentation(tr("%@に更新があります", issue.title), Tone.ATTENTION)
                    else -> StatusPresentation(tr("%@の更新を確認できません", issue.title), Tone.ATTENTION)
                }
            }
            if (checking) return StatusPresentation(tr("更新を確認中"), Tone.CHECKING)
            val unknown = values.filter { it.state == DataUpdateState.UNCONFIRMED }
            if (unknown.isNotEmpty()) {
                val title = if (unknown.size == 1) tr("%@の更新が未確認", unknown[0].title)
                else tr("%lld件のデータの更新が未確認", unknown.size)
                return StatusPresentation(title, Tone.UNKNOWN)
            }
            if (values.any { it.state == DataUpdateState.CONFIRMED }) return StatusPresentation(tr("更新確認済み"), Tone.GOOD)
            return StatusPresentation(tr("データを設定してください"), Tone.NEUTRAL)
        }

        private val issueStates = setOf(
            DataUpdateState.UNAVAILABLE, DataUpdateState.FAILED, DataUpdateState.UPDATE_AVAILABLE, DataUpdateState.UPDATE_WAITING,
        )

        fun network(path: NetworkPathState?): StatusPresentation {
            val detail = tr("端末の接続状況です。APIの応答を保証するものではありません。")
            return when (path) {
                NetworkPathState.SATISFIED -> StatusPresentation(tr("ネットワーク接続あり"), Tone.GOOD, detail)
                NetworkPathState.UNSATISFIED -> StatusPresentation(tr("ネットワーク接続なし"), Tone.UNAVAILABLE, detail)
                NetworkPathState.REQUIRES_CONNECTION -> StatusPresentation(tr("接続の確立が必要"), Tone.ATTENTION, detail)
                null -> StatusPresentation(tr("未確認"), Tone.UNKNOWN)
            }
        }

        /** The Timetable Files screen's automatic checks. A pause the user chose is not a fault. */
        fun automaticFileChecks(materialsPaused: Boolean, specialsPaused: Boolean): StatusPresentation = when {
            !materialsPaused && !specialsPaused -> StatusPresentation(tr("有効"), Tone.GOOD)
            materialsPaused && specialsPaused -> StatusPresentation(tr("一時停止中"), Tone.NEUTRAL)
            else -> StatusPresentation(tr("一部一時停止中"), Tone.NEUTRAL)
        }
    }
}

/** The device's network path. It says nothing about whether a service answers, and no request is sent only to find out. */
enum class NetworkPathState { SATISFIED, UNSATISFIED, REQUIRES_CONNECTION }

/** The sentence shown where a source that can change the day is missing, so only the regular timetable is shown. */
object ReferenceTimetableNotice {
    enum class Source { SCHOOL_EVENTS, SPECIAL_SCHEDULES }

    /** The saved source could not be read. */
    fun unavailable(source: Source): String = when (source) {
        Source.SCHOOL_EVENTS -> tr("学校行事を確認できないため、通常の時間割を表示しています。")
        Source.SPECIAL_SCHEDULES -> tr("試験・返却資料を確認できないため、通常の時間割を表示しています。")
    }

    /** The saved source is still being read. */
    fun checking(source: Source): String = when (source) {
        Source.SCHOOL_EVENTS -> tr("学校行事を確認中のため、通常の時間割を表示しています。")
        Source.SPECIAL_SCHEDULES -> tr("試験・返却資料を確認中のため、通常の時間割を表示しています。")
    }
}
