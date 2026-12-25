package jp.n624.takupoke.android.shell

import android.content.Context
import androidx.compose.runtime.staticCompositionLocalOf
import jp.n624.takupoke.android.account.CustomTabBrowser
import jp.n624.takupoke.android.events.legacySchoolEvents
import jp.n624.takupoke.android.status.AppStatusSources
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.events.SchoolEventsModel
import jp.n624.takupoke.core.home.HomeScheduleClock
import jp.n624.takupoke.core.links.LinksModel
import jp.n624.takupoke.core.mapping.AccountDataModel
import jp.n624.takupoke.core.mapping.MappingModel
import jp.n624.takupoke.core.status.ServiceStatusModel
import jp.n624.takupoke.core.syllabus.SyllabusModel
import jp.n624.takupoke.core.times.TimetableTimesModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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

    private val mutableState = MutableStateFlow(ApplicationState())
    val state: StateFlow<ApplicationState> = mutableState.asStateFlow()

    val mappings = MappingModel(database.school, scope, network)
    val times = TimetableTimesModel(database.school, scope, network)
    val links = LinksModel(database.school, preferences, scope, network)
    val syllabus = SyllabusModel(database.school, scope, network)
    val schoolEvents = SchoolEventsModel(
        context.noBackupFilesDir.toPath(), network, scope, legacy = legacySchoolEvents(context),
    )
    val serviceStatus = ServiceStatusModel(network, preferences, scope)
    val homeClock = HomeScheduleClock(scope)
    val account = AccountDataModel(scope, CustomTabBrowser(context), network)
    val appStatus = AppStatusSources(this)
}

/** `LocalApplicationData.current` in a screen. */
val LocalApplicationData = staticCompositionLocalOf<ApplicationData> { error("ApplicationData is not provided") }
