package jp.n624.takupoke.android.timetable

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import jp.n624.takupoke.android.shell.FormContent
import jp.n624.takupoke.android.shell.FormScreen
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.PickerRow
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.android.shell.ToggleRow
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.timetable.ArtElective
import jp.n624.takupoke.core.timetable.TimetableSchedule

/**
 * The timetable's own class and, for the first year, an additional one, joined with `|` in [value].
 * In [setupMode] it is a page of the initial setup, which has its own title bar.
 */
@Composable
fun TimetablePrimaryClassSelection(classes: List<String>, value: String, onValue: (String) -> Unit, setupMode: Boolean = false) {
    val preferences = LocalApplicationData.current.preferences
    val setting = preferences.timetableInternationalStudent
    val art by preferences.timetableArtElective.flow.collectAsState()
    val international by setting.flow.collectAsState()
    val fields = @Composable {
        if (setupMode) {
            Section(tr("クラスを選ぶ")) { ListRow { Text(tr("時間割に表示するクラスを選びます。1年生は追加クラスも選べます。")) } }
        }
        PrimaryClassFields(classes, value, onValue, international) { setting.value = it }
        if (decodeClasses(value).any { ArtElective.applies(it) }) {
            Section(footer = tr("選ぶと、ほかの選択科目だけの授業・試験・返却・変更を表示しません。未選択ではすべて表示します。")) {
                PickerRow(
                    tr("芸術の選択科目"), listOf<ArtElective?>(null) + ArtElective.entries, ArtElective.fromRawValue(art),
                    label = { tr(it?.rawValue ?: "未選択") },
                    modifier = Modifier.testTag("art-elective"),
                ) { preferences.timetableArtElective.value = it?.rawValue.orEmpty() }
            }
        }
    }
    if (setupMode) FormContent { fields() } else FormScreen(tr("クラス")) { fields() }
}

@Composable
internal fun PrimaryClassFields(
    classes: List<String>,
    value: String,
    onValue: (String) -> Unit,
    international: Boolean,
    onInternational: (Boolean) -> Unit,
) = Section {
    val selected = value.split("|").filter { it.isNotEmpty() }
    val primary = selected.firstOrNull().orEmpty()
    val additional = selected.getOrNull(1).orEmpty()
    val candidates = classes.filter { TimetableSchedule.compatibleAdditionalClass(it, primary) }
    PickerRow(
        tr("クラス"), options(classes, primary), primary,
        label = { classLabel(it, classes, none = tr("クラスを選択")) },
        modifier = Modifier.testTag("class-primary"),
    ) { onValue(it) }
    PickerRow(
        tr("追加クラス（1年生のみ・任意）"), options(candidates, additional), additional,
        label = { classLabel(it, candidates, none = tr("追加なし")) },
        modifier = Modifier.testTag("class-additional"),
        enabled = candidates.isNotEmpty() || additional.isNotEmpty(),
    ) { onValue(if (it.isEmpty()) primary else "$primary|$it") }
    ToggleRow(tr("留学生向けの授業も表示"), international, Modifier.testTag("class-international"), onChange = onInternational)
}

/** "None", a saved class that the current material no longer has, and the available ones. */
private fun options(classes: List<String>, saved: String): List<String> =
    listOf("") + listOf(saved).filter { it.isNotEmpty() && it !in classes } + classes

private fun classLabel(name: String, classes: List<String>, none: String): String = when {
    name.isEmpty() -> none
    name in classes -> TimetableDisplayText.className(name)
    else -> tr("%@（保存済み・現在の資料に該当なし）", TimetableDisplayText.className(name))
}

internal const val MAXIMUM_CHANGE_CLASSES = 30

/** The classes as one group per year; classes without a year (the advanced course) come last. */
internal fun classGroups(classes: List<String>): List<Pair<Int?, List<String>>> =
    classes.groupBy { it.substringBefore("_").toIntOrNull() }.toList()
        .sortedBy { it.first ?: Int.MAX_VALUE }
        .map { (year, names) -> year to names.sorted() }

/** Clears a fully selected group, otherwise adds its classes up to the limit. */
internal fun togglingGroup(selected: Set<String>, group: List<String>): Set<String> {
    if (selected.containsAll(group)) return selected - group.toSet()
    val next = selected.toMutableSet()
    for (name in group) if (next.size < MAXIMUM_CHANGE_CLASSES) next += name
    return next
}

/** The classes of the changes list. Nothing is saved before 「適用」. */
@Composable
fun TimetableChangeClassSelection(classes: List<String>, value: String, onValue: (String) -> Unit) {
    val navigator = LocalNavigator.current
    var draft by rememberSaveable { mutableStateOf(value) }
    val selected = decodeClasses(draft).toSet()
    fun select(next: Set<String>) {
        draft = next.sorted().joinToString("|")
    }
    FormScreen(
        tr("変更一覧のクラス"),
        actions = {
            TextButton(
                onClick = {
                    onValue(draft)
                    navigator.pop()
                },
                Modifier.testTag("change-class-apply"),
                enabled = selected.isNotEmpty(),
            ) { Text(tr("適用")) }
        },
    ) {
        Text(
            tr("%lldクラス選択中（上限30クラス）", selected.size),
            Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        classGroups(classes).forEach { (year, names) -> ClassGroup(year, names, selected, ::select) }
        val unavailable = (selected - classes.toSet()).sorted()
        if (unavailable.isNotEmpty()) {
            Section(tr("保存済み・現在の資料に該当なし")) {
                unavailable.forEach { name ->
                    ToggleRow(TimetableDisplayText.className(name), true, Modifier.testTag("change-class-$name")) { select(selected - name) }
                }
            }
        }
    }
}

@Composable
private fun ClassGroup(year: Int?, names: List<String>, selected: Set<String>, select: (Set<String>) -> Unit) = Section {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            if (year == null) tr("専攻科") else tr("%lld年", year),
            Modifier.weight(1f).semantics { heading() },
            style = MaterialTheme.typography.titleSmall,
        )
        TextButton({ select(togglingGroup(selected, names)) }, Modifier.testTag("change-class-group-${year ?: "advanced"}")) {
            Text(if (selected.containsAll(names)) tr("すべて解除") else tr("すべて選択"))
        }
    }
    names.forEach { name ->
        val checked = name in selected
        ToggleRow(
            TimetableDisplayText.className(name), checked, Modifier.testTag("change-class-$name"),
            enabled = checked || selected.size < MAXIMUM_CHANGE_CLASSES,
        ) { select(if (it) selected + name else selected - name) }
    }
}
