package jp.n624.takupoke.core.countdown

import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.schoolDate
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.notifications.NotificationDelivery
import jp.n624.takupoke.core.status.StatusPresentation
import jp.n624.takupoke.core.widget.WidgetSnapshotBuilder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class CountdownState(
    val library: CountdownLibrary = CountdownLibrary(),
    val cards: List<CountdownCard> = emptyList(),
    val day: LocalDate = SchoolDate.today(),
    val feedback: StatusPresentation? = null,
    val storageState: StorageState = StorageState.unloaded,
    val storageActionInProgress: Boolean = false,
    val notificationStatuses: Map<CountdownNoticeTarget, String> = emptyMap(),
    val publicEvents: List<CountdownPublicEvent> = emptyList(),
    val automaticSchoolExams: List<CountdownPublicEvent> = emptyList(),
    val automaticProgress: CountdownExamProgress? = null,
    val classProgressUnavailable: Boolean = false,
    /** Every card that can have reminders; null before the first update. */
    val notificationCards: Map<CountdownNoticeTarget, CountdownCard>? = null,
    /** Widget coverage includes earlier days and exams hidden by fixed registrations. */
    val automaticCandidates: List<CountdownCard> = emptyList(),
) {
    @Suppress("EnumEntryName")
    enum class StorageState { unloaded, ready, unavailable, corrupt }

    val isConfigured: Boolean get() = library.registrations.isNotEmpty() || library.automatic.enabled
    val homeCards: List<CountdownCard> get() = CountdownCard.home(cards, day)

    fun notificationCard(target: CountdownNoticeTarget): CountdownCard? = notificationCards?.get(target)

    fun isWaitingForNotificationTarget(target: CountdownNoticeTarget): Boolean = when {
        storageState == StorageState.unloaded -> true
        storageState != StorageState.ready -> false
        notificationCards == null -> true
        else -> notificationCards.values.any { it.id == target.id && it.availability == CountdownAvailability.loading }
    }
}

/**
 * The registered and automatic countdowns, their storage and their reminders. Work runs on [io], one
 * operation at a time. [inputs] is read on [main]; it returns null while the other areas cannot be used,
 * for example before the current half year is opened, and the cards and reminders then stay as they are.
 */
