package jp.n624.takupoke.android.shell

import android.content.Context
import android.util.Log
import androidx.compose.runtime.staticCompositionLocalOf
import java.time.LocalDate
import java.util.UUID
import jp.n624.takupoke.android.account.CustomTabBrowser
import jp.n624.takupoke.android.countdown.countdownReminders
import jp.n624.takupoke.android.events.legacySchoolEvents
import jp.n624.takupoke.android.materials.FileCheckRunView
import jp.n624.takupoke.android.materials.MaterialsView
import jp.n624.takupoke.android.materials.PickedDocuments
import jp.n624.takupoke.android.materials.createFileServices
import jp.n624.takupoke.android.notifications.BackgroundRefresh
import jp.n624.takupoke.android.notifications.NotificationCenter
import jp.n624.takupoke.android.pdf.PDFKitReader
import jp.n624.takupoke.android.personal.createPersonalEventsModel
import jp.n624.takupoke.android.status.AppStatusSources
import jp.n624.takupoke.android.status.MaterialStatusScreenFiles
import jp.n624.takupoke.android.widget.WidgetSnapshotStore
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.SchoolDataRetention
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.countdown.CountdownModel
import jp.n624.takupoke.core.countdown.CountdownReminders
import jp.n624.takupoke.core.countdown.CountdownStore
import jp.n624.takupoke.core.events.SchoolEventsModel
import jp.n624.takupoke.core.home.HomeScheduleClock
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.links.LinksModel
import jp.n624.takupoke.core.mapping.AccountDataModel
import jp.n624.takupoke.core.mapping.MappingModel
import jp.n624.takupoke.core.materials.FileCheckCenter
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.FileServices
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialsModel
import jp.n624.takupoke.core.materials.ScopedMaterialSelection
import jp.n624.takupoke.core.materials.SpecialSchedulesModel
import jp.n624.takupoke.core.notifications.BackgroundRefreshDiagnostics
import jp.n624.takupoke.core.notifications.NotificationBaselineStore
import jp.n624.takupoke.core.notifications.ScheduleNotifications
import jp.n624.takupoke.core.recovery.PDFRecoveryCoordinator
import jp.n624.takupoke.core.recovery.RecoveryDocumentKind
import jp.n624.takupoke.core.recovery.SelectedFilesRecoveryTarget
import jp.n624.takupoke.core.status.NetworkPathState
import jp.n624.takupoke.core.status.ServiceStatusModel
import jp.n624.takupoke.core.syllabus.SyllabusDepartmentModel
import jp.n624.takupoke.core.syllabus.SyllabusModel
import jp.n624.takupoke.core.syllabus.SyllabusScope
import jp.n624.takupoke.core.times.TimetableTimesModel
import jp.n624.takupoke.core.timetable.TimetableProjectionCache
import jp.n624.takupoke.core.timetable.TimetableSchedule
import jp.n624.takupoke.core.widget.WidgetSnapshotBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One owner for foreground and background work. Every area model is constructed here once; its
 * dependencies are constructor parameters, never singletons. Use it from the main thread.
 */
