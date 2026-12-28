package jp.n624.takupoke.android.shell

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import java.util.UUID
import jp.n624.takupoke.core.l10n.tr

/**
 * The screens above the root of one tab (iOS: `NavigationStack`). The port of a `NavigationLink`:
 *
 *     val navigator = LocalNavigator.current
 *     NavigationRow(tr("対応状況")) { navigator.push("status") { AppStatusView() } }
 *
 * The content must not capture the activity: read `LocalContext` inside it.
 */
class Navigator {
    internal class Entry(val key: String, val id: String, val onRemove: () -> Unit, val content: @Composable () -> Unit)

    private val entries = mutableStateListOf<Entry>()

    /** Closed screens whose saved input must be forgotten. */
    internal val closed = mutableStateListOf<String>()

    internal val top: Entry? get() = entries.lastOrNull()
    val canPop: Boolean get() = entries.isNotEmpty()

    /** Opens a screen. [key] names it (`countdown/edit`); pushing the key on top again (double tap) does nothing. */
    fun push(key: String, content: @Composable () -> Unit) = push(key, {}, content)

    /** Releases resources owned by this entry, including a duplicate that never reaches composition. */
    internal fun push(key: String, onRemove: () -> Unit, content: @Composable () -> Unit) {
        if (top?.key == key) return onRemove()
        // Unique across processes: restored state must never reach another screen.
        entries += Entry(key, "$key#${UUID.randomUUID()}", onRemove, content)
    }

    fun pop() {
        val entry = entries.removeLastOrNull() ?: return
        closed += entry.id
        entry.onRemove()
    }

    internal fun popIfCurrent(id: String?, parentID: String? = null) {
        if (id == null || top?.id != id) return
        pop()
        if (parentID != null && top?.id == parentID) pop()
    }

    fun popToRoot() {
        while (canPop) pop()
    }

    /** True once the activity has ended: its screens are released, but the user did not leave them. */
    internal var released = false
        private set

    internal fun release() {
        released = true
        popToRoot()
    }
}

val LocalNavigator = staticCompositionLocalOf<Navigator> { error("No navigator") }

/** Shows [root], or the screen on top of [navigator], and handles the back gesture. */
@Composable
fun NavigationHost(navigator: Navigator, root: @Composable () -> Unit) {
    val states = rememberSaveableStateHolder()
    val top = navigator.top
    CompositionLocalProvider(LocalNavigator provides navigator) {
        BackHandler(enabled = top != null) { navigator.pop() }
        states.SaveableStateProvider(top?.id ?: "root") { (top?.content ?: root)() }
        LaunchedEffect(navigator.closed.size) {
            navigator.closed.forEach(states::removeState)
            navigator.closed.clear()
        }
    }
}

/**
 * Title bar with the back button of a pushed screen. [close] shows a close button instead (sheets and
 * full-screen covers).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScreenScaffold(
    title: String,
    modifier: Modifier = Modifier,
    close: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    val navigator = LocalNavigator.current
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(title, Modifier.semantics { heading() }) },
                navigationIcon = {
                    if (close != null) {
                        IconButton(onClick = close) { Icon(Icons.Default.Close, tr("閉じる")) }
                    } else if (navigator.canPop) {
                        IconButton(onClick = navigator::pop) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("戻る")) }
                    }
                },
                actions = actions,
            )
        },
        bottomBar = bottomBar,
        content = content,
    )
}
