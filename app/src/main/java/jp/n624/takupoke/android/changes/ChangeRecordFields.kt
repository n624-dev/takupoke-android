package jp.n624.takupoke.android.changes

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import jp.n624.takupoke.android.shell.DisclosureGroup
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.LabeledContent
import jp.n624.takupoke.core.changes.ChangeUnresolvedTargets
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.changes.changeDate
import jp.n624.takupoke.core.changes.changePeriod
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.ChangePresentation
import jp.n624.takupoke.core.special.TimetableDisplayText

@Composable
fun ChangePendingWarning(targets: List<ChangeUnresolvedTargets>, accessibilityID: String) {
    if (targets.isNotEmpty()) InlineWarning(changePendingMessage(targets), Modifier.testTag(accessibilityID))
}

fun changePendingMessage(targets: List<ChangeUnresolvedTargets>): String {
    val separator = if (JapaneseDateDisplay.isEnglish(JapaneseDateDisplay.locale)) " · " else "、"
    return tr("時間割変更の対象を確認中です。%@。", targets.map { it.scope.label }.distinct().sorted().joinToString(separator))
}

@Composable
fun ChangeAllTargetFields(targets: ScheduleChange.AllTargets) {
    val pending = targets.pending
    LabeledContent(
        tr(if (pending == null) "「全」の対象" else "「全」の確定済み対象"),
        TimetableDisplayText.classNames(targets.classes),
    )
    if (pending != null) LabeledContent(tr("確認待ち"), pending.label)
}

@Composable
fun ChangeRecordFields(record: ScheduleChange, names: ChangePresentation) {
    val allTargets = record.allTargets
    val explicitTargets = record.explicitTargets
    Column {
        LabeledContent(tr("日付"), TimetableDisplayText.changeDate(record))
        LabeledContent(tr("クラス"), TimetableDisplayText.className(record.displayClassName))
        if (allTargets != null) {
            ChangeAllTargetFields(allTargets)
        } else if (explicitTargets != null) {
            LabeledContent(tr("元のファイルの行の対象クラス"), TimetableDisplayText.classNames(explicitTargets))
        }
        Field(tr("時限"), if (record.period.isEmpty()) "" else TimetableDisplayText.changePeriod(record))
        Field(tr("変更前"), names.before.detailSubject)
        Field(tr("変更前の教員"), names.before.detailTeacher)
        Field(tr("変更前の教室"), names.before.detailRoom)
        Field(tr("変更後"), names.after.detailSubject)
        Field(tr("変更後の教員"), names.after.detailTeacher)
        Field(tr("変更後の教室"), names.after.detailRoom)
        Field(tr("備考"), record.note)
        DisclosureGroup(tr("元の記載")) {
            if (record.beforeSubject.isNotEmpty()) LabeledContent(tr("変更前"), record.beforeSubject)
            if (record.afterSubject.isNotEmpty()) LabeledContent(tr("変更後"), record.afterSubject)
            if (record.rawText.isNotEmpty()) SelectableText(record.originalForDisplay)
        }
    }
}

@Composable
private fun Field(title: String, value: String) {
    if (value.isNotEmpty()) LabeledContent(title, TimetableDisplayText.kana(value))
}
