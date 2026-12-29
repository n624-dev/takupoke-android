package jp.n624.takupoke.core.materials

import java.io.File
import java.time.Instant
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.pdf.PDFClassAssignment
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.RoomLegend
import jp.n624.takupoke.core.recovery.RecoveryConversion
import jp.n624.takupoke.core.recovery.RecoveryJobState
import jp.n624.takupoke.core.recovery.RecoveryPolicy
import jp.n624.takupoke.core.recovery.RecoveryValidator
import jp.n624.takupoke.core.recovery.recoveryKind
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleRecord
import jp.n624.takupoke.core.special.SpecialScheduleSource
import jp.n624.takupoke.core.special.assign
import kotlinx.serialization.Serializable

/** What is saved for one [SpecialScheduleKind]. [record] may be of an older file than [source]. */
@Serializable
data class StoredSpecialSchedule(
    val source: SpecialScheduleSource? = null,
    val record: SpecialScheduleRecord? = null,
    val acquisitionAttempt: AcquisitionAttempt? = null,
)

/** The private copies and analyses of the exam and exam return timetables. Used on one [OwnerQueue] only. */
class SpecialScheduleStore(root: File, replace: (File, ByteArray) -> Unit = SelectedFileStorage.Companion::replaceAtomically) {
    private val storage = SelectedFileStorage(
        root, SpecialScheduleKind.entries.map { it.name }, StoredSpecialSchedule.serializer(), ::storedNames, ::isValid, replace,
        requiredNames = { value ->
            // A validated exam result can still supply lessons after its private copy disappears.
            val record = value.record
            if (record?.kind == SpecialScheduleKind.exam && record.analysis.recovery == null) {
                storedNames(value) - record.storedName
            } else storedNames(value)
        },
    )
    val files: File get() = storage.files
    val wasPartiallyRecovered: Boolean get() = storage.wasPartiallyRecovered
    val sources: Map<SpecialScheduleKind, SpecialScheduleSource> get() = each { it.source }
    val records: Map<SpecialScheduleKind, SpecialScheduleRecord> get() = each { it.record }
    val acquisitionAttempts: Map<SpecialScheduleKind, AcquisitionAttempt> get() = each { it.acquisitionAttempt }

    private fun <T : Any> each(value: (StoredSpecialSchedule) -> T?): Map<SpecialScheduleKind, T> = buildMap {
        for (kind in SpecialScheduleKind.entries) storage.saved[kind.name]?.let(value)?.let { put(kind, it) }
    }

    private fun stored(kind: SpecialScheduleKind) = storage.saved[kind.name] ?: StoredSpecialSchedule()

    private fun update(kind: SpecialScheduleKind, change: (StoredSpecialSchedule) -> StoredSpecialSchedule) {
        val next = change(stored(kind))
        storage.save(kind.name, next.takeIf { it != StoredSpecialSchedule() })
    }

    fun newStagingURL(): File = storage.newStagingURL()
    fun discardStaging(url: File) = storage.discardStaging(url)

    /** The original of the saved analysis. */
    fun savedURL(kind: SpecialScheduleKind): File? = records[kind]?.let { File(files, it.storedName) }
    fun selectedURL(kind: SpecialScheduleKind): File? = sources[kind]?.let { File(files, it.storedName) }
    fun hasSelectedFile(kind: SpecialScheduleKind): Boolean = selectedURL(kind)?.isFile == true

    /** Leaves out a recovered result that can no longer be proven, without deleting it. */
    fun displayableRecords(): Displayable {
        val rejected = mutableSetOf<SpecialScheduleKind>()
        val visible = records.toMutableMap()
        for ((kind, record) in records) {
            if (record.analysis.recovery == null) continue
            // Keep the selected file's parser version visible until it has actually been read again.
            val proved = if (sources[kind]?.digest != record.digest) {
                MaterialRecovery.projected(record.analysis, record.digest)
            } else {
                MaterialRecovery.displayable(record.analysis, record.digest)
            }
            if (proved != null) {
                visible[kind] = record.copy(analysis = proved)
            } else {
                visible.remove(kind)
                rejected += kind
            }
        }
        return Displayable(visible, rejected)
    }

