package jp.n624.takupoke.core.materials

import java.io.File
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.changes.ChangeParseAttempt
import jp.n624.takupoke.core.changes.ChangeParseError
import jp.n624.takupoke.core.changes.ChangePreview
import jp.n624.takupoke.core.changes.applyRowSkips
import jp.n624.takupoke.core.changes.captureLegacyChangeEdits
import jp.n624.takupoke.core.changes.changeEditor
import jp.n624.takupoke.core.changes.legacyChangeSettings
import jp.n624.takupoke.core.changes.needsStoredChangeAnalysis
import jp.n624.takupoke.core.changes.personalChangeIdentity
import jp.n624.takupoke.core.changes.previewChanges
import jp.n624.takupoke.core.changes.reanalyzeChanges
import jp.n624.takupoke.core.changes.reconcileChangeEdits
import jp.n624.takupoke.core.changes.saveChangeEditor
import jp.n624.takupoke.core.changes.stabilizeLegacyChangeSelection
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Step
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFParseAttempt
import jp.n624.takupoke.core.pdf.PDFParseError

val MaterialKind.source: Source
    get() = when (this) {
        MaterialKind.timetable -> Source.timetable
        MaterialKind.changes -> Source.changes
        MaterialKind.events -> throw MaterialError(MaterialError.Code.invalidState)
    }

/** The work on the regular timetable and the change workbook, on one [OwnerQueue]. */
class MaterialWorker internal constructor(private val files: FileServices, private val queue: OwnerQueue, val library: MaterialLibrary) {
    var changePreview: ChangePreview? = null
    var timetableFailure: PDFParseError? = null
    private var analyzedPDF = false

