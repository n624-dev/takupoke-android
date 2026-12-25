package jp.n624.takupoke.core.status

import jp.n624.takupoke.core.l10n.tr

enum class DataUpdateState {
    unused, unconfirmed, checking, confirmed, updateAvailable, updateWaiting, failed, unavailable;

    companion object {
        fun withoutLocalData(checking: Boolean, failed: Boolean): DataUpdateState = when {
            checking -> DataUpdateState.checking
            failed -> unavailable
            else -> unused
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
