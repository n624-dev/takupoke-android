package jp.n624.takupoke.android.shell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** A scrolling page of [Section]s (iOS: `List`/`Form`). Long lists use their own LazyColumn in a [ScreenScaffold]. */
@Composable
fun FormScreen(
    title: String,
    modifier: Modifier = Modifier,
    close: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) = ScreenScaffold(title, modifier, close, actions) { padding -> FormContent(Modifier.padding(padding), content) }

/** The scrolling part of [FormScreen], for sheets. The width is limited on tablets. */
@Composable
fun FormContent(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Box(modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
            content = content,
        )
    }
}

/** A titled group of rows. [header] and [footer] are displayed text. */
@Composable
fun Section(
    header: String? = null,
    modifier: Modifier = Modifier,
    footer: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (header != null) {
            Text(
                header,
                Modifier.padding(horizontal = 16.dp).semantics { heading() },
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), content = content)
        }
        if (footer != null) {
            Text(
                footer,
                Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private val rowPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)

/** Any content with the spacing of a list row. */
@Composable
fun ListRow(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) = Column(
    modifier.fillMaxWidth().padding(rowPadding),
    verticalArrangement = Arrangement.spacedBy(4.dp),
    content = content,
)

@Composable
private fun TitleValueRow(
    title: String,
    value: String?,
    modifier: Modifier,
    detail: String? = null,
    trailing: @Composable () -> Unit = {},
) = Row(
    modifier.fillMaxWidth().heightIn(min = 48.dp).padding(rowPadding),
    horizontalArrangement = Arrangement.spacedBy(12.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) {
        Text(title)
        if (detail != null) {
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (value != null) {
        Text(value, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.End)
    }
    trailing()
}

@Composable
fun LabeledContent(title: String, value: String, modifier: Modifier = Modifier) =
    TitleValueRow(title, value, modifier.semantics(mergeDescendants = true) {})

/** Opens another screen: call `LocalNavigator.current.push` in [onClick]. */
@Composable
fun NavigationRow(
    title: String,
    modifier: Modifier = Modifier,
    value: String? = null,
    detail: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) = TitleValueRow(title, value, modifier.alpha(if (enabled) 1f else 0.5f).clickable(enabled, role = Role.Button, onClick = onClick), detail) {
    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
}

/** An action of the list; [destructive] is shown in the error colour. */
@Composable
fun ButtonRow(
    title: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
    onClick: () -> Unit,
) = Text(
    title,
    modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.5f).clickable(enabled, role = Role.Button, onClick = onClick)
        .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 12.dp),
    color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
)

@Composable
fun ToggleRow(
    title: String,
    checked: Boolean,
    modifier: Modifier = Modifier,
    detail: String? = null,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) = TitleValueRow(
    title,
    null,
    modifier.alpha(if (enabled) 1f else 0.5f).toggleable(checked, enabled, Role.Switch, onValueChange = onChange),
    detail,
) { Switch(checked, onCheckedChange = null, enabled = enabled) }

/** A menu of one choice (iOS: `Picker` with the menu style). [label] gives the displayed text of an option. */
@Composable
fun <T> PickerRow(
    title: String,
    options: List<T>,
    selected: T,
    label: (T) -> String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onSelect: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val current = selected
    Box(modifier.fillMaxWidth()) {
        TitleValueRow(
            title,
            label(selected),
            Modifier.alpha(if (enabled) 1f else 0.5f).clickable(enabled, role = Role.DropdownList) { expanded = true },
        ) { Icon(Icons.Default.ArrowDropDown, contentDescription = null) }
        Box(Modifier.align(Alignment.BottomEnd)) {
            DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                options.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(label(option)) },
                        onClick = {
                            expanded = false
                            onSelect(option)
                        },
                        modifier = Modifier.semantics { this.selected = option == current },
                        trailingIcon = { if (option == selected) Icon(Icons.Default.Check, contentDescription = null) },
                    )
                }
            }
        }
    }
}

@Composable
fun DisclosureGroup(
    title: String,
    modifier: Modifier = Modifier,
    initiallyExpanded: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    Column(modifier.fillMaxWidth()) {
        TitleValueRow(
            title,
            null,
            Modifier.clickable(role = Role.Button) { expanded = !expanded }.semantics {
                // TalkBack announces "expanded" or "collapsed" from the available action.
                if (expanded) collapse { expanded = false; true } else expand { expanded = true; true }
            },
        ) {
            Icon(
                if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                contentDescription = null,
                tint = LocalContentColor.current,
            )
        }
        AnimatedVisibility(expanded) { Column(Modifier.fillMaxWidth(), content = content) }
    }
}
