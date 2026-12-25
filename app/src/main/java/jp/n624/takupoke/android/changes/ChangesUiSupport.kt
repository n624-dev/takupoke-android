package jp.n624.takupoke.android.changes

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import jp.n624.takupoke.core.l10n.tr

private val rowPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)
internal val rowModifier: Modifier = Modifier.fillMaxWidth().padding(rowPadding)

internal val rowSetSaver = listSaver<Set<Int>, Int>(save = { it.toList() }, restore = { it.toSet() })

/** A pushed screen with its title, a way back and a scrolling list. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DetailPage(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    listTag: String? = null,
    navigationIcon: @Composable () -> Unit = { BackButton(onBack) },
    actions: @Composable RowScope.() -> Unit = {},
    content: LazyListScope.() -> Unit,
) {
    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text(title, Modifier.semantics { heading() }, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                navigationIcon = navigationIcon,
                actions = actions,
            )
        },
    ) { padding ->
        LazyColumn(
            Modifier.padding(padding).imePadding().fillMaxSize().then(listTag?.let { Modifier.testTag(it) } ?: Modifier),
            contentPadding = PaddingValues(bottom = 24.dp),
            content = content,
        )
    }
}

@Composable
internal fun BackButton(onBack: () -> Unit) {
    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = tr("戻る")) }
}

/** A headed group of rows. A null header keeps only the separation. */
internal fun LazyListScope.section(header: String? = null, tag: String? = null, content: @Composable ColumnScope.() -> Unit) {
    item {
        Column(Modifier.fillMaxWidth()) {
            SectionHeader(header, tag)
            content()
        }
    }
}

/** A section that is itself one lazy item. */
@Composable
internal fun SectionBlock(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        SectionHeader(null, null)
        content()
    }
}

/** The header alone, for a section whose rows are separate lazy items. */
internal fun LazyListScope.sectionHeader(header: String) {
    item { SectionHeader(header, null) }
}

@Composable
private fun SectionHeader(header: String?, tag: String?) {
    HorizontalDivider(Modifier.padding(top = 8.dp, bottom = 4.dp))
    if (header == null) return
    Text(
        header,
        Modifier.padding(rowPadding).semantics { heading() }.then(tag?.let { Modifier.testTag(it) } ?: Modifier),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
    )
}

/** Gives a component without its own list margins the margins of the other rows. */
@Composable
internal fun ListRow(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth().padding(rowPadding), content = content)
}

@Composable
internal fun BodyText(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.fillMaxWidth().padding(rowPadding))
}

@Composable
internal fun SecondaryText(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier.fillMaxWidth().padding(rowPadding),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun SelectableText(text: String) {
    SelectionContainer { BodyText(text) }
}

/** A name and its value, read as one element. A long value moves below its name. */
@Composable
internal fun LabeledContent(title: String, value: String, modifier: Modifier = Modifier) {
    FlowRow(
        modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(rowPadding),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(title, Modifier.padding(end = 12.dp))
        Text(value, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun ActionRow(
    title: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
    accessibilityLabel: String? = null,
    onClick: () -> Unit,
) {
    TextButton(
        onClick,
        modifier.padding(horizontal = 4.dp).semantics { accessibilityLabel?.let { contentDescription = it } },
        enabled = enabled,
    ) {
        Text(title, color = if (destructive && enabled) MaterialTheme.colorScheme.error else Color.Unspecified)
    }
}

/** A row that opens another page. */
@Composable
internal fun NavigationRow(
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Row(
        modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp).padding(rowPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp), content = content)
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun NavigationRow(title: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    NavigationRow(modifier, enabled, onClick) {
        val color = MaterialTheme.colorScheme.onSurface
        Text(title, color = if (enabled) color else color.copy(alpha = 0.38f))
    }
}

@Composable
internal fun DisclosureGroup(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    DisclosureGroup(title, expanded, { expanded = it }, modifier, content)
}

@Composable
internal fun DisclosureGroup(
    title: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val state = if (expanded) tr("展開済み") else tr("折りたたみ")
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier.fillMaxWidth().clickable(role = Role.Button) { onExpandedChange(!expanded) }
                .semantics { stateDescription = state }.heightIn(min = 48.dp).padding(rowPadding),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, Modifier.weight(1f))
            Icon(if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown, null)
        }
        if (expanded) Column(Modifier.padding(start = 8.dp), content = content)
    }
}

/** A single choice shown as a row that opens a menu. */
@Composable
internal fun <T> MenuPicker(label: String, options: List<Pair<T, String>>, selected: T, modifier: Modifier = Modifier, onSelect: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.DropdownList) { open = true }.heightIn(min = 48.dp).padding(rowPadding),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, Modifier.padding(end = 12.dp))
            Text(options.firstOrNull { it.first == selected }?.second.orEmpty(), color = MaterialTheme.colorScheme.primary)
        }
        DropdownMenu(open, { open = false }) {
            options.forEach { (value, title) ->
                DropdownMenuItem(text = { Text(title) }, onClick = { open = false; onSelect(value) })
            }
        }
    }
}

@Composable
internal fun ToggleRow(title: String, checked: Boolean, modifier: Modifier = Modifier, onChange: (Boolean) -> Unit) {
    Row(
        modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange)
            .heightIn(min = 48.dp).padding(rowPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f))
        Switch(checked, null)
    }
}