    data class Displayable(val records: Map<SpecialScheduleKind, SpecialScheduleRecord>, val rejected: Set<SpecialScheduleKind>)

    /** Deletes the document first, so an interruption leaves only copies that the next opening removes. */
    fun removeSelection(kind: SpecialScheduleKind) {
        val names = storedNames(stored(kind))
        storage.save(kind.name, null)
        storage.retire(names)
        runCatching { storage.forgetDamaged(kind.name) }
    }

    fun saveSelection(
        staged: File,
        kind: SpecialScheduleKind,
        originalName: String,
        byteCount: Int,
        digest: String,
        grant: SourceGrant? = null,
    ) {
        if (!storage.isStaged(staged) || byteCount !in 1..MaterialLibrary.maximumBytes || digest.isEmpty()) throw invalidState()
        val name = SelectedFileStorage.newStoredName("pdf")
        val destination = storage.moveIntoFiles(staged, name)
        val now = Instant.now()
        val source = SpecialScheduleSource(
            kind = kind, originalName = originalName, storedName = name, byteCount = byteCount, digest = digest, acquiredAt = now,
            lastAcquiredAt = now, lastCheckedAt = now, grant = grant,
        )
        try {
            update(kind) { it.copy(source = source, acquisitionAttempt = null) }
        } catch (error: Throwable) {
            destination.delete()
            throw error
        }
        runCatching { storage.removeUnreferencedFiles() }
    }

    fun recordSuccessfulCheck(
        kind: SpecialScheduleKind,
        digest: String,
        originalName: String? = null,
        checkedAt: Instant = Instant.now(),
    ) {
        val source = sources[kind]
        if (source == null || source.digest != digest || originalName?.isEmpty() == true) throw invalidState()
        val checked = source.copy(
            originalName = originalName ?: source.originalName, lastCheckedAt = checkedAt, lastAcquiredAt = checkedAt,
            acquisitionFailure = null,
        )
        update(kind) { it.copy(source = checked, acquisitionAttempt = null) }
    }

    /** An accepted recovery stays; a later normal reading of the same file may only add proven clocks to it. */
    fun acceptParsedAnalysis(parsed: SpecialScheduleAnalysis, selectedURL: File, check: () -> Unit) {
        val prior = records[parsed.kind]
        val accepted = prior != null && prior.digest == parsed.sourceDigest &&
            RecoveryValidator.previouslyAccepted(prior.analysis.recovery, prior.digest)
        if (prior == null || !accepted) {
            saveAnalysis(parsed)
            return
        }
        val verified = MaterialRecovery.recertified(prior.analysis, parsed.sourceDigest)
        if (verified == null || verified.schoolYear != parsed.schoolYear ||
            verified.lessons.groupingBy { it }.eachCount() != parsed.lessons.groupingBy { it }.eachCount() ||
            verified.coveredClasses != parsed.coveredClasses || verified.coveredDates != parsed.coveredDates ||
            verified.periodTimes != parsed.periodTimes
        ) throw PDFParseError(PDFParseError.Code.ambiguous)
        val updated = if (parsed.kind == SpecialScheduleKind.exam) RecoveryConversion.updatingExamClocks(verified, parsed)
            else verified.takeIf { it.dedicatedTimeDate == parsed.dedicatedTimeDate && it.consecutiveTimes == parsed.consecutiveTimes }
        val digest = selectedURL.inputStream().use { MaterialFileReader.copy(it, null, isWorkbook = false, check = check).digest }
        if (updated == null || digest != prior.digest) throw PDFParseError(PDFParseError.Code.ambiguous)
        check()
        saveAnalysis(updated, prior)
    }

    fun saveAnalysis(analysis: SpecialScheduleAnalysis) = saveAnalysis(analysis, null)

