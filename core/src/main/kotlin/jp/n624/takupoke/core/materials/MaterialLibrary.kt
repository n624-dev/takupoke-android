package jp.n624.takupoke.core.materials

import java.io.File
import java.time.Instant
import java.util.UUID
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeParseAttempt
import jp.n624.takupoke.core.changes.ChangeParseError
import jp.n624.takupoke.core.changes.PersonalChangeSettings
import jp.n624.takupoke.core.changes.retainLastKnown
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFClassAssignment
import jp.n624.takupoke.core.pdf.PDFParseAttempt
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFSchoolParser
import jp.n624.takupoke.core.recovery.RecoveryDocumentKind
import jp.n624.takupoke.core.recovery.RecoveryJobState
import jp.n624.takupoke.core.recovery.RecoveryPolicy
import jp.n624.takupoke.core.recovery.RecoveryValidator
import kotlinx.serialization.Serializable

/** What is saved for one [MaterialKind]. */
@Serializable
data class StoredMaterial(
    val record: MaterialRecord? = null,
    val attempt: AcquisitionAttempt? = null,
    val pdfAnalysis: PDFAnalysis? = null,
    val pdfParseAttempt: PDFParseAttempt? = null,
    /** The original of [pdfAnalysis] while a newer file could not be parsed. */
    val analysisStoredName: String? = null,
    val changeAnalysis: ChangeAnalysis? = null,
    val changeParseAttempt: ChangeParseAttempt? = null,
)

/** The private copies of the regular timetable and the change workbook. Used on one [OwnerQueue] only. */
class MaterialLibrary(root: File, replace: (File, ByteArray) -> Unit = SelectedFileStorage.Companion::replaceAtomically) {
    private val storage = SelectedFileStorage(
        root, kinds.map { it.rawValue }, StoredMaterial.serializer(), ::storedNames, ::isValid, replace,
    )
    val files: File get() = storage.files
    val wasPartiallyRecovered: Boolean get() = storage.wasPartiallyRecovered
    var state: MaterialLibraryState = merge(storage.saved)
        private set

    fun newStagingURL(): File = storage.newStagingURL()
    fun discardStaging(url: File) = storage.discardStaging(url)

    /** Saves each file whose state changed. An operation changes one file, so its save is atomic. */
    fun persist(next: MaterialLibraryState) {
        if (next.records.any { it.kind !in kinds }) throw MaterialError(MaterialError.Code.invalidState)
        for (kind in kinds) {
            val previous = storage.saved[kind.rawValue]
            val value = stored(next, kind, previous)
            if (value != previous) storage.save(kind.rawValue, value)
        }
        state = next
    }

    private fun stored(next: MaterialLibraryState, kind: MaterialKind, previous: StoredMaterial?): StoredMaterial? {
        val key = kind.rawValue
        val record = next.record(kind)
        val analysis = next.pdfAnalyses[key]
        val original = when {
            analysis == null || record?.digest == analysis.sourceDigest -> null
            previous?.pdfAnalysis?.sourceDigest != analysis.sourceDigest -> null
            else -> previous.analysisStoredName ?: previous.record?.takeIf { it.digest == analysis.sourceDigest }?.storedName
        }
        val changes = kind == MaterialKind.changes
        return StoredMaterial(
            record, next.attempts[key], analysis, next.pdfParseAttempts[key], original,
            next.changeAnalysis.takeIf { changes }, next.changeParseAttempt.takeIf { changes },
        ).takeIf { it != StoredMaterial() }
    }

    fun recordFailure(kind: MaterialKind, message: String, cancelled: Boolean? = null, problem: AcquisitionProblem? = null) {
        val attempt = AcquisitionAttempt(Instant.now(), message, cancelled, problem)
        // Cancelling a retry leaves the previous failed first import unresolved.
        if (!attempt.failedToAcquire && state.record(kind) == null && state.attempts[kind.rawValue]?.failedToAcquire == true) return
        persist(state.copy(attempts = state.attempts + (kind.rawValue to attempt)))
    }

