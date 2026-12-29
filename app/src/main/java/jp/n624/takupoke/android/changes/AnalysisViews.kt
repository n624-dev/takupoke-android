package jp.n624.takupoke.android.changes

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import jp.n624.takupoke.android.materials.FileMonitorWarning
import jp.n624.takupoke.android.materials.FileSelectionRequest
import jp.n624.takupoke.android.materials.LatestFileAttemptRow
import jp.n624.takupoke.android.materials.LocalMaterialDocumentPicker
import jp.n624.takupoke.android.materials.SingleFileCheckSection
import jp.n624.takupoke.android.materials.fileStatus
import jp.n624.takupoke.android.materials.rememberFailedFileMonitors
import jp.n624.takupoke.android.pdf.PDFLessonDetail
import jp.n624.takupoke.android.pdf.SavedPDFView
import jp.n624.takupoke.android.recovery.PDFRecoveryView
import jp.n624.takupoke.android.recovery.usePDFRecovery
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.rememberSchoolYearInput
import jp.n624.takupoke.android.timetable.decodeClasses
import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.mapping.ChangePresentation
import jp.n624.takupoke.core.mapping.MappingModel
import jp.n624.takupoke.core.mapping.presenting
import jp.n624.takupoke.core.materials.AcquisitionAttempt
import jp.n624.takupoke.core.materials.FileOperationState
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.MaterialError
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialsModel
import jp.n624.takupoke.core.materials.SavedPDFLease
import jp.n624.takupoke.core.materials.SpecialSchedulesModel
import jp.n624.takupoke.core.materials.source
import jp.n624.takupoke.core.recovery.RecoveryDocumentKind
import jp.n624.takupoke.core.recovery.RecoverySession
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.timetable.ArtElective
import jp.n624.takupoke.core.timetable.LessonVisibility
import jp.n624.takupoke.core.timetable.lessonNames
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private val SpecialScheduleKind.recoveryKind
    get() = if (this == SpecialScheduleKind.exam) RecoveryDocumentKind.exam else RecoveryDocumentKind.`return`

private fun FileOperationState.shown() = OperationState(
    savedFilesAvailable, busy, cancellationRequested, lastOperationWasCancelled, message.takeIf { failed && !lastOperationUsedPipeline },
)

private fun checkParts(
    source: Source, materials: MaterialsModel?, specials: SpecialSchedulesModel?, saved: AcquisitionAttempt?,
    beforeCheck: () -> Boolean = { true },
) =
    FileCheckParts(
        latestAttempt = { LatestFileAttemptRow(source, saved) },
        monitorWarning = { FileMonitorWarning(rememberFailedFileMonitors(materials, specials).filter { it == source }) },
        check = { disabled -> SingleFileCheckSection(source, disabled, beforeCheck) },
    )

