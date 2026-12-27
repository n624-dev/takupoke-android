package jp.n624.takupoke.core.materials

import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.recovery.RecoveryConversion
import jp.n624.takupoke.core.recovery.RecoveryValidator
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis

/** Proves saved recovered results again. A check that cannot finish counts as not proven. */
internal object MaterialRecovery {
    fun displayable(analysis: PDFAnalysis, hash: String): PDFAnalysis? =
        proved { RecoveryValidator.verifiedTimetable(analysis, hash) {} }

    fun displayable(analysis: SpecialScheduleAnalysis, hash: String): SpecialScheduleAnalysis? =
        proved { RecoveryConversion.verifiedSpecial(analysis, hash) {} }

    fun projected(analysis: SpecialScheduleAnalysis, hash: String): SpecialScheduleAnalysis? =
        proved { RecoveryConversion.projectedSpecial(analysis, hash) }

    fun outdated(analysis: PDFAnalysis) = analysis.version < PDFAnalysis.parserVersion ||
        analysis.recovery?.let { it.result.metadata != RecoveryValidator.metadata } == true

    fun outdated(analysis: SpecialScheduleAnalysis) = analysis.version < SpecialScheduleAnalysis.parserVersion ||
        analysis.recovery?.let { it.result.metadata != RecoveryValidator.metadata } == true

    fun recertified(analysis: PDFAnalysis, hash: String): PDFAnalysis? =
        proved { RecoveryValidator.recertifiedTimetable(analysis, hash) }

    fun recertified(analysis: SpecialScheduleAnalysis, hash: String): SpecialScheduleAnalysis? =
        proved { RecoveryConversion.recertifiedSpecial(analysis, hash) }

    fun trustsAcquisitionCache(analysis: PDFAnalysis, hash: String): Boolean =
        analysis.recovery == null || recertified(analysis, hash) != null

    fun trustsAcquisitionCache(analysis: SpecialScheduleAnalysis, hash: String): Boolean =
        analysis.recovery == null || recertified(analysis, hash) != null

    private fun <T : Any> proved(body: () -> T?): T? = try {
        body()
    } catch (_: PDFParseError) {
        null
    }
}