    fun commit(
        staged: File,
        kind: MaterialKind,
        source: MaterialSource,
        originalName: String,
        byteCount: Int,
        digest: String,
        modifiedAt: Instant?,
        reuseUnchanged: Boolean = false,
        legacyChangeSettings: PersonalChangeSettings? = null,
    ) {
        if (!storage.isStaged(staged) || byteCount !in 1..maximumBytes) throw MaterialError(MaterialError.Code.invalidFile)
        val old = state.record(kind).takeIf { reuseUnchanged }
        val changes = kind == MaterialKind.changes
        val selected = MaterialSource(
            grant = source.grant,
            personalChanges = old?.let { it.source.personalChanges ?: legacyChangeSettings.takeIf { changes } },
            selectionID = if (old == null) UUID.randomUUID().toString() else old.source.selectionID ?: old.storedName.takeIf { changes },
            weekdayConsent = old?.source?.weekdayConsent?.takeIf { old.digest == digest },
            rowSkipConsent = old?.source?.rowSkipConsent?.takeIf { old.digest == digest },
        )
        val now = Instant.now()
        val attempts = state.attempts + (kind.rawValue to AcquisitionAttempt(now))
        val unchanged = old != null && old.digest == digest && old.byteCount == byteCount && old.originalName == originalName &&
            File(files, old.storedName).isFile
        if (old != null && unchanged) {
            val record = old.copy(source = selected, sourceModifiedAt = modifiedAt, lastCheckedAt = now, lastAcquiredAt = now)
            persist(state.replacing(record).copy(attempts = attempts))
            return
        }
        val name = SelectedFileStorage.newStoredName(kind.fileExtension)
        val destination = storage.moveIntoFiles(staged, name)
        val record = MaterialRecord(
            kind = kind, source = selected, originalName = originalName, storedName = name, byteCount = byteCount, digest = digest,
            sourceModifiedAt = modifiedAt, acquiredAt = now, lastAcquiredAt = now, lastCheckedAt = now,
        )
        // A failure from another selection does not describe this file, even when its bytes match.
        val parseAttempt = if (changes && !reuseUnchanged) null else state.changeParseAttempt
        try {
            persist(state.replacing(record).copy(attempts = attempts, changeParseAttempt = parseAttempt))
        } catch (error: Throwable) {
            destination.delete()
            throw error
        }
        // Interrupted cleanup is retried the next time the library opens.
        runCatching { storage.removeUnreferencedFiles() }
    }

    fun localURL(kind: MaterialKind): File? = state.record(kind)?.let { File(files, it.storedName) }

    /** The original that the shown analysis was read from. */
    fun analysisPDFURL(kind: MaterialKind): File? {
        val digest = state.pdfAnalyses[kind.rawValue]?.sourceDigest ?: return null
        val record = state.record(kind)
        val name = if (record?.digest == digest) record.storedName else storage.saved[kind.rawValue]?.analysisStoredName
        return name?.let { File(files, it) }?.takeIf { it.isFile }
    }

    // Analyses

    /** Leaves out a recovered result that can no longer be proven, without deleting it. */
    fun displayable(): Displayable {
        val rejected = mutableSetOf<MaterialKind>()
        val visible = state.pdfAnalyses.toMutableMap()
        for ((key, analysis) in state.pdfAnalyses) {
            if (analysis.recovery == null) continue
            val proved = MaterialRecovery.displayable(analysis, analysis.sourceDigest)
            if (proved != null) {
                visible[key] = proved
            } else {
                visible.remove(key)
                rejected += analysis.kind
            }
        }
        return Displayable(state.copy(pdfAnalyses = visible), rejected)
    }

    data class Displayable(val state: MaterialLibraryState, val rejected: Set<MaterialKind>)

