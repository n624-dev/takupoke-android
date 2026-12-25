package jp.n624.takupoke.core.materials

import java.util.concurrent.CancellationException
import jp.n624.takupoke.core.changes.ChangeParseError
import jp.n624.takupoke.core.pdf.PDFParseError

object FileOperationOutcome {
    fun isCancellation(error: Throwable): Boolean = when (error) {
        is MaterialError -> error.code == MaterialError.Code.cancelled
        is PDFParseError -> error.code == PDFParseError.Code.cancelled
        is ChangeParseError -> error.code == ChangeParseError.Code.cancelled
        else -> error === FilePipeline.Failure.cancelled || error is CancellationException
    }

    fun message(error: Throwable): String {
        if (isCancellation(error)) return MaterialError.Code.cancelled.localizedDescription
        return knownMessage(error) ?: MaterialError.Code.unavailable.localizedDescription
    }

    internal fun knownMessage(error: Throwable): String? = when (error) {
        is ChangeParseError -> error.message
        is PDFParseError -> error.message
        is FilePipeline.Failure -> error.localizedDescription
        is MaterialError -> error.localizedDescription
        else -> null
    }
}
