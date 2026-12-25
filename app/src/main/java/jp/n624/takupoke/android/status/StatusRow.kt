package jp.n624.takupoke.android.status

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import java.time.Instant
import jp.n624.takupoke.android.shell.LocalStatusColors
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.status.StatusPresentation
import jp.n624.takupoke.core.status.StatusPresentation.Tone

val StatusPresentation.color: Color
    @Composable @ReadOnlyComposable get() = when (tone) {
        Tone.good -> LocalStatusColors.current.success
        Tone.checking -> MaterialTheme.colorScheme.primary
        Tone.neutral, Tone.unknown -> MaterialTheme.colorScheme.onSurfaceVariant
        Tone.attention -> LocalStatusColors.current.warning
        Tone.unavailable -> MaterialTheme.colorScheme.error
    }

/** Every tone has its own symbol, so the state does not depend on the color. */
val StatusPresentation.symbol: ImageVector
    get() = when (tone) {
        Tone.good -> Icons.Outlined.CheckCircle
        Tone.checking -> Icons.Default.Refresh
        Tone.neutral -> minusCircle
        Tone.unknown -> questionCircle
        Tone.attention -> Icons.Default.Warning
        Tone.unavailable -> crossCircle
    }

@Composable
fun StatusIcon(status: StatusPresentation, modifier: Modifier = Modifier, contentDescription: String? = null) =
    Icon(status.symbol, contentDescription, modifier.size(20.dp), tint = status.color)

@Composable
fun StatusLabel(value: StatusPresentation, modifier: Modifier = Modifier, style: TextStyle = MaterialTheme.typography.bodyMedium) {
    Row(modifier.semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StatusIcon(value)
        Text(value.title, color = value.color, style = style)
    }
}

/**
 * The state of one item. With [onClick] the row opens the item's detail screen. The status screen
 * lists states only ([showsDetail] false); causes and dates are on each item's detail screen.
 */
@Composable
fun StatusRow(
    title: String,
    status: StatusPresentation,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    date: Instant? = null,
    dateLabel: String = tr("最終確認"),
    showsDetail: Boolean = true,
    onClick: (() -> Unit)? = null,
) {
    val action = if (onClick == null) Modifier.semantics(mergeDescendants = true) {}
    else Modifier.clickable(role = Role.Button, onClick = onClick)
    Row(
        modifier.fillMaxWidth().then(action).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (subtitle != null) SecondaryText(subtitle, style = MaterialTheme.typography.bodyMedium)
            StatusLabel(status)
            status.detail?.takeIf { showsDetail }?.let { SecondaryText(it) }
            if (date != null) SecondaryText(tr("%@：%@", dateLabel, JapaneseDateDisplay.dateTime(date)))
        }
        if (onClick != null) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
    }
}

@Composable
internal fun SecondaryText(text: String, modifier: Modifier = Modifier, style: TextStyle = MaterialTheme.typography.bodySmall) =
    Text(text, modifier, color = MaterialTheme.colorScheme.onSurfaceVariant, style = style)

private fun circled(name: String, mark: PathBuilder.() -> Unit): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round) {
            moveTo(21f, 12f)
            arcToRelative(9f, 9f, 0f, true, true, -18f, 0f)
            arcToRelative(9f, 9f, 0f, true, true, 18f, 0f)
            mark()
        }
    }.build()

private val minusCircle = circled("MinusCircle") {
    moveTo(8f, 12f)
    lineTo(16f, 12f)
}

private val crossCircle = circled("CrossCircle") {
    moveTo(9f, 9f)
    lineTo(15f, 15f)
    moveTo(15f, 9f)
    lineTo(9f, 15f)
}

private val questionCircle = circled("QuestionCircle") {
    moveTo(9.5f, 9.5f)
    curveTo(9.5f, 6.2f, 14.5f, 6.2f, 14.5f, 9.5f)
    curveTo(14.5f, 11.5f, 12f, 11.5f, 12f, 13.5f)
    moveTo(12f, 16.8f)
    lineTo(12f, 16.9f)
}
