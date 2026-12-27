package jp.n624.takupoke.android.shell

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import jp.n624.takupoke.core.common.Preference

internal class SchoolYearInput(
    val text: String,
    val year: Int?,
    val edit: (String) -> Unit,
    val commit: () -> Boolean,
)

@Composable
internal fun rememberSchoolYearInput(
    preference: Preference<String>,
    parse: (String) -> Int?,
    onYearChanged: () -> Unit = {},
    onEditing: (Boolean) -> Unit = {},
): SchoolYearInput {
    val saved by preference.flow.collectAsState()
    var incomplete by rememberSaveable { mutableStateOf<String?>(null) }
    // Leaving the screen commits automatic mode, so a returning tab must not restore a blank draft.
    var clearing by remember { mutableStateOf(false) }

    fun save(text: String) {
        val previous = preference.value
        if (previous == text) return
        preference.value = text
        if (parse(previous) != parse(text)) onYearChanged()
    }
    fun commit(): Boolean {
        if (clearing) {
            clearing = false
            save("")
            onEditing(false)
        }
        return incomplete == null && parse(preference.value) != null
    }
    DisposableEffect(preference) {
        if (incomplete != null) onEditing(true)
        onDispose {
            commit()
            onEditing(false)
        }
    }

    val text = if (clearing) "" else incomplete ?: saved
    return SchoolYearInput(text, parse(text), edit = { value ->
        incomplete = value.takeIf { parse(it) == null }
        clearing = incomplete == null && value.none { it in '0'..'9' }
        if (!clearing && incomplete == null) save(value)
        onEditing(clearing || incomplete != null)
    }, commit = ::commit)
}

@Composable
internal fun SchoolYearField(
    label: String,
    value: String,
    modifier: Modifier,
    enabled: Boolean,
    isError: Boolean,
    onChange: (String) -> Unit,
    commit: () -> Boolean,
) {
    val focus = LocalFocusManager.current
    var focused by remember { mutableStateOf(false) }
    ListRow {
        OutlinedTextField(
            value, onChange,
            modifier.fillMaxWidth().onFocusChanged {
                if (focused && !it.isFocused) commit()
                focused = it.isFocused
            },
            enabled = enabled,
            label = { Text(label) },
            isError = isError,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = {
                commit()
                focus.clearFocus()
            }),
        )
    }
}