    fun saveChangeAnalysis(
        analysis: ChangeAnalysis,
        authorizeWeekdayCorrection: Boolean = false,
        authorizeRowSkip: Boolean = false,
        check: () -> Unit = {},
    ) {
        val record = state.record(MaterialKind.changes) ?: throw storageFailure()
        val current = record.digest == analysis.sourceDigest && analysis.version == ChangeAnalysis.parserVersion
        if (!current || !analysis.hasValidRecordCount || analysis.excludedSourceRowCount != null) throw storageFailure()
        val identity = record.selectionIdentity
        val savedSkip = record.source.rowSkipConsent
        val weekday = analysis.weekdayConsent
        val skip = analysis.rowSkipConsent
        if (weekday != null) {
            val authorized = authorizeWeekdayCorrection || record.source.weekdayConsent == weekday
            if (!authorized || !weekday.matches(analysis.sourceDigest, analysis.defaultYear)) throw storageFailure()
        }
        if (skip != null) {
            val revalidated = savedSkip != null && savedSkip.parserVersion < ChangeAnalysis.parserVersion && savedSkip.rows == skip.rows &&
                savedSkip.identifies(skip.sourceIdentity, skip.digest, skip.defaultYear)
            val authorized = authorizeRowSkip || savedSkip == skip || revalidated
            if (!authorized || !skip.matches(identity, analysis.sourceDigest, analysis.defaultYear)) throw storageFailure()
        } else if (!authorizeRowSkip && savedSkip?.identifies(identity, analysis.sourceDigest, analysis.defaultYear) == true) {
            // A success must never silently leave out the exclusions used to obtain it.
            throw storageFailure()
        }
        val source = record.source.copy(weekdayConsent = weekday ?: record.source.weekdayConsent, rowSkipConsent = skip)
        val accepted = analysis.copy(sourceModifiedAt = record.sourceModifiedAt, sourceSelectionIdentity = identity)
            .retainLastKnown(state.changeAnalysis, skip?.rows.orEmpty().toSet(), check)
        check()
        persist(
            state.replacing(record.copy(source = source)).copy(
                changeAnalysis = accepted,
                changeParseAttempt = ChangeParseAttempt(
                    date = analysis.parsedAt, sourceDigest = analysis.sourceDigest, defaultYear = analysis.defaultYear,
                    parserVersion = ChangeAnalysis.parserVersion,
                ),
            ),
        )
    }

    private fun storageFailure() = ChangeParseError(ChangeParseError.Code.storage)

    fun savePDFAnalysis(analysis: PDFAnalysis) {
        val key = analysis.kind.rawValue
        if (!validPDFAnalysis(analysis) || state.record(analysis.kind)?.digest != analysis.sourceDigest) {
            throw PDFParseError(PDFParseError.Code.storage)
        }
        if (analysis.recovery?.previousAcceptance != null) {
            val proved = state.pdfAnalyses[key]?.let { MaterialRecovery.recertified(it, analysis.sourceDigest) }
            if (proved != analysis) throw PDFParseError(PDFParseError.Code.storage)
        }
        val attempt = PDFParseAttempt(
            date = analysis.parsedAt, sourceDigest = analysis.sourceDigest, parserVersion = PDFAnalysis.currentVersion(analysis.kind),
        )
        persist(state.copy(pdfAnalyses = state.pdfAnalyses + (key to analysis), pdfParseAttempts = state.pdfParseAttempts + (key to attempt)))
    }

    /** Whether a recovered result the user accepted earlier is still proven for this file. */
    fun recertifyAcceptedTimetable(hash: String): Boolean {
        val key = MaterialKind.timetable.rawValue
        val original = state.pdfAnalyses[key] ?: return false
        if (original.recovery == null || state.record(MaterialKind.timetable)?.digest != hash) return false
        return MaterialRecovery.recertified(original, hash) != null
    }

    /** Only explicit adoption may replace a different accepted reading of the same PDF. */
    internal fun acceptParsedTimetable(parsed: PDFAnalysis) {
        val saved = state.pdfAnalyses[parsed.kind.rawValue]
        if (saved != null && RecoveryValidator.previouslyAccepted(saved.recovery, parsed.sourceDigest)) {
            if (MaterialRecovery.recertified(saved, parsed.sourceDigest) == null || saved.schoolYear != parsed.schoolYear ||
                saved.term != parsed.term || saved.lessons.groupingBy { it }.eachCount() != parsed.lessons.groupingBy { it }.eachCount()
            ) throw PDFParseError(PDFParseError.Code.ambiguous)
            savePDFAnalysis(saved)
        } else {
            savePDFAnalysis(parsed)
        }
    }

    fun recordPDFFailure(error: PDFParseError, kind: MaterialKind, previousCopy: Boolean = false) {
        val key = kind.rawValue
        val parserVersion = PDFAnalysis.currentVersion(kind)
        val source = state.record(kind)
        val analysis = state.pdfAnalyses[key]
        val analyses = if (error.isTerminal && analysis != null && MaterialRecovery.outdated(analysis) &&
            (previousCopy || analysis.sourceDigest == source?.digest)
        ) state.pdfAnalyses + (key to analysis.copy(failedUpgradeVersion = parserVersion)) else state.pdfAnalyses
        if (previousCopy) {
            persist(state.copy(pdfAnalyses = analyses))
            return
        }
        val previous = state.pdfParseAttempts[key]
        val keepsPendingJob = error.code == PDFParseError.Code.cancelled && source != null && previous != null &&
            previous.recoveryJob?.state == RecoveryJobState.pending &&
            RecoveryPolicy.mayRecover(
                source.digest, RecoveryDocumentKind.timetable, parserVersion, previous.sourceDigest, previous.parserVersion,
                previous.failure, previous.recoveryJob,
            )
        if (keepsPendingJob) return
        val now = Instant.now()
        val job = source?.let { RecoveryPolicy.pendingJob(error, it.digest, RecoveryDocumentKind.timetable, now) }
        val attempt = PDFParseAttempt(now, source?.digest, error, job, parserVersion)
        persist(state.copy(pdfAnalyses = analyses, pdfParseAttempts = state.pdfParseAttempts + (key to attempt)))
    }

