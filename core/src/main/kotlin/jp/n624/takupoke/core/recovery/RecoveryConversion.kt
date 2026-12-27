package jp.n624.takupoke.core.recovery

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.util.Locale
import java.util.UUID
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFClassAssignment
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.special.RecoveredExamClockEvidence
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleLesson
import jp.n624.takupoke.core.special.SpecialScheduleScope
import jp.n624.takupoke.core.special.SpecialScheduleSource
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.special.assign

/** The saved PDF a recovery reads: exactly the file whose normal parsing failed. */
data class RecoverySelectedSource(
    val kind: RecoveryDocumentKind,
    val file: File,
    val digest: String,
    val originalName: String,
    val storedName: String,
    val period: SchoolDataPeriod,
)

/** A proven result the user has not accepted yet. It is never saved in this form. */
data class RecoveryPreview(
    val document: RecoveryDocument,
    val result: RecoveryResult,
    val source: RecoverySelectedSource,
    val id: UUID = UUID.randomUUID(),
)

val SpecialScheduleKind.recoveryKind: RecoveryDocumentKind
    get() = if (this == SpecialScheduleKind.exam) RecoveryDocumentKind.exam else RecoveryDocumentKind.`return`

/** Turns an accepted result into the same analysis the normal parser saves. */
object RecoveryConversion {
    /** Same limit as the saved materials. */
    const val maximumBytes = 50L * 1024 * 1024

    /** A saved result may skip reading the file again only while it is still proven. */
    fun trustsAcquisitionCache(analysis: PDFAnalysis, hash: String): Boolean =
        analysis.recovery == null || RecoveryValidator.recertifiedTimetable(analysis, hash) != null

    fun trustsAcquisitionCache(analysis: SpecialScheduleAnalysis, hash: String): Boolean =
        analysis.recovery == null || recertifiedSpecial(analysis, hash) != null

    fun matchesPeriod(document: RecoveryDocument, period: SchoolDataPeriod): Boolean {
        if (document.schoolYear != period.schoolYear) return false
        if (document.kind == RecoveryDocumentKind.timetable) return document.term == if (period.half == 1) "前期" else "後期"
        return document.days.isNotEmpty() && document.days.all { day ->
            SchoolDate(iso8601 = day)?.let { SchoolDataPeriod(it) } == period
        }
    }

    /** Called only for the user's explicit acceptance. */
    fun adopted(preview: RecoveryPreview, now: Instant = Instant.now()): RecoveryAdopted {
        val proven = matchesPeriod(preview.document, preview.source.period) &&
            preview.document.pdfHash == preview.source.digest &&
            RecoveryValidator.validate(preview.document, preview.result).canAdopt
        if (!proven) throw PDFParseError(PDFParseError.Code.ambiguous)
        val acceptance = RecoveryValidator.accept(preview.document, preview.result, now)
        return RecoveryAdopted(preview.document, preview.result, acceptance)
    }

    fun timetable(preview: RecoveryPreview, now: Instant = Instant.now()): PDFAnalysis {
        if (preview.document.kind != RecoveryDocumentKind.timetable) throw invalid()
        return timetable(adopted(preview, now), preview.source.originalName)
    }

    internal fun timetable(adopted: RecoveryAdopted, sourceName: String): PDFAnalysis {
        val document = adopted.document
        val lessons = lessons(adopted) { cell, slot, lines ->
            val lesson = PDFLesson(
                className = slot.className,
                weekday = slot.day.toIntOrNull() ?: throw invalid(),
                period = slot.period,
                names = TimetableLessonNames(subject = lines[0], teacher = lines[1], room = lines[2]),
                sourceText = lines.joinToString("\n"),
                page = cell.page,
            )
            PDFClassAssignment.assign(lesson)
        }
        return PDFAnalysis(
            kind = MaterialKind.timetable,
            sourceDigest = document.pdfHash,
            sourceName = sourceName,
            parsedAt = adopted.acceptance.acceptedAt,
            schoolYear = document.schoolYear,
            term = document.term,
            lessons = lessons,
            events = emptyList(),
            notices = listOf("端末内の復旧結果を確認して採用しました。"),
            recovery = adopted,
        )
    }

    /** The name may have changed since the preview was made; the file may not. */
    fun special(preview: RecoveryPreview, selected: SpecialScheduleSource, now: Instant = Instant.now()): SpecialScheduleAnalysis {
        val same = preview.document.kind == selected.kind.recoveryKind && preview.source.storedName == selected.storedName &&
            preview.source.digest == selected.digest && preview.document.pdfHash == selected.digest
        if (!same) throw invalid()
        return special(preview.copy(source = preview.source.copy(originalName = selected.originalName)), now)
    }

