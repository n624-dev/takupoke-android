package jp.n624.takupoke.core.materials

import java.io.File
import java.time.Instant
import java.util.UUID
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.changes.ChangeParseError
import jp.n624.takupoke.core.changes.ChangePreview
import jp.n624.takupoke.core.changes.ChangeRowEdit
import jp.n624.takupoke.core.changes.ChangeWorkbookReview
import jp.n624.takupoke.core.changes.hasOldChangeAnalysis
import jp.n624.takupoke.core.changes.matches
import jp.n624.takupoke.core.changes.saveChangeEditor
import jp.n624.takupoke.core.common.schoolDate
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.recovery.RecoveryAdoptionResult
import jp.n624.takupoke.core.recovery.RecoveryConversion
import jp.n624.takupoke.core.recovery.RecoveryDocumentKind
import jp.n624.takupoke.core.recovery.RecoveryPolicy
import jp.n624.takupoke.core.recovery.RecoveryPreview
import jp.n624.takupoke.core.recovery.RecoverySelectedSource
import jp.n624.takupoke.core.timetable.TimetableSchedule
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

data class MaterialsModelState(
    val library: MaterialLibraryState = MaterialLibraryState(),
    val operation: FileOperationState = FileOperationState(),
    /** Changes only when the timetable or its changes would be shown differently. */
    val scheduleGeneration: UUID = UUID.randomUUID(),
    val scheduleMaterials: TimetableSchedule.SourceIndex.Materials = TimetableSchedule.SourceIndex.Materials(null, null),
    val rejectedRecoveryKinds: Set<MaterialKind> = emptySet(),
    val changePreview: ChangePreview? = null,
    val pdfURLs: Map<MaterialKind, File> = emptyMap(),
    val analysisPDFURLs: Map<MaterialKind, File> = emptyMap(),
    val timetableFailure: PDFParseError? = null,
) {
    val ready: Boolean get() = operation.ready
    val busy: Boolean get() = operation.busy
    val message: String? get() = operation.message
    val failed: Boolean get() = operation.failed
    val wasPartiallyRecovered: Boolean get() = operation.wasPartiallyRecovered

    fun record(kind: MaterialKind): MaterialRecord? = library.record(kind)
}

/**
 * The regular timetable and the change workbook.
 *
 * @param configuredSchoolYear the school year the user set for dates without a year, as entered.
 */
