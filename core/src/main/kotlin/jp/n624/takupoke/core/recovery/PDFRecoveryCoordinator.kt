package jp.n624.takupoke.core.recovery

import java.time.Instant
import java.util.concurrent.CancellationException
import jp.n624.takupoke.core.common.Preference
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialsModel
import jp.n624.takupoke.core.materials.SpecialSchedulesModel
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The materials a recovery reads from and is saved to. */
interface RecoveryTarget {
    suspend fun recoverySource(kind: RecoveryDocumentKind): RecoverySelectedSource?
    suspend fun adoptRecovery(preview: RecoveryPreview): RecoveryAdoptionResult

    /** Whether the same file is still selected in the same half year. */
    fun isCurrent(source: RecoverySelectedSource): Boolean
    val timetable: PDFAnalysis?
    fun special(kind: SpecialScheduleKind): SpecialScheduleAnalysis?
}

class SelectedFilesRecoveryTarget(
    private val materials: MaterialsModel,
    private val specialSchedules: SpecialSchedulesModel,
    private val currentPeriod: () -> SchoolDataPeriod = { SchoolDataPeriod.current() },
) : RecoveryTarget {
    private val RecoveryDocumentKind.special: SpecialScheduleKind?
        get() = SpecialScheduleKind.entries.firstOrNull { it.recoveryKind == this }

    override suspend fun recoverySource(kind: RecoveryDocumentKind): RecoverySelectedSource? =
        when (val special = kind.special) {
            null -> materials.recoverySource()
            else -> specialSchedules.recoverySource(special)
        }

    override suspend fun adoptRecovery(preview: RecoveryPreview): RecoveryAdoptionResult =
        if (preview.document.kind == RecoveryDocumentKind.timetable) materials.adoptRecovery(preview)
        else specialSchedules.adoptRecovery(preview)

    override fun isCurrent(source: RecoverySelectedSource): Boolean {
        if (source.period != currentPeriod()) return false
        val special = source.kind.special
        if (special == null) {
            val record = materials.state.value.library.record(MaterialKind.timetable)
            return record?.digest == source.digest && record.storedName == source.storedName
        }
        val record = specialSchedules.state.value.sources[special]
        return record?.digest == source.digest && record.storedName == source.storedName
    }

    override val timetable: PDFAnalysis? get() = materials.state.value.library.pdfAnalyses[MaterialKind.timetable.rawValue]
    override fun special(kind: SpecialScheduleKind): SpecialScheduleAnalysis? = specialSchedules.state.value.records[kind]?.analysis
}

data class PDFRecoveryState(
    val running: Boolean = false,
    /** Cancelled work of these documents has not ended yet. */
    val endingRecovery: Set<RecoveryDocumentKind> = emptySet(),
    val status: String = "",
    val preview: RecoveryPreview? = null,
    val comparison: RecoveryManualComparison.Result? = null,
    val previousDate: Instant? = null,
    val failure: RecoveryFailure? = null,
    /** The file that could not be recovered, while it is still selected. */
    val failedSource: RecoverySelectedSource? = null,
)

/**
 * Runs one recovery at a time, only when the user starts it, and saves a result only when the user accepts it.
 * Use it from the thread of [scope].
 */
