package jp.n624.takupoke.core.recovery

import java.time.Instant
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFParseError.Stage

/** Decides which failures of the normal parser the user may try to recover. */
object RecoveryPolicy {
    /** Text in pictures, hidden contents and event tables cannot be solved by labels and rows. */
    private val excluded = setOf(
        Stage.characterMapping, Stage.pageRotation, Stage.eventColumns, Stage.monthHeading, Stage.vectorObjects, Stage.duplicateClass,
        Stage.rasterInput, Stage.paintVisibility, Stage.clippingBounds, Stage.contentTags,
    )

    fun eligible(failure: PDFParseError): Boolean =
        (failure.code == PDFParseError.Code.unsupported || failure.code == PDFParseError.Code.ambiguous) && failure.stage !in excluded

    /** Only the latest failure of the file that is selected now, read by the present parser. */
    fun mayRecover(
        digest: String,
        kind: RecoveryDocumentKind,
        parserVersion: Int,
        attemptDigest: String?,
        attemptVersion: Int?,
        failure: PDFParseError?,
        job: RecoveryJob?,
    ): Boolean = attemptDigest == digest && attemptVersion == parserVersion && failure != null && eligible(failure) &&
        job?.pdfHash == digest && job.kind == kind

    /** Saved with a failed normal parsing to offer the recovery later. Nothing starts by itself. */
    fun pendingJob(failure: PDFParseError, digest: String, kind: RecoveryDocumentKind, date: Instant): RecoveryJob? =
        if (eligible(failure)) RecoveryJob(digest, kind, RecoveryJobState.pending, date) else null
}
