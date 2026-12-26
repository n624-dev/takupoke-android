package jp.n624.takupoke.core.materials

import java.time.Instant
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeParseAttempt
import jp.n624.takupoke.core.changes.ChangeRowSkipConsent
import jp.n624.takupoke.core.changes.ChangeWeekdayConsent
import jp.n624.takupoke.core.changes.PersonalChangeSettings
import jp.n624.takupoke.core.changes.matches
import jp.n624.takupoke.core.common.InstantSerializer
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFParseAttempt
import kotlinx.serialization.Serializable

/** The user's lasting permission to read one document. [bookmark] is the document's address (iOS: bookmark data). */
@Serializable
data class SourceGrant(val bookmark: String, val name: String, val requestID: String? = null) {
    /** Workbook corrections follow the document across separate picks. */
    fun references(selection: ScopedMaterialSelection): Boolean = bookmark == selection.url
}

/** A document the user just picked. */
@Serializable
data class ScopedMaterialSelection(val url: String, val requestID: String? = null)

@Serializable
data class MaterialSource(
    val grant: SourceGrant? = null,
    val personalChanges: PersonalChangeSettings? = null,
    val selectionID: String? = null,
    val weekdayConsent: ChangeWeekdayConsent? = null,
    val rowSkipConsent: ChangeRowSkipConsent? = null,
)

@Serializable
data class MaterialRecord(
    val kind: MaterialKind,
    val source: MaterialSource,
    val originalName: String,
    val storedName: String,
    val byteCount: Int,
    val digest: String,
    @Serializable(with = InstantSerializer::class) val sourceModifiedAt: Instant? = null,
    @Serializable(with = InstantSerializer::class) val acquiredAt: Instant,
    @Serializable(with = InstantSerializer::class) val lastAcquiredAt: Instant? = null,
    @Serializable(with = InstantSerializer::class) val lastCheckedAt: Instant? = null,
) {
    /** Stays the same while the user keeps this selection, also when its contents change. */
    val selectionIdentity: String get() = source.selectionID ?: storedName
}

@Serializable
data class AcquisitionAttempt(
    @Serializable(with = InstantSerializer::class) val date: Instant,
    val failure: String? = null,
    val cancelled: Boolean? = null,
    val problem: AcquisitionProblem? = null,
) {
    val failedToAcquire: Boolean
        get() = failure != null && !(cancelled ?: (failure == MaterialError.Code.cancelled.diagnosticMessage))

    val wasCancelled: Boolean get() = failure != null && !failedToAcquire

    val userFailure: String?
        get() = when {
            failure == null -> null
            wasCancelled -> MaterialError.Code.cancelled.localizedDescription
            else -> MaterialError.knownDiagnostic(failure)?.localizedDescription
                ?: problem?.message
                ?: MaterialError.Code.unavailable.localizedDescription
        }
}

@Suppress("EnumEntryName")
@Serializable
enum class AcquisitionProblem(private val code: MaterialError.Code) {
    sizeLimit(MaterialError.Code.tooLarge),
    invalidFormat(MaterialError.Code.invalidFile),
    permission(MaterialError.Code.accessExpired),
    unresolvedBookmark(MaterialError.Code.bookmarkUnresolved),
    temporary(MaterialError.Code.providerReadFailed),
    storage(MaterialError.Code.invalidState),
    unavailable(MaterialError.Code.unavailable);

    val message: String get() = code.localizedDescription
    val diagnosticMessage: String get() = code.diagnosticMessage

    companion object {
        operator fun invoke(error: Throwable): AcquisitionProblem = when ((error as? MaterialError)?.code) {
            MaterialError.Code.tooLarge -> sizeLimit
            MaterialError.Code.invalidFile -> invalidFormat
            MaterialError.Code.accessExpired, MaterialError.Code.bookmarkFailed -> permission
            MaterialError.Code.bookmarkUnresolved -> unresolvedBookmark
            MaterialError.Code.providerReadFailed -> temporary
            MaterialError.Code.invalidState -> storage
            else -> if (FilePipeline.isTransient(error, FilePipeline.Stage.acquiring)) temporary else unavailable
        }
    }
}

/** Everything saved about the regular timetable and the change workbook. Maps use [MaterialKind.rawValue]. */
data class MaterialLibraryState(
    val records: List<MaterialRecord> = emptyList(),
    val attempts: Map<String, AcquisitionAttempt> = emptyMap(),
    val changeAnalysis: ChangeAnalysis? = null,
    val changeParseAttempt: ChangeParseAttempt? = null,
    val pdfAnalyses: Map<String, PDFAnalysis> = emptyMap(),
    val pdfParseAttempts: Map<String, PDFParseAttempt> = emptyMap(),
) {
    fun record(kind: MaterialKind): MaterialRecord? = records.firstOrNull { it.kind == kind }

    fun replacing(record: MaterialRecord): MaterialLibraryState =
        copy(records = records.filter { it.kind != record.kind } + record)
}

/** The workbook rows the user excluded, while they still apply to the current file and school year. */
fun MaterialLibraryState.excludedChangeRows(year: Int?): List<Int> {
    val source = record(MaterialKind.changes) ?: return emptyList()
    val identity = source.selectionIdentity
    val personal = source.source.personalChanges
    val rows = personal?.rows
    if (personal != null && personal.year == year && rows != null && rows.sourceIdentity == identity && rows.digest == source.digest &&
        changeAnalysis?.matches(source, year) == true
    ) {
        return rows.entries.filter { it.edit.excluded }.map { it.row }
    }
    val skip = source.source.rowSkipConsent
    return if (skip != null && skip.matches(identity, source.digest, year)) skip.rows else emptyList()
}
