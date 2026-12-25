package jp.n624.takupoke.core.changes

import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.special.TimetableDisplayText

/** The workbook's kind name; empty for a 「-」 row, which has no classification. */
fun TimetableDisplayText.changeKind(change: ScheduleChange): String = when (change.kind) {
    ScheduleChange.Kind.cancellation -> tr("休講")
    ScheduleChange.Kind.makeup -> tr("補講")
    ScheduleChange.Kind.change -> tr("変更")
    ScheduleChange.Kind.roomChange -> tr("教室変更")
    ScheduleChange.Kind.unclassified -> ""
}

fun TimetableDisplayText.changeDate(change: ScheduleChange): String {
    val day = SchoolDate(iso8601 = change.changeDate) ?: try {
        SchoolDate(iso8601 = ChangeNormalizer.date(change.changeDate, defaultYear = null))
    } catch (_: ChangeParseError) {
        null
    }
    return day?.let { JapaneseDateDisplay.full(it) } ?: tr("月日を確認")
}

fun TimetableDisplayText.changePeriod(change: ScheduleChange): String {
    if (change.period.trimSpaces().isEmpty() && change.retainedPeriods.isNullOrEmpty()) return tr("記載なし")
    val periods = change.detailPeriods
    return if (periods != null && JapaneseDateDisplay.isEnglish(JapaneseDateDisplay.locale)) periodListLabel(periods) else change.displayPeriod
}
