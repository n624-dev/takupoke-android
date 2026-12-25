package jp.n624.takupoke.core.pdf

import java.text.Normalizer
import jp.n624.takupoke.core.materials.MaterialKind

object PDFSchoolParser {
    const val maximumRecords = 10_000

    /** Compatibility-normalized text without whitespace, for headings and labels. */
    fun key(value: String): String = buildString {
        Normalizer.normalize(value, Normalizer.Form.NFKC).codePoints().forEach { if (!isPDFSpace(it)) appendCodePoint(it) }
    }

    fun parse(pages: List<PDFPageLayout>, kind: MaterialKind, digest: String, name: String, check: () -> Unit = {}): PDFAnalysis {
        val result = PDF239SchoolParser.parse(pages, kind, digest, name, check)
        return result.copy(lessons = result.lessons.map { PDFClassAssignment.assign(it) })
    }
}