    fun clearWeekdayConsent() {
        val record = state.record(MaterialKind.changes) ?: return
        if (record.source.weekdayConsent == null) return
        persist(state.replacing(record.copy(source = record.source.copy(weekdayConsent = null))))
    }

    fun clearRowSkipConsent() {
        val record = state.record(MaterialKind.changes) ?: return
        if (record.source.rowSkipConsent == null) return
        persist(state.replacing(record.copy(source = record.source.copy(rowSkipConsent = null))))
    }

    fun recordParseFailure(error: ChangeParseError, defaultYear: Int?) {
        val digest = state.record(MaterialKind.changes)?.digest
        persist(
            state.copy(
                changeParseAttempt = ChangeParseAttempt(Instant.now(), digest, defaultYear, error, ChangeAnalysis.parserVersion),
            ),
        )
    }

    // Pipeline

    /** What one job works on, without a reference to the live library. */
    class PipelineSnapshot internal constructor(private val state: MaterialLibraryState, private val inputs: List<File>) {
        fun open(root: File): MaterialLibrary {
            val copy = MaterialLibrary(root)
            inputs.forEach { PipelineWorkspace.copyIfPresent(it, File(copy.files, it.name)) }
            copy.persist(state)
            return copy
        }
    }

    fun pipelineSnapshot(kind: MaterialKind): PipelineSnapshot {
        val key = kind.rawValue
        val changes = kind == MaterialKind.changes
        val frozen = MaterialLibraryState(
            records = state.records.filter { it.kind == kind },
            attempts = state.attempts.filterKeys { it == key },
            changeAnalysis = state.changeAnalysis.takeIf { changes },
            changeParseAttempt = state.changeParseAttempt.takeIf { changes },
            pdfAnalyses = state.pdfAnalyses.filterKeys { it == key },
            pdfParseAttempts = state.pdfParseAttempts.filterKeys { it == key },
        )
        return PipelineSnapshot(frozen, listOfNotNull(localURL(kind)))
    }

    /** Everything a job's result depends on. A job is stale when it differs at the end. */
    data class PipelineIdentity(
        val record: MaterialRecord?,
        val changes: ChangeAnalysis?,
        val pdf: PDFAnalysis?,
        val changeAttempt: ChangeParseAttempt?,
        val pdfAttempt: PDFParseAttempt?,
    )

    fun pipelineIdentity(kind: MaterialKind): PipelineIdentity {
        val changes = kind == MaterialKind.changes
        return PipelineIdentity(
            state.record(kind), state.changeAnalysis.takeIf { changes }, state.pdfAnalyses[kind.rawValue],
            state.changeParseAttempt.takeIf { changes }, state.pdfParseAttempts[kind.rawValue],
        )
    }

    /** Takes over only this file's state; the other file may have been saved meanwhile. */
    fun acceptPipeline(
        copy: MaterialLibrary,
        kind: MaterialKind,
        expected: PipelineIdentity,
        ticket: FilePipeline.Ticket,
        period: SchoolDataPeriod,
    ) {
        if (pipelineIdentity(kind) != expected) throw FilePipeline.Failure.stale
        ticket.beginCommit(period)
        val key = kind.rawValue
        val oldNames = storage.saved[key]?.let(::storedNames).orEmpty()
        val record = copy.state.record(kind)
        var imported: File? = null
        if (record != null && record.storedName != state.record(kind)?.storedName) {
            val input = copy.localURL(kind) ?: throw MaterialError(MaterialError.Code.invalidState)
            imported = storage.moveIntoFiles(input, record.storedName)
        }
        val changes = kind == MaterialKind.changes
        val next = state.copy(
            records = state.records.filter { it.kind != kind } + listOfNotNull(record ?: state.record(kind)),
            attempts = state.attempts.replacing(key, copy.state.attempts[key]),
            changeAnalysis = if (changes) copy.state.changeAnalysis else state.changeAnalysis,
            changeParseAttempt = if (changes) copy.state.changeParseAttempt else state.changeParseAttempt,
            pdfAnalyses = state.pdfAnalyses.replacing(key, copy.state.pdfAnalyses[key]),
            pdfParseAttempts = state.pdfParseAttempts.replacing(key, copy.state.pdfParseAttempts[key]),
        )
        try {
            persist(next)
        } catch (error: Throwable) {
            imported?.delete()
            throw error
        }
        ticket.didCommit()
        storage.retire(oldNames)
    }