    /** Reparse the last good PDF without changing the newer selection or its failure. */
    internal fun upgradePreviousAnalysis(saved: SpecialScheduleRecord, analysis: SpecialScheduleAnalysis) {
        if (records[analysis.kind] != saved || analysis.sourceDigest != saved.digest || analysis.sourceName != saved.originalName ||
            analysis.version != SpecialScheduleAnalysis.parserVersion || !valid(analysis)
        ) throw invalidState()
        if (saved.analysis.recovery != null) throw PDFParseError(PDFParseError.Code.ambiguous)
        update(saved.kind) { it.copy(record = saved.copy(analysis = analysis, failedUpgradeVersion = null)) }
    }

    private fun saveAnalysis(analysis: SpecialScheduleAnalysis, prior: SpecialScheduleRecord?) {
        val kind = analysis.kind
        val source = sources[kind] ?: throw invalidState()
        val named = analysis.sourceName == source.originalName || analysis.sourceName == prior?.analysis?.sourceName
        val current = analysis.sourceDigest == source.digest && analysis.version == SpecialScheduleAnalysis.parserVersion
        if (!named || !current || !valid(analysis)) throw invalidState()
        val carriesAcceptance = analysis.recovery?.previousAcceptance != null || analysis.recoveredExamClockEvidence != null
        if (prior == null && carriesAcceptance) {
            val proved = records[kind]?.let { MaterialRecovery.recertified(it.analysis, source.digest) }
            if (proved != analysis) throw invalidState()
        }
        val record = SpecialScheduleRecord(
            kind = kind, originalName = source.originalName, storedName = source.storedName, byteCount = source.byteCount,
            digest = source.digest, acquiredAt = source.acquiredAt, analysis = analysis,
        )
        val cleared = source.copy(
            failure = null, recoveryJob = null, attemptParserVersion = SpecialScheduleAnalysis.parserVersion,
        )
        update(kind) { it.copy(source = cleared, record = record) }
        runCatching { storage.removeUnreferencedFiles() }
    }

    fun recordAcquisitionFailure(kind: SpecialScheduleKind, error: Throwable) {
        val problem = AcquisitionProblem(error)
        val attempt = AcquisitionAttempt(Instant.now(), problem.diagnosticMessage, problem = problem)
        update(kind) {
            it.copy(source = it.source?.copy(acquisitionFailure = problem.diagnosticMessage), acquisitionAttempt = attempt)
        }
    }

    fun recordFailure(failure: PDFParseError, kind: SpecialScheduleKind, previousCopy: Boolean = false) {
        val source = sources[kind] ?: throw invalidState()
        val version = SpecialScheduleAnalysis.parserVersion
        val record = records[kind]
        val retained = if (failure.isTerminal && record != null && MaterialRecovery.outdated(record.analysis) &&
            (previousCopy || record.digest == source.digest)
        ) record.copy(failedUpgradeVersion = version) else record
        if (previousCopy) {
            update(kind) { it.copy(record = retained) }
            return
        }
        val keepsPendingJob = failure.code == PDFParseError.Code.cancelled &&
            source.recoveryJob?.state == RecoveryJobState.pending && RecoveryPolicy.mayRecover(
                source.digest, kind.recoveryKind, version, source.digest, source.attemptParserVersion, source.failure, source.recoveryJob,
            )
        if (keepsPendingJob) return
        val job = RecoveryPolicy.pendingJob(failure, source.digest, kind.recoveryKind, Instant.now())
        val failed = source.copy(failure = failure, attemptParserVersion = version, recoveryJob = job)
        update(kind) { it.copy(source = failed, record = retained) }
    }

    // Pipeline

    /** What one job works on, without a reference to the live store. */
    class PipelineSnapshot internal constructor(
        private val kind: SpecialScheduleKind,
        private val document: StoredSpecialSchedule,
        private val inputs: List<File>,
    ) {
        fun open(root: File): SpecialScheduleStore {
            val copy = SpecialScheduleStore(root)
            inputs.forEach { PipelineWorkspace.copyIfPresent(it, File(copy.files, it.name)) }
            copy.update(kind) { document }
            return copy
        }
    }

    fun pipelineSnapshot(kind: SpecialScheduleKind): PipelineSnapshot {
        val document = stored(kind)
        return PipelineSnapshot(kind, document, storedNames(document).map { File(files, it) })
    }

