package jp.n624.takupoke.android.pdf

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import jp.n624.takupoke.android.shell.DisclosureGroup
import jp.n624.takupoke.android.shell.FormScreen
import jp.n624.takupoke.android.shell.LabeledContent
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.pdf.PDFDisplayText
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.special.TimetableLessonNames

/** One lesson of a saved timetable. [names] are its names after the user's name data was applied. */
@Composable
fun PDFLessonDetail(lesson: PDFLesson, names: TimetableLessonNames) {
    FormScreen(tr("授業詳細")) {
        Section {
            ListRow { Text(PDFDisplayText.continuous(names.detailSubject), style = MaterialTheme.typography.titleLarge) }
            LabeledContent(tr("クラス"), TimetableDisplayText.className(lesson.className))
            LabeledContent(tr("時限"), tr("%lld限", lesson.period))
            LabeledContent(tr("教員"), written(names.detailTeacher))
            LabeledContent(tr("教室"), written(names.detailRoom))
        }
        Section(tr("PDFの記載名")) {
            LabeledContent(tr("科目"), PDFDisplayText.continuous(lesson.names.subject))
            LabeledContent(tr("教員"), written(lesson.names.teacher))
            LabeledContent(tr("教室"), written(lesson.names.room))
        }
        Section {
            DisclosureGroup(tr("元のセルの記載")) {
                ListRow { SelectionContainer { Text(PDFDisplayText.continuous(lesson.sourceText)) } }
            }
        }
    }
}

private fun written(value: String) = if (value.isEmpty()) tr("記載なし") else PDFDisplayText.continuous(value)
