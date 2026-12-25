package jp.n624.takupoke.core.materials

import java.io.File
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFSchoolParser
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleParser

/** Reads the characters and rules of a saved PDF. Implemented with a PDF library outside this module. */
interface MaterialPDFReader {
    fun read(file: File, kind: MaterialKind, check: () -> Unit): List<PDFPageLayout>
    fun readSpecial(file: File, check: () -> Unit): List<PDFPageLayout>
}

/** Reading and parsing together, so that tests can stand in for both. */
interface MaterialPDFAnalyzer {
    fun timetable(file: File, digest: String, name: String, check: () -> Unit): PDFAnalysis
    fun special(file: File, kind: SpecialScheduleKind, digest: String, name: String, check: () -> Unit): SpecialScheduleAnalysis
}

class SavedPDFAnalyzer(private val reader: MaterialPDFReader) : MaterialPDFAnalyzer {
    override fun timetable(file: File, digest: String, name: String, check: () -> Unit): PDFAnalysis =
        PDFSchoolParser.parse(reader.read(file, MaterialKind.timetable, check), MaterialKind.timetable, digest, name, check = check)

    override fun special(
        file: File,
        kind: SpecialScheduleKind,
        digest: String,
        name: String,
        check: () -> Unit,
    ): SpecialScheduleAnalysis =
        SpecialScheduleParser.parse(reader.readSpecial(file, check), kind, digest, name, check = check)
}