@Composable
fun ChangeAnalysisView(model: MaterialsModel, mappings: MappingModel) {
    val application = LocalApplicationData.current
    val navigator = LocalNavigator.current
    val preferences = application.preferences
    val state by model.state.collectAsState()
    val observation by application.files.pipeline.observations.collectAsState()
    val names by mappings.state.collectAsState()
    val rules = names.current?.rules
    val yearEditor = remember(model) { UUID.randomUUID() }
    val input = rememberSchoolYearInput(
        preferences.changeDefaultSchoolYear,
        parse = { ChangeNormalizer.effectiveSchoolYear(it, SchoolDate.today()) },
        onYearChanged = model::dismissPreview,
        onEditing = { model.setSchoolYearEditing(yearEditor, it) },
    )
    val selectedClass by preferences.changeAnalysisSelectedClass.flow.collectAsState()
    val choose = LocalMaterialDocumentPicker.current
    val today = SchoolDate.today()
    ChangeAnalysisContent(
        ChangeAnalysisState(
            library = state.library,
            status = model.fileStatus(MaterialKind.changes, observation),
            operation = state.operation.shown(),
            failureMessage = model.changeFailureMessage,
            yearText = input.text,
            currentSchoolYear = today.schoolYear,
            defaultYear = input.year,
            selectedClass = selectedClass,
        ),
        ChangeAnalysisActions(
            analyze = { if (input.commit()) model.analyzeChanges() },
            openEditor = { if (input.commit()) model.openChangeEditor() },
            refresh = { if (input.commit()) model.refresh(MaterialKind.changes) },
            chooseFile = { if (input.commit()) choose(FileSelectionRequest(Source.changes)) },
            cancel = { model.cancelCurrentOperation() },
            setYear = input.edit,
            commitYear = input.commit,
            selectClass = { preferences.changeAnalysisSelectedClass.value = it },
        ),
        checkParts(Source.changes, model, null, state.library.attempts[MaterialKind.changes.rawValue], input.commit),
        { change -> rules?.presenting(change) ?: ChangePresentation.source(change) },
        navigator::pop,
    )
    val preview = state.changePreview
    val editor = preview?.editor ?: return
    val holder = viewModel { ChangeEditorHolder(model.state) }
    ChangeWorkbookEditorView(
        holder.draft(preview, editor),
        ChangeEditorStatus(
            analysis = state.library.changeAnalysis,
            busy = state.busy,
            cancellationRequested = state.operation.cancellationRequested,
            failureMessage = model.changeFailureMessage,
            // While an operation runs, its own row already explains why nothing can be saved.
            actionFailure = if (state.busy) null else model.changePreviewActionFailure(preview),
        ),
        ChangeEditorActions(
            openSheet = { sheet, row -> model.openChangeEditor(sheet, row) },
            save = { review, edits -> model.savePersonalChanges(preview, review, edits) },
            cancelOperation = { model.cancelCurrentOperation() },
            dismiss = model::dismissPreview,
        ),
        { change -> rules?.presenting(change) ?: ChangePresentation.source(change) },
    )
}

/** School events come from the server on Android, so only the regular timetable has a PDF here. */
@Composable
fun PDFAnalysisView(model: MaterialsModel, mappings: MappingModel, kind: MaterialKind) {
    require(kind == MaterialKind.timetable) { "No PDF analysis screen for $kind" }
    val application = LocalApplicationData.current
    val navigator = LocalNavigator.current
    val preferences = application.preferences
    val state by model.state.collectAsState()
    val observation by application.files.pipeline.observations.collectAsState()
    val selectedClass by preferences.pdfAnalysisSelectedClass.flow.collectAsState()
    val selectedWeekday by preferences.pdfAnalysisSelectedWeekday.flow.collectAsState()
    val choose = LocalMaterialDocumentPicker.current
    val showPDF = rememberPDFOpener(
        kind.title, application.scope, remember(model) { model.state.map { it.operation.savedFilesAvailable } },
    )
    PDFAnalysisContent(
        PDFAnalysisState(
            library = state.library,
            status = model.fileStatus(kind, observation),
            operation = state.operation.shown(),
            failure = state.timetableFailure,
            hasSelectedPDF = state.pdfURLs[kind] != null,
            hasAnalysisPDF = state.analysisPDFURLs[kind] != null,
            selectedClass = selectedClass,
            selectedWeekday = selectedWeekday,
        ),
        PDFAnalysisActions(
            analyze = { model.analyzePDF(kind) },
            refresh = { model.refresh(kind) },
            chooseFile = { choose(FileSelectionRequest(kind.source)) },
            cancel = { model.cancelCurrentOperation() },
            showSelectedPDF = { showPDF(state.pdfURLs[kind]) },
            showAnalysisPDF = { showPDF(state.analysisPDFURLs[kind]) },
            openLesson = { lesson ->
                navigator.push("pdf-lesson") {
                    val classes by preferences.timetableSelectedClasses.flow.collectAsState()
                    val art by preferences.timetableArtElective.flow.collectAsState()
                    val names by mappings.state.collectAsState()
                    val visibility = LessonVisibility(ArtElective.fromRawValue(art), decodeClasses(classes))
                    PDFLessonDetail(lesson, names.current?.rules.lessonNames(lesson, visibility))
                }
            },
            selectClass = { preferences.pdfAnalysisSelectedClass.value = it },
            selectWeekday = { preferences.pdfAnalysisSelectedWeekday.value = it },
            recover = {
                val session = RecoverySession(RecoveryDocumentKind.timetable)
                navigator.push("pdf-recovery", { application.recovery.cancel(session) }) {
                    PDFRecoveryView(session, application.recovery, preferences.usePDFRecovery)
                }
            },
        ),
        checkParts(kind.source, model, null, state.library.attempts[kind.rawValue]),
        navigator::pop,
    )
}

