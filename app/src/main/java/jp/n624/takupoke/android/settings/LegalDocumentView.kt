package jp.n624.takupoke.android.settings

import android.content.Context
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.io.IOException
import jp.n624.takupoke.android.shell.FormScreen
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.core.l10n.tr

@Suppress("EnumEntryName")
enum class LegalDocument {
    terms, privacy;

    val title: String get() = if (this == terms) tr("利用規約") else tr("プライバシーポリシー")
}

/** The bundled document; its text stays Japanese in every display language, as on iOS. */
@Composable
fun LegalDocumentView(document: LegalDocument) {
    val context = LocalContext.current
    val paragraphs = remember(document) {
        assetText(context, "${document.name}.txt")?.split("\n\n")?.map(String::trim)?.filter(String::isNotEmpty)
    }
    FormScreen(document.title) {
        if (paragraphs == null) {
            InlineWarning(tr("文書を読み込めませんでした。"))
        } else {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) { paragraphs.forEach { Paragraph(it) } }
            }
        }
    }
}

@Composable
private fun Paragraph(text: String) {
    if (text.startsWith("## ")) {
        Text(
            text.removePrefix("## "),
            Modifier.padding(top = 8.dp).semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
        )
    } else {
        Text(text, style = MaterialTheme.typography.bodyLarge)
    }
}

internal fun assetText(context: Context, name: String): String? = try {
    context.assets.open(name).bufferedReader().use { it.readText() }
} catch (_: IOException) {
    null
}
