package jp.n624.takupoke.core.recovery

import java.time.LocalDate
import jp.n624.takupoke.core.pdf.PDFGlyph
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import jp.n624.takupoke.core.special.PDF239SpecialScheduleParser
import jp.n624.takupoke.core.special.states
import jp.n624.takupoke.core.timetable.TimetableSchedule

/** The clock chart of an exam or return page, and the note that gives the other return days their ordinary times. */
internal class RecoveryClockReader(private val builder: RecoveryDocumentBuilder) {
    private class PrintedClock(val value: String, val id: String, val binding: RecoveryClockBinding)

    val times = sortedMapOf<String, String>()
    val spanTimes = sortedMapOf<String, String>()
    val timeEvidence = mutableListOf<String>()
    val noteEvidence = mutableListOf<String>()
    val commonEvidence = mutableListOf<String>()
    val commonRegions = sortedMapOf<String, RecoveryHeaderRegion>()
    val clockEvidence = sortedMapOf<String, MutableList<String>>()
    val bindings = sortedMapOf<String, RecoveryClockBinding>()
    val replicas = sortedMapOf<String, MutableList<RecoveryClockBinding>>()
    val explicitSpans = sortedSetOf<String>()
    private var agreedSpans: Map<String, String>? = null

    companion object {
        private val pattern = Regex("([1-8](?:[・･][1-8]時限連続|時限目))([0-9]{1,2}:[0-9]{2})[~〜～]([0-9]{1,2}:[0-9]{2})")

        private fun printedTime(value: String): String {
            val (hour, minute) = value.split(':').map(String::toInt)
            if (hour > 23 || minute > 59) throw ambiguous()
            return "%02d:%02d".format(java.util.Locale.ROOT, hour, minute)
        }
    }

    fun read(sheet: RecoverySheet) {
        val isReturn = builder.kind == RecoveryDocumentKind.`return`
        val remaining = RecoveryGrid.rows(sheet.remaining)
        val days = (if (isReturn) sheet.horizontal else sheet.vertical).map { it.value }.sorted()
        val first = LocalDate.parse(days[0])
        val heading = if (isReturn) "${first.monthValue}月${first.dayOfMonth}日の時間割は以下のとおりです。" else "試験時間割"
        val headingRow = remaining.firstOrNull {
            heading in RecoveryText.joined(it) && (!isReturn || PDF239SpecialScheduleParser.states(heading, listOf(it)))
        } ?: throw unsupported(Stage.periodHeading)
        val headingGlyphs = builder.extract(heading, headingRow)
        val headingId = builder.add(sheet, headingGlyphs)
        commonEvidence += headingId
        commonRegions["${sheet.number}"] = sheet.above(RecoveryStructure.bounds(headingGlyphs))

        val clocks = mutableMapOf<Int, PrintedClock>()
        val spans = sortedMapOf<String, PrintedClock>()
        for (row in remaining) {
            val raw = RecoveryText.joined(row)
            val matches = pattern.findAll(raw).toList()
            val key = RecoveryText.key(raw)
            if (!RecoveryText.allWholeHeadings(key, pattern.findAll(key).toList())) throw ambiguous(Stage.periodHeading)
            for (match in matches) readClock(sheet, row, match, clocks, spans)
        }
        if (clocks.size != builder.periodCount) throw unsupported(Stage.periodHeading)
        val printed = spans.mapValues { it.value.value }
        if (agreedSpans != null && agreedSpans != printed) throw ambiguous(Stage.periodHeading)
        agreedSpans = printed

        var notes = emptyList<String>()
        if (isReturn) {
            val note = remaining.singleOrNull { "通常の授業日どおりの授業時間" in RecoveryText.joined(it) } ?: throw ambiguous()
            notes = listOf(headingId, builder.add(sheet, note))
            noteEvidence += notes
        }
        for (day in days) {
            if (isReturn && day != days[0]) {
                for (period in 1..builder.periodCount) {
                    times["$day:$period"] = TimetableSchedule.normalPeriodTimes[period - 1]
                    if ("$day:$period" !in clockEvidence) clockEvidence["$day:$period"] = notes.toMutableList()
                }
                continue
            }
            for (period in 1..builder.periodCount) bind(times, "$day:$period", day, clocks.getValue(period))
            for ((span, clock) in spans) {
                bind(spanTimes, "$day:$span", day, clock)
                explicitSpans += "$day:$span"
                if (clock.id !in timeEvidence) timeEvidence += clock.id
            }
        }
        builder.cells.filter { it.page == sheet.number && it.slots.size > 1 }.forEach(::deriveSpan)
    }

