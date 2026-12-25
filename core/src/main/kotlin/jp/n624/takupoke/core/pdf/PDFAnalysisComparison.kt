package jp.n624.takupoke.core.pdf

import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibrary
import jp.n624.takupoke.core.recovery.RecoveryDocumentKind
import jp.n624.takupoke.core.recovery.RecoveryManualComparison

val PDFTimetableSlot.comparisonSlot: RecoveryManualComparison.Slot
    get() = RecoveryManualComparison.Slot(className, weekday.toString(), period)

/** The strict result as the baseline for reviewing a recovered timetable, or null when it cannot be one. */
fun PDFAnalysis.strictComparisonSnapshot(check: () -> Unit = {}): RecoveryManualComparison.Snapshot? {
    check()
    val usable = kind == MaterialKind.timetable && recovery == null && version == PDFAnalysis.parserVersion &&
        MaterialLibrary.validPDFAnalysis(this)
    if (!usable) return null
    val entries = mutableMapOf<RecoveryManualComparison.Slot, MutableList<RecoveryManualComparison.Lesson>>()
    strictTimetableSlots.orEmpty().forEach { entries[it.comparisonSlot] = mutableListOf() }
    for (lesson in lessons) {
        check()
        val slot = RecoveryManualComparison.sourceSlot(
            lesson.className, lesson.sourceClassName, lesson.weekday.toString(), lesson.period,
        )
        entries.getOrPut(slot) { mutableListOf() } += RecoveryManualComparison.Lesson(
            subject = lesson.names.subject,
            teacher = lesson.names.teacher,
            room = lesson.names.room,
            spanStart = lesson.period,
            spanEnd = lesson.period,
            time = null,
        )
    }
    val slots = entries.keys.toList()
    val scope = RecoveryManualComparison.Scope(
        kind = RecoveryDocumentKind.timetable.name,
        schoolYear = schoolYear,
        term = term,
        classes = slots.map { it.className }.distinct(),
        days = slots.map { it.day }.distinct(),
        slots = slots,
    )
    check()
    return RecoveryManualComparison.Snapshot(scope, entries)
}