    /** Everything a job's result depends on. A job is stale when it differs at the end. */
    data class PipelineIdentity(val source: SpecialScheduleSource?, val record: SpecialScheduleRecord?)

    fun pipelineIdentity(kind: SpecialScheduleKind) =
        PipelineIdentity(sources[kind]?.copy(acquisitionFailure = null), records[kind])

    fun acceptPipeline(
        copy: SpecialScheduleStore,
        kind: SpecialScheduleKind,
        expected: PipelineIdentity,
        ticket: FilePipeline.Ticket,
        period: SchoolDataPeriod,
    ) {
        if (pipelineIdentity(kind) != expected) throw FilePipeline.Failure.stale
        ticket.beginCommit(period)
        val old = stored(kind)
        val next = copy.stored(kind).let { it.copy(source = it.source ?: old.source, record = it.record ?: old.record) }
        val imported = mutableListOf<File>()
        try {
            for (name in storedNames(next).filter { !File(files, it).isFile }) {
                val input = File(copy.files, name)
                if (input.isFile || name !in storedNames(old)) imported += storage.moveIntoFiles(input, name)
            }
            update(kind) { next }
        } catch (error: Throwable) {
            imported.forEach { it.delete() }
            throw error
        }
        ticket.didCommit()
        storage.retire(storedNames(old))
    }

    companion object {
        private const val RETURN_DATES = 5
        private const val RETURN_CLASSES = 17

        /** From the first version this app saved through the current parser. */
        internal val readableVersions = 35..SpecialScheduleAnalysis.parserVersion

        private fun invalidState() = MaterialError(MaterialError.Code.invalidState)

        private fun storedNames(value: StoredSpecialSchedule): Set<String> =
            setOfNotNull(value.source?.storedName, value.record?.storedName)

        private fun isValid(key: String, value: StoredSpecialSchedule): Boolean {
            val source = value.source
            val record = value.record
            if (source == null) return record == null
            return source.kind.name == key && source.byteCount in 1..MaterialLibrary.maximumBytes &&
                storedNames(value).all { SelectedFileStorage.isStoredName(it, "pdf") } &&
                (
                    record == null || record.kind == source.kind && record.analysis.kind == source.kind &&
                        record.digest == record.analysis.sourceDigest && valid(record.analysis)
                    )
        }

        fun valid(analysis: SpecialScheduleAnalysis): Boolean {
            if (analysis.legend?.isValid == false) return false
            val isReturn = analysis.kind == SpecialScheduleKind.examReturn
            val count = analysis.kind.periodCount
            val dates = analysis.coveredDates.toSet()
            val classes = analysis.coveredClasses.toSet()
            val dedicated = analysis.dedicatedTimeDate
            val validScope = analysis.validScopes && dates.size == analysis.coveredDates.size &&
                classes.size == analysis.coveredClasses.size && (!isReturn || dates.size == RETURN_DATES && classes.size == RETURN_CLASSES)
            val validTimes = analysis.hasValidConsecutiveTimes && analysis.periodTimes.size == count &&
                (if (dedicated == null) !isReturn || analysis.recovery != null else dedicated in dates)
            return analysis.version in readableVersions && validScope && validTimes &&
                (analysis.strictComparisonCoverage == null || analysis.validStrictComparisonCoverage) && analysis.lessons.isNotEmpty() &&
                analysis.lessons.all { lesson ->
                    lesson.period in 1..count && lesson.spanStart in 1..lesson.period && lesson.spanEnd in lesson.period..count &&
                        (lesson.noteRoom == null || analysis.kind == SpecialScheduleKind.exam && lesson.cellRoom.isEmpty() &&
                            lesson.noteRoom.length in 1..RoomLegend.maximumLength) &&
                        lesson.date in dates && (lesson.sourceClassName ?: lesson.className) in classes &&
                        PDFClassAssignment.assign(lesson) == lesson && analysis.applies(lesson.date, lesson.className) &&
                        analysis.timeRange(lesson) != null
                }
        }
    }
}