    private fun readClock(
        sheet: RecoverySheet, row: List<PDFGlyph>, match: MatchResult,
        clocks: MutableMap<Int, PrintedClock>, spans: MutableMap<String, PrintedClock>,
    ) {
        val label = match.groupValues[1]
        val labelGlyphs = builder.extract(label, row)
        val timeGlyphs = builder.extract(match.value.removePrefix(label), row)
        val labelId = builder.add(sheet, labelGlyphs)
        val timeId = builder.add(sheet, timeGlyphs)
        val first = label[0].digitToInt()
        val last = if ("連続" in label) label[2].digitToInt() else first
        if (first > last || last > builder.periodCount) throw ambiguous()
        val clock = PrintedClock(
            printedTime(match.groupValues[2]) + "〜" + printedTime(match.groupValues[3]), timeId,
            RecoveryClockBinding(
                page = sheet.number, box = RecoveryStructure.bounds(timeGlyphs), day = "", spanStart = first, spanEnd = last,
                dayHeaderIds = emptyList(), periodHeaderIds = listOf(labelId),
                periodRegion = sheet.left(RecoveryStructure.bounds(labelGlyphs)), commonScope = true,
            ),
        )
        if (first < last) {
            if (spans.put("$first-$last", clock) != null) throw ambiguous()
            return
        }
        if (clocks.put(first, clock) != null) throw ambiguous()
        builder.periodEvidence.getOrPut("$first") { mutableListOf() } += labelId
        timeEvidence += timeId
    }

    /** Every page repeats the chart; all of them must agree before one is used. */
    private fun bind(values: MutableMap<String, String>, key: String, day: String, clock: PrintedClock) {
        val known = values[key]
        if (known != null && known != clock.value) throw ambiguous()
        values[key] = clock.value
        clockEvidence.getOrPut(key) { mutableListOf() } += clock.id
        val binding = clock.binding.copy(day = day)
        if (key in bindings) replicas.getOrPut(key) { mutableListOf() } += binding else bindings[key] = binding
    }

    /** A merged cell without its own printed clock runs from its first period's start to its last period's end. */
    private fun deriveSpan(cell: RecoveryCell) {
        val day = cell.slots[0].day
        val first = cell.slots.minOf { it.period }
        val last = cell.slots.maxOf { it.period }
        val key = "$day:$first-$last"
        if (key in explicitSpans) return
        val start = times["$day:$first"] ?: throw ambiguous()
        val end = times["$day:$last"] ?: throw ambiguous()
        val all = (clockEvidence.getValue("$day:$first") + clockEvidence.getValue("$day:$last")).distinct()
            .map { builder.positions.getValue(it) }.sorted().map { builder.sources[it] }
        if (all.isEmpty()) throw ambiguous()
        val page = bindings["$day:$first"]?.page ?: all[0].page
        val evidence = all.filter { it.page == page }
        if (evidence.isEmpty()) throw ambiguous()
        val box = boundingBox(evidence.map { it.box })
        spanTimes[key] = start.substringBefore('〜') + "〜" + end.substringAfterLast('〜')
        clockEvidence[key] = evidence.map { it.id }.toMutableList()
        bindings[key] = RecoveryClockBinding(
            page = page, box = box, day = day, spanStart = first, spanEnd = last, dayHeaderIds = emptyList(),
            periodHeaderIds = emptyList(), periodRegion = RecoveryHeaderRegion(page, box, RecoveryHeaderAxis.above), derivedSpan = true,
        )
    }
}