class MaterialsModel(
    files: FileServices,
    private val configuredSchoolYear: () -> String? = { null },
) : SelectedFilesModel<MaterialKind, MaterialWorker, MaterialsModel.Projection>(
    files, "takupoke-materials", MaterialLibrary.kinds.associateWith { it.source },
) {
    /** Everything the screens show, taken from the library in one step. */
    class Projection internal constructor(
        internal val display: MaterialLibrary.Displayable,
        internal val schedule: TimetableSchedule.SourceIndex.Materials,
        internal val preview: ChangePreview?,
        internal val timetableFailure: PDFParseError?,
        internal val pdfURLs: Map<MaterialKind, File>,
        internal val analysisPDFURLs: Map<MaterialKind, File>,
    )

    private data class ChangeFailureContext(val identity: String, val digest: String, val year: Int)

    private val mutableState = MutableStateFlow(MaterialsModelState())
    val state: StateFlow<MaterialsModelState> = mutableState.asStateFlow()
    private var changeFailureContext: ChangeFailureContext? = null

    override var operation: FileOperationState
        get() = mutableState.value.operation
        set(value) = mutableState.update { it.copy(operation = value) }

    // The shared operations

    override fun open(): MaterialWorker =
        MaterialWorker(files, queue, MaterialLibrary(File(files.root, FileServices.MATERIALS)))

    override fun project(worker: MaterialWorker): Projection {
        val library = worker.library
        val display = library.displayable()
        val key = MaterialKind.timetable.rawValue
        val shown = MaterialKind.timetable.takeIf { key in display.state.pdfAnalyses }
        return Projection(
            display,
            TimetableSchedule.SourceIndex.Materials(display.state.pdfAnalyses[key], display.state.changeAnalysis),
            worker.changePreview.also { worker.changePreview = null },
            worker.timetableFailure,
            urls(MaterialKind.timetable, library::localURL),
            urls(shown, library::analysisPDFURL),
        )
    }

    private fun urls(kind: MaterialKind?, url: (MaterialKind) -> File?): Map<MaterialKind, File> =
        listOfNotNull(kind).mapNotNull { key -> url(key)?.let { key to it } }.toMap()

    override fun wasPartiallyRecovered(worker: MaterialWorker): Boolean = worker.library.wasPartiallyRecovered

    override fun outdatedAnalyses(worker: MaterialWorker): Map<Source, MaterialKind> {
        val year = automaticChangeSchoolYear
        val outdated = worker.outdatedAnalyses(year)
        // An invalid year only postpones the workbook's upgrade.
        val postponed = year == null && worker.library.hasOldChangeAnalysis
        return if (postponed) outdated + (Source.changes to MaterialKind.changes) else outdated
    }

    override fun apply(projection: Projection) = mutableState.update { old ->
        val next = projection.display.state
        val key = MaterialKind.timetable.rawValue
        val same = TimetableSchedule.sameProjection(old.library.pdfAnalyses[key], next.pdfAnalyses[key]) &&
            TimetableSchedule.sameProjection(old.library.changeAnalysis, next.changeAnalysis)
        old.copy(
            library = next,
            scheduleGeneration = if (same) old.scheduleGeneration else UUID.randomUUID(),
            scheduleMaterials = projection.schedule,
            rejectedRecoveryKinds = projection.display.rejected,
            pdfURLs = projection.pdfURLs,
            analysisPDFURLs = projection.analysisPDFURLs,
            timetableFailure = projection.timetableFailure,
        )
    }

    override fun clearProjection() {
        changeFailureContext = null
        mutableState.value = MaterialsModelState()
    }

    override fun selected(): Map<MaterialKind, SourceGrant?> =
        mutableState.value.library.records.associate { it.kind to it.source.grant }

    override fun failureMessage(error: Throwable): String =
        FileOperationOutcome.knownMessage(error) ?: MaterialError.Code.unavailable.localizedDescription

    override fun load() {
        val year = automaticChangeSchoolYear
        performChange(success = null, preserveChangePreview = operation.ready) { worker, control ->
            worker.recoverStoredAnalyses(year, control)
        }
    }

    /** Call when the configured year becomes valid again. An upgrade that came due meanwhile was skipped. */
    suspend fun resumePostponedUpgrade() {
        while (operation.busy) state.first { !it.busy }
        loadAutomatically()
    }

    // Selecting and checking

    fun selectFile(url: ScopedMaterialSelection, kind: MaterialKind, finished: SelectionCompletion = { null }) = select(url, kind, finished)

    override fun startSelection(kind: MaterialKind, selection: ScopedMaterialSelection): Boolean {
        if (!acceptsChangeYear(kind)) return false
        val year = automaticChangeSchoolYear
        performChange(
            tr("%@を取得して解析しました。", kind.title), onStart = { bindChecks(setOf(kind.source), selection = true) },
        ) { worker, control ->
            worker.pipeline(kind, FilePipeline.Reason.selection, control) { isolated, inner ->
                isolated.selectFile(selection, kind, inner)
                isolated.analyze(kind, year, inner)
            }
        }
        return true
    }

    override fun refresh(kind: MaterialKind) {
        if (isRetired || defersRefresh(kind) || !acceptsChangeYear(kind)) return
        val year = automaticChangeSchoolYear
        performChange(tr("%@を再取得して解析しました。", kind.title)) { worker, control ->
            worker.pipeline(kind, FilePipeline.Reason.manual, control) { isolated, inner ->
                isolated.refresh(kind, inner)
                isolated.analyze(kind, year, inner)
            }
        }
    }

    override fun startCheck(requested: Set<Source>) {
        val year = automaticChangeSchoolYear
        performChange(
            tr("選択済みファイルの更新を確認しました。"), preserveChangePreview = true, onStart = { bindChecks(requested) },
        ) { worker, control ->
            refreshSelectedFiles(worker, requested, year, control, FilePipeline.Reason.manual)
        }
    }

    override fun startAutomaticRefresh(requested: Set<Source>) {
        val year = automaticChangeSchoolYear
        performChange(tr("保存済みファイルの変更を確認しました。"), preserveChangePreview = true) { worker, control ->
            refreshSelectedFiles(worker, requested, year, control, FilePipeline.Reason.automatic)
        }
    }

    override fun backgroundCheck(): BackgroundCheck<MaterialWorker> {
        val year = automaticChangeSchoolYear
        changeFailureContext = null
        return BackgroundCheck(
            tr("保存済みファイルの変更を確認しました。"),
            load = { worker, control -> worker.recoverStoredAnalyses(year, control) },
            granted = { worker -> worker.library.state.records.filter { it.source.grant != null }.map { it.kind.source }.toSet() },
            refresh = { worker, requested, control ->
                refreshSelectedFiles(worker, requested, year, control, FilePipeline.Reason.background)
            },
        )
    }

    private fun refreshSelectedFiles(
        worker: MaterialWorker,
        requested: Set<Source>,
        year: Int?,
        control: AcquisitionControl,
        reason: FilePipeline.Reason,
    ) {
        val kinds = MaterialLibrary.kinds.filter { it.source in requested }.associateBy { it.source }
        SelectedFileRefresher.refresh(kinds.keys.toList(), files.diagnostics, control::check) { source ->
            val kind = kinds.getValue(source)
            worker.pipeline(kind, reason, control) { isolated, inner ->
                val record = isolated.library.state.record(kind)
                if (reason == FilePipeline.Reason.manual && record != null && record.source.grant == null) {
                    throw MaterialError(MaterialError.Code.accessExpired)
                }
                isolated.refreshIfChanged(kind, year, inner)
            }
        }
    }

    // The school year of dates without one

    private val yearEditors = mutableSetOf<UUID>()
    override val postponedChecks: Set<Source>
        get() = if (yearEditors.isEmpty()) emptySet() else setOf(Source.changes)

    /** Each open screen owns its draft. Read the saved year only after the last draft is resolved. */
    fun setSchoolYearEditing(editor: UUID, editing: Boolean) {
        if (editing) yearEditors.add(editor)
        else if (yearEditors.remove(editor) && yearEditors.isEmpty()) resumeChecks()
    }

    val automaticChangeSchoolYear: Int?
        get() = ChangeNormalizer.effectiveSchoolYear(configuredSchoolYear(), Instant.now().schoolDate)

    /** The last failure, while it still describes the selected workbook. */
    val changeFailureMessage: String?
        get() {
            val current = mutableState.value
            val context = changeFailureContext ?: return null
            val record = current.record(MaterialKind.changes) ?: return null
            val same = current.failed && context.identity == record.selectionIdentity && context.digest == record.digest &&
                context.year == automaticChangeSchoolYear
            return current.message.takeIf { same }
        }

    private fun acceptsChangeYear(kind: MaterialKind): Boolean {
        if (kind != MaterialKind.changes || automaticChangeSchoolYear != null) return true
        reportMissingYear()
        return false
    }

    private fun reportMissingYear() {
        operation = operation.copy(failed = true, message = ChangeParseError(ChangeParseError.Code.defaultYear).message)
    }

    // Analyzing the saved copies

    fun analyzePDF(kind: MaterialKind) {
        performChange(tr("%@を解析しました。", kind.title)) { worker, control ->
            worker.pipeline(kind, FilePipeline.Reason.manual, control) { isolated, inner -> isolated.analyzePDF(kind, inner) }
        }
    }

    fun analyzeChanges(defaultYear: Int? = null) {
        val year = defaultYear ?: automaticChangeSchoolYear
        if (year == null || year !in ChangeNormalizer.schoolYears) {
            reportMissingYear()
            return
        }
        performChange(tr("時間割変更を解析しました。"), changeYear = year) { worker, control ->
            worker.pipeline(MaterialKind.changes, FilePipeline.Reason.manual, control) { isolated, inner ->
                isolated.analyzeChanges(year, inner)
            }
        }
    }

    // Personal corrections of the change workbook

    val canPreviewChanges: Boolean
        get() {
            val library = mutableState.value.library
            val year = automaticChangeSchoolYear ?: return false
            val record = library.record(MaterialKind.changes) ?: return false
            val attempt = library.changeParseAttempt ?: return false
            if (attempt.sourceDigest != record.digest || attempt.parserVersion != ChangeAnalysis.parserVersion) return false
            val analysis = library.changeAnalysis
            if (analysis != null && analysis.isPartial && analysis.matches(record, year)) return true
            if (record.source.rowSkipConsent?.matches(record.selectionIdentity, record.digest, year) == true) return true
            val failure = attempt.failure ?: return false
            return (failure.permitsPreview || failure.code in repeatable) && attempt.matches(record.digest, year)
        }

    /** The preview appears in [state] when it is ready. */
    fun openChangeEditor(sheet: String? = null, headerRow: Int? = null) {
        val year = automaticChangeSchoolYear ?: return
        review(success = null, year, dismiss = false) { worker, control -> worker.openChangeEditor(year, sheet, headerRow, control) }
    }

    /** @return why nothing was started, or null. */
    fun savePersonalChanges(preview: ChangePreview, view: ChangeWorkbookReview, edits: Map<Int, ChangeRowEdit>): String? {
        changePreviewActionFailure(preview)?.let { return it }
        val year = preview.defaultYear
        val digest = preview.sourceDigest
        val identity = preview.sourceIdentity
        if (year == null || digest == null || identity == null) {
            return ChangeParseError(ChangeParseError.Code.staleConfirmation).message
        }
        review(tr("個人修正を時間割に反映しました。"), year) { worker, control ->
            worker.refresh(MaterialKind.changes, control)
            control.pipelineTicket?.enter(FilePipeline.Stage.parsing)
            worker.library.saveChangeEditor(
                view, year, expectedIdentity = identity, expectedDigest = digest, edits = edits, manual = true, check = control::check,
            )
        }
        return null
    }

    fun previewChanges() {
        val year = automaticChangeSchoolYear
        if (!canPreviewChanges || year == null) return
        performChange(success = null, changeYear = year) { worker, control ->
            worker.pipeline(MaterialKind.changes, FilePipeline.Reason.review, control) { isolated, inner ->
                isolated.previewChanges(year, inner)
            }
        }
    }

    fun changePreviewActionFailure(preview: ChangePreview): String? {
        if (isRetired) return tr("資料の画面を開き直してください。")
        if (operation.busy) return tr("処理が終わってから、もう一度確定してください。")
        val record = mutableState.value.record(MaterialKind.changes)
        val current = record != null && preview.sourceDigest == record.digest &&
            preview.sourceIdentity == record.selectionIdentity && preview.defaultYear == automaticChangeSchoolYear &&
            preview.parserVersion == ChangeAnalysis.parserVersion
        return if (current) null else tr("資料または補完年度が変わりました。内容を確認し直してください。")
    }

    fun correctWeekdays(preview: ChangePreview): String? {
        changePreviewActionFailure(preview)?.let { return it }
        val year = automaticChangeSchoolYear ?: return ChangeParseError(ChangeParseError.Code.defaultYear).message
        if (!preview.canCorrectWeekdays) return tr("曜日の確認内容を開き直してください。")
        review(tr("日付から求めた曜日で読み込みました。同じ内容の行には更新後も適用します。"), year) { worker, control ->
            worker.correctWeekdays(preview, year, control)
        }
        return null
    }

    fun skipChangeRows(preview: ChangePreview, rows: Set<Int>, correctWeekdays: Boolean = false): String? {
        changePreviewActionFailure(preview)?.let { return it }
        val year = automaticChangeSchoolYear ?: return ChangeParseError(ChangeParseError.Code.defaultYear).message
        val chosen = rows.isNotEmpty() || correctWeekdays || preview.usesDateDerivedWeekdays
        if (!preview.canSkipRows || !chosen) return tr("除外する行を確認してください。")
        val success = tr("選んだ%lld行を除外して読み込みました。同じ内容の行には更新後も適用します。", rows.size)
        review(success, year) { worker, control -> worker.skipChangeRows(preview, rows, year, correctWeekdays, control) }
        return null
    }

    fun dismissPreview() = mutableState.update { it.copy(changePreview = null) }

    private fun review(success: String?, year: Int, dismiss: Boolean = true, work: (MaterialWorker, AcquisitionControl) -> Unit) =
        performChange(success, preserveChangePreview = true, dismissChangePreviewOnSuccess = dismiss, changeYear = year) { worker, control ->
            worker.pipeline(MaterialKind.changes, FilePipeline.Reason.review, control, work)
        }

    private fun performChange(
        success: String?,
        preserveChangePreview: Boolean = false,
        dismissChangePreviewOnSuccess: Boolean = false,
        changeYear: Int? = null,
        onStart: () -> Unit = {},
        work: (MaterialWorker, AcquisitionControl) -> Unit,
    ) {
        if (operation.busy || isRetired) return
        val record = mutableState.value.record(MaterialKind.changes)
        changeFailureContext =
            if (changeYear == null || record == null) null else ChangeFailureContext(record.selectionIdentity, record.digest, changeYear)
        if (!preserveChangePreview) dismissPreview()
        perform(
            success,
            onStart = onStart,
            succeeded = { projection ->
                if (projection.preview != null || !preserveChangePreview || dismissChangePreviewOnSuccess) {
                    mutableState.update { it.copy(changePreview = projection.preview) }
                }
            },
            work = work,
        )
    }

    // Recovery of an unreadable timetable

    /** The saved PDF a recovery may read, or null when recovery is not offered for it. */
    suspend fun recoverySource(): RecoverySelectedSource? = withContext(files.main) {
        var source: RecoverySelectedSource? = null
        val found = performAndWait(success = null) { worker, control ->
            val library = worker.library
            val record = library.state.record(MaterialKind.timetable)
            val attempt = library.state.pdfParseAttempts[MaterialKind.timetable.rawValue]
            val offered = record != null && attempt != null && RecoveryPolicy.mayRecover(
                record.digest, RecoveryDocumentKind.timetable, PDFAnalysis.parserVersion, attempt.sourceDigest, attempt.parserVersion,
                attempt.failure, attempt.recoveryJob,
            )
            val url = library.localURL(MaterialKind.timetable)
            if (!offered || url == null) throw PDFParseError(PDFParseError.Code.unsupported)
            source = RecoverySelectedSource(
                RecoveryDocumentKind.timetable, url, record.digest, record.originalName, record.storedName, control.period,
            )
        }
        source.takeIf { found }
    }

    suspend fun adoptRecovery(preview: RecoveryPreview): RecoveryAdoptionResult {
        var analysis: PDFAnalysis? = null
        return adopt(
            verify = { worker, check ->
                val state = worker.library.state
                val record = state.record(MaterialKind.timetable)
                val attempt = state.pdfParseAttempts[MaterialKind.timetable.rawValue]
                val same = record != null && record.storedName == preview.source.storedName && record.digest == preview.source.digest &&
                    attempt?.sourceDigest == record.digest && attempt.parserVersion == PDFAnalysis.parserVersion &&
                    attempt.failure?.let(RecoveryPolicy::eligible) == true && attempt.recoveryJob?.pdfHash == record.digest &&
                    preview.document.pdfHash == record.digest
                if (!same) throw PDFParseError(PDFParseError.Code.storage)
                RecoveryConversion.verifyFile(preview.source, files.currentPeriod, check)
                analysis = RecoveryConversion.timetable(preview)
            },
            save = { worker ->
                worker.library.savePDFAnalysis(checkNotNull(analysis))
                worker.timetableFailure = null
                files.pipeline.clearTerminalStatus(Source.timetable)
            },
        )
    }

    private companion object {
        val repeatable = setOf(
            ChangeParseError.Code.cancelled, ChangeParseError.Code.storage, ChangeParseError.Code.staleConfirmation,
        )
    }
}
