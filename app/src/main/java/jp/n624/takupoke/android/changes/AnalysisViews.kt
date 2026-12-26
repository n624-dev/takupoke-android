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
import jp.n624.takupoke.android.materials.SingleFileCheckSection
import jp.n624.takupoke.android.materials.fileStatus
import jp.n624.takupoke.android.materials.rememberFailedFileMonitors
import jp.n624.takupoke.android.materials.rememberMaterialDocumentPicker
import jp.n624.takupoke.android.pdf.PDFLessonDetail
import jp.n624.takupoke.android.recovery.PDFRecoveryView
import jp.n624.takupoke.android.recovery.usePDFRecovery
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.mapping.MappingModel
import jp.n624.takupoke.core.materials.AcquisitionAttempt
import jp.n624.takupoke.core.materials.FileOperationState
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.MaterialError
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialsModel
import jp.n624.takupoke.core.materials.SpecialSchedulesModel
import jp.n624.takupoke.core.materials.source
import jp.n624.takupoke.core.recovery.RecoveryDocumentKind
import jp.n624.takupoke.core.special.SpecialScheduleKind
import java.io.File

private val SpecialScheduleKind.recoveryKind
    get() = if (this == SpecialScheduleKind.exam) RecoveryDocumentKind.exam else RecoveryDocumentKind.`return`

private fun FileOperationState.shown() = OperationState(ready, busy, cancellationRequested, lastOperationWasCancelled)

private fun checkParts(source: Source, materials: MaterialsModel?, specials: SpecialSchedulesModel?, saved: AcquisitionAttempt?) =
    FileCheckParts(
        latestAttempt = { LatestFileAttemptRow(source, saved) },
        monitorWarning = { FileMonitorWarning(rememberFailedFileMonitors(materials, specials).filter { it == source }) },
        check = { disabled -> SingleFileCheckSection(source, disabled) },
    )

@Composable
fun ChangeAnalysisView(model: MaterialsModel, mappings: MappingModel) {
    val application = LocalApplicationData.current
    val navigator = LocalNavigator.current
    val preferences = application.preferences
    val state by model.state.collectAsState()
    val observation by application.files.pipeline.observations.collectAsState()
    val year by preferences.changeDefaultSchoolYear.flow.collectAsState()
    val selectedClass by preferences.changeAnalysisSelectedClass.flow.collectAsState()
    val choose = rememberMaterialDocumentPicker { _, selection -> model.selectFile(selection, MaterialKind.changes) }
    val today = SchoolDate.today()
    ChangeAnalysisContent(
        ChangeAnalysisState(
            library = state.library,
            status = model.fileStatus(MaterialKind.changes, observation),
            operation = state.operation.shown(),
            failureMessage = model.changeFailureMessage,
            yearText = year,
            currentSchoolYear = today.schoolYear,
            defaultYear = ChangeNormalizer.effectiveSchoolYear(year, today),
            selectedClass = selectedClass,
        ),
        ChangeAnalysisActions(
            analyze = { model.analyzeChanges() },
            openEditor = { model.openChangeEditor() },
            refresh = { model.refresh(MaterialKind.changes) },
            chooseFile = { choose(FileSelectionRequest(Source.changes)) },
            cancel = { model.cancelCurrentOperation() },
            setYear = {
                preferences.changeDefaultSchoolYear.value = it
                model.dismissPreview()
            },
            selectClass = { preferences.changeAnalysisSelectedClass.value = it },
        ),
        checkParts(Source.changes, model, null, state.library.attempts[MaterialKind.changes.rawValue]),
        mappings::names,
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
        mappings::names,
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
    val choose = rememberMaterialDocumentPicker { _, selection -> model.selectFile(selection, kind) }
    val showPDF = rememberPDFOpener(kind.title) { model.state.collectAsState().value.ready }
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
            openLesson = { lesson -> navigator.push("pdf-lesson") { PDFLessonDetail(lesson, mappings.names(lesson)) } },
            selectClass = { preferences.pdfAnalysisSelectedClass.value = it },
            selectWeekday = { preferences.pdfAnalysisSelectedWeekday.value = it },
            recover = {
                navigator.push("pdf-recovery") {
                    PDFRecoveryView(RecoveryDocumentKind.timetable, application.recovery, preferences.usePDFRecovery, model.state)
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
    val choose = rememberMaterialDocumentPicker { _, selection -> model.importPDF(selection, kind) }
    val showPDF = rememberPDFOpener(kind.title) { model.state.collectAsState().value.ready }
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
                navigator.push("pdf-recovery") {
                    PDFRecoveryView(kind.recoveryKind, application.recovery, preferences.usePDFRecovery, model.state)
                }
            },
        ),
        checkParts(kind.source, null, model, attempt),
        navigator::pop,
    )
}

/** Opens a saved original, or explains that it cannot be opened. The viewer closes when the library is reloaded. */
@Composable
private fun rememberPDFOpener(title: String, ready: @Composable () -> Boolean): (File?) -> Unit {
    val navigator = LocalNavigator.current
    var failed by remember { mutableStateOf(false) }
    if (failed) PDFOpenFailure { failed = false }
    return { file ->
        if (file == null || !canOpenPDF(file)) {
            failed = true
        } else {
            navigator.push("saved-pdf") {
                val available = ready()
                LaunchedEffect(available) { if (!available) navigator.pop() }
                LeasedPDFView(file, title, navigator::pop)
            }
        }
    }
}