@Composable
fun SpecialScheduleAnalysisView(model: SpecialSchedulesModel, kind: SpecialScheduleKind) {
    val application = LocalApplicationData.current
    val navigator = LocalNavigator.current
    val preferences = application.preferences
    val state by model.state.collectAsState()
    val observation by application.files.pipeline.observations.collectAsState()
    val choose = LocalMaterialDocumentPicker.current
    val showPDF = rememberPDFOpener(
        kind.title, application.scope,
        remember(model, kind) { model.state.map { it.operation.savedFilesAvailable && (kind in it.sources || kind in it.records) } },
    )
    val source = state.sources[kind]
    val record = state.records[kind]
    val attempt = state.acquisitionAttempts[kind]
    SpecialScheduleAnalysisContent(
        SpecialAnalysisState(
            kind = kind,
            source = source,
            record = record,
            status = model.fileStatus(kind, observation),
            operation = state.operation.shown(),
            acquisitionFailure = source?.acquisitionFailure?.let { attempt?.problem?.message ?: MaterialError.userMessage(forLegacyFailure = it) },
            hasSelectedPDF = state.urls[kind] != null,
            hasAnalysisPDF = state.analysisPDFURLs[kind] != null,
            canRemoveSelection = model.canRemoveSelection(kind),
        ),
        SpecialAnalysisActions(
            analyze = { model.analyzePDF(kind) },
            refresh = { model.refresh(kind) },
            chooseFile = { choose(FileSelectionRequest(kind.source)) },
            cancel = { model.cancelCurrentOperation() },
            showSelectedPDF = { showPDF(state.urls[kind]) },
            showAnalysisPDF = { showPDF(state.analysisPDFURLs[kind]) },
            removeSelection = { model.removeSelection(kind) },
            openLesson = { lesson ->
                val time = record?.analysis?.timeRange(lesson)
                navigator.push("special-lesson") {
                    val current by model.state.collectAsState()
                    val positions = ReturnPositionsState(
                        current.operation.shown(), current.returnPositions?.takeIf { it.lesson == lesson }?.text, current.message, current.failed,
                    )
                    SpecialLessonDetail(
                        lesson, time, navigator::pop, positions.takeIf { kind == SpecialScheduleKind.examReturn },
                        diagnose = { model.diagnoseReturnLesson(lesson) }, cancel = { model.cancelCurrentOperation() },
                    )
                }
            },
            recover = {
                val session = RecoverySession(kind.recoveryKind)
                navigator.push("pdf-recovery", { application.recovery.cancel(session) }) {
                    PDFRecoveryView(session, application.recovery, preferences.usePDFRecovery)
                }
            },
        ),
        checkParts(kind.source, null, model, attempt),
        navigator::pop,
    )
}

/** The entry keeps the original through replacement. Removal must also reach a viewer on a hidden tab. */
@Composable
internal fun rememberPDFOpener(title: String, scope: CoroutineScope, available: Flow<Boolean>): (File?) -> Unit {
    val navigator = LocalNavigator.current
    var failed by remember { mutableStateOf(false) }
    if (failed) PDFOpenFailure { failed = false }
    return { file ->
        val lease = file?.let(SavedPDFLease::open)
        if (lease == null) {
            failed = true
        } else {
            var removed by mutableStateOf(false)
            val watch = scope.launch {
                available.first { !it }
                removed = true
                lease.close()
            }
            navigator.push("saved-pdf", onRemove = {
                watch.cancel()
                lease.close()
            }) {
                if (removed) LaunchedEffect(Unit) { navigator.pop() }
                else SavedPDFView(lease.url, title, navigator::pop)
            }
        }
    }
}