class PDFRecoveryCoordinator(
    private val scope: CoroutineScope,
    private val setting: Preference<Boolean>,
    private val target: RecoveryTarget,
    private val read: (source: RecoverySelectedSource, check: () -> Unit) -> List<PDFPageLayout>,
    private val worker: CoroutineDispatcher = Dispatchers.Default,
    private val waits: RecoveryWaitWatch<RecoveryDocumentKind> = RecoveryWaitWatch(scope),
    private val currentPeriod: () -> SchoolDataPeriod = { SchoolDataPeriod.current() },
) {
    private class Operation

    private data class Found(val preview: RecoveryPreview, val comparison: RecoveryManualComparison.Result, val previousDate: Instant?)

    private val mutableState = MutableStateFlow(PDFRecoveryState())
    val state: StateFlow<PDFRecoveryState> = mutableState.asStateFlow()
    val wait: StateFlow<RecoveryWaitWatch.State<RecoveryDocumentKind>> = waits.state

    /** Work that has not ended, even if it was cancelled. The same document cannot start again before that. */
    private val workers = mutableMapOf<RecoveryDocumentKind, Operation>()
    private var operation = Operation()
    private var task: Job? = null
    private var source: RecoverySelectedSource? = null

    init {
        scope.launch {
            setting.flow.drop(1).collect { enabled ->
                cancel()
                if (!enabled) change { it.copy(status = tr("復旧はOFFです。")) }
            }
        }
    }

    fun continueWaiting() = waits.continueWaiting()

    fun start(kind: RecoveryDocumentKind) {
        if (state.value.running || kind in workers) return
        cancel()
        if (!setting.value) return change { it.copy(status = tr("復旧はOFFです。")) }
        change { it.copy(running = true, status = tr("保存済みのPDFを確認しています⋯")) }
        run(kind) { operation ->
            try {
                val selected = target.recoverySource(kind)
                currentCoroutineContext().ensureActive()
                if (selected == null) throw RecoveryException(RecoveryFailure.SourceNeedsAnalysis)
                source = selected
                check(operation)
                val found = recover(selected, operation)
                check(operation)
                change {
                    it.copy(
                        running = false, preview = found.preview, comparison = found.comparison, previousDate = found.previousDate,
                        status = tr("採用前に元のPDFと内容を確認してください。"),
                    )
                }
            } catch (error: Exception) {
                if (this.operation !== operation) return@run
                val failed = source?.takeIf(target::isCurrent)
                change { it.copy(running = false, failure = RecoveryFailure.of(error), failedSource = failed) }
            }
        }
    }

    private suspend fun recover(source: RecoverySelectedSource, operation: Operation): Found {
        val timetable = target.timetable
        val special = SpecialScheduleKind.entries.firstOrNull { it.recoveryKind == source.kind }?.let(target::special)
        val job = currentCoroutineContext()
        val check = {
            job.ensureActive()
            if (!setting.value) throw CancellationException()
        }
        val pages = withContext(worker) {
            RecoveryConversion.verifyFile(source, currentPeriod, check)
            read(source, check)
        }
        check(operation)
        change { it.copy(status = tr("端末内で読み取り、原文を検証しています⋯")) }
        return withContext(worker) {
            val document = RecoveryDocumentBuilder.build(pages, source.kind, source.digest, check)
            if (!RecoveryConversion.matchesPeriod(document, source.period)) throw RecoveryException(RecoveryFailure.DifferentPeriod)
            val preview = RecoveryPreview(document, RecoveryEngine.run(document, check), source)
            val previousDate = if (source.kind == RecoveryDocumentKind.timetable) timetable?.parsedAt else special?.parsedAt
            Found(preview, preview.changes(timetable, special, check), previousDate)
        }
    }

    /** The user's explicit acceptance of the whole document that is shown. */
    fun adopt() {
        val preview = state.value.preview ?: return
        val kind = preview.source.kind
        if (!setting.value || state.value.running || kind in workers) return
        change { it.copy(running = true, failure = null, status = tr("確認済みの結果を保存しています⋯")) }
        run(kind) { operation ->
            try {
                check(operation)
                val result = target.adoptRecovery(preview)
                if (this.operation !== operation) return@run
                if (result != RecoveryAdoptionResult.retryableFailure) source = null
                change {
                    when (result) {
                        RecoveryAdoptionResult.saved ->
                            PDFRecoveryState(endingRecovery = it.endingRecovery, status = tr("復旧結果を採用しました。"))
                        RecoveryAdoptionResult.retryableFailure -> it.copy(
                            running = false, status = tr("確認済みの復旧結果を保存できます。"), failure = RecoveryFailure.AdoptionStorageFailure,
                        )
                        RecoveryAdoptionResult.invalidated ->
                            PDFRecoveryState(endingRecovery = it.endingRecovery, failure = RecoveryFailure.AdoptionTargetChanged)
                    }
                }
            } catch (_: CancellationException) {
                if (this.operation !== operation) return@run
                change { it.copy(running = false, failure = RecoveryFailure.AdoptionCancelled) }
            }
        }
    }

    /** Also called when the screen closes or the app leaves the foreground: nothing unaccepted is kept. */
    fun cancel() {
        val ending = workers.entries.firstOrNull { it.value === operation }?.key
        operation = Operation()
        task?.cancel()
        task = null
        source = null
        change { PDFRecoveryState(endingRecovery = it.endingRecovery + setOfNotNull(ending), status = tr("復旧を開始してください。")) }
    }

    /** A result for a file that is no longer selected must not stay on the screen. */
    fun invalidateIfSourceChanged() {
        val source = source ?: return
        if (state.value.failure != null && state.value.preview == null || target.isCurrent(source)) return
        cancel()
        change { it.copy(failure = RecoveryFailure.SelectionChanged) }
    }

    private suspend fun check(operation: Operation) {
        currentCoroutineContext().ensureActive()
        val current = this.operation === operation && setting.value && source?.let(target::isCurrent) == true
        if (!current) throw CancellationException()
    }

    private fun run(kind: RecoveryDocumentKind, body: suspend (Operation) -> Unit) {
        val operation = Operation()
        this.operation = operation
        workers[kind] = operation
        // Undispatched: even work that is cancelled at once must reach `finally`.
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                body(operation)
            } finally {
                workers.remove(kind)
                change { it.copy(endingRecovery = it.endingRecovery - kind) }
            }
        }
        if (this.operation === operation) task = job
    }

    private fun change(next: (PDFRecoveryState) -> PDFRecoveryState) {
        val before = state.value
        mutableState.update(next)
        val after = state.value
        if (after.running != before.running) waits.runningChanged(after.running)
        if (after.endingRecovery != before.endingRecovery) waits.endingChanged(after.endingRecovery)
    }
}
