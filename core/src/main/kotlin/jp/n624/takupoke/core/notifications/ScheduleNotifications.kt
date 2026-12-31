package jp.n624.takupoke.core.notifications

import java.time.Instant
import java.util.UUID
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.changes.PendingChangeCoverage
import jp.n624.takupoke.core.changes.matches
import jp.n624.takupoke.core.common.PreferenceStore
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.schoolDate
import jp.n624.takupoke.core.countdown.CountdownNotice
import jp.n624.takupoke.core.countdown.CountdownNoticeTarget
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.SchoolNames
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.notifications.ScheduleNotificationSnapshot.Companion.CHANGES
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleRecord
import jp.n624.takupoke.core.special.SpecialScheduleSource
import jp.n624.takupoke.core.timetable.ArtElective
import jp.n624.takupoke.core.timetable.LessonVisibility
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Sends the timetable change, exam and exam return notifications.
 *
 * All state belongs to [main], the dispatcher of [scope] (the main thread in the app). [work] serializes everything
 * that reads or writes the saved baseline; a newer input replaces a waiting one.
 */
class ScheduleNotifications(
    private val delivery: NotificationDelivery,
    preferences: PreferenceStore,
    private val baselines: NotificationBaselineStore,
    private val scope: CoroutineScope,
    private val main: CoroutineContext,
    private val background: CoroutineContext,
    private val now: () -> Instant = Instant::now,
) {
    @Suppress("EnumEntryName")
    enum class Status {
        saveFailed, awaitingMaterials, unsupportedFormat, loadFailed, deliveryFailed;

        val message: String
            get() = when (this) {
                saveFailed -> tr("通知の更新確認を保存できませんでした。")
                awaitingMaterials -> tr("現在の資料が準備できたら、通知の比較データを復旧します。")
                unsupportedFormat -> tr("この版では通知の比較データを読み込めません。")
                loadFailed -> tr("通知の比較データを読み込めませんでした。次の更新確認で再試行します。")
                deliveryFailed -> tr("更新通知を送信できませんでした。次の更新確認で再試行します。")
            }
    }

    /** Why the device does not show notifications that are on in the app. */
    sealed interface PermissionProblem {
        data object Denied : PermissionProblem
        data object Unknown : PermissionProblem
        data class CategoryOff(val categories: List<NotificationCategory>) : PermissionProblem

        val message: String
            get() = when (this) {
                Denied -> tr("端末で通知が許可されていません。")
                Unknown -> tr("通知の許可を確認できませんでした。")
                is CategoryOff -> categories.joinToString("\n") {
                    val title = if (it == NotificationCategory.changes) tr("時間割変更") else tr("試験・返却")
                    tr("端末の設定で「%@」の通知がオフになっています。", title)
                }
            }
    }

    data class State(
        val requestingPermission: Boolean = false,
        val status: Status? = null,
        val permissionProblem: PermissionProblem? = null,
    ) {
        val message: String? get() = status?.message
        val permissionMessage: String? get() = permissionProblem?.message
    }

    data class CountdownDestination(val target: CountdownNoticeTarget)

    /** The opened notification, until the root view takes it by setting null. */
    val openedCountdown = MutableStateFlow<CountdownDestination?>(null)
    val openedUpdate = MutableStateFlow<ScheduleUpdateNotice?>(null)

    private val changesPreference = preferences.boolean("notifyScheduleChanges")
    private val specialsPreference = preferences.boolean("notifySpecialSchedules")
    private val setupCompleted = preferences.boolean("notificationsSetupCompleted")
    private val selectedClassesPreference = preferences.string("timetableSelectedClasses")
    private val art = preferences.string(ArtElective.STORAGE_KEY)
    private val international = preferences.boolean("timetableInternationalStudent")
    private val includesChanges = preferences.boolean("timetableIncludesChanges", true)
    private val schoolYear = preferences.string("changeDefaultSchoolYear")

    val changesEnabled: StateFlow<Boolean> = changesPreference.flow
    val specialsEnabled: StateFlow<Boolean> = specialsPreference.flow
    private val mutableState = MutableStateFlow(State())
    val state: StateFlow<State> = mutableState.asStateFlow()

    private val work = Mutex()
    private var baseline: ScheduleNotificationSnapshot? = null
    private var pending: Request? = null
    private var preparedChanges: ScheduleNotificationSnapshot.PreparedChanges? = null
    private var preparedVisibility: ScheduleNotificationSnapshot.ChangeVisibility? = null
    private val specialComparisonsToReset = mutableSetOf<SpecialScheduleKind>()
    private var removals = 0
    private var generation = 0
    private var latestRevision = 0

    /** The system can deny an enable action before any notification preference is saved. */
    private var deniedEnableRequest = false

    private class Request(
        val changeDocument: String?,
        val revision: Int,
        val accepted: ChangeAnalysis?,
        val latestAnalysis: ChangeAnalysis?,
        val mapping: () -> SchoolNames?,
        val specials: Map<String, String>,
        val availability: ScheduleNotificationSnapshot.Availability,
        val readState: ScheduleNotificationSnapshot.ReadState,
        val period: SchoolDataPeriod,
    )

    // region Opening

    /** Handles the values of an opened notification; other values are ignored. */
    fun open(identifier: String?, days: List<String>, value: (String) -> String?) {
        if (identifier == null) return
        val update = ScheduleUpdateNotice(identifier, value("revision"), value(DOCUMENT), value(CLASSES_VERSION), days)
        if (update != null) {
            openedUpdate.value = update
            return
        }
        if (!identifier.startsWith(CountdownNotice.prefix)) return
        val id = try {
            UUID.fromString(value(COUNTDOWN_ID) ?: return)
        } catch (_: IllegalArgumentException) {
            return
        }
        val key = value(TARGET_KEY) ?: return
        openedCountdown.value = CountdownDestination(CountdownNoticeTarget(id, key))
    }

    // endregion
    // region Settings and permission

    /** Turning a type on first asks for permission; a denial leaves it off. */
    suspend fun setEnabled(changes: Boolean, value: Boolean) = outlivingCaller {
        if (state.value.requestingPermission) return@outlivingCaller
        if (value && !requestingPermission { confirmAuthorization() }) return@outlivingCaller
        applyPreference(changes, value)
        if (value) return@outlivingCaller checkPermission()
        val kinds = if (changes) listOf(ScheduleUpdateNotice.Kind.changes)
        else listOf(ScheduleUpdateNotice.Kind.exam, ScheduleUpdateNotice.Kind.examReturn)
        delivery.remove(kinds.flatMap { it.identifiers })
        work.withLock {
            // The type may have been turned on again while an earlier check finished.
            if (enabled(kinds.first())) return@withLock
            delivery.remove(kinds.flatMap { it.identifiers })
            val current = baseline ?: return@withLock
            var next = kinds.fold(current) { snapshot, kind ->
                snapshot.withoutPending(kind.rawValue).withoutPending(kind.unreadableKey)
            }
            if (changes) next = next.copy(heldChangeTargets = null)
            saveReporting(next)
        }
    }

    suspend fun enableFromSetup() = withContext(main) {
        if (state.value.requestingPermission || setupCompleted.value) return@withContext
        if (requestingPermission { confirmAuthorization() }) {
            applyPreference(changes = true, value = true)
            applyPreference(changes = false, value = true)
        }
        setupCompleted.value = true
    }

    /** Reads the device settings again, for example when the app returns to the foreground. */
    fun checkPermission() {
        val enabledKinds = ScheduleUpdateNotice.Kind.entries.filter(::enabled)
        val allowed = delivery.allowed()
        if (allowed) deniedEnableRequest = false
        val blocked = enabledKinds.map { NotificationCategory.of(it) }.distinct().filterNot { delivery.allowed(it) }
        val problem = when {
            enabledKinds.isEmpty() && !deniedEnableRequest -> null
            !allowed -> PermissionProblem.Denied
            blocked.isNotEmpty() -> PermissionProblem.CategoryOff(blocked)
            else -> null
        }
        mutableState.update { it.copy(permissionProblem = problem) }
    }

    private fun applyPreference(changes: Boolean, value: Boolean) {
        (if (changes) changesPreference else specialsPreference).value = value
        // Manual choices also complete the notification setup; reopening the
        // general setup must not enable a type the person turned off.
        setupCompleted.value = true
        if (value || (!changesPreference.value && !specialsPreference.value)) deniedEnableRequest = false
        mutableState.update { it.copy(status = null) }
        checkPermission()
    }

    private suspend fun confirmAuthorization(): Boolean {
        val allowed = try {
            delivery.requestAuthorization()
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            mutableState.update { it.copy(permissionProblem = PermissionProblem.Unknown) }
            return false
        }
        deniedEnableRequest = !allowed
        checkPermission()
        return allowed
    }

    private suspend fun <T> requestingPermission(request: suspend () -> T): T {
        mutableState.update { it.copy(requestingPermission = true) }
        try {
            return request()
        } finally {
            mutableState.update { it.copy(requestingPermission = false) }
        }
    }

    /** A screen that closes must not leave a setting half applied. */
    private suspend fun outlivingCaller(block: suspend () -> Unit) = scope.launch(main) { block() }.join()

    private fun enabled(kind: ScheduleUpdateNotice.Kind): Boolean =
        if (kind == ScheduleUpdateNotice.Kind.changes) changesPreference.value else specialsPreference.value

    // endregion
    // region Removal

    /** The document was removed: forget its comparison, so that selecting it again is a first import. */
    fun removeSpecialSchedule(kind: SpecialScheduleKind) {
        latestRevision += 1
        removals += 1
        pending = null
        specialComparisonsToReset += kind
        val notice = ScheduleUpdateNotice.Kind.of(kind)
        delivery.remove(notice.identifiers)
        if (openedUpdate.value?.kind == notice) openedUpdate.value = null
        val operation = generation
        scope.launch(main) {
            work.withLock {
                if (operation != generation || kind !in specialComparisonsToReset) return@withLock
                val saved = try {
                    baseline ?: withContext(background) { baselines.load() }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // The reset stays pending for the next check.
                    return@withLock report(Status.saveFailed)
                }
                if (operation == generation && saveReporting(saved.removingSpecialSchedule(kind))) {
                    specialComparisonsToReset -= kind
                }
            }
        }
    }

    /** Returns after the last write, so the caller may then delete the saved data. */
    suspend fun suspendForUnavailableData() = withContext(main) {
        generation += 1
        pending = null
        preparedChanges = null
        preparedVisibility = null
        work.withLock { baseline = null }
    }

    suspend fun resetForRetention() {
        suspendForUnavailableData()
        withContext(main) {
            specialComparisonsToReset.clear()
            openedUpdate.value = null
            delivery.remove(ScheduleUpdateNotice.Kind.entries.flatMap { it.identifiers })
        }
    }

    // endregion
    // region Comparison

    suspend fun reconcile(
        state: MaterialLibraryState, records: Map<SpecialScheduleKind, SpecialScheduleRecord>,
        sources: Map<SpecialScheduleKind, SpecialScheduleSource>, period: SchoolDataPeriod,
        materialsReady: Boolean = true, specialsReady: Boolean = true, mapping: () -> SchoolNames? = { null },
    ) = withContext(main) {
        if (period != currentPeriod()) return@withContext
        val source = state.record(MaterialKind.changes)
        val year = ChangeNormalizer.effectiveSchoolYear(schoolYear.value, today())
        val accepted = state.changeAnalysis?.takeIf { source != null && it.matches(source, year) }
        var availability = ScheduleNotificationSnapshot.availability(materialsReady, specialsReady, state, records, sources)
        if (accepted == null && availability.changes == ScheduleNotificationSnapshot.Readiness.available) {
            availability = availability.copy(changes = ScheduleNotificationSnapshot.Readiness.unavailable)
        }
        val specials = ScheduleNotificationSnapshot.acceptedSpecialDigests(records, sources)
        latestRevision += 1
        pending = Request(
            changeDocument = source?.let { (it.source.selectionID ?: it.storedName) + "/" + it.digest },
            revision = latestRevision, accepted = accepted, latestAnalysis = state.changeAnalysis, mapping = mapping,
            specials = specials, availability = availability,
            readState = ScheduleNotificationSnapshot.readState(
                materialsReady, specialsReady, state, year, sources, accepted, specials, selectedClasses(), today(),
            ),
            period = period,
        )
        // Whoever holds the lock takes the newest request; the others find none.
        work.withLock {
            while (true) {
                val request = pending ?: break
                pending = null
                apply(request)
            }
        }
    }

    private suspend fun apply(request: Request) {
        val operation = generation
        try {
            Reconciliation(request, operation).run()
        } catch (error: CancellationException) {
            // The request may be another caller's; that caller waits for the lock and takes it again.
            if (operation == generation && latestRevision == request.revision) pending = pending ?: request
            throw error
        } catch (_: Exception) {
            if (operation == generation) report(Status.saveFailed)
        }
    }

    private inner class Reconciliation(private val request: Request, private val operation: Int) {
        private val removalsAtStart = removals

        /** The saved data may still be used: neither retention nor a removal intervened. */
        private fun dataIsCurrent() =
            operation == generation && removalsAtStart == removals && request.period == currentPeriod()

        /** After a wait an older input must not become the baseline. */
        private fun mayContinue() = dataIsCurrent() && latestRevision == request.revision

        suspend fun run() {
            val prepared = prepare()
            if (!mayContinue()) return
            val current = loadBaseline(prepared) ?: return
            if (!mayContinue()) return
            val scope = changeScope(prepared)
            if (!mayContinue()) return
            checkPermission()
            val reset = specialComparisonsToReset.toSet()
            val previous = reset.fold(current) { value, kind -> value.removingSpecialSchedule(kind) }
            val changesEnabled = enabled(ScheduleUpdateNotice.Kind.changes) && delivery.allowed(NotificationCategory.changes)
            val specialsEnabled = specialsPreference.value && delivery.allowed(NotificationCategory.specials)
            val next = previous.reconciling(prepared, scope, selectedClasses(), changesEnabled, specialsEnabled)
                .notingUnreadableUpdates(request.readState, previous, changesEnabled, specialsEnabled)
            // Save the baseline and the outgoing notices together before sending, so
            // an interrupted send is retried without losing the data difference.
            if (next != baseline) save(next)
            specialComparisonsToReset -= reset
            val failed = ScheduleUpdateNotice.Kind.entries.filter { kind ->
                if (!mayContinue()) return
                val available = request.availability.state(kind.rawValue) == ScheduleNotificationSnapshot.Readiness.available
                enabled(kind) && available && !deliver(kind, prepared)
            }
            val unreadable = ScheduleUpdateNotice.Kind.entries.filter { kind ->
                if (!mayContinue()) return
                enabled(kind) && !deliverUnreadable(kind)
            }
            if (mayContinue()) report(if ((failed + unreadable).any(::enabled)) Status.deliveryFailed else null)
        }

        /** Hashes the rows once per accepted result, off the main thread. */
        private suspend fun prepare(): ScheduleNotificationSnapshot.PreparedChanges? {
            val accepted = request.accepted
            val current = preparedChanges
            if (accepted == null || current?.matches(accepted) != true) preparedVisibility = null
            if (accepted == null) {
                preparedChanges = null
                return null
            }
            if (current?.matches(accepted) == true) return current
            val rows = withContext(background) { ScheduleNotificationSnapshot.PreparedChanges(accepted) }
            if (operation == generation) preparedChanges = rows
            return rows
        }

        /** What the timetable shows now. Name data replaced in the meantime is applied again. */
        private suspend fun changeScope(prepared: ScheduleNotificationSnapshot.PreparedChanges?): ScheduleNotificationSnapshot.ChangeScope? {
            if (prepared == null) return null
            while (true) {
                val mapping = request.mapping()
                val lessons = lessonVisibility(mapping)
                val current = preparedVisibility
                if (current?.mappingRevision == ScheduleNotificationSnapshot.ChangeVisibility.revision(mapping, lessons)) {
                    return ScheduleNotificationSnapshot.ChangeScope(
                        current, international.value, includesChanges.value,
                        prepared.previousRows, prepared.analysis.manualNoticeEvidence,
                    )
                }
                val visibility = withContext(background) {
                    ScheduleNotificationSnapshot.ChangeVisibility(prepared.rows, mapping, lessons)
                }
                if (!dataIsCurrent()) return null
                preparedVisibility = visibility
            }
        }

        private fun ScheduleNotificationSnapshot.reconciling(
            prepared: ScheduleNotificationSnapshot.PreparedChanges?, scope: ScheduleNotificationSnapshot.ChangeScope?,
            classes: Set<String>, changesEnabled: Boolean, specialsEnabled: Boolean,
        ) = reconciling(
            changes = prepared?.changes, specials = request.specials, availability = request.availability,
            today = today(), classes = classes, changesEnabled = changesEnabled, specialsEnabled = specialsEnabled,
            changeDocument = request.changeDocument, personalEdit = request.latestAnalysis?.personalEdit == true, scope = scope,
            unresolved = request.accepted?.takeIf { it.isPartial }?.let { PendingChangeCoverage(it.pendingTargets) },
            undonePersonalRows = request.latestAnalysis?.undonePersonalNoticeFingerprints.orEmpty().toSet(),
        )

        private suspend fun loadBaseline(
            prepared: ScheduleNotificationSnapshot.PreparedChanges?,
        ): ScheduleNotificationSnapshot? {
            baseline?.let { return it }
            val saved = try {
                withContext(background) { baselines.load() }
            } catch (error: CancellationException) {
                throw error
            } catch (error: NotificationBaselineStore.ReadError) {
                if (!mayContinue()) return null
                if (error.code != NotificationBaselineStore.ReadError.Code.invalidStructure) {
                    report(Status.unsupportedFormat)
                    return null
                }
                val unavailable = ScheduleNotificationSnapshot.Readiness.unavailable
                if (ScheduleUpdateNotice.Kind.entries.all { request.availability.state(it.rawValue) == unavailable }) {
                    report(Status.awaitingMaterials)
                    return null
                }
                // Start from the current data without announcing it.
                val scope = changeScope(prepared)
                if (!mayContinue()) return null
                val current = ScheduleNotificationSnapshot().reconciling(prepared, scope, emptySet(), false, false)
                withContext(NonCancellable + background) { baselines.restoreKnownStructure(current) }
                current
            } catch (_: Exception) {
                if (mayContinue()) report(Status.loadFailed)
                return null
            }
            if (operation != generation) return null
            baseline = saved
            return saved
        }

        /** Returns false when the system refused the notification; it stays queued for the next check. */
        private suspend fun deliver(
            kind: ScheduleUpdateNotice.Kind, prepared: ScheduleNotificationSnapshot.PreparedChanges?,
        ): Boolean {
            val notice = baseline?.pending?.get(kind.rawValue) ?: return true
            val shown = shownRevisions(kind.identifier)
            val content = if (kind == ScheduleUpdateNotice.Kind.changes) {
                changeContent(notice, prepared ?: return true, shown) ?: return true
            } else content(kind, notice)
            if (content.revision !in shown && !send(content)) return false
            baseline?.let { save(it.withoutPending(kind.rawValue)) }
            return true
        }

        private suspend fun deliverUnreadable(kind: ScheduleUpdateNotice.Kind): Boolean {
            val notice = baseline?.pending?.get(kind.unreadableKey) ?: return true
            val content = unreadableContent(kind, notice)
            if (content.revision !in shownRevisions(content.identifier) && !send(content)) return false
            baseline?.let { save(it.withoutPending(kind.unreadableKey)) }
            return true
        }

        /** The list only prevents a second notice. An update is sent even if the system does not return it. */
        private fun shownRevisions(identifier: String): Set<String> =
            runCatching { delivery.shownRevisions(identifier) }.getOrDefault(emptySet())

        private fun send(content: NotificationContent): Boolean = runCatching { delivery.send(content) }.isSuccess

        private suspend fun changeContent(
            queued: ScheduleNotificationSnapshot.Pending, prepared: ScheduleNotificationSnapshot.PreparedChanges,
            shown: Set<String>,
        ): NotificationContent? {
            val kind = ScheduleUpdateNotice.Kind.changes
            val current = (baseline ?: return null).acknowledgingHeldChanges(shown)
            while (true) {
                val scope = changeScope(prepared) ?: return null
                if (!mayContinue() || !enabled(kind)) return null
                val classes = selectedClasses()
                val day = today()
                val valid = current.validTargets(queued.changeTargets.orEmpty(), prepared.changes, day, classes, scope)
                val targets = current.undeliveredTargets(valid, shown)
                if (targets.isEmpty()) {
                    save(current.withoutPending(CHANGES))
                    return null
                }
                val notice = ScheduleNotificationSnapshot.notice(targets)
                // Record the acknowledgement before a new notice takes the shared identifier.
                save(current.copy(pending = current.pending + (CHANGES to notice)))
                if (!mayContinue() || !enabled(kind)) return null
                // A preference change during the write can precede its observer's next reconciliation.
                val mapping = scope.visibility.mappingRevision
                val latest = request.mapping()
                if (classes != selectedClasses() || day != today() || scope.international != international.value ||
                    scope.showsChanges != includesChanges.value ||
                    mapping != ScheduleNotificationSnapshot.ChangeVisibility.revision(latest, lessonVisibility(latest))
                ) continue
                val content = content(kind, notice)
                val document = request.changeDocument ?: return content
                return content.copy(
                    information = mapOf(
                        DOCUMENT to ScheduleUpdateNotice.digest(document),
                        CLASSES_VERSION to ScheduleUpdateNotice.selectedClassesRevision(classes, scope.international, mapping),
                    ),
                    days = targets.map { it.date }.distinct().sorted().take(366),
                )
            }
        }
    }

    private fun content(kind: ScheduleUpdateNotice.Kind, notice: ScheduleNotificationSnapshot.Pending): NotificationContent {
        val title = when (kind) {
            ScheduleUpdateNotice.Kind.changes -> tr("時間割変更があります")
            ScheduleUpdateNotice.Kind.exam -> tr("試験時間割が更新されました")
            ScheduleUpdateNotice.Kind.examReturn -> tr("試験返却時間割が更新されました")
        }
        val body = if (kind == ScheduleUpdateNotice.Kind.changes) tr("%lld件の時間割変更を確認してください。", notice.count)
        else tr("時間割で更新内容を確認してください。")
        return NotificationContent(kind.identifier, NotificationCategory.of(kind), title, body, notice.fingerprint)
    }

    private fun unreadableContent(kind: ScheduleUpdateNotice.Kind, notice: ScheduleNotificationSnapshot.Pending): NotificationContent {
        val title = when (kind) {
            ScheduleUpdateNotice.Kind.changes -> tr("時間割変更が更新されました")
            ScheduleUpdateNotice.Kind.exam -> tr("試験時間割が更新されました")
            ScheduleUpdateNotice.Kind.examReturn -> tr("試験返却時間割が更新されました")
        }
        val body = tr("読み取れない部分があります。元のファイルを確認してください。")
        return NotificationContent(kind.unreadableIdentifier, NotificationCategory.of(kind), title, body, notice.fingerprint)
    }

    // endregion

    private fun today() = now().schoolDate
    private fun currentPeriod() = SchoolDataPeriod.current(now())

    private fun lessonVisibility(mapping: SchoolNames?) =
        LessonVisibility(ArtElective.fromRawValue(art.value), selectedClasses(), mapping?.rules)

    private fun selectedClasses(): Set<String> = selectedClassesPreference.value.split('|').filter { it.isNotEmpty() }
        .mapTo(mutableSetOf()) { ChangeNormalizer.canonicalClassName(it) }

    private fun report(status: Status?) = mutableState.update { it.copy(status = status) }

    /** Requires [work]. */
    private suspend fun save(value: ScheduleNotificationSnapshot) = withContext(NonCancellable) {
        withContext(background) { baselines.save(value) }
        baseline = value
    }

    private suspend fun saveReporting(value: ScheduleNotificationSnapshot): Boolean = try {
        save(value)
        true
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        report(Status.saveFailed)
        false
    }

    companion object {
        const val DOCUMENT = "document"
        const val CLASSES_VERSION = "selectedClassesVersion"
        const val COUNTDOWN_ID = "countdownID"
        const val TARGET_KEY = "targetKey"
    }
}
