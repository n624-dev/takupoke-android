package jp.n624.takupoke.core.special

import jp.n624.takupoke.core.pdf.PDFClassAssignment
import jp.n624.takupoke.core.pdf.PDFPageLayout

/** The normal parsing path: the PDF's own cells, then first-year lessons moved to the department they name. */
object SpecialScheduleParser {
    fun parse(
        pages: List<PDFPageLayout>,
        kind: SpecialScheduleKind,
        digest: String,
        name: String,
        check: () -> Unit = {},
    ): SpecialScheduleAnalysis {
        val analysis = PDF239SpecialScheduleParser.parse(pages, kind, digest, name, check = check)
        return analysis.copy(lessons = analysis.lessons.map { PDFClassAssignment.assign(it) })
    }
}