    fun special(preview: RecoveryPreview, now: Instant = Instant.now()): SpecialScheduleAnalysis {
        if (preview.document.kind == RecoveryDocumentKind.timetable) throw invalid()
        return special(adopted(preview, now), preview.source.originalName)
    }

    private fun special(adopted: RecoveryAdopted, sourceName: String): SpecialScheduleAnalysis {
        val document = adopted.document
        val exam = document.kind == RecoveryDocumentKind.exam
        val days = document.days.sorted()
        val day = days.firstOrNull() ?: throw invalid()
        val lessons = lessons(adopted) { cell, slot, lines ->
            val first = cell.slots.minOf { it.period }
            val last = cell.slots.maxOf { it.period }
            val lesson = SpecialScheduleLesson(
                date = slot.day,
                className = slot.className,
                period = slot.period,
                spanStart = first,
                spanEnd = last,
                timeRange = document.clock(slot.day, first, last),
                lines = lines,
                page = cell.page,
            )
            PDFClassAssignment.assign(lesson)
        }
        val scopes = document.cells.groupBy { it.page }.toSortedMap().map { (page, cells) ->
            val slots = cells.flatMap { it.slots }
            SpecialScheduleScope(page, slots.map { it.className }.distinct().sorted(), slots.map { it.day }.distinct().sorted())
        }
        val chart = document.explicitSpanTimeKeys?.mapNotNull { key ->
            val binding = document.clockBindings[key] ?: return@mapNotNull null
            document.spanTimes[key]?.let { "${binding.spanStart}-${binding.spanEnd}" to it }
        }?.toMap()
        return SpecialScheduleAnalysis(
            kind = if (exam) SpecialScheduleKind.exam else SpecialScheduleKind.examReturn,
            sourceDigest = document.pdfHash,
            sourceName = sourceName,
            parsedAt = adopted.acceptance.acceptedAt,
            schoolYear = document.schoolYear,
            coveredDates = days,
            coveredClasses = document.classes.sorted(),
            periodTimes = (1..if (exam) 6 else 8).mapNotNull { period -> document.times["$day:$period"]?.let { period to it } }.toMap(),
            lessons = lessons,
            recovery = adopted,
            dedicatedTimeDate = day.takeIf { !exam && chart != null },
            scopes = scopes,
            consecutiveTimes = chart,
        )
    }

    private fun <T> lessons(adopted: RecoveryAdopted, make: (RecoveryCell, RecoverySlot, List<String>) -> T): List<T> {
        val cells = adopted.document.cells.associateBy { it.id }
        return adopted.result.cells.filter { it.state == RecoveryValueState.present }.flatMap { output ->
            val cell = cells[output.cellId] ?: throw invalid()
            cell.slots.flatMap { slot ->
                output.lessons.map { make(cell, slot, listOf(it.subject.value, it.teacher.value, it.room.value)) }
            }
        }
    }

    /** The saved schedule for the present app version, only if it is still exactly what the accepted result gives. */
    fun recertifiedSpecial(analysis: SpecialScheduleAnalysis, hash: String, check: () -> Unit = {}): SpecialScheduleAnalysis? {
        if (analysis.version != SpecialScheduleAnalysis.parserVersion || analysis.recovery?.result?.metadata != RecoveryValidator.metadata) {
            return null
        }
        return verifiedSpecial(analysis, hash, check)
    }

    internal fun verifiedSpecial(analysis: SpecialScheduleAnalysis, hash: String, check: () -> Unit): SpecialScheduleAnalysis? =
        projectedSpecial(analysis, hash, check)?.let { analysis }

    /** Rebuilds the view of an accepted result without certifying a new reading of the PDF. */
    internal fun projectedSpecial(analysis: SpecialScheduleAnalysis, hash: String, check: () -> Unit = {}): SpecialScheduleAnalysis? {
        val adopted = analysis.recovery ?: return null
        val sameFile = analysis.version in 4..SpecialScheduleAnalysis.parserVersion && analysis.sourceDigest == hash &&
            analysis.hasValidConsecutiveTimes && adopted.document.kind == analysis.kind.recoveryKind
        if (!sameFile || !RecoveryValidator.verified(adopted, hash, check)) return null
        // Earlier readers could bind a clock to only the suffix of a printed period list.
        if (analysis.version < 39) {
            val explicit = adopted.document.clockBindings.values.filter { it.spanStart < it.spanEnd && !it.derivedSpan }
                .map { Triple(it.day, it.spanStart, it.spanEnd) }.toSet()
            if (analysis.lessons.any { Triple(it.date, it.spanStart, it.spanEnd) in explicit }) return null
        }
        // Separately read examination clocks belong to the acceptance and stay with it.
        val current = special(adopted, analysis.sourceName).copy(recoveredExamClockEvidence = analysis.recoveredExamClockEvidence)
        if (current.copy(version = analysis.version) != analysis) return null
        return if (adopted.result.metadata == RecoveryValidator.metadata) current else analysis
    }

