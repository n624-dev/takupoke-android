package jp.n624.takupoke.android.shell

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import jp.n624.takupoke.core.l10n.tr

/** [title] is displayed text: pass `tr("読み込み中⋯")`. */
@Composable
fun LoadingRow(title: String, modifier: Modifier = Modifier, cancel: (() -> Unit)? = null) {
    Column(
        modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            Modifier.semantics(mergeDescendants = true) {},
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            Text(title, textAlign = TextAlign.Center)
        }
        if (cancel != null) TextButton(onClick = cancel) { Text(tr("中止")) }
    }
}

/** A warning of one or more lines. [message] is displayed text. */
@Composable
fun InlineWarning(message: String, modifier: Modifier = Modifier) {
    val color = LocalStatusColors.current.warning
    Row(modifier.semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(Icons.Default.Warning, contentDescription = null, Modifier.size(20.dp), tint = color)
        Text(message, color = color, style = MaterialTheme.typography.bodyMedium)
    }
}
