package jp.n624.takupoke.android.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import jp.n624.takupoke.android.shell.LocalMainColor
import jp.n624.takupoke.android.shell.LocalStatusColors
import jp.n624.takupoke.android.shell.displayColor
import jp.n624.takupoke.core.home.HomeLessonText
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock

/** One lesson of today; a tap opens its details. */
@Composable
fun HomeLessonRow(
    block: GridBlock,
    time: String?,
    names: TimetableLessonNames,
    inProgress: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val text = HomeLessonText(block, names)
    val label = TimetableDisplayText.lessonAccessibilityLabel(names, time, text.kind, text.isPrevious, inProgress)
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier.fillMaxWidth()
            .clickable(onClickLabel = tr("授業詳細を開きます"), role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) { contentDescription = label }
            .testTag("home-lesson-row")
            .heightIn(min = 56.dp).height(IntrinsicSize.Min).padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val mark = if (inProgress) {
            Modifier.background(LocalMainColor.current.displayColor(), RoundedCornerShape(2.dp)).testTag("home-lesson-in-progress")
        } else {
            Modifier
        }
        Box(Modifier.width(3.dp).fillMaxHeight().then(mark))
        Text(
            time?.let(TimetableDisplayText::periodTime) ?: tr("時刻未確認"),
            Modifier.widthIn(min = 56.dp),
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            textAlign = TextAlign.Center,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            LessonLabels(text, inProgress)
            text.subject?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
            if (text.metadata.isNotEmpty()) Text(text.metadata, style = MaterialTheme.typography.bodyMedium, color = secondary)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = secondary)
    }
}

/** 「休講」「補講」「変更」, 「前回結果」 and 「授業中」; they wrap with large text. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LessonLabels(text: HomeLessonText, inProgress: Boolean) {
    val style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
    val kind = text.kind.orEmpty()
    if (kind.isEmpty() && !inProgress) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (kind.isNotEmpty()) {
            val color = LocalStatusColors.current.warning
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Refresh, contentDescription = null, Modifier.size(14.dp), tint = color)
                Text(kind, color = color, style = style)
            }
            if (text.isPrevious) Text(tr("前回結果"), color = MaterialTheme.colorScheme.onSurfaceVariant, style = style)
        }
        if (inProgress) Text(tr("授業中"), color = MaterialTheme.colorScheme.primary, style = style)
    }
}