    private fun <T : Any> Map<String, T>.replacing(key: String, value: T?): Map<String, T> =
        if (value == null) this - key else this + (key to value)

    companion object {
        const val maximumBytes = 50 * 1024 * 1024
        val kinds = listOf(MaterialKind.timetable, MaterialKind.changes)

        private fun storedNames(value: StoredMaterial): Set<String> =
            setOfNotNull(value.record?.storedName, value.analysisStoredName)

        private fun isValid(key: String, value: StoredMaterial): Boolean {
            val kind = kinds.firstOrNull { it.rawValue == key } ?: return false
            val changes = value.changeAnalysis
            return (value.record == null || value.record.kind == kind) &&
                storedNames(value).all { SelectedFileStorage.isStoredName(it, kind.fileExtension) } &&
                (value.pdfAnalysis == null || value.pdfAnalysis.kind == kind && validPDFAnalysis(value.pdfAnalysis)) &&
                (changes == null || changes.version in 1..ChangeAnalysis.parserVersion && changes.hasValidRecordCount)
        }

        private fun merge(saved: Map<String, StoredMaterial>): MaterialLibraryState {
            fun <T : Any> each(value: (StoredMaterial) -> T?): Map<String, T> =
                buildMap { saved.forEach { (key, stored) -> value(stored)?.let { put(key, it) } } }
            val changes = saved[MaterialKind.changes.rawValue]
            return MaterialLibraryState(
                records = kinds.mapNotNull { saved[it.rawValue]?.record },
                attempts = each { it.attempt },
                changeAnalysis = changes?.changeAnalysis,
                changeParseAttempt = changes?.changeParseAttempt,
                pdfAnalyses = each { it.pdfAnalysis },
                pdfParseAttempts = each { it.pdfParseAttempt },
            )
        }

        fun validPDFAnalysis(analysis: PDFAnalysis): Boolean {
            if (analysis.legend != null && (analysis.kind != MaterialKind.timetable || !analysis.legend.isValid)) return false
            val validSize = analysis.lessons.size + analysis.events.size <= PDFSchoolParser.maximumRecords
            if (analysis.version !in 1..PDFAnalysis.parserVersion || !validSize) return false
            if (!validSlots(analysis)) return false
            return when (analysis.kind) {
                MaterialKind.timetable -> analysis.lessons.isNotEmpty() && analysis.events.isEmpty() && analysis.lessons.all {
                    it.weekday in 1..5 && it.period in 1..8 && it.names.subject.isNotEmpty() &&
                        (analysis.version < 33 || PDFClassAssignment.assign(it) == it)
                }
                MaterialKind.events -> analysis.events.isNotEmpty() && analysis.lessons.isEmpty() &&
                    analysis.events.all { it.scope in setOf("共通", "詫間") && it.title.isNotEmpty() }
                MaterialKind.changes -> false
            }
        }

        private fun validSlots(analysis: PDFAnalysis): Boolean {
            val proof = analysis.strictTimetableSlots ?: return true
            if (analysis.kind != MaterialKind.timetable || analysis.recovery != null) return false
            if (proof.isEmpty() || proof.size > PDFSchoolParser.maximumRecords) return false
            val slots = proof.map { Triple(it.className, it.weekday, it.period) }.toSet()
            return slots.size == proof.size && proof.size == proof.distinctBy { it.className }.size * 40 &&
                proof.all { it.className.isNotEmpty() && it.weekday in 1..5 && it.period in 1..8 } &&
                analysis.lessons.all { Triple(it.sourceClassName ?: it.className, it.weekday, it.period) in slots }
        }
    }
}