    /** Runs [operation] on a private copy and takes over its result, or its recorded failure, in one save. */
    fun pipeline(
        kind: MaterialKind,
        reason: FilePipeline.Reason,
        control: AcquisitionControl,
        operation: (MaterialWorker, AcquisitionControl) -> Unit,
    ) {
        class Outcome(val worker: MaterialWorker, val failure: Exception?, val acquired: Set<Source>)

        val source = kind.source
        if (control.isSkipped(source)) throw FilePipeline.Failure.cancelled
        val started = uptimeSeconds()
        val expected = library.pipelineIdentity(kind)
        val snapshot = library.pipelineSnapshot(kind)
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
                val isolated = MaterialWorker(files, queue, snapshot.open(root))
                ticket.check()
                val inner = AcquisitionControl(control.provider, period = control.period, pipelineTicket = ticket)
                val failure = files.recordedFailure(ticket, reason) { operation(isolated, inner) }
                Outcome(isolated, failure, inner.acquiredProviderSources)
            },
            cleanup = workspace::removeAll,
            retryQueue = queue,
            requestID = control.operationID,
            budgetStartedAt = started,
            expectedIntent = control.intentSnapshot[source],
            commit = { outcome, ticket ->
                val editing = kind == MaterialKind.changes && reason == FilePipeline.Reason.review
                storing({
                    if (editing) ChangeParseError(ChangeParseError.Code.storage) else MaterialError(MaterialError.Code.invalidState)
                }) {
                    library.acceptPipeline(outcome.worker.library, kind, expected, ticket, files.currentPeriod())
                }
                if (kind == MaterialKind.changes) changePreview = outcome.worker.changePreview
                if (outcome.worker.analyzedPDF) timetableFailure = outcome.worker.timetableFailure
                outcome.acquired.forEach(control::recordProviderAcquisition)
                outcome.failure?.let { throw it }
            },
        )
    }

    fun selectFile(selection: ScopedMaterialSelection, kind: MaterialKind, control: AcquisitionControl) {
        val sameOriginal = kind == MaterialKind.changes && library.state.record(kind)?.source?.grant?.references(selection) == true
        acquire(selection.url, null, kind, control, reuseUnchanged = sameOriginal, requestID = selection.requestID)
    }

    fun refresh(kind: MaterialKind, control: AcquisitionControl) {
        val source = library.state.record(kind)?.source ?: throw MaterialError(MaterialError.Code.unavailable)
        val grant = source.grant ?: throw MaterialError(MaterialError.Code.invalidState)
        acquire(grant.bookmark, grant, kind, control, reuseUnchanged = true)
    }

    /**
     * Reads the original again, then parses only when its contents changed, an analysis was interrupted, or the
     * parser changed. An unavailable original keeps the previous result.
     */
    fun refreshIfChanged(kind: MaterialKind, defaultYear: Int?, control: AcquisitionControl) {
        if (kind == MaterialKind.changes && (defaultYear == null || defaultYear !in ChangeNormalizer.schoolYears)) {
            throw ChangeParseError(ChangeParseError.Code.defaultYear)
        }
        val previous = library.state.record(kind) ?: return
        if (previous.source.grant == null) return
        refresh(kind, control)
        val current = library.state.record(kind) ?: return
        val sameDigest = current.digest == previous.digest
        files.diagnostics.record(if (sameDigest) Step.hashSame else Step.hashChanged, kind.source)
        if (sameDigest) {
            control.pipelineTicket?.unchanged()
            if (kind == MaterialKind.timetable && library.recertifyAcceptedTimetable(current.digest)) return
            if (!needsAnalysis(current, defaultYear)) return
        }
        analyze(kind, defaultYear, control)
    }

    private fun needsAnalysis(current: MaterialRecord, defaultYear: Int?): Boolean {
        val state = library.state
        if (current.kind == MaterialKind.changes) {
            return ChangeParseAttempt.needsAnalysis(
                digest = current.digest, defaultYear = defaultYear, analysis = state.changeAnalysis, attempt = state.changeParseAttempt,
                weekdayConsent = current.source.weekdayConsent, rowSkipConsent = current.source.rowSkipConsent,
                personalSourceIdentity = current.personalChangeIdentity(defaultYear),
            )
        }
        val analysis = state.pdfAnalyses[current.kind.rawValue]?.takeIf { MaterialRecovery.trustsAcquisitionCache(it, current.digest) }
        val attempt = state.pdfParseAttempts[current.kind.rawValue]
        return PDFParseAttempt.needsAnalysis(
            digest = current.digest, parserVersion = PDFAnalysis.parserVersion, analysisDigest = analysis?.sourceDigest,
            analysisVersion = analysis?.version, attemptDigest = attempt?.sourceDigest, failure = attempt?.failure,
            attemptVersion = attempt?.parserVersion,
        )
    }

    private fun acquire(
        url: String,
        grant: SourceGrant?,
        kind: MaterialKind,
        control: AcquisitionControl,
        reuseUnchanged: Boolean,
        requestID: String? = null,
    ) {
        val staged = library.newStagingURL()
        try {
            val file = control.copyProviderFile(url, staged, kind.source, kind.fileExtension)
            control.pipelineTicket?.enter(FilePipeline.Stage.access)
            val source = MaterialSource(grant ?: control.provider.grant(url, file.name).copy(requestID = requestID))
            control.pipelineTicket?.enter(FilePipeline.Stage.validating)
            control.check()
            val changed = library.state.record(kind)?.digest != file.digest
            val legacySettings = if (kind == MaterialKind.changes && reuseUnchanged && changed) {
                library.legacyChangeSettings(check = control::check)
            } else {
                null
            }
            control.check()
            library.commit(
                staged, kind, source, file.name, file.count, file.digest, file.modifiedAt, reuseUnchanged, legacySettings,
            )
            control.pipelineTicket?.afterCommit(file.receipt::acknowledge) ?: file.receipt.acknowledge()
            control.recordProviderAcquisition(kind.source)
        } catch (error: Exception) {
            val safeError = error as? MaterialError ?: MaterialError(MaterialError.Code.unavailable, error)
            val cancelled = safeError.code == MaterialError.Code.cancelled
            val problem = if (cancelled) null else AcquisitionProblem(error)
            runCatching { library.recordFailure(kind, safeError.diagnosticMessage, cancelled, problem) }
            throw safeError
        } finally {
            library.discardStaging(staged)
        }
    }

    // Analysis

    fun analyze(kind: MaterialKind, defaultYear: Int?, control: AcquisitionControl) {
        if (kind == MaterialKind.changes) analyzeChanges(defaultYear, control) else analyzePDF(kind, control)
    }

    internal fun outdatedAnalyses(defaultYear: Int?): Map<Source, MaterialKind> {
        val state = library.state
        return MaterialLibrary.kinds.filter { kind ->
            val record = state.record(kind) ?: return@filter false
            if (kind == MaterialKind.changes) return@filter library.needsStoredChangeAnalysis(defaultYear)
            val saved = state.pdfAnalyses[kind.rawValue] ?: return@filter false
            MaterialRecovery.outdated(saved) &&
                saved.failedUpgradeVersion != PDFAnalysis.parserVersion &&
                (saved.sourceDigest != record.digest || needsAnalysis(record, defaultYear))
        }.associateBy { it.source }
    }

    fun recoverStoredAnalyses(defaultYear: Int?, control: AcquisitionControl) {
        val state = library.state
        val outdated = outdatedAnalyses(defaultYear)
        control.upgradeStored(outdated.keys, files.diagnostics) { source ->
            val kind = outdated.getValue(source)
            val record = checkNotNull(state.record(kind))
            val previous = state.pdfAnalyses[kind.rawValue]?.takeIf { it.sourceDigest != record.digest }
            val file = if (previous != null) library.analysisPDFURL(kind) else library.localURL(kind)
            if (file == null) return@upgradeStored
            val count = if (previous != null) file.length().toInt() else record.byteCount
            if (!MaterialFileReader.matchesStoredCopy(file, count, previous?.sourceDigest ?: record.digest, kind == MaterialKind.changes)) {
                return@upgradeStored
            }
            pipeline(kind, FilePipeline.Reason.automatic, control) { worker, inner ->
                if (previous == null) worker.analyze(kind, defaultYear, inner)
                else worker.upgradePreviousTimetable(file, previous, inner)
            }
        }
    }

    private fun upgradePreviousTimetable(file: File, saved: PDFAnalysis, control: AcquisitionControl) {
        val copy = library.files.resolve(file.name)
        PipelineWorkspace.copyIfPresent(file, copy)
        control.pipelineTicket?.enter(FilePipeline.Stage.parsing)
        val parsed = try {
            val reading = files.analyzer.timetable(copy, saved.sourceDigest, saved.sourceName, pdfCheck(control))
            // A newer selection owns the pending job. Never replace an acceptance behind it.
            if (saved.recovery != null) throw PDFParseError(PDFParseError.Code.ambiguous)
            reading
        } catch (error: PDFParseError) {
            library.recordPDFFailure(error, saved.kind, previousCopy = true)
            throw error
        }
        control.pipelineTicket?.enter(FilePipeline.Stage.validating)
        control.check()
        if (parsed.kind != saved.kind || parsed.sourceDigest != saved.sourceDigest || parsed.sourceName != saved.sourceName ||
            parsed.version != PDFAnalysis.parserVersion || !MaterialLibrary.validPDFAnalysis(parsed)
        ) throw PDFParseError(PDFParseError.Code.storage)
        // Leave the failed attempt for the newer selection intact.
        library.persist(library.state.copy(pdfAnalyses = library.state.pdfAnalyses + (saved.kind.rawValue to parsed)))
        control.pipelineTicket?.parsed()
    }

    private fun parseCheck(control: AcquisitionControl): () -> Unit = {
        try {
            control.check()
        } catch (_: Exception) {
            throw ChangeParseError(ChangeParseError.Code.cancelled)
        }
    }

    fun analyzeChanges(defaultYear: Int?, control: AcquisitionControl, authorizeWeekdayCorrection: Boolean = false) {
        control.pipelineTicket?.enter(FilePipeline.Stage.parsing)
        val record = library.state.record(MaterialKind.changes) ?: throw ChangeParseError(ChangeParseError.Code.invalidArchive)
        val check = parseCheck(control)
        try {
            val oldConsent = listOfNotNull(record.source.weekdayConsent?.parserVersion, record.source.rowSkipConsent?.parserVersion)
                .any { it < ChangeAnalysis.parserVersion }
            if (oldConsent) library.captureLegacyChangeEdits(check)
            if (defaultYear != null && library.state.record(MaterialKind.changes)?.source?.personalChanges?.year == defaultYear) {
                reapplyPersonalChanges(record, defaultYear, check)
            } else {
                val saved = record.source.weekdayConsent
                if (saved != null && !saved.matches(record.digest, defaultYear)) library.clearWeekdayConsent()
                val consent = library.state.record(MaterialKind.changes)?.source?.weekdayConsent
                library.reanalyzeChanges(
                    defaultYear,
                    dateDerivedWeekdays = authorizeWeekdayCorrection || consent?.matches(record.digest, defaultYear) == true,
                    authorizeWeekdayCorrection = authorizeWeekdayCorrection,
                    check = check,
                )
            }
            control.pipelineTicket?.parsed()
        } catch (error: Exception) {
            val failure = error as? ChangeParseError ?: ChangeParseError(ChangeParseError.Code.storage)
            recordParseFailure(failure, defaultYear)
            throw failure
        }
    }

    private fun reapplyPersonalChanges(record: MaterialRecord, year: Int, check: () -> Unit) {
        val view = library.changeEditor(year, check = check)
        if (!view.requiresLayoutConfirmation) library.reconcileChangeEdits(view, year)
        if (view.requiresLayoutConfirmation || view.conflicts.isNotEmpty()) {
            throw ChangeParseError(ChangeParseError.Code.staleConfirmation)
        }
        library.saveChangeEditor(
            view, year, expectedIdentity = record.selectionIdentity, expectedDigest = record.digest, edits = view.edits, manual = false,
            check = check,
        )
    }

    private fun recordParseFailure(failure: ChangeParseError, defaultYear: Int?) {
        try {
            library.recordParseFailure(failure, defaultYear)
        } catch (_: Exception) {
            throw ChangeParseError(ChangeParseError.Code.storage)
        }
    }

    fun openChangeEditor(year: Int, sheet: String?, headerRow: Int?, control: AcquisitionControl) {
        control.pipelineTicket?.enter(FilePipeline.Stage.parsing)
        val record = library.state.record(MaterialKind.changes) ?: throw ChangeParseError(ChangeParseError.Code.invalidArchive)
        val view = library.changeEditor(year, sheet, headerRow, control::check)
        changePreview = ChangePreview(
            sourceName = record.originalName, defaultYear = year, records = emptyList(), warnings = emptyList(),
            sourceIdentity = record.selectionIdentity, sourceDigest = record.digest, editor = view,
        )
    }

    fun previewChanges(defaultYear: Int?, control: AcquisitionControl) {
        control.pipelineTicket?.enter(FilePipeline.Stage.parsing)
        library.stabilizeLegacyChangeSelection()
        // Neither the last success nor the failed attempt changes.
        changePreview = library.previewChanges(defaultYear, parseCheck(control))
    }

    fun skipChangeRows(preview: ChangePreview, rows: Set<Int>, defaultYear: Int, correctWeekdays: Boolean, control: AcquisitionControl) {
        if (!preview.canSkipRows || preview.defaultYear != defaultYear) throw ChangeParseError(ChangeParseError.Code.unsupported)
        library.stabilizeLegacyChangeSelection()
        refresh(MaterialKind.changes, control)
        try {
            control.pipelineTicket?.enter(FilePipeline.Stage.parsing)
            library.applyRowSkips(preview, rows, defaultYear, correctWeekdays = correctWeekdays, check = parseCheck(control))
        } catch (error: Exception) {
            val failure = error as? ChangeParseError ?: ChangeParseError(ChangeParseError.Code.storage)
            // An outdated confirmation did not parse the newly acquired file.
            if (isConfirmed(preview)) recordParseFailure(failure, defaultYear)
            throw failure
        }
    }

    fun correctWeekdays(preview: ChangePreview, defaultYear: Int, control: AcquisitionControl) {
        if (!preview.canCorrectWeekdays || preview.defaultYear != defaultYear) {
            throw ChangeParseError(ChangeParseError.Code.unsupported)
        }
        library.stabilizeLegacyChangeSelection()
        refresh(MaterialKind.changes, control)
        if (!isConfirmed(preview)) throw ChangeParseError(ChangeParseError.Code.staleConfirmation)
        control.check()
        analyzeChanges(defaultYear, control, authorizeWeekdayCorrection = true)
    }

    private fun isConfirmed(preview: ChangePreview): Boolean {
        val record = library.state.record(MaterialKind.changes)
        return record != null && record.digest == preview.sourceDigest && record.selectionIdentity == preview.sourceIdentity
    }

    fun analyzePDF(kind: MaterialKind, control: AcquisitionControl) {
        control.pipelineTicket?.enter(FilePipeline.Stage.parsing)
        timetableFailure = null
        analyzedPDF = true
        val check = pdfCheck(control)
        try {
            val record = library.state.record(kind)
            val url = library.localURL(kind)
            if (kind != MaterialKind.timetable || record == null || url == null) throw PDFParseError(PDFParseError.Code.unreadable)
            val analysis = files.analyzer.timetable(url, record.digest, record.originalName, check)
            control.pipelineTicket?.enter(FilePipeline.Stage.validating)
            check()
            try {
                library.acceptParsedTimetable(analysis)
            } catch (error: PDFParseError) {
                throw error
            } catch (_: Exception) {
                throw PDFParseError(PDFParseError.Code.storage)
            }
            control.pipelineTicket?.parsed()
        } catch (error: Exception) {
            val failure = error as? PDFParseError ?: PDFParseError(PDFParseError.Code.unreadable)
            timetableFailure = failure
            try {
                library.recordPDFFailure(failure, kind)
            } catch (_: Exception) {
                throw PDFParseError(PDFParseError.Code.storage).also { timetableFailure = it }
            }
            throw failure
        }
    }
}

internal fun pdfCheck(control: AcquisitionControl): () -> Unit = {
    try {
        control.check()
    } catch (_: Exception) {
        throw PDFParseError(PDFParseError.Code.cancelled)
    }
}

/**
 * Runs the isolated part of a job. Returns a failure that belongs in the saved state; throws what must not be saved:
 * a cancellation, or a provider failure that will be tried again.
 */
internal fun FileServices.recordedFailure(ticket: FilePipeline.Ticket, reason: FilePipeline.Reason, body: () -> Unit): Exception? {
    try {
        body()
        return null
    } catch (error: Exception) {
        ticket.check()
        val retries = reason != FilePipeline.Reason.review && reason != FilePipeline.Reason.background &&
            ticket.attempt < pipeline.limits.retries && FilePipeline.isTransient(error, ticket.stage)
        if (retries || FileOperationOutcome.isCancellation(error)) throw error
        return error
    }
}