class ApplicationData(
    val context: Context,
    val network: HttpNetwork = OkHttpNetwork(),
    val preferences: AppPreferences,
    val database: SchoolDatabase = SchoolDatabase(context),
    val backgroundRefresh: BackgroundRefresh = BackgroundRefresh(context),
    val notificationCenter: NotificationCenter = NotificationCenter(context),
    internal val reminders: CountdownReminders = countdownReminders(context, database.personal, notificationCenter),
) {
    /** For the models; lives as long as the process. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val instanceID = UUID.randomUUID()

    private val mutableState = MutableStateFlow(ApplicationState())
    val state: StateFlow<ApplicationState> = mutableState.asStateFlow()
    private val readyForCurrentPeriod get() = state.value.readyForCurrentPeriod

    private val legacy = LegacyData(context)

    val mappings = MappingModel(scope)
    val times = TimetableTimesModel(database.school, scope, network)
    val links = LinksModel(database.school, preferences, scope, network)
    val syllabus = SyllabusModel(database.school, scope, network)
    /** The syllabus itself, for the department in use; [syllabus] only has the subject names. */
    val syllabusDepartment = SyllabusDepartmentModel(database.school, scope, network) { currentSyllabusScope() }
    val schoolEvents = SchoolEventsModel(
        context.noBackupFilesDir.toPath(), network, scope, legacy = legacySchoolEvents(context), startsActive = false,
    )
    val serviceStatus = ServiceStatusModel(network, preferences, scope)
    val homeClock = HomeScheduleClock(scope)
    /** The department and grade of the user; follows the classes, the department in Settings and the day. */
    val syllabusScope: StateFlow<SyllabusScope> = combine(
        preferences.timetableSelectedClasses.flow, preferences.syllabusDepartmentID.flow, homeClock.epoch, state,
    ) { _, _, _, _ -> currentSyllabusScope() }.stateIn(scope, SharingStarted.Eagerly, currentSyllabusScope())
    val account = AccountDataModel(scope, CustomTabBrowser(context), network)

    val notifications = ScheduleNotifications(
        notificationCenter, preferences, NotificationBaselineStore(database.school), scope,
        main = Dispatchers.Main.immediate, background = Dispatchers.IO,
    )

    internal val picked = PickedDocuments(context, scope)
    val files: FileServices = createFileServices(context, preferences).also {
        it.reservedGrants = { legacy.documentAddresses() + picked.addresses() }
    }
    val materials = MaterialsModel(files) { preferences.changeDefaultSchoolYear.value.ifEmpty { null } }
    val specialSchedules = SpecialSchedulesModel(files) { kind -> notifications.removeSpecialSchedule(kind) }
    val fileCheckCenter = FileCheckCenter(files, materials, specialSchedules)
    val recovery = PDFRecoveryCoordinator(
        scope, preferences.boolean("useAiFeatures"), SelectedFilesRecoveryTarget(materials, specialSchedules),
        read = { source, check -> PDFKitReader.readForRecovery(source.file, source.kind == RecoveryDocumentKind.timetable, check) },
    )
    val projections = TimetableProjectionCache(suspended = true)

    val countdown = CountdownModel(
        CountdownStore(database.personal, database.school), reminders, notificationCenter, this::countdownInputs,
    )
    val personalEvents = createPersonalEventsModel(
        context, preferences, scope,
        scheduleWidgetSnapshot = ::scheduleWidgetSnapshot,
        removeWidgetPersonalEvents = WidgetSnapshotStore::removePersonalEvents,
    )
    val appStatus = AppStatusSources(
        this,
        MaterialStatusScreenFiles(
            this, files, materials, specialSchedules, fileCheckCenter,
            progress = { FileCheckRunView(it) }, screen = { MaterialsView() },
        ),
    )

    /** Documents of version 0.1.1 are still being read. */
    val importsDocuments: Boolean get() = legacy.documentAddresses().isNotEmpty()

    internal fun needsReselection(source: Source) = legacy.needsReselection(source)

    internal fun selectDocument(source: Source, selection: ScopedMaterialSelection, period: SchoolDataPeriod) {
        picked.reserve(source, selection, period)
        deliverDocuments()
    }

    private fun deliverDocuments() {
        val period = state.value.loadedPeriod ?: return
        if (readyForCurrentPeriod) picked.deliver(period, materials, specialSchedules, files)
    }

    /** An activity is visible. */
    private var foreground = false
    private var preparing = false
    private var backgroundRun: Deferred<Boolean>? = null
    private var widgetUpdate: Job? = null
    private var widgetUpdateScheduled = false

    /** Replaced when the school data is dropped, so that an older activation cannot open the new data. */
    private var generation = UUID.randomUUID()

    init {
        observe()
    }

    /** The lookup tables shared by the screens, the countdown and the status. */
    fun scheduleSourceIndex(): TimetableSchedule.SourceIndex {
        val regular = materials.state.value
        val special = specialSchedules.state.value
        val key = TimetableProjectionCache.Key(regular.scheduleGeneration, special.scheduleGeneration, schoolEvents.scheduleGeneration)
        return projections.sourceIndex(key) {
            TimetableSchedule.SourceIndex(regular.scheduleMaterials, schoolEvents.analysis, special.scheduleAnalyses)
        }
    }

    private val selectedClasses get() = preferences.timetableSelectedClasses.value.split("|").filter { it.isNotEmpty() }

    private fun currentSyllabusScope() = SyllabusScope.of(
        selectedClasses.firstOrNull().orEmpty(), selectedClasses.drop(1), preferences.syllabusDepartmentID.value, SchoolDate.today(),
    )

    /** For a lesson of [className]; a screen also reads [syllabusScope] to follow the settings. */
    fun syllabusScope(className: String, date: LocalDate): SyllabusScope = SyllabusScope.forLesson(
        className, selectedClasses.firstOrNull().orEmpty(), selectedClasses.drop(1), preferences.syllabusDepartmentID.value, date,
    )

    // region Observation

    private fun observe() {
        scope.launch {
            networkPaths(context).collect { path ->
                mutableState.update { it.copy(networkPath = path) }
                schoolEvents.setNetworkReachable(path == NetworkPathState.satisfied)
            }
        }
        val choices = merge(
            preferences.timetableSelectedClasses.flow, preferences.timetableInternationalStudent.flow,
            preferences.timetableChangeClasses.flow, preferences.changeDefaultSchoolYear.flow,
            preferences.timetableIncludesChanges.flow, preferences.timetableArtElective.flow,
        )
        val documents = merge(
            materials.state.map { listOf(it.library, it.ready, it.operation.countdownReady, it.operation.documentFailed) }.distinctUntilChanged(),
            specialSchedules.state.map {
                listOf(it.records, it.sources, it.ready, it.operation.countdownReady, it.operation.documentFailed)
            }.distinctUntilChanged(),
        )
        scope.launch {
            merge(materials.state, specialSchedules.state, syllabus.state, state).collect { updateNames() }
        }
        val names = mappings.state.map { it.current }.distinctUntilChanged()
        val events = schoolEvents.state.map { listOf(it.saved, it.sourcePresentationRevision, it.ready, it.failed) }.distinctUntilChanged()

        onChange(merge(documents, names, events, homeClock.epoch, choices, reminders.deliveries)) {
            if (foreground && !preparing) updateCountdown()
        }
        // A permission result can arrive as the activity leaves the foreground.
        scope.launch { notificationCenter.grants.drop(1).collect { updateCountdown() } }
        onChange(merge(documents, names, choices)) { if (foreground) checkNotifications() }
        val validYear = preferences.changeDefaultSchoolYear.flow.map { materials.automaticChangeSchoolYear != null }
        scope.launch {
            validYear.distinctUntilChanged().drop(1).collectLatest { valid -> if (valid && foreground) materials.resumePostponedUpgrade() }
        }
        // A changed class or department needs the syllabus of another department.
        scope.launch {
            syllabusScope.drop(1).collectLatest { if (foreground && readyForCurrentPeriod) syllabusDepartment.refresh() }
        }
        // After analysis or saving, edited countdowns, newly fetched events or names, and a new day.
        scope.launch {
            merge(materials.state, specialSchedules.state, schoolEvents.state, mappings.state, times.state, countdown.state, homeClock.epoch, choices)
                .collect { scheduleWidgetSnapshot() }
        }
        scope.launch {
            combine(materials.state, specialSchedules.state, state.map { it.ready }.distinctUntilChanged()) { _, _, _ -> }.collect {
                recovery.invalidateIfSourceChanged()
                if (readyForCurrentPeriod) legacy.importDocuments(materials, specialSchedules, scope)
                deliverDocuments()
            }
        }
    }

    /** Several changes in one turn of the main thread cause one [update]; a change during it causes another. */
    private fun onChange(changes: Flow<*>, update: suspend () -> Unit) {
        val request = MutableStateFlow(0)
        scope.launch { changes.collect { request.value += 1 } }
        scope.launch(Dispatchers.Main) { request.collect { update() } }
    }

    suspend fun updateCountdown() {
        if (readyForCurrentPeriod || state.value.retentionFailure) countdown.update(homeClock.currentDate)
    }

    private fun updateNames() {
        val period = state.value.loadedPeriod ?: return
        val regular = materials.state.value
        val special = specialSchedules.state.value
        val saved = syllabus.current
        mappings.update(
            MappingModel.Source(
                MappingModel.Key(regular.scheduleGeneration, special.scheduleGeneration, saved?.revision, period.schoolYear),
                regular.library.pdfAnalyses[MaterialKind.timetable.rawValue], regular.library.changeAnalysis,
                special.scheduleAnalyses, saved?.data,
            ),
        )
    }

    private suspend fun checkNotifications() {
        updateNames()
        mappings.waitUntilCurrent()
        val period = state.value.loadedPeriod
        if (!readyForCurrentPeriod || period == null) return
        val special = specialSchedules.state.value
        notifications.reconcile(
            materials.state.value.library, special.records, special.sources, period,
            materials.state.value.ready, special.ready, mapping = { mappings.current },
        )
    }

    // endregion
    // region Widgets

    /**
     * Joins the changes of half a second into one snapshot. Nothing is built while a source is loading or
     * analyzing; the change that ends it schedules the snapshot again.
     */
    fun scheduleWidgetSnapshot() {
        if (widgetUpdateScheduled) return
        WidgetSnapshotStore.invalidate()
        widgetUpdateScheduled = true
        widgetUpdate = scope.launch(Dispatchers.Main) {
            delay(500)
            widgetUpdateScheduled = false
            if (readyForCurrentPeriod && !preparing && preferences.timetableSelectedClasses.value.isEmpty()) {
                WidgetSnapshotStore.remove()
                return@launch
            }
            if (!canPublishWidgetSnapshot) return@launch
            if (personalEvents.showsInWidgets) personalEvents.prepareWidgetEvents(WidgetSnapshotBuilder.weeks(homeClock.currentDate))
            if (!canPublishWidgetSnapshot) return@launch
            updateNames()
            mappings.waitUntilCurrent()
            if (!canPublishWidgetSnapshot) return@launch
            val outcome = widgetSnapshot()
            WidgetSnapshotStore.publish(outcome) { canPublishWidgetSnapshot && widgetSnapshot() == outcome }
        }
    }

    private fun widgetSnapshot() = WidgetSnapshotBuilder.capture(widgetSources(), homeClock.currentDate)

    private val canPublishWidgetSnapshot: Boolean
        get() = readyForCurrentPeriod && !preparing && !materials.state.value.busy && !specialSchedules.state.value.busy && !schoolEvents.busy

    /** Until no newer snapshot replaced the one waited for. */
    private suspend fun waitForWidgetSnapshot() {
        var waited: Job? = null
        while (true) {
            val update = widgetUpdate
            if (update == null || update === waited) return
            waited = update
            update.join()
        }
    }

    // endregion
    // region Half years

    /** Opens the saved data of the current half year, or deletes the data of an earlier one first. */
    private suspend fun prepare(): Boolean {
        if (preparing) return false
        preparing = true
        try {
            openPeriod(SchoolDataPeriod.current())
            return true
        } catch (error: CancellationException) {
            // An interrupted check says nothing about the validity of this half year's reservations.
            val loaded = state.value.loadedPeriod
            if (loaded != null && loaded != SchoolDataPeriod.current()) withContext(NonCancellable) { closePrivateData(null) }
            throw error
        } catch (error: Exception) {
            Log.w("ApplicationData", "Could not open the school data", error)
            withContext(NonCancellable) {
                closePrivateData(error as? SchoolDataRetention.Failure ?: SchoolDataRetention.Failure.Cleanup())
            }
            return false
        } finally {
            preparing = false
        }
    }

    private suspend fun closePrivateData(failure: SchoolDataRetention.Failure?) {
        mutableState.update { it.copy(ready = false, loadedPeriod = null, retentionFailureReason = failure) }
        WidgetSnapshotStore.invalidate(forgetRevision = true)
        if (foreground && failure != null) schoolEvents.setSourceChecksActive(true)
        stopPrivateWork(resetNotifications = false)
    }

    private suspend fun openPeriod(period: SchoolDataPeriod) {
        val retention = SchoolDataRetention(context.noBackupFilesDir) { picked.releaseExpired(period, files) }
        var invalid = false
        val installed = withContext(Dispatchers.IO) {
            picked.restore(period)
            try {
                retention.installedPeriod()
            } catch (_: SchoolDataRetention.Failure.InvalidMarker) {
                invalid = true
                null
            }
        }
        if (installed == period) {
            withContext(Dispatchers.IO) {
                retention.finalizeUnverifiedArchive()
                retention.saveProofForInstalledPeriod(period)
            }
        } else {
            // Once the marker requires a switch, finish retiring the old data before another opening.
            withContext(NonCancellable) { switchPeriod(retention, installed, period, invalid) }
        }
        withContext(Dispatchers.IO) {
            database.school.removeAll("mapping/")
            legacy.importAccountData(database.school)
        }
        materials.resumeAfterRetention()
        specialSchedules.resumeAfterRetention()
        projections.resume()
        homeClock.allow()
        mutableState.update { it.copy(ready = true, loadedPeriod = period, retentionFailureReason = null) }
    }

    private suspend fun switchPeriod(
        retention: SchoolDataRetention, installed: SchoolDataPeriod?, period: SchoolDataPeriod, invalid: Boolean,
    ) {
        mutableState.update { it.copy(ready = false, loadedPeriod = null) }
        // The switch is recorded only after the widgets' copy is gone. A damaged record keeps its own reason.
        val failure = if (invalid) SchoolDataRetention.Failure.InvalidMarker() else SchoolDataRetention.Failure.Cleanup()
        val had = withContext(Dispatchers.IO) { retention.hasPrivateData }
        if (!WidgetSnapshotStore.remove() || !stopPrivateWork(resetNotifications = true)) throw failure
        // The old app has its own record of the period. Without a record of this app its data may be of this half year.
        val hadPrivateData = withContext(Dispatchers.IO) {
            val expired = legacy.discardUnless(period.takeIf { installed == null })
            database.closeSchool()
            if (invalid) {
                val kept = retention.restoreInvalidPeriod(period)
                val message = if (kept) tr("保存期間の記録を復旧しました。")
                else tr("保存期間の記録を復旧しました。期間を確認できない資料は端末に保全しています。")
                mutableState.update { it.copy(recoveredRetention = message) }
            } else {
                retention.replace(period)
            }
            // A read that was still running may have opened the deleted file again.
            database.closeSchool()
            had || expired
        }
        mutableState.update { it.copy(retentionNotice = hadPrivateData && !invalid) }
        files.diagnostics.clear()
    }

    /** Without [resetNotifications] the saved data only cannot be opened now, so the reserved notices stay. */
    private suspend fun stopPrivateWork(resetNotifications: Boolean): Boolean {
        generation = UUID.randomUUID()
        // Cancelling a read retires model work, but doesn't invalidate the user's open screens.
        if (resetNotifications || state.value.retentionFailure) {
            mutableState.update { it.copy(schoolDataGeneration = it.schoolDataGeneration + 1) }
        }
        projections.suspend()
        homeClock.suspend()
        recovery.cancel()
        setFileMonitoring(false)
        account.cancel()
        // Pending reads are dropped before the first suspension.
        if (resetNotifications || !state.value.retentionFailure) schoolEvents.resetForRetention()
        mappings.resetForRetention()
        times.resetForRetention()
        syllabus.resetForRetention()
        syllabusDepartment.resetForRetention()
        links.resetForRetention()
        val countdownCleared: Boolean
        if (resetNotifications) {
            countdownCleared = countdown.expirePrivateNotices()
            notifications.resetForRetention()
        } else {
            countdown.hidePrivateCards()
            countdownCleared = true
            notifications.suspendForUnavailableData()
        }
        account.stopForRetention()
        picked.suspendDelivery()
        materials.closeForRetention()
        specialSchedules.closeForRetention()
        return countdownCleared
    }

    fun dismissRetentionNotice() = mutableState.update { it.copy(retentionNotice = false) }
    fun dismissRecoveredRetention() = mutableState.update { it.copy(recoveredRetention = null) }

    // endregion
    // region Foreground

    fun enterForeground() {
        foreground = true
        if (state.value.retentionFailure) schoolEvents.setSourceChecksActive(true)
        backgroundRefresh.noteForeground()
        scope.launch { activate() }
    }

    fun enterBackground() {
        foreground = false
        mutableState.update { it.copy(foregroundPeriodVerified = false) }
        schoolEvents.setSourceChecksActive(false)
        recovery.cancel()
        setFileMonitoring(false)
        scope.launch { backgroundRefresh.scheduleOnEnteringBackground() }
    }

    /** Also the retry after a failure, and the check for a new half year. */
    suspend fun activate() {
        if (!foreground) return
        // Hide the previous half even while an older refresh is unwinding.
        mutableState.update { it.copy(ready = it.readyForCurrentPeriod, foregroundPeriodVerified = false) }
        backgroundRun?.cancelAndJoin()
        val opening = !readyForCurrentPeriod
        if (!prepare() || !foreground) return
        mutableState.update { it.copy(foregroundPeriodVerified = true) }
        resumeAccountData()
        // These read on their own queues, alongside the syllabus and times.
        materials.loadAutomatically()
        specialSchedules.loadAutomatically()
        if (!mappings.state.value.ready || !schoolEvents.ready || !times.state.value.ready || !syllabus.state.value.ready) {
            // Keep the loading row until the timetable can use the names and times.
            if (opening) mutableState.update { it.copy(ready = false) }
            val started = generation
            loadSavedData()
            if (started !== generation || state.value.loadedPeriod != SchoolDataPeriod.current()) return
            if (opening) mutableState.update { it.copy(ready = true) }
            if (!foreground) return
        }
        legacy.importDocuments(materials, specialSchedules, scope)
        schoolEvents.setSourceChecksActive(true)
        schoolEvents.refreshAtStartup()
        updateCountdown()
        checkNotifications()
        scheduleWidgetSnapshot()
        if (foreground) setFileMonitoring(true)
        coroutineScope {
            launch { links.refresh() }
            launch { syllabus.refresh() }
            launch { syllabusDepartment.refresh() }
            if (!account.busy.value) launch { times.check() }
        }
        if (foreground) checkNotifications()
    }

    private fun resumeAccountData() {
        links.resumeAfterRetention()
        mappings.resumeAfterRetention()
        times.resumeAfterRetention()
        syllabus.resumeAfterRetention()
        syllabusDepartment.resumeAfterRetention()
        // The screens open without waiting for this one; it appears once it is read.
        syllabusDepartment.loadIfNeeded()
    }

    private suspend fun loadSavedData() {
        schoolEvents.loadIfNeeded()
        times.loadIfNeeded()
        syllabus.loadIfNeeded()
        links.loadIfNeeded()
        schoolEvents.waitForLoad()
        times.waitForLoad()
        syllabus.waitForLoad()
        updateNames()
        mappings.waitUntilCurrent()
    }

    private fun setFileMonitoring(active: Boolean) {
        if (active) homeClock.start() else homeClock.pause()
        materials.setFileMonitoring(active && state.value.ready)
        specialSchedules.setFileMonitoring(active && state.value.ready)
    }

    // endregion
    // region Background

    /** The hourly check. The protected data is not downloaded here; only its public revisions are checked. */
    suspend fun refreshInBackground() {
        if (backgroundRun != null || foreground) return
        backgroundRefresh.recordExecution()
        val run = scope.async { runInBackground() }
        backgroundRun = run
        var result = BackgroundRefreshDiagnostics.Execution.cancelled
        try {
            val checked = run.await()
            result = if (checked) BackgroundRefreshDiagnostics.Execution.completed else BackgroundRefreshDiagnostics.Execution.skipped
        } catch (error: CancellationException) {
            // Opening the app cancels the run; that is not a cancellation of the caller.
            kotlin.coroutines.coroutineContext.ensureActive()
            Log.i("ApplicationData", "The background check was stopped", error)
        } finally {
            withContext(NonCancellable) { run.cancelAndJoin() }
            backgroundRun = null
            backgroundRefresh.recordExecutionEnd(result)
        }
    }

    /** False when the saved data could not be opened, so nothing was checked. */
    private suspend fun runInBackground(): Boolean {
        val opening = !readyForCurrentPeriod
        if (!prepare()) return false
        // Opening the app during this run opens the gate itself after the saved data is read.
        if (opening) mutableState.update { it.copy(ready = false) }
        resumeAccountData()
        val started = generation
        setFileMonitoring(false)
        coroutineScope {
            buildList<Deferred<Any?>> {
                add(async { materials.refreshInBackground() })
                add(async { specialSchedules.refreshInBackground() })
                add(async { schoolEvents.refreshInBackground() })
                add(async { links.refresh() })
                add(async { syllabus.refresh() })
                add(async { syllabusDepartment.refresh() })
                if (!account.busy.value) add(async { times.check() })
            }.awaitAll()
        }
        if (started !== generation || state.value.loadedPeriod != SchoolDataPeriod.current()) return true
        syllabus.loadIfNeeded()
        syllabus.waitForLoad()
        updateNames()
        mappings.waitUntilCurrent()
        if (started !== generation || state.value.loadedPeriod != SchoolDataPeriod.current()) return true
        if (opening) mutableState.update { it.copy(ready = true) }
        updateCountdown()
        checkNotifications()
        // The process can be stopped as soon as this run ends.
        personalEvents.refresh()
        scheduleWidgetSnapshot()
        waitForWidgetSnapshot()
        return true
    }

    // endregion

    /** For tests: stops everything and closes the files. */
    fun close() {
        scope.cancel()
        files.scope.cancel()
        database.close()
    }
}

/** `LocalApplicationData.current` in a screen. */
val LocalApplicationData = staticCompositionLocalOf<ApplicationData> { error("ApplicationData is not provided") }