class CountdownModel(
    private val store: CountdownStore,
    private val reminders: CountdownReminders,
    private val delivery: NotificationDelivery,
    private val inputs: (Instant) -> CountdownInputs?,
    private val main: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Instant = Instant::now,
) {
    data class AutomaticDraftPreview(
        val progress: CountdownExamProgress? = null,
        val availability: CountdownAvailability? = null,
        val classProgressUnavailable: Boolean = false,
    )

    private val mutable = MutableStateFlow(CountdownState())
    val state: StateFlow<CountdownState> = mutable.asStateFlow()

    private val access = Mutex()
    private val publishedEvents = CountdownEventCache()

    /** The first class exam seen with an old progress date; the date is bound to it only while it is still shown. */
    private var legacyProgressTarget: CountdownExamProgressKey? = null
    private var decidedLegacyProgressTarget = false

    private val current: CountdownState get() = mutable.value
    private val ready: Boolean get() = current.storageState == CountdownState.StorageState.ready

    private fun change(block: (CountdownState) -> CountdownState) {
        mutable.value = block(mutable.value)
    }

    private fun report(title: String, tone: StatusPresentation.Tone = StatusPresentation.Tone.attention) =
        change { it.copy(feedback = StatusPresentation(title, tone)) }

    private suspend fun <T> exclusive(block: suspend () -> T): T = access.withLock { withContext(io) { block() } }

    private suspend fun readInputs(at: Instant): CountdownInputs? = withContext(main) { inputs(at) }

    // region Storage

    suspend fun load() = exclusive { openStorage(reportFailure = false) }

    private fun openStorage(reportFailure: Boolean) {
        if (ready || current.storageActionInProgress) return
        try {
            val library = store.load()
            store.discardUnusedClassProgress(library.classProgressFile)
            change { it.copy(library = library, storageState = CountdownState.StorageState.ready, feedback = null) }
        } catch (error: Exception) {
            val corrupt = (error as? CountdownStore.ReadError)?.kind == CountdownStore.ReadError.Kind.corrupt
            val next = if (corrupt) CountdownState.StorageState.corrupt else CountdownState.StorageState.unavailable
            val changed = current.storageState != next
            change { it.copy(storageState = next) }
            if (changed || reportFailure) report(tr("保存したカウントダウンを読み込めません。端末内の登録は保持しています。"))
        }
    }

    suspend fun retryStorageLoad() = exclusive {
        openStorage(reportFailure = true)
        evaluate(now())
    }

    suspend fun recoverCorruptStorage() = exclusive {
        if (current.storageState != CountdownState.StorageState.corrupt) return@exclusive
        change { it.copy(storageActionInProgress = true) }
        val outcome = runCatching { store.preserveCorruptFileAndReset() }
        val failure = outcome.exceptionOrNull()
        if (failure == null) {
            store.discardUnusedClassProgress(null)
            val removed = reminders.removeAll()
            change {
                it.copy(
                    library = CountdownLibrary(), storageState = CountdownState.StorageState.ready,
                    storageActionInProgress = false,
                )
            }
            if (removed) report(tr("元のファイルを保全して、カウントダウンを初期化しました。"), StatusPresentation.Tone.good)
            else report(tr("元のファイルを保全して初期化しました。以前の予約済み通知は確認できていません。"))
        } else {
            change { it.copy(storageActionInProgress = false) }
            openStorage(reportFailure = true)
            val readable = (failure as? CountdownStore.ReadError)?.kind == CountdownStore.ReadError.Kind.noLongerCorrupt
            if (!ready && !readable) report(tr("初期化できませんでした。元のファイルを保持しています。"))
        }
        evaluate(now())
    }

    suspend fun stopNoticesWhileStorageIsUnavailable() = exclusive {
        val state = current.storageState
        if (state != CountdownState.StorageState.unavailable && state != CountdownState.StorageState.corrupt) return@exclusive
        change { it.copy(storageActionInProgress = true) }
        val removed = reminders.removeAll()
        change { it.copy(storageActionInProgress = false) }
        if (removed) {
            report(tr("予約済みのカウントダウン通知を取り消しました。元のファイルは保持しています。"), StatusPresentation.Tone.good)
        } else {
            report(tr("予約済みのカウントダウン通知を確認できません。もう一度お試しください。"))
        }
    }

    // endregion
    // region Editing

    suspend fun save(registration: CountdownRegistration, original: CountdownRegistration? = null): Boolean = exclusive {
        val saved = current.library.registrations
        val index = saved.indexOfFirst { it.id == registration.id }
        val existing = saved.getOrNull(index)
        if (original?.withPublishedDatesOf(existing) != existing) {
            report(tr("編集中に予定が変更または削除されたため、保存できませんでした。一覧で現在の予定を確認してください。"))
            return@exclusive false
        }
        val next = if (index < 0) saved + registration else saved.toMutableList().also {
            it[index] = registration.withPublishedDatesOf(existing)
        }
        commit(current.library.copy(registrations = next))
    }

    private fun CountdownRegistration.withPublishedDatesOf(saved: CountdownRegistration?): CountdownRegistration {
        val school = target as? CountdownRegistration.Target.School ?: return this
        val latest = saved?.target as? CountdownRegistration.Target.School ?: return this
        if (school.reference != latest.reference) return this
        return copy(target = school.copy(lastSaved = latest.lastSaved))
    }

    suspend fun delete(id: UUID): Boolean = exclusive {
        commit(current.library.copy(registrations = current.library.registrations.filter { it.id != id }))
    }

    private fun CountdownLibrary.matchesAutomatic(original: CountdownLibrary, edit: CountdownOriginEdit?): Boolean {
        val before = original.automatic
        if (automatic.enabled != before.enabled || automatic.mode != before.mode || automatic.preferences != before.preferences) {
            return false
        }
        if (edit == null) return true
        if (edit == CountdownOriginEdit.DiscardUnlinked || edit is CountdownOriginEdit.Change && edit.useUnlinked) {
            if (automatic.unlinkedProgressStart != before.unlinkedProgressStart) return false
        }
        if (edit !is CountdownOriginEdit.Change) return true
        if (edit.key.isPrivate) return classProgressFile == original.classProgressFile
        return automatic.customOrigins?.find { it.key == edit.key } == before.customOrigins?.find { it.key == edit.key }
    }

    suspend fun save(
        automatic: CountdownAutomatic, original: CountdownLibrary, originEdit: CountdownOriginEdit? = null,
    ): Boolean = exclusive {
        val library = current.library
        if (!library.matchesAutomatic(original, originEdit)) {
            report(tr("編集中に試験の自動表示の設定が変更されたため、保存できませんでした。設定を開き直してください。"))
            return@exclusive false
        }
        var next = automatic.copy(
            customOrigins = library.automatic.customOrigins,
            unlinkedProgressStart = library.automatic.unlinkedProgressStart,
        )
        var classProgress: CountdownClassProgress? = null
        when (originEdit) {
            null -> Unit
            CountdownOriginEdit.DiscardUnlinked -> next = next.copy(unlinkedProgressStart = null)
            is CountdownOriginEdit.Change -> {
                val (key, date, useUnlinked) = originEdit
                val time = now()
                val inputs = readInputs(time)
                val progress = inputs?.let { preview(automatic, it, time).progress }
                if (progress == null || progress.key != key) {
                    report(tr("対象の試験が変わりました。起点日を選び直してください。"))
                    return@exclusive false
                }
                if (date != null && (!date.isValidCalendarDay || date >= progress.goal)) {
                    report(tr("進捗の起点日は、目標日より前に設定してください。"))
                    return@exclusive false
                }
                if (useUnlinked) next = next.copy(unlinkedProgressStart = null)
                if (key.isPrivate) {
                    val stored = inputs.loadedPeriod?.let(::storedClassProgress)
                    if (stored == null) {
                        report(tr("この試験の起点日の保存先を確認できません。しばらく待って再試行してください。"))
                        return@exclusive false
                    }
                    // The fallback key describes just this one day. Remove it when the user edits the now-known period.
                    val entries = if (key is CountdownExamProgressKey.ClassPeriod) {
                        val fallback = CountdownExamProgressKey.ClassDay(key.scope, progress.goal)
                        CountdownCustomProgress.replacing(fallback, null, stored.entries)
                    } else stored.entries
                    classProgress = stored.copy(entries = CountdownCustomProgress.replacing(key, date, entries))
                } else {
                    val origins = CountdownCustomProgress.replacing(key, date, next.customOrigins.orEmpty())
                    next = next.copy(customOrigins = origins)
                }
            }
        }
        commit(library.copy(automatic = next), classProgress)
    }

    private suspend fun commit(draft: CountdownLibrary, classProgress: CountdownClassProgress? = null): Boolean {
        if (!ready) return false
        val previous = current.library
        val next = try {
            if (classProgress != null) store.save(draft, classProgress) else draft.also(store::save)
        } catch (_: Exception) {
            report(tr("カウントダウンを保存できません。前の設定を保持しています。"))
            return false
        }
        change { it.copy(library = next, feedback = null) }
        removeDisabledNotices(previous, next)
        evaluate(now())
        return true
    }

    /** Withdraws them at once, also when the other data cannot be read now. */
    private fun removeDisabledNotices(previous: CountdownLibrary, next: CountdownLibrary) {
        val disabled = notifying(previous) - notifying(next)
        if (disabled.isEmpty()) return
        reminders.remove { it.id in disabled }
        change { state -> state.copy(notificationStatuses = state.notificationStatuses.filterKeys { it.id !in disabled }) }
    }

    private fun notifying(library: CountdownLibrary): Set<UUID> = buildSet {
        library.registrations.filter { it.preferences.notifications }.forEach { add(it.id) }
        if (library.automatic.enabled && library.automatic.preferences.notifications) add(library.automatic.id)
    }

    /** The app observes a grant from either editor or the timetable and refreshes the reservations. */
    suspend fun notificationPermission() {
        try {
            delivery.requestAuthorization()
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            report(tr("通知の許可を確認できません。端末の通知設定を確認してください。"))
        }
    }

    // endregion
    // region Evaluation

    /** Call when an input changed, on a new day, and when the app becomes active. */
    suspend fun update(at: Instant = now()) = exclusive {
        openStorage(reportFailure = false)
        evaluate(at)
    }

    private suspend fun evaluate(at: Instant) {
        if (!ready) return
        val inputs = readInputs(at) ?: return
        val today = at.schoolDate
        val index = publishedEvents.index(inputs.events)
        followPublishedDates(index)
        val evaluation = CountdownEvaluation(inputs, index, today, at)
        val library = current.library
        val automatic = library.automatic
        val fixed = library.registrations.map(evaluation::fixed)
        val classProgress = classProgress(automatic, inputs, today)
        val evaluated = evaluation.automatic(automatic, fixed.mapNotNull { it.reference }.toSet(), classProgress)
        val displayed = evaluated.cards.displayed
        if (library.canMigrateProgress(displayed?.availability) && migrate(library, displayed, classProgress)) return evaluate(at)

        val first = WidgetSnapshotBuilder.firstDay(today)
        val earlier = evaluation.earlierExams(automatic, first)
        // An ongoing exam may have started before one that already ended.
        val candidates = if (earlier.isEmpty()) evaluated.cards.ordered
            else CountdownCard.sorted(earlier + evaluated.cards.ordered, first)
        val targets = fixed + evaluated.cards.notificationTargets
        val previousIndex = current.notificationCards
        val cards = previousIndex?.takeIf { CountdownNotice.matchesIndex(it, targets) } ?: targets.associateBy { it.noticeTarget }
        val keepsExams = automatic.preferences.notifications && displayed != null && displayed.dates == null &&
            displayed.availability.keepsReservations
        val byClass = automatic.mode == CountdownExamMode.selectedClass
        val statuses = reminders.reconcile(
            CountdownNoticePlan(
                CountdownNotice.planned(targets, at), cards,
                keptClassScope = if (keepsExams && byClass) inputs.selection.scope else null,
                keepsSchoolExams = keepsExams && !byClass,
                activeReminderKeys = automatic.preferences.reminders.map { it.key }.toSet(),
            ),
        )
        change {
            it.copy(
                cards = CountdownCard.sorted(fixed + listOfNotNull(displayed), today),
                automaticCandidates = candidates,
                day = today,
                publicEvents = index.events,
                automaticSchoolExams = evaluated.schoolExams,
                automaticProgress = displayed?.examProgress,
                classProgressUnavailable = displayed?.examProgress?.key?.isPrivate == true && classProgress == null,
                notificationCards = cards,
                notificationStatuses = statuses,
            )
        }
    }

    /** A registered school event follows the published event with the same ID. */
    private fun followPublishedDates(index: CountdownEventCache.Index) {
        val library = current.library
        if (library.version != CountdownLibrary.currentVersion) return
        val next = library.copy(
            registrations = library.registrations.map { registration ->
                val target = registration.target as? CountdownRegistration.Target.School ?: return@map registration
                val dates = index.byReference[target.reference]?.dates ?: return@map registration
                if (dates == target.lastSaved) registration else registration.copy(target = target.copy(lastSaved = dates))
            },
        )
        if (next == library) return
        try {
            store.save(next)
            change { it.copy(library = next, feedback = null) }
        } catch (_: Exception) {
            report(tr("カウントダウンを保存できません。前の設定を保持しています。"))
        }
    }

    private fun classProgress(automatic: CountdownAutomatic, inputs: CountdownInputs, today: LocalDate): CountdownClassProgress? {
        if (!automatic.enabled || automatic.mode != CountdownExamMode.selectedClass) return null
        return inputs.loadedPeriod?.takeIf { it == SchoolDataPeriod(today) }?.let(::storedClassProgress)
    }

    private fun storedClassProgress(period: SchoolDataPeriod): CountdownClassProgress? =
        runCatching { store.loadClassProgress(current.library.classProgressFile, period) }.getOrNull()

    private fun migrate(library: CountdownLibrary, displayed: CountdownCard?, classProgress: CountdownClassProgress?): Boolean {
        val key = displayed?.examProgress?.key
        if (!decidedLegacyProgressTarget) {
            if (displayed?.availability?.usesSavedDates == true) legacyProgressTarget = key
            decidedLegacyProgressTarget = true
        }
        return try {
            val next = store.saveMigratingProgress(library, key.takeIf { it == legacyProgressTarget }, classProgress)
            legacyProgressTarget = null
            change { it.copy(library = next, feedback = null) }
            true
        } catch (_: Exception) {
            report(tr("カウントダウンを移行できません。前の設定を保持しています。"))
            false
        }
    }

    /** The exam and progress start an unsaved automatic setting would show. */
    suspend fun previewAutomatic(draft: CountdownAutomatic, at: Instant = now()): AutomaticDraftPreview = exclusive {
        val inputs = if (ready) readInputs(at) else null
        if (inputs == null) AutomaticDraftPreview() else preview(draft, inputs, at)
    }

    private fun preview(draft: CountdownAutomatic, inputs: CountdownInputs, at: Instant): AutomaticDraftPreview {
        if (!draft.enabled || !ready) return AutomaticDraftPreview()
        val today = at.schoolDate
        val references = current.library.registrations.mapNotNull { it.reference }.toSet()
        val classProgress = classProgress(draft, inputs, today)
        val card = CountdownEvaluation(inputs, publishedEvents.index(inputs.events), today, at)
            .automatic(draft, references, classProgress).cards.displayed
        val progress = card?.examProgress?.takeIf { card.availability.usesSavedDates }
        return AutomaticDraftPreview(progress, card?.availability, progress?.key?.isPrivate == true && classProgress == null)
    }

    // endregion

    /** The saved school data cannot be opened now. The reservations stay: none is due after its period ends. */
    suspend fun hidePrivateCards() = exclusive { hidePrivate() }

    /** Before the school data of the half year is deleted. False when a reminder could not be withdrawn. */
    suspend fun expirePrivateNotices(): Boolean = exclusive {
        hidePrivate()
        reminders.expirePrivate()
    }

    private fun hidePrivate() {
        if (legacyProgressTarget?.isPrivate == true) legacyProgressTarget = null
        change { state ->
            state.copy(
                cards = state.cards.filter { !it.isPrivate },
                automaticCandidates = state.automaticCandidates.filter { !it.isPrivate },
                automaticProgress = state.automaticProgress?.takeIf { !it.key.isPrivate },
                notificationCards = state.notificationCards?.filterValues { !it.isPrivate },
            )
        }
    }
}
