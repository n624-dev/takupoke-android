package jp.n624.takupoke.core.materials

import java.io.File
import java.util.UUID
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Step
import jp.n624.takupoke.core.pdf.PDFParseAttempt
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.recovery.RecoveryAdoptionResult
import jp.n624.takupoke.core.recovery.RecoveryConversion
import jp.n624.takupoke.core.recovery.RecoveryPolicy
import jp.n624.takupoke.core.recovery.RecoveryPreview
import jp.n624.takupoke.core.recovery.RecoverySelectedSource
import jp.n624.takupoke.core.recovery.recoveryKind
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleAvailability
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleLesson
import jp.n624.takupoke.core.special.SpecialScheduleRecord
import jp.n624.takupoke.core.special.SpecialScheduleSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

val SpecialScheduleKind.source: Source
    get() = if (this == SpecialScheduleKind.exam) Source.exam else Source.examReturn

/** The text-free positions around one lesson, requested by the user. Never saved. */
data class ReturnPositionsReport(val lesson: SpecialScheduleLesson, val text: String)

data class SpecialSchedulesModelState(
    val records: Map<SpecialScheduleKind, SpecialScheduleRecord> = emptyMap(),
    val sources: Map<SpecialScheduleKind, SpecialScheduleSource> = emptyMap(),
    val acquisitionAttempts: Map<SpecialScheduleKind, AcquisitionAttempt> = emptyMap(),
    val urls: Map<SpecialScheduleKind, File> = emptyMap(),
    val analysisPDFURLs: Map<SpecialScheduleKind, File> = emptyMap(),
    val rejectedRecoveryKinds: Set<SpecialScheduleKind> = emptySet(),
    val scheduleAnalyses: List<SpecialScheduleAnalysis> = emptyList(),
    /** Changes only with [scheduleAnalyses]. */
    val scheduleGeneration: UUID = UUID.randomUUID(),
    /** Kept only until the next operation. */
    val returnPositions: ReturnPositionsReport? = null,
    val operation: FileOperationState = FileOperationState(),
) {
    val ready: Boolean get() = operation.ready
    val busy: Boolean get() = operation.busy
    val message: String? get() = operation.message
    val failed: Boolean get() = operation.failed
    val wasPartiallyRecovered: Boolean get() = operation.wasPartiallyRecovered

    val availability: SpecialScheduleAvailability
        get() = SpecialScheduleAvailability(operation.savedFilesAvailable, busy, failed, sources, records, acquisitionAttempts)
}

/**
 * The exam and exam return timetables.
 *
 * @param onSelectionRemoved called on the main thread after a document was removed, to forget its notifications.
 */
