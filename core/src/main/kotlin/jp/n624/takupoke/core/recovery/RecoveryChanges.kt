package jp.n624.takupoke.core.recovery

import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.strictComparisonSnapshot
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis

/** What the screen compares: every slot of the document, with its literal lessons. */
fun RecoveryPreview.changes(
    previousTimetable: PDFAnalysis?,
    previousSpecial: SpecialScheduleAnalysis?,
    check: () -> Unit = {},
): RecoveryManualComparison.Result {
    var previous: RecoveryManualComparison.Snapshot? = null
    var byPeriod = false
    if (document.kind == RecoveryDocumentKind.timetable) {
        if (previousTimetable?.recovery != null) {
            val saved = RecoveryValidator.recertifiedTimetable(previousTimetable, previousTimetable.sourceDigest, check)
            previous = saved?.recovery?.let { snapshot(it.document, it.result) }
        } else if (previousTimetable?.kind == MaterialKind.timetable) {
            previous = previousTimetable.strictComparisonSnapshot(check)
            byPeriod = previous != null
        }
    } else if (previousSpecial?.kind?.recoveryKind == document.kind) {
        previous = if (previousSpecial.recovery != null) {
            val saved = RecoveryConversion.recertifiedSpecial(previousSpecial, previousSpecial.sourceDigest, check)
            saved?.recovery?.let { snapshot(it.document, it.result) }
        } else {
            previousSpecial.strictComparisonSnapshot(check)
        }
    }
    check()
    return RecoveryManualComparison.compare(snapshot(document, result, byPeriod), previous)
}
