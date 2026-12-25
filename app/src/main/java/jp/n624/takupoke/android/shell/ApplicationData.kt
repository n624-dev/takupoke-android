package jp.n624.takupoke.android.shell

import android.content.Context
import androidx.compose.runtime.staticCompositionLocalOf
import jp.n624.takupoke.core.common.HttpNetwork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * One owner for foreground and background work. Every area model is constructed here once; its
 * dependencies are constructor parameters, never singletons.
 */
class ApplicationData(
    val context: Context,
    val network: HttpNetwork = OkHttpNetwork(),
    val preferences: AppPreferences = AppPreferences(context),
    val database: SchoolDatabase = SchoolDatabase(context),
) {
    /** For the models; lives as long as the process. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
}

/** `LocalApplicationData.current` in a screen. */
val LocalApplicationData = staticCompositionLocalOf<ApplicationData> { error("ApplicationData is not provided") }