class SpecialSchedulesModel(
    files: FileServices,
    private val onSelectionRemoved: (SpecialScheduleKind) -> Unit = {},
) : SelectedFilesModel<SpecialScheduleKind, SpecialScheduleStore, SpecialSchedulesModel.Projection>(
    files, "takupoke-special-schedules", SpecialScheduleKind.entries.associateWith { it.source },
) {
    /** Everything the screens show, taken from the store in one step. */
    class Projection internal constructor(
        internal val display: SpecialScheduleStore.Displayable,
        internal val sources: Map<SpecialScheduleKind, SpecialScheduleSource>,
        internal val attempts: Map<SpecialScheduleKind, AcquisitionAttempt>,
        internal val urls: Map<SpecialScheduleKind, File>,
        internal val analysisPDFURLs: Map<SpecialScheduleKind, File>,
    )

    private val mutableState = MutableStateFlow(SpecialSchedulesModelState())
    val state: StateFlow<SpecialSchedulesModelState> = mutableState.asStateFlow()

    /** Named in the message when saving fails for an unknown reason. */
    private var reportedKind: SpecialScheduleKind? = null

    override var operation: FileOperationState
        get() = mutableState.value.operation
        set(value) = mutableState.update { it.copy(operation = value) }

    // The shared operations

    override fun open() = SpecialScheduleStore(File(files.root, FileServices.SPECIALS))

    override fun project(worker: SpecialScheduleStore): Projection {
        val display = worker.displayableRecords()
        fun urls(kinds: Collection<SpecialScheduleKind>, url: (SpecialScheduleKind) -> File?) =
            kinds.mapNotNull { kind -> url(kind)?.takeIf { it.isFile }?.let { kind to it } }.toMap()
        return Projection(
            display, worker.sources, worker.acquisitionAttempts, urls(SpecialScheduleKind.entries, worker::selectedURL),
            urls(display.records.keys, worker::savedURL),
        )
    }

    override fun wasPartiallyRecovered(worker: SpecialScheduleStore): Boolean = worker.wasPartiallyRecovered

    override fun apply(projection: Projection) = mutableState.update { old ->
        val analyses = projection.display.records.entries.sortedBy { it.key.name }.map { it.value.analysis }
        old.copy(
            records = projection.display.records,
            sources = projection.sources,
            acquisitionAttempts = projection.attempts,
            urls = projection.urls,
            analysisPDFURLs = projection.analysisPDFURLs,
            rejectedRecoveryKinds = projection.display.rejected,
            scheduleAnalyses = analyses,
            returnPositions = null,
            scheduleGeneration = if (analyses == old.scheduleAnalyses) old.scheduleGeneration else UUID.randomUUID(),
        )
    }

    override fun clearProjection() {
        mutableState.value = SpecialSchedulesModelState()
    }

    override fun selected(): Map<SpecialScheduleKind, SourceGrant?> = mutableState.value.sources.mapValues { it.value.grant }

    override fun failureMessage(error: Throwable): String = FileOperationOutcome.knownMessage(error)
        ?: tr("%@を保存できませんでした。", reportedKind?.title ?: tr("試験時間割・試験返却時間割"))

    override fun load() = start(null, success = null, work = ::recoverStoredAnalyses)

    override fun outdatedAnalyses(worker: SpecialScheduleStore): Map<Source, SpecialScheduleKind> =
        worker.records.filter { (kind, record) ->
            record.analysis.recovery == null && record.analysis.version < SpecialScheduleAnalysis.parserVersion &&
                record.failedUpgradeVersion != SpecialScheduleAnalysis.parserVersion &&
                (record.digest != worker.sources[kind]?.digest || needsAnalysis(worker, kind))
        }.keys.associateBy { it.source }

    private fun recoverStoredAnalyses(store: SpecialScheduleStore, control: AcquisitionControl) {
        val outdated = outdatedAnalyses(store)
        control.upgradeStored(outdated.keys, files.diagnostics) { source ->
            val kind = outdated.getValue(source)
            val record = store.records.getValue(kind)
            fun matches(file: File?) = file != null &&
                MaterialFileReader.matchesStoredCopy(file, record.byteCount, record.digest, isWorkbook = false)
            val selected = store.selectedURL(kind).takeIf { record.digest == store.sources[kind]?.digest }
            val previous = !matches(selected)
            if (previous) {
                val saved = store.savedURL(kind)
                if (saved == selected || !matches(saved)) return@upgradeStored
            }
            pipeline(store, kind, FilePipeline.Reason.automatic, control, previous) { isolated, inner ->
                analyze(isolated, kind, inner, previous)
            }
        }
    }

    private fun start(
        kind: SpecialScheduleKind?,
        success: String?,
        succeeded: () -> Unit = {},
        onStart: () -> Unit = {},
        work: (SpecialScheduleStore, AcquisitionControl) -> Unit,
    ) {
        if (operation.busy || isRetired) return
        reportedKind = kind
        mutableState.update { it.copy(returnPositions = null) }
        perform(success, succeeded = { succeeded() }, onStart = onStart) { store, control ->
            control.check()
            work(store, control)
        }
    }

    // Selecting and checking

    fun importPDF(selection: ScopedMaterialSelection, kind: SpecialScheduleKind, finished: SelectionCompletion = { null }) =
        select(selection, kind, finished)

    override fun startSelection(kind: SpecialScheduleKind, selection: ScopedMaterialSelection): Boolean {
        start(
            kind, tr("%@を解析して保存しました。", kind.title), onStart = { bindChecks(setOf(kind.source), selection = true) },
        ) { store, control ->
            pipeline(store, kind, FilePipeline.Reason.selection, control) { isolated, inner ->
                acquire(isolated, kind, selection.url, null, inner, requestID = selection.requestID)
                analyze(isolated, kind, inner)
            }
        }
        return true
    }

    fun analyzePDF(kind: SpecialScheduleKind) {
        start(kind, tr("%@を解析して保存しました。", kind.title)) { store, control ->
            pipeline(store, kind, FilePipeline.Reason.manual, control) { isolated, inner -> analyze(isolated, kind, inner) }
        }
    }

    /** Reads the saved original of the shown return timetable again and records positions only. Saves nothing. */
    fun diagnoseReturnLesson(lesson: SpecialScheduleLesson) {
        var report: String? = null
        start(
            kind = null,
            success = tr("位置情報を取得しました。コピーして開発相談へ貼り付けてください。"),
            succeeded = { mutableState.update { it.copy(returnPositions = report?.let { text -> ReturnPositionsReport(lesson, text) }) } },
        ) { store, control ->
            val check = pdfCheck(control)
            val url = store.savedURL(SpecialScheduleKind.examReturn)
            val record = store.records[SpecialScheduleKind.examReturn]
            if (url == null || record == null || lesson !in record.analysis.lessons) throw PDFParseError(PDFParseError.Code.storage)
            val text = try {
                files.analyzer.returnPositions(url, lesson, record.digest, record.originalName, check)
            } catch (error: Exception) {
                throw error as? PDFParseError ?: PDFParseError(PDFParseError.Code.unreadable)
            }
            check()
            report = text ?: throw PDFParseError(PDFParseError.Code.unsupported)
        }
    }

    override fun refresh(kind: SpecialScheduleKind) {
        if (!operation.savedFilesAvailable || isRetired || mutableState.value.sources[kind]?.grant == null || defersRefresh(kind)) return
        start(null, tr("%@を再取得して解析しました。", kind.title)) { store, control ->
            refreshSelectedFiles(store, setOf(kind.source), control, FilePipeline.Reason.manual, force = true)
        }
    }

    override fun startCheck(requested: Set<Source>) = start(
        null, tr("選択済みファイルの更新を確認しました。"), onStart = { bindChecks(requested) },
    ) { store, control ->
        refreshSelectedFiles(store, requested, control, FilePipeline.Reason.manual)
    }

    override fun startAutomaticRefresh(requested: Set<Source>) = start(null, success = null) { store, control ->
        refreshSelectedFiles(store, requested, control, FilePipeline.Reason.automatic)
    }

    override fun backgroundCheck(): BackgroundCheck<SpecialScheduleStore> {
        reportedKind = null
        return BackgroundCheck(
            success = null,
            load = ::recoverStoredAnalyses,
            granted = { store -> store.sources.filterValues { it.grant != null }.keys.map { it.source }.toSet() },
            refresh = { store, requested, control ->
                refreshSelectedFiles(store, requested, control, FilePipeline.Reason.background)
            },
        )
    }

    // Removing

    fun canRemoveSelection(kind: SpecialScheduleKind): Boolean = operation.savedFilesAvailable && !operation.busy && !isRetired &&
        kind in mutableState.value.sources && !files.pipeline.isRecovering(kind.source)

    /** Deletes this app's copy, its analysis and the permission. The original stays where it is. */
    fun removeSelection(kind: SpecialScheduleKind) {
        if (!canRemoveSelection(kind)) return
        files.pipeline.clearTerminalStatus(kind.source)
        forgetPending(kind)
        start(kind, tr("%@の選択を解除しました。", kind.title), succeeded = { onSelectionRemoved(kind) }) { store, control ->
            if (control.period != files.currentPeriod()) throw FilePipeline.Failure.stale
            store.removeSelection(kind)
        }
    }

    // On the queue

    private fun pipeline(
        store: SpecialScheduleStore,
        kind: SpecialScheduleKind,
        reason: FilePipeline.Reason,
        control: AcquisitionControl,
        previous: Boolean = false,
        operation: (SpecialScheduleStore, AcquisitionControl) -> Unit,
    ) {
        class Outcome(val store: SpecialScheduleStore, val failure: Exception?, val acquired: Set<Source>)

        val source = kind.source
        if (control.isSkipped(source)) throw FilePipeline.Failure.cancelled
        val started = uptimeSeconds()
        val expected = store.pipelineIdentity(kind)
        val snapshot = store.pipelineSnapshot(kind)
        val workspace = files.workspace.Lease()
        files.pipeline.run(
            source = source,
            reason = reason,
            period = control.period,
            cancelled = {
                control.check()
                if (control.isSkipped(source)) throw FilePipeline.Failure.cancelled
            },
            registerCancellation = control::registerCancellationTarget,
            work = { ticket ->
                val root = workspace.create()
                ticket.check()
                val isolated = snapshot.open(root)
                ticket.check()
                val inner = AcquisitionControl(control.provider, period = control.period, pipelineTicket = ticket)
                val failure = files.recordedFailure(ticket, reason) { operation(isolated, inner) }
                if (previous && failure is PDFParseError) isolated.recordFailure(failure, kind, previousCopy = true)
                if (failure != null && !previous) record(failure, isolated, kind)
                Outcome(isolated, failure, inner.acquiredProviderSources)
            },
            cleanup = workspace::removeAll,
            retryQueue = queue,
            requestID = control.operationID,
            budgetStartedAt = started,
            expectedIntent = control.intentSnapshot[source],
            commit = { outcome, ticket ->
                store.acceptPipeline(outcome.store, kind, expected, ticket, files.currentPeriod())
                outcome.acquired.forEach(control::recordProviderAcquisition)
                outcome.failure?.let { throw it }
            },
        )
    }

    private fun record(failure: Exception, store: SpecialScheduleStore, kind: SpecialScheduleKind) {
        runCatching {
            if (failure is PDFParseError && kind in store.sources) {
                store.recordFailure(failure, kind)
            } else {
                store.recordAcquisitionFailure(kind, failure)
            }
        }
    }

    /**
     * @param grant the permission saved with this document; null when it was just selected.
     * @param keepsUnchanged leaves the saved copy when the contents are the same.
     * @return whether another file was saved.
     */
    private fun acquire(
        store: SpecialScheduleStore,
        kind: SpecialScheduleKind,
        url: String,
        grant: SourceGrant?,
        control: AcquisitionControl,
        keepsUnchanged: Boolean = false,
        requestID: String? = null,
    ): Boolean {
        val staged = store.newStagingURL()
        try {
            val file = control.copyProviderFile(url, staged, kind.source, "pdf")
            control.pipelineTicket?.enter(FilePipeline.Stage.access)
            val permission = grant ?: control.provider.grant(url, file.name).copy(requestID = requestID)
            val same = grant != null && file.digest == store.sources[kind]?.digest
            if (grant != null) files.diagnostics.record(if (same) Step.hashSame else Step.hashChanged, kind.source)
            control.pipelineTicket?.enter(FilePipeline.Stage.validating)
            control.check()
            val unchanged = same && keepsUnchanged && store.hasSelectedFile(kind)
            if (unchanged) {
                control.pipelineTicket?.unchanged()
                store.recordSuccessfulCheck(kind, file.digest, file.name)
            } else {
                store.saveSelection(staged, kind, file.name, file.count, file.digest, permission)
            }
            control.pipelineTicket?.afterCommit(file.receipt::acknowledge) ?: file.receipt.acknowledge()
            control.recordProviderAcquisition(kind.source)
            return !unchanged
        } finally {
            store.discardStaging(staged)
        }
    }

    private fun analyze(store: SpecialScheduleStore, kind: SpecialScheduleKind, control: AcquisitionControl, previous: Boolean = false) {
        val check = pdfCheck(control)
        val source = store.sources[kind]
        val saved = if (previous) store.records[kind] else null
        val url = if (previous) store.savedURL(kind) else store.selectedURL(kind)
        if (source == null || url == null) throw PDFParseError(PDFParseError.Code.unreadable)
        control.pipelineTicket?.enter(FilePipeline.Stage.parsing)
        val analysis = try {
            files.analyzer.special(url, kind, saved?.digest ?: source.digest, saved?.originalName ?: source.originalName, check)
        } catch (error: Exception) {
            throw error as? PDFParseError ?: PDFParseError(PDFParseError.Code.unreadable)
        }
        control.pipelineTicket?.enter(FilePipeline.Stage.validating)
        check()
        try {
            if (saved != null) store.upgradePreviousAnalysis(saved, analysis) else store.acceptParsedAnalysis(analysis, url, check)
        } catch (error: Exception) {
            throw error as? PDFParseError ?: PDFParseError(PDFParseError.Code.storage)
        }
        control.pipelineTicket?.parsed()
    }

    private fun refreshSelectedFiles(
        store: SpecialScheduleStore,
        requested: Set<Source>,
        control: AcquisitionControl,
        reason: FilePipeline.Reason,
        force: Boolean = false,
    ) {
        val kinds = SpecialScheduleKind.entries.filter { it.source in requested && it in store.sources }.associateBy { it.source }
        SelectedFileRefresher.refresh(kinds.keys.toList(), files.diagnostics, control::check) { source ->
            val kind = kinds.getValue(source)
            pipeline(store, kind, reason, control) { isolated, inner ->
                val grant = isolated.sources[kind]?.grant
                if (reason == FilePipeline.Reason.manual && grant == null) throw MaterialError(MaterialError.Code.accessExpired)
                val outdated = needsAnalysis(isolated, kind)
                // The original is read first: a damaged old copy must not prevent getting its replacement.
                val changed = grant != null && acquire(isolated, kind, grant.bookmark, grant, inner, keepsUnchanged = !force)
                if (changed || outdated || force) analyze(isolated, kind, inner)
            }
        }
    }

    private fun needsAnalysis(store: SpecialScheduleStore, kind: SpecialScheduleKind): Boolean {
        val source = store.sources[kind] ?: return false
        val saved = store.records[kind]?.takeIf { MaterialRecovery.trustsAcquisitionCache(it.analysis, source.digest) }
        val lacksClocks = kind == SpecialScheduleKind.exam && source.failure == null && saved?.digest == source.digest &&
            saved.analysis.consecutiveTimes == null && saved.analysis.recoveredExamClockEvidence == null
        return lacksClocks || PDFParseAttempt.needsAnalysis(
            digest = source.digest, parserVersion = SpecialScheduleAnalysis.parserVersion, analysisDigest = saved?.digest,
            analysisVersion = saved?.analysis?.version, attemptDigest = source.digest, failure = source.failure,
            attemptVersion = source.attemptParserVersion,
        )
    }

    // Recovery of an unreadable PDF

    /** The saved PDF a recovery may read, or null when recovery is not offered for it. */
    suspend fun recoverySource(kind: SpecialScheduleKind): RecoverySelectedSource? = withContext(files.main) {
        reportedKind = null
        var selected: RecoverySelectedSource? = null
        val found = performAndWait(success = null) { store, control ->
            val source = store.sources[kind]
            val url = store.selectedURL(kind)
            val offered = source != null && RecoveryPolicy.mayRecover(
                source.digest, kind.recoveryKind, SpecialScheduleAnalysis.parserVersion, source.digest, source.attemptParserVersion,
                source.failure, source.recoveryJob,
            )
            if (!offered || url == null) throw PDFParseError(PDFParseError.Code.unsupported)
            selected = RecoverySelectedSource(
                kind.recoveryKind, url, source.digest, source.originalName, source.storedName, control.period,
            )
        }
        selected.takeIf { found }
    }

    suspend fun adoptRecovery(preview: RecoveryPreview): RecoveryAdoptionResult {
        val kind = SpecialScheduleKind.entries.firstOrNull { it.recoveryKind == preview.document.kind }
            ?: return RecoveryAdoptionResult.invalidated
        var analysis: SpecialScheduleAnalysis? = null
        return adopt(
            verify = { store, check ->
                val source = store.sources[kind]
                val same = source != null && source.attemptParserVersion == SpecialScheduleAnalysis.parserVersion &&
                    source.failure?.let(RecoveryPolicy::eligible) == true && source.recoveryJob?.pdfHash == source.digest &&
                    store.selectedURL(kind) == preview.source.file
                if (!same) throw PDFParseError(PDFParseError.Code.storage)
                analysis = RecoveryConversion.special(preview, source)
                RecoveryConversion.verifyFile(preview.source, files.currentPeriod, check)
            },
            save = { store ->
                store.saveAnalysis(checkNotNull(analysis))
                files.pipeline.clearTerminalStatus(kind.source)
            },
        )
    }
}
