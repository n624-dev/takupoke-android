package jp.n624.takupoke.core.home

import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.changes.changeKind
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock

/** The texts of one lesson row of Home. */
class HomeLessonText(block: GridBlock, private val names: TimetableLessonNames) {
    private val content = block.content
    val change: ScheduleChange? = (content as? GridBlock.Content.Change)?.change
    val kind: String? = change?.let { TimetableDisplayText.changeKind(it) }

    /** The change is a kept result of an earlier workbook. */
    val isPrevious: Boolean get() = change?.retainedFrom != null

    /** Exam documents print whole names that are not split for cells. */
    private val usesRawMetadata = content is GridBlock.Content.Special

    /** Null for a cancelled lesson, whose row shows no subject. */
    val subject: String?
        get() {
            if (change?.isCancellation == true) return null
            val source = names.detailSubject.ifEmpty { tr("変更を確認") }
            val text = if (usesRawMetadata) printed(source) else TimetableDisplayText.continuous(source)
            return TimetableDisplayText.cellSubject(text)
        }

    private val teacher: String
        get() = when {
            content is GridBlock.Content.Normal -> TimetableDisplayText.continuous(names.cellTeacher)
            usesRawMetadata -> printed(names.teacher)
            else -> printed(names.cellTeacher)
        }

    private val room: String get() = TimetableDisplayText.continuous(if (usesRawMetadata) names.room else names.cellRoom)

    val metadata: String get() = listOf(teacher, room).filter { it.isNotEmpty() }.joinToString("・")

    private fun printed(value: String) = TimetableDisplayText.cardLine(TimetableDisplayText.kana(value))
}