    /** Adds the clocks a later normal reading proved to an accepted examination timetable, and nothing else. */
    fun updatingExamClocks(accepted: SpecialScheduleAnalysis, parsed: SpecialScheduleAnalysis): SpecialScheduleAnalysis? {
        val times = parsed.consecutiveTimes ?: return null
        val readable = parsed.kind == SpecialScheduleKind.exam && parsed.recovery == null &&
            parsed.hasValidConsecutiveTimes && parsed.scopes != null && parsed.validScopes
        if (!readable) return null
        val verified = recertifiedSpecial(accepted, parsed.sourceDigest) ?: return null
        val acceptance = verified.recovery?.acceptance ?: return null
        val sameTable = verified.kind == SpecialScheduleKind.exam && verified.schoolYear == parsed.schoolYear &&
            verified.coveredDates == parsed.coveredDates && verified.coveredClasses == parsed.coveredClasses &&
            verified.periodTimes == parsed.periodTimes && normalized(verified.scopes) == normalized(parsed.scopes)
        if (!sameTable) return null
        verified.consecutiveTimes?.let { return if (it == times) verified else null }
        return verified.copy(recoveredExamClockEvidence = RecoveredExamClockEvidence(acceptance, times))
    }

    private fun normalized(scopes: List<SpecialScheduleScope>?) =
        scopes?.map { SpecialScheduleScope(it.page, it.classes.sorted(), it.dates.sorted()) }

    /** The saved file must still be the one that was selected, in the same half year. */
    fun verifyFile(
        source: RecoverySelectedSource,
        currentPeriod: () -> SchoolDataPeriod = { SchoolDataPeriod.current() },
        check: () -> Unit,
    ) {
        if (currentPeriod() != source.period) throw PDFParseError(PDFParseError.Code.cancelled)
        val hash = MessageDigest.getInstance("SHA-256")
        var count = 0L
        try {
            source.file.inputStream().use { input ->
                val buffer = ByteArray(65_536)
                while (true) {
                    check()
                    val size = input.read(buffer)
                    if (size < 0) break
                    count += size
                    if (count > maximumBytes) throw overLimit()
                    hash.update(buffer, 0, size)
                }
            }
        } catch (_: IOException) {
            throw invalid()
        }
        val digest = hash.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
        if (count == 0L || digest != source.digest) throw invalid()
        check()
        if (currentPeriod() != source.period) throw PDFParseError(PDFParseError.Code.cancelled)
    }

    private fun invalid() = PDFParseError(PDFParseError.Code.storage)
}

/** The clock printed for a cell, or for the range a merged cell covers. */
fun RecoveryDocument.clock(day: String, first: Int, last: Int): String? =
    if (first == last) times["$day:$first"] else spanTimes["$day:$first-$last"]

/** The normal parser saves one lesson per period, so [byPeriod] ignores how cells were merged. */
internal fun snapshot(
    document: RecoveryDocument,
    result: RecoveryResult,
    byPeriod: Boolean = false,
): RecoveryManualComparison.Snapshot {
    val outputs = result.cells.associateBy { it.cellId }
    val entries = linkedMapOf<RecoveryManualComparison.Slot, MutableList<RecoveryManualComparison.Lesson>>()
    for (cell in document.cells) {
        val output = outputs[cell.id] ?: continue
        val first = cell.slots.minOfOrNull { it.period } ?: continue
        val last = cell.slots.maxOf { it.period }
        for (slot in cell.slots) {
            val time = if (document.kind == RecoveryDocumentKind.timetable) null else document.clock(slot.day, first, last)
            val key = RecoveryManualComparison.Slot(slot.className, slot.day, slot.period)
            entries.getOrPut(key) { mutableListOf() } += output.lessons.map {
                RecoveryManualComparison.Lesson(
                    subject = it.subject.value, teacher = it.teacher.value, room = it.room.value,
                    spanStart = if (byPeriod) slot.period else first, spanEnd = if (byPeriod) slot.period else last, time = time,
                )
            }
        }
    }
    val slots = document.requiredSlots.map { RecoveryManualComparison.Slot(it.className, it.day, it.period) }
    val scope = RecoveryManualComparison.Scope(
        document.kind.name, document.schoolYear, document.term, document.classes, document.days, slots,
    )
    return RecoveryManualComparison.Snapshot(scope, entries)
}
