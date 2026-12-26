package jp.n624.takupoke.core.recovery

import java.security.MessageDigest
import java.time.Instant
import jp.n624.takupoke.core.changes.SchoolClassCatalog
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFParseError
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Proves a result against the printed page, independently of how it was built. A result can be shown, adopted or
 * used again only while this returns no error. The codes are fixed words and never contain text from the file.
 */
object RecoveryValidator {
    const val schemaVersion = 2
    const val version = 9
    val specialClasses: List<String> = SchoolClassCatalog.specialClasses
    val knownClasses: List<String> = specialClasses + SchoolClassCatalog.departmentClasses[0]
    val metadata = RecoveryMetadata("rule", "3", schemaVersion, version, "android", recoveryVersion = "3")

    private val json = Json { encodeDefaults = true }

    fun validate(document: RecoveryDocument, result: RecoveryResult, check: () -> Unit = {}): RecoveryValidation =
        validate(document, result, RecoveryValidationWork(check))

    internal fun validate(document: RecoveryDocument, result: RecoveryResult, work: RecoveryValidationWork): RecoveryValidation =
        RecoveryValidation(RecoveryDocumentCheck(document, result, null, work, metadata).run())

    /** Checks the table alone, before any lesson is taken from it. */
    internal fun inputErrors(document: RecoveryDocument, unresolvedCellIds: Set<String>, work: RecoveryValidationWork): List<String> {
        val cells = document.cells.map { RecoveredCell(it.id, RecoveryValueState.missing, emptyList()) }
        val placeholder = RecoveryResult(document.pdfHash, document.kind, document.schoolYear, document.term, cells, metadata)
        return RecoveryDocumentCheck(document, placeholder, unresolvedCellIds, work, metadata).run()
    }

    fun fingerprint(document: RecoveryDocument): String = fingerprint(RecoveryDocument.serializer(), document)

    fun fingerprint(result: RecoveryResult): String = fingerprint(RecoveryResult.serializer(), result)

    private fun <T> fingerprint(serializer: KSerializer<T>, value: T): String {
        val text = sorted(json.encodeToJsonElement(serializer, value)).toString()
        return MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
    }

    /** The order in which a map was filled or read back must not change the fingerprint. */
    private fun sorted(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(LinkedHashMap<String, JsonElement>().apply {
            element.keys.sorted().forEach { put(it, sorted(element.getValue(it))) }
        })
        is JsonArray -> JsonArray(element.map(::sorted))
        else -> element
    }

    fun accept(document: RecoveryDocument, result: RecoveryResult, acceptedAt: Instant) =
        RecoveryAcceptance(document.pdfHash, fingerprint(result), fingerprint(document), result.metadata, acceptedAt)

    /** Whether the user really accepted this saved result for this file, whatever the present checks say. */
    fun previouslyAccepted(adopted: RecoveryAdopted?, hash: String): Boolean {
        if (adopted == null) return false
        val acceptance = adopted.acceptance
        return adopted.document.pdfHash == hash && adopted.result.pdfHash == hash && acceptance.pdfHash == hash &&
            acceptance.metadata == adopted.result.metadata && acceptance.resultHash == fingerprint(adopted.result) &&
            acceptance.scopeHash == fingerprint(adopted.document)
    }

    /** An adoption stays valid only for the same file, unchanged saved data and the present checks. */
    fun canReuse(adopted: RecoveryAdopted, hash: String, check: () -> Unit = {}): Boolean {
        return adopted.result.metadata == metadata && verified(adopted, hash, check)
    }

    /** Old evidence may still be displayed and compared, never promoted to a new reading. */
    internal fun verified(adopted: RecoveryAdopted, hash: String, check: () -> Unit): Boolean {
        if (!previouslyAccepted(adopted, hash)) return false
        val result = adopted.result
        val expected = if (result.metadata.recoveryVersion == "2") metadata.copy(recoveryVersion = "2") else metadata
        return try {
            RecoveryDocumentCheck(adopted.document, result, null, RecoveryValidationWork(check), expected).run().isEmpty()
        } catch (error: PDFParseError) {
            if (error.code == PDFParseError.Code.cancelled) throw error
            false
        }
    }

    /** The saved timetable for the present app version, only if it is still exactly what the accepted result gives. */
    fun recertifiedTimetable(analysis: PDFAnalysis, hash: String, check: () -> Unit = {}): PDFAnalysis? {
        if (analysis.version != PDFAnalysis.parserVersion || analysis.recovery?.result?.metadata != metadata) return null
        return verifiedTimetable(analysis, hash, check)
    }

    internal fun verifiedTimetable(analysis: PDFAnalysis, hash: String, check: () -> Unit): PDFAnalysis? {
        val adopted = analysis.recovery ?: return null
        val sameFile = analysis.sourceDigest == hash && adopted.document.kind == RecoveryDocumentKind.timetable
        if (analysis.version !in 1..PDFAnalysis.parserVersion || !sameFile || !verified(adopted, hash, check)) return null
        val current = RecoveryConversion.timetable(adopted, analysis.sourceName)
        val unchanged = analysis.kind == current.kind && analysis.schoolYear == current.schoolYear && analysis.term == current.term &&
            analysis.lessons == current.lessons && analysis.events.isEmpty() && analysis.parsedAt == current.parsedAt
        return analysis.takeIf { unchanged }
    }
}
