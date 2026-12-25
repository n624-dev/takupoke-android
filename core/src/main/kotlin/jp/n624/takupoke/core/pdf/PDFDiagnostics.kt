package jp.n624.takupoke.core.pdf

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Accepts only fixed codes and numbers, never source text. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class PDFDiagnosticSnapshot(
    @EncodeDefault val schemaVersion: Int = 1,
    val parserVersion: Int,
    val totalEntries: Int,
    val omittedEntries: Int,
    val entries: List<Entry>,
) {
    @Serializable
    data class Rect(
        val state: State,
        val x: Double? = null,
        val y: Double? = null,
        val width: Double? = null,
        val height: Double? = null,
    ) {
        @Serializable
        enum class State { valid, empty, nonFinite }

        companion object {
            fun of(box: PDFBox): Rect {
                val width = box.right - box.left
                val height = box.bottom - box.top
                val state = when {
                    !listOf(box.left, box.top, width, height).all(Double::isFinite) -> State.nonFinite
                    width <= 0 || height <= 0 -> State.empty
                    else -> State.valid
                }
                fun finite(value: Double) = value.takeIf(Double::isFinite)
                return Rect(state, finite(box.left), finite(box.top), finite(width), finite(height))
            }
        }
    }

    @Serializable
    enum class Step {
        start, material, file, document, page, pageText, paths, pageComplete, readComplete,
        parse, parseComplete, save, saveComplete, failure, failureSave, failureSaved, failureSaveFailed, complete,
    }

    @Serializable
    data class Entry(
        val sequence: Int,
        val step: Step,
        val page: Int? = null,
        val index: Int? = null,
        val length: Int? = null,
        val line: Int? = null,
        val values: List<Double?>,
        val bounds: Rect? = null,
        val code: PDFParseError.Code? = null,
        val stage: PDFParseError.Stage? = null,
    )

    val report: String get() = "TAKUPOKE-PDF-TRACE-1\n" + Json.encodeToString(serializer(), this)
}

/** One instance per attempt. Keeps the startup context and the latest entries if a document hits the limit. */
class PDFDiagnosticRecorder(limit: Int = maximumEntries, private val parserVersion: Int = PDFAnalysis.parserVersion) {
    private val limit = limit.coerceIn(2, maximumEntries)
    private val prefixCount = minOf(64, this.limit / 2)
    private val entries = mutableListOf<PDFDiagnosticSnapshot.Entry>()
    private var total = 0
    private var nextReplacement = prefixCount

    fun record(
        step: PDFDiagnosticSnapshot.Step,
        page: Int? = null,
        index: Int? = null,
        length: Int? = null,
        line: Int? = null,
        values: List<Double> = emptyList(),
        bounds: PDFBox? = null,
        failure: PDFParseError? = null,
    ) {
        val entry = PDFDiagnosticSnapshot.Entry(
            total, step, page, index, length, line, values.map { it.takeIf(Double::isFinite) },
            bounds?.let(PDFDiagnosticSnapshot.Rect::of), failure?.code, failure?.stage,
        )
        total += 1
        if (entries.size < limit) {
            entries += entry
        } else {
            entries[nextReplacement] = entry
            nextReplacement += 1
            if (nextReplacement == limit) nextReplacement = prefixCount
        }
    }

    val snapshot: PDFDiagnosticSnapshot
        get() = PDFDiagnosticSnapshot(
            parserVersion = parserVersion,
            totalEntries = total,
            omittedEntries = total - entries.size,
            entries = entries.sortedBy { it.sequence },
        )

    fun attaching(error: Throwable, fallback: PDFParseError.Code = PDFParseError.Code.unreadable): PDFParseError {
        val failure = error as? PDFParseError ?: PDFParseError(fallback, branch = PDFParseError.Branch.b032)
        record(PDFDiagnosticSnapshot.Step.failure, page = failure.page, failure = failure)
        return failure.copy(trace = snapshot)
    }

    companion object {
        const val maximumEntries = 16_384
    }
}
