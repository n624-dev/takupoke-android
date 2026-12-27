package jp.n624.takupoke.core.recovery

import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.timetable.TimetableSchedule
import kotlin.math.abs

/** One run of [RecoveryValidator]. With [unresolvedCellIds] it checks the table only, not the lessons. */
internal class RecoveryDocumentCheck(
    private val doc: RecoveryDocument,
    private val result: RecoveryResult,
    private val unresolvedCellIds: Set<String>?,
    private val work: RecoveryValidationWork,
    private val expectedMetadata: RecoveryMetadata,
) {
    private val errors = linkedSetOf<String>()
    private val periodCount = if (doc.kind == RecoveryDocumentKind.exam) 6 else 8
    private val days = doc.days.sorted()
    private val timeIds = doc.timeEvidence.toSet()
    private val noteIds = doc.normalTimeNoteEvidence.toSet()
    private val periodIds = (1..periodCount).associateWith { doc.periodEvidence["$it"].orEmpty().toSet() }
    private lateinit var index: RecoverySourceIndex
    private lateinit var pageCells: Map<Int, List<RecoveryCell>>
    private var noteValid = false

    private val isTimetable = doc.kind == RecoveryDocumentKind.timetable
    private val isReturn = doc.kind == RecoveryDocumentKind.`return`
    private val isExam = doc.kind == RecoveryDocumentKind.exam

    private fun require(ok: Boolean, code: String) {
        work.charge()
        if (!ok) errors += code
    }

    private fun key(value: String) = RecoveryText.key(value)
    private fun unique(values: Collection<*>) = values.toSet().size == values.size
    private fun at(id: String, accept: (RecoverySource) -> Boolean) = index.byId[id]?.let(accept) == true
    private fun pageOf(id: String) = index.byId[id]?.page ?: 0
    private fun original(ids: List<String>) = index.original(ids).orEmpty()

    fun run(): List<String> {
        if (exceedsLimits()) return listOf("inputLimit")
        if (result.cells.any { cell -> cell.lessons.any { lesson -> fields(lesson).any { it.second.value.length > 1024 } } }) {
            return listOf("fieldLimit")
        }
        chargeReferences()
        index = RecoverySourceIndex(doc.sources, work)
        pageCells = doc.cells.groupBy { it.page }
        checkIdentity()
        checkScope()
        checkHeadings()
        checkHeadingCoverage()
        checkPositions()
        if (isTimetable) require(doc.explicitSpanTimeKeys == null, "clockScope") else checkClocks()
        val recovered = result.cells.associateBy { it.cellId }
        for (cell in doc.cells) {
            checkCell(cell)
            if (unresolvedCellIds == null) recovered[cell.id]?.let { checkLessons(cell, it) }
        }
        return errors.toList()
    }

    private fun exceedsLimits() = doc.schoolYear !in 1900..9998 || doc.classes.size !in 1..64 || doc.days.size !in 1..31 ||
        doc.cells.size !in 1..20_000 || doc.sources.size > 100_000 || result.cells.size > 20_000 ||
        doc.annotations.size > 20_000 || doc.clockBindings.size > 20_000 || doc.clockReplicas.size > 20_000 ||
        doc.cells.any { it.roleScopes.size > 12 || it.lessonBindings.size > 4 } || result.cells.any { it.lessons.size > 4 }

    private fun fields(lesson: RecoveryLesson) = RecoveryRole.entries.map { it to lesson.field(it) }

    private fun chargeReferences() {
        for (cell in doc.cells) {
            for (span in cell.sharedSpans) {
                work.charge(1 + span.slots.size + span.classHeaderIds.size + span.dayHeaderIds.size + span.periodHeaderIds.size)
            }
            work.charge(
                1 + cell.sourceIds.size + cell.slots.size + cell.classHeaderIds.size + cell.dayHeaderIds.size + cell.periodHeaderIds.size +
                    cell.roleScopes.sumOf { it.labelSourceIds.size } +
                    cell.lessonBindings.sumOf { it.subject.size + it.teacher.size + it.room.size },
            )
        }
        for (evidence in listOf(doc.dayEvidence, doc.classEvidence, doc.periodEvidence, doc.clockEvidence)) {
            work.charge(evidence.values.sumOf { 1 + it.size })
        }
        work.charge(doc.annotations.sumOf { 1 + it.sourceIds.size })
        work.charge((doc.clockBindings.values + doc.clockReplicas.values.flatten()).sumOf { 1 + it.periodHeaderIds.size })
        work.charge(
            doc.yearEvidence.size + doc.termEvidence.size + doc.timeEvidence.size + doc.normalTimeNoteEvidence.size +
                doc.commonClockEvidence.size,
        )
        for (cell in result.cells) {
            work.charge(
                1 + cell.lessons.sumOf { lesson ->
                    fields(lesson).sumOf { it.second.evidence.size } + lesson.dateEvidence.size + lesson.periodEvidence.size
                },
            )
        }
    }

    private fun checkIdentity() {
        if (unresolvedCellIds != null) {
            val nonempty = doc.cells.filter { !it.confirmedEmpty && it.sourceIds.isNotEmpty() }.map { it.id }.toSet()
            require(nonempty.containsAll(unresolvedCellIds), "unresolvedStructure")
        }
        require(sha256.matches(doc.pdfHash) && result.pdfHash == doc.pdfHash, "sourceHash")
        require(result.kind == doc.kind && result.schoolYear == doc.schoolYear && result.term == doc.term, "documentIdentity")
        require(!isTimetable || doc.term == "前期" || doc.term == "後期", "yearTerm")
        require(result.metadata == expectedMetadata, "versions")
        require(doc.complete, "incompleteDocument")
    }

    private fun checkScope() {
        require(unique(doc.classes) && RecoveryValidator.knownClasses.containsAll(doc.classes) && unique(doc.days), "scope")
        if (isReturn) require(doc.classes.toSet() == RecoveryValidator.specialClasses.toSet() && doc.days.size == 5, "specialScope")
        if (isExam) require(RecoveryValidator.specialClasses.containsAll(doc.classes), "specialScope")
        if (isTimetable) {
            require(days == listOf("1", "2", "3", "4", "5"), "weekdays")
        } else {
            for (day in doc.days) require(SchoolDate(iso8601 = day)?.schoolYear == doc.schoolYear, "dates")
        }
        val expected = if (isExam) examSlots() else RecoveryDocumentBuilder.slots(doc.classes, doc.days, periodCount)
        val required = expected.toSet()
        val slots = doc.cells.flatMap { it.slots }
        require(required.size == expected.size, "duplicatePageScope")
        require(doc.requiredSlots.size == required.size && doc.requiredSlots.toSet() == required, "requiredScope")
        // A split slot may have a private part and a joint part. Each must
        // be a different, adjoining printed box on the same page.
        val complete = slots.size == required.size || isTimetable && doc.cells.flatMap { cell ->
            cell.slots.map { it to cell }
        }.groupBy({ it.first }, { it.second }).values.all { parts ->
            parts.size == 1 || parts.any { it.slots.size > 1 } &&
                parts.sortedBy { it.box.y }.zipWithNext().all { (a, b) ->
                    a.page == b.page && a.slots != b.slots && abs(a.box.bottom - b.box.y) < 1e-7 && a.box.overlapsColumns(b.box)
                }
        }
        require(complete && slots.toSet() == required, "coverage")
        require(unique(doc.cells.map { it.id }) && index.byId.size == doc.sources.size, "duplicateIds")
        require(unique(result.cells.map { it.cellId }), "duplicateCells")
        require(result.cells.map { it.cellId }.toSet() == doc.cells.map { it.id }.toSet(), "resultCoverage")
    }

    /** Each exam page has its own classes and dates; their union must not invent a combination. */
    private fun examSlots(): List<RecoverySlot> {
        val pages = doc.sources.map { it.page }.distinct().sorted()
        require(pages.size <= 12 && pages.all { it in 1..12 }, "specialPages")
        return pages.flatMap { page ->
            fun on(evidence: Map<String, List<String>>, key: String) = evidence[key].orEmpty().any { pageOf(it) == page }
            val classes = doc.classes.filter { on(doc.classEvidence, it) }
            val dates = doc.days.filter { on(doc.dayEvidence, it) }
            require(classes.isNotEmpty() && dates.isNotEmpty(), "specialPageScope")
            RecoveryDocumentBuilder.slots(classes, dates, periodCount)
        }
    }

    /** Different, existing and allowed sources, whose text is the given value. */
    private fun evidence(ids: List<String>, allowed: Collection<String>? = null, value: String? = null): Boolean {
        work.charge(ids.size + if (allowed is Set) 0 else allowed?.size ?: 0)
        if (ids.isEmpty() || !unique(ids) || ids.any { it !in index.byId }) return false
        if (allowed != null && !allowed.toSet().containsAll(ids)) return false
        return value == null || key(value).isNotEmpty() && key(original(ids)) == key(value)
    }

    private fun inOrder(ids: List<String>): Boolean {
        work.charge(ids.size)
        return ids.all { it in index.order } && ids.zipWithNext().all { (a, b) -> index.order.getValue(a) < index.order.getValue(b) }
    }

    private fun heading(ids: List<String>, allowed: Collection<String>?, labels: List<String>, each: Boolean = true): Boolean {
        if (!evidence(ids, allowed) || !inOrder(ids)) return false
        val texts = labels.map(::key)
        return key(original(ids)) in texts || each && ids.all { key(index.byId.getValue(it).text) in texts }
    }

    /** A heading that is also printed directly above or to the left of what it names. */
    private fun alignedHeading(
        ids: List<String>, allowed: Collection<String>?, labels: List<String>, page: Int, box: RecoveryBox, region: RecoveryHeaderRegion?,
    ): Boolean {
        if (!heading(ids, allowed, labels, each = false) || region == null || region.page != page || !region.box.valid) return false
        val aligned = when (region.axis) {
            RecoveryHeaderAxis.above -> region.box.bottom <= box.y && region.box.overlapsColumns(box)
            RecoveryHeaderAxis.left -> region.box.right <= box.x && region.box.overlapsRows(box)
        }
        return aligned && ids.all { id -> at(id) { it.page == region.page && region.box.contains(it.box) } }
    }

    private fun periodLabels(period: Int) = listOf("$period", "${period}限", "${period}時限", "${period}時限目", "第${period}時限")

    private fun classLabels(name: String): List<String> =
        listOf(name, name.replace('_', '-'), name.replace("_", "")) + if (name.startsWith("AI_")) listOf(name.drop(3) + "年") else emptyList()

    private fun dayLabels(day: String): List<String> {
        if (isTimetable) {
            val label = "月火水木金".getOrNull((day.toIntOrNull() ?: 0) - 1) ?: '?'
            return listOf("$label", "${label}曜", "${label}曜日")
        }
        val date = SchoolDate(iso8601 = day) ?: return emptyList()
        val text = "${date.monthValue}月${date.dayOfMonth}日"
        val plain = listOf(day, "${date.year}/${date.monthValue}/${date.dayOfMonth}", "${date.monthValue}/${date.dayOfMonth}", text)
        if (!isExam) return plain
        val weekday = RecoveryText.weekdayName(date)
        return plain + listOf(weekday, "${weekday}曜", "${weekday}曜日").flatMap { listOf("$text$it", "$text($it)") }
    }

    private fun checkHeadings() {
        require(doc.sources.all { it.page > 0 && it.box.valid && it.text.length <= 4096 }, "sourceLimit")
        require(evidence(doc.yearEvidence), "yearEvidence")
        require(heading(doc.yearEvidence, null, listOf("${doc.schoolYear}年度", "令和${doc.schoolYear - 2018}年度")), "yearEvidenceText")
        doc.term?.let { require(heading(doc.termEvidence, null, listOf(it)), "termEvidence") }
        for (name in doc.classes) require(evidence(doc.classEvidence[name].orEmpty()), "classEvidence")
        for (day in doc.days) require(heading(doc.dayEvidence[day].orEmpty(), null, dayLabels(day)), "dayEvidence")
        for (period in 1..periodCount) {
            require(heading(doc.periodEvidence["$period"].orEmpty(), null, periodLabels(period)), "periodEvidence")
        }
        noteValid = isNoteValid()
    }

    /** 「…日の時間割は以下のとおり…日〜…日は通常の授業日どおりの授業時間」, naming exactly the printed days. */
    private fun isNoteValid(): Boolean {
        if (!isReturn || !evidence(doc.normalTimeNoteEvidence) || days.size != 5) return false
        val dates = days.map { SchoolDate(iso8601 = it) ?: return false }
        if (dates[1].monthValue != dates[4].monthValue) return false
        val expected = "${dates[0].monthValue}月${dates[0].dayOfMonth}日の時間割は以下のとおり" +
            "${dates[1].monthValue}月${dates[1].dayOfMonth}日〜${dates[4].dayOfMonth}日は通常の授業日どおりの授業時間"
        return doc.normalTimeNoteEvidence.groupBy(::pageOf).all { (page, ids) ->
            page in pageCells && key(original(ids)).replace('~', '〜').replace("です。", "").replace("。", "") == expected
        }
    }

    private fun checkHeadingCoverage() {
        val filled = doc.cells.flatMap { it.spans() }.filter { it.slots.isNotEmpty() }
        val byClass = filled.groupBy { it.slots[0].className }
        val byDay = filled.groupBy { it.slots[0].day }
        for (name in doc.classes) {
            val used = byClass[name].orEmpty().flatMap { it.classHeaderIds }.toSet()
            require(doc.classEvidence[name].orEmpty().toSet() == used, "classEvidence")
        }
        for (day in doc.days) {
            val used = byDay[day].orEmpty().flatMap { it.dayHeaderIds }.toSet()
            require(doc.dayEvidence[day].orEmpty().toSet() == used, "dayHeaderCoverage")
        }
        val clocks = doc.clockBindings.filter { (key, binding) ->
            val clock = (if (binding.spanStart == binding.spanEnd) doc.times else doc.spanTimes)[key]
            clock != null && isClockBound(binding.day, binding.spanStart, binding.spanEnd, clock)
        }.flatMap { (key, binding) -> listOf(binding) + doc.clockReplicas[key].orEmpty() }
        for (period in 1..periodCount) {
            val allowed = periodIds.getValue(period)
            val inTable = doc.cells.filter { cell -> cell.slots.any { it.period == period } }.flatMap { it.allPeriodIds }.filter { it in allowed }
            val inChart = clocks.filter { it.spanStart == period && it.spanEnd == period }.flatMap { it.periodHeaderIds }
            require(allowed == (inTable + inChart).toSet(), "periodHeaderCoverage")
        }
    }

    private fun checkPositions() {
        for (cells in pageCells.values) {
            val active = mutableListOf<RecoveryCell>()
            for (cell in cells.sortedBy { it.box.x }) {
                work.charge(active.size * 2 + 2)
                active.removeAll { it.box.right <= cell.box.x }
                require(active.none { it.box.overlapsRows(cell.box) }, "cellOverlap")
                active += cell
            }
        }
        for (note in doc.annotations) {
            val cells = pageCells[note.page].orEmpty()
            work.charge(cells.size + note.sourceIds.size)
            val table = note.tableBox
            val outside = note.box.right <= table.x || note.box.x >= table.right || note.box.bottom <= table.y || note.box.y >= table.bottom
            val valid = note.page > 0 && note.box.valid && table.valid && evidence(note.sourceIds) && outside &&
                note.sourceIds.all { id -> at(id) { it.page == note.page && note.box.contains(it.box) } } &&
                cells.all { table.contains(it.box) }
            require(valid, "annotationEvidence")
        }
        require(classifiedIds() == index.byId.keys, "unclassifiedSource")
    }

    /** Every character the document gives a meaning to. Nothing on the page may be left out silently. */
    private fun classifiedIds(): Set<String> = buildSet {
        for (cell in doc.cells) {
            addAll(cell.sourceIds)
            cell.roleScopes.forEach { addAll(it.labelSourceIds) }
        }
        addAll(doc.yearEvidence)
        if (doc.term != null) addAll(doc.termEvidence)
        doc.annotations.forEach { addAll(it.sourceIds) }
        addAll(doc.commonClockEvidence)
        doc.classes.forEach { addAll(doc.classEvidence[it].orEmpty()) }
        doc.days.forEach { addAll(doc.dayEvidence[it].orEmpty()) }
        periodIds.values.forEach { addAll(it) }
        if (!isTimetable) {
            for (key in doc.times.keys + doc.spanTimes.keys) {
                addAll(doc.clockEvidence[key].orEmpty())
                doc.clockBindings[key]?.let { addAll(it.periodHeaderIds) }
                doc.clockReplicas[key].orEmpty().forEach { addAll(it.periodHeaderIds) }
            }
        }
        if (isReturn) addAll(doc.normalTimeNoteEvidence)
    }

    private fun printedClock(raw: String): String? {
        val match = clockText.matchEntire(key(raw).replace('~', '〜')) ?: return null
        val (h1, m1, h2, m2) = match.destructured
        if (h1.toInt() > 23 || h2.toInt() > 23 || m1.toInt() > 59 || m2.toInt() > 59) return null
        return "${h1.padStart(2, '0')}:${m1.padStart(2, '0')}〜${h2.padStart(2, '0')}:${m2.padStart(2, '0')}"
    }

    private fun normalClock(first: Int, last: Int): String =
        TimetableSchedule.normalPeriodTimes[first - 1].take(5) + "〜" + TimetableSchedule.normalPeriodTimes[last - 1].takeLast(5)

    /** A return day after the first, which the printed note gives its ordinary time. */
    private fun isNormalClockBound(day: String, period: Int, clock: String) = isReturn && day != days[0] && noteValid &&
        clock == normalClock(period, period) && evidence(doc.clockEvidence["$day:$period"].orEmpty(), noteIds)

    /** The clock is printed beside its own period label, under the heading of the chart, on every page that repeats it. */
    private fun isClockBound(day: String, first: Int, last: Int, clock: String): Boolean {
        if (first < 1 || last > periodCount || first > last) return false
        val key = if (first == last) "$day:$first" else "$day:$first-$last"
        val ids = doc.clockEvidence[key].orEmpty()
        val primary = doc.clockBindings[key] ?: return false
        val replicas = doc.clockReplicas[key].orEmpty()
        if (primary.derivedSpan) return replicas.isEmpty() && isDerivedSpanBound(primary, ids, day, first, last, clock)
        if (!evidence(ids, timeIds)) return false
        val bindings = listOf(primary) + replicas
        val pages = bindings.map { it.page }
        if (!unique(pages) || ids.any { pageOf(it) !in pages }) return false
        return bindings.all { binding -> isPrintedBinding(binding, day, first, last, clock, ids.filter { pageOf(it) == binding.page }) }
    }

    private fun isDerivedSpanBound(
        binding: RecoveryClockBinding, ids: List<String>, day: String, first: Int, last: Int, clock: String,
    ): Boolean {
        val start = doc.times["$day:$first"] ?: return false
        val end = doc.times["$day:$last"] ?: return false
        fun bound(period: Int, time: String) = isClockBound(day, period, period, time) || isNormalClockBound(day, period, time)
        val parts = (doc.clockEvidence["$day:$first"].orEmpty() + doc.clockEvidence["$day:$last"].orEmpty())
            .filter { pageOf(it) == binding.page }.toSet()
        return first < last && evidence(ids) && ids.all { it in timeIds || it in noteIds } && binding.day == day &&
            binding.spanStart == first && binding.spanEnd == last && binding.periodHeaderIds.isEmpty() && !binding.commonScope &&
            start.substringBefore('〜') + "〜" + end.substringAfterLast('〜') == clock && ids.toSet() == parts &&
            ids.all { id -> at(id) { it.page == binding.page && binding.box.contains(it.box) } } && bound(first, start) && bound(last, end)
    }

    private fun isPrintedBinding(
        binding: RecoveryClockBinding, day: String, first: Int, last: Int, clock: String, ids: List<String>,
    ): Boolean {
        val labels = if (first == last) periodLabels(first) else {
            listOf("$first・${last}時限連続", "$first〜${last}時限連続", "$first〜${last}限", "$first-${last}限")
        }
        val sameSpan = binding.day == day && binding.spanStart == first && binding.spanEnd == last
        if (!sameSpan || binding.page <= 0 || !binding.box.valid || !binding.commonScope) return false
        if (binding.dayHeaderIds.isNotEmpty() || binding.dayRegion != null) return false
        if (!evidence(ids, timeIds) || printedClock(original(ids)) != clock) return false
        if (!ids.all { id -> at(id) { binding.box.contains(it.box) } }) return false
        val times = clock.split('〜')
        if (times.size != 2 || times[0] >= times[1]) return false
        val allowed = if (first == last) periodIds[first].orEmpty() else null
        if (!alignedHeading(binding.periodHeaderIds, allowed, labels, binding.page, binding.box, binding.periodRegion)) return false
        val region = doc.commonClockRegions["${binding.page}"] ?: return false
        val above = region.page == binding.page && region.axis == RecoveryHeaderAxis.above && region.box.bottom <= binding.box.y
        val headings = doc.commonClockEvidence.filter { pageOf(it) == binding.page }
        if (!above || !evidence(headings) || !headings.all { id -> at(id) { region.box.contains(it.box) } }) return false
        if (isExam) {
            val inTable = pageCells[binding.page].orEmpty().flatMap { cell -> cell.slots.map { it.day } }.toSet()
            val printed = doc.days.filter { date -> doc.dayEvidence[date].orEmpty().any { pageOf(it) == binding.page } }.toSet()
            return heading(headings, null, listOf("試験時間割", "試験時間", "試験時刻")) && inTable == printed
        }
        val date = SchoolDate(iso8601 = day)
        if (!isReturn || day != days[0] || date == null) return false
        val text = "${date.monthValue}月${date.dayOfMonth}日の時間割は以下のとおり"
        return heading(headings, null, listOf("${text}です。", text))
    }

    private fun checkClocks() {
        val merged = doc.cells.filter { it.slots.size > 1 }
            .map { cell -> "${cell.slots[0].day}:${cell.slots.minOf { it.period }}-${cell.slots.maxOf { it.period }}" }
        // Older documents have no independent clock chart. Their merged cells still need bound times.
        val printed = doc.explicitSpanTimeKeys.orEmpty()
        val spans = (merged + printed).toSet()
        val keys = doc.times.keys + spans
        val sameKeys = spans == doc.spanTimes.keys && keys == doc.clockEvidence.keys && keys.containsAll(doc.clockBindings.keys) &&
            doc.clockBindings.keys.containsAll(doc.clockReplicas.keys)
        require(sameKeys, "clockScope")
        checkPrintedSpans(printed)
        require(doc.clockEvidence.values.flatten().toSet().containsAll(timeIds), "clockCoverage")
        require(doc.times.size == doc.days.size * periodCount && evidence(doc.timeEvidence), "times")
        for (day in doc.days) checkDayClocks(day)
        if (isReturn) require(noteValid, "normalTimeNote")
    }

    private fun checkDayClocks(day: String) {
        var previous = "00:00"
        for (period in 1..periodCount) {
            val key = "$day:$period"
            val clock = doc.times[key].orEmpty()
            val valid = clockRange.matches(clock)
            require(valid, "clock")
            val bound = isClockBound(day, period, period, clock)
            require(bound || isNormalClockBound(day, period, clock), "clockEvidence")
            require(bound || key !in doc.clockBindings, "clockBinding")
            if (isReturn && day != days[0]) require(noteValid && clock == normalClock(period, period), "normalTimeCondition")
            if (!valid) continue
            require(clock.take(5) >= previous && clock.takeLast(5) > clock.take(5), "clockOrder")
            previous = clock.takeLast(5)
        }
    }

    private fun checkPrintedSpans(printed: List<String>) {
        class Found(val range: String, val day: String, val time: String)

        require(unique(printed) && printed == printed.sorted(), "explicitSpanScope")
        val eligible = if (isExam) doc.days else days.take(1)
        val pages = doc.cells.filter { it.slots.isNotEmpty() }.groupBy({ it.slots[0].day }, { it.page })
        val found = mutableListOf<Found>()
        for (key in printed) {
            work.charge()
            val time = doc.spanTimes[key]
            val primary = doc.clockBindings[key]
            if (time == null || primary == null || primary.day !in eligible || primary.spanStart >= primary.spanEnd) {
                require(false, "explicitSpanBinding")
                continue
            }
            val range = "${primary.spanStart}-${primary.spanEnd}"
            val bindings = listOf(primary) + doc.clockReplicas[key].orEmpty()
            val valid = key == "${primary.day}:$range" && bindings.all { it.commonScope && !it.derivedSpan } &&
                bindings.map { it.page }.toSet() == pages[primary.day].orEmpty().toSet() &&
                isClockBound(primary.day, primary.spanStart, primary.spanEnd, time)
            require(valid, "explicitSpanBinding")
            found += Found(range, primary.day, time)
        }
        val agreed = found.groupBy { it.range }.values.all { group ->
            group.map { it.day }.toSet() == eligible.toSet() && group.map { it.time }.toSet().size == 1
        }
        require(agreed, "explicitSpanScope")
    }

    private fun checkCell(cell: RecoveryCell) {
        val owned = index.ofCell(cell.id)
        work.charge(cell.sourceIds.size + owned.size + 1)
        val ids = cell.sourceIds.toSet()
        require(ids == owned.map { it.id }.toSet(), "sourceInventory")
        require(index.allInside(cell.page, cell.box) { it.cellId == cell.id && it.id in ids }, "unassignedCellText")
        require(cell.box.valid && cell.page > 0 && cell.inputState == RecoveryInputState.complete, "incompleteCell")
        val positioned = ids.size == cell.sourceIds.size &&
            ids.all { id -> at(id) { it.cellId == cell.id && it.page == cell.page && cell.box.contains(it.box) } }
        require(positioned, "sourcePosition")
        val spans = cell.spans()
        require((isTimetable || spans.size == 1) && spans.flatMap { it.slots } == cell.slots && unique(cell.slots), "span")
        if (spans.size > 1) {
            val days = cell.slots.map { it.day }.distinct()
            val periods = spans.first().slots.map { it.period }
            val samePeriods = spans.all { span -> span.slots.map { it.period } == periods }
            val completeDays = days.size == 1 || days.toSet() == doc.days.toSet() && periods.size == periodCount
            require(samePeriods && completeDays, "span")
        }
        for (span in spans) checkSpan(cell, span)
        checkBinding(cell, ids)
    }

    private fun checkSpan(cell: RecoveryCell, span: RecoverySpan) {
        span.slots.firstOrNull()?.let { slot ->
            val classIds = doc.classEvidence[slot.className].orEmpty()
            val dayIds = doc.dayEvidence[slot.day].orEmpty()
            require(
                alignedHeading(span.classHeaderIds, classIds, classLabels(slot.className), cell.page, cell.box, span.classRegion),
                "classBinding",
            )
            require(alignedHeading(span.dayHeaderIds, dayIds, dayLabels(slot.day), cell.page, cell.box, span.dayRegion), "dayBinding")
            val periodsBound = span.slots.all {
                val region = span.periodRegions["${it.period}"]
                val members = members(span.periodHeaderIds, it.period)
                alignedHeading(members, periodIds[it.period].orEmpty(), periodLabels(it.period), cell.page, cell.box, region)
            }
            require(periodsBound, "periodBinding")
        }
        val periods = span.slots.map { it.period }.sorted()
        val oneSpan = periods.isNotEmpty() && span.slots.map { it.className to it.day }.toSet().size == 1 &&
            periods.zipWithNext().all { (a, b) -> b == a + 1 }
        require(oneSpan, "span")
        if (!isTimetable && periods.size > 1) checkSpanClock(span.slots[0].day, periods.first(), periods.last())
    }

    private fun checkSpanClock(day: String, first: Int, last: Int) {
        val clock = doc.spanTimes["$day:$first-$last"]
        require(clock != null && isClockBound(day, first, last, clock) && clockRange.matches(clock), "spanTimeEvidence")
        if (isReturn && day != days[0]) {
            require(noteValid && clock != null && first >= 1 && last <= 8 && clock == normalClock(first, last), "normalSpanTimeCondition")
        }
    }

    private fun members(ids: List<String>, period: Int): List<String> {
        work.charge(ids.size)
        return ids.filter { it in periodIds[period].orEmpty() }
    }

    private fun checkBinding(cell: RecoveryCell, ids: Set<String>) {
        val incomplete = unresolvedCellIds?.contains(cell.id) == true
        val fixed = cell.bindingMode == RecoveryBindingMode.fixed
        val bound = cell.lessonBindings.flatMap { it.subject + it.teacher + it.room }
        val labels = cell.roleScopes.flatMap { it.labelSourceIds }
        if (cell.parallelSeparators.isNotEmpty()) checkParallel(cell, ids, bound)
        if (fixed) {
            val labelled = cell.lessonBindings.any { binding -> RecoveryRole.entries.any { RecoveryRole.hasLabelPrefix(original(binding.ids(it))) } }
            require(!labelled, "unboundRoleLabel")
            val wholeCell = cell.lessonBindings.size == cell.parallelCount && unique(bound) &&
                bound.toSet() == ids - cell.parallelSeparators.values.toSet()
            val valid = if (cell.confirmedEmpty) cell.lessonBindings.isEmpty() else incomplete || wholeCell
            require(cell.roleScopes.isEmpty() && valid, "lessonBinding")
        } else {
            checkRoleScopes(cell, ids, labels, incomplete)
        }
        val single = fixed && cell.parallelCount == 1 && cell.lessonBindings.size == 1
        val wholeWeek = isTimetable && doc.classes.size == 17 && doc.days.size == 5 && doc.requiredSlots.size == 680
        if (wholeWeek && single && RecoveryRole.entries.all { cell.lessonBindings[0].ids(it).size == 1 }) {
            val rows = bound.mapNotNull { index.byId[it] }
            require(rows.size == 3 && separateRows(rows), "orderedRowEvidence")
        }
        cell.orderedRowProof?.let { checkOrderedRows(cell, it, bound, wholeWeek && single && !incomplete) }
        if (!incomplete && !cell.confirmedEmpty) checkOneLessonPerCell(cell, labels.toSet())
    }

    private fun separateRows(rows: List<RecoverySource>) = rows.zipWithNext().all { (a, b) -> a.box.bottom < b.box.y }

    private fun checkOrderedRows(cell: RecoveryCell, proof: RecoveryOrderedRowProof, bound: List<String>, eligible: Boolean) {
        work.charge(proof.sourceIds.size + proof.rows.sumOf { it.size } + 1)
        val contract = proof.version == 1 && eligible && doc.classes.toSet() == RecoveryValidator.specialClasses.toSet() &&
            !cell.confirmedEmpty && cell.slots.size == 1 && cell.parallelSeparators.isEmpty() && cell.blankFields.isEmpty() &&
            proof.sourceIds.size == 3 && proof.sourceIds == bound && proof.sourceIds == cell.sourceIds
        require(contract, "orderedRowContract")
        val rows = proof.sourceIds.mapNotNull { index.byId[it] }
        val valid = rows.size == 3 && proof.rows.size == 3 && separateRows(rows) &&
            rows.all {
                it.text.isNotBlank() && !RecoveryRole.hasLabelPrefix(it.text) && !RecoveryText.hasSeparator(it.text) &&
                    it.cellId == cell.id && it.page == cell.page && cell.box.contains(it.box)
            } && proof.rows.zip(rows).all { (pieces, source) -> RecoveryOrderedRowProof.singleRow(pieces, source) }
        require(valid, "orderedRowEvidence")
    }

    /** Two roles that each name two people or rooms cannot be one lesson. */
    private fun checkOneLessonPerCell(cell: RecoveryCell, labels: Set<String>) {
        val lessons = if (cell.bindingMode == RecoveryBindingMode.fixed) {
            cell.lessonBindings.map { binding -> RecoveryRole.entries.map { original(binding.ids(it)) } }
        } else {
            (0 until cell.parallelCount.coerceIn(0, 4)).map { lesson ->
                RecoveryRole.entries.map { role ->
                    val scope = cell.roleScopes.firstOrNull { it.lessonIndex == lesson && it.role == role }
                    val owned = index.ofCell(cell.id)
                    work.charge(cell.roleScopes.size + owned.size + 1)
                    original(owned.filter { it.id !in labels && scope?.box?.contains(it.box) == true }.map { it.id })
                }
            }
        }
        for (values in lessons) require(values.count { RecoveryText.parts(it).size > 1 } < 2, "parallelLessons")
    }

    private fun checkParallel(cell: RecoveryCell, ids: Set<String>, bound: List<String>) {
        val contract = cell.bindingMode == RecoveryBindingMode.fixed && cell.parallelCount == 2 && cell.lessonBindings.size == 2 &&
            cell.parallelSeparators.size == 3 && unique(cell.parallelSeparators.values)
        require(contract, "parallelEvidence")
        if (cell.lessonBindings.size != 2) return
        for (role in RecoveryRole.entries) {
            val id = cell.parallelSeparators[role.name]
            val mark = index.byId[id]
            if (id == null || mark == null) {
                require(false, "parallelEvidence")
                continue
            }
            fun inRow(source: RecoverySource) =
                abs(source.box.y + source.box.height / 2 - mark.box.y - mark.box.height / 2) <= 2
            val valid = (mark.text == "・" || mark.text == "･") && id in ids && id !in bound &&
                cell.lessonBindings[0].ids(role).all { left -> at(left) { it.box.right <= mark.box.x && inRow(it) } } &&
                cell.lessonBindings[1].ids(role).all { right -> at(right) { it.box.x >= mark.box.right && inRow(it) } }
            require(valid, "parallelEvidence")
        }
    }

    private fun checkRoleScopes(cell: RecoveryCell, ids: Set<String>, labels: List<String>, incomplete: Boolean) {
        val scopes = cell.roleScopes
        val keys = scopes.map { it.lessonIndex to it.role }
        val contract = cell.parallelSeparators.isEmpty() && !cell.confirmedEmpty && cell.lessonBindings.isEmpty() &&
            cell.parallelCount in 1..4 && (incomplete || scopes.size == cell.parallelCount * 3) && unique(labels)
        require(contract, "roleScope")
        val expected = (0 until cell.parallelCount.coerceIn(0, 4)).flatMap { lesson -> RecoveryRole.entries.map { lesson to it } }.toSet()
        require(unique(keys) && (incomplete || keys.toSet() == expected), "roleScope")
        val excluded = labels.toSet()
        scopes.forEachIndexed { position, scope ->
            val texts = scope.role.labels.flatMap { listOf(it, "$it:") }
            val proven = scope.page == cell.page && cell.box.contains(scope.box) && ids.containsAll(scope.labelSourceIds) &&
                cell.box.contains(scope.labelRegion.box) && scope.proof == RecoveryRoleProof.inlineLabel &&
                alignedHeading(scope.labelSourceIds, ids, texts, cell.page, scope.box, scope.labelRegion)
            require(proven, "roleEvidence")
            val filled = cell.sourceIds.any { id -> id !in excluded && at(id) { scope.box.contains(it.box) } }
            require(!scope.emptyVerified || !filled, "falseBlankField")
            val overlaps = scopes.take(position).any { it.box.overlapsColumns(scope.box) && it.box.overlapsRows(scope.box) }
            require(!overlaps, "roleScopeOverlap")
        }
    }

    private fun checkLessons(cell: RecoveryCell, output: RecoveredCell) {
        if (output.state == RecoveryValueState.empty) {
            require(cell.confirmedEmpty && cell.sourceIds.isEmpty() && output.lessons.isEmpty(), "falseEmpty")
            return
        }
        val valid = !cell.confirmedEmpty && output.state == RecoveryValueState.present && cell.parallelCount in 1..4 &&
            output.lessons.size == cell.parallelCount
        require(valid, "cellState")
        val labels = cell.roleScopes.flatMap { it.labelSourceIds }.toSet()
        val body = cell.sourceIds.filter { it !in labels }
        output.lessons.forEachIndexed { position, lesson ->
            for ((role, field) in fields(lesson)) checkField(cell, position, role, field, body)
            val dated = cell.slots.isNotEmpty() && cell.slots[0].day in doc.dayEvidence && evidence(lesson.dateEvidence, cell.allDayIds)
            require(dated && cell.sharedSpans.all { lesson.dateEvidence.containsAll(it.dayHeaderIds) }, "lessonDateEvidence")
            val timed = evidence(lesson.periodEvidence, cell.allPeriodIds) &&
                cell.slots.all { members(lesson.periodEvidence, it.period).isNotEmpty() }
            require(timed && cell.sharedSpans.all { lesson.periodEvidence.containsAll(it.periodHeaderIds) }, "lessonPeriodEvidence")
            require(lesson !in output.lessons.take(position), "parallelDuplicate")
        }
        if (cell.bindingMode != RecoveryBindingMode.roleProposal) return
        val used = output.lessons.flatMap { lesson -> fields(lesson).flatMap { it.second.evidence } }
        require(unique(used) && used.toSet() == body.toSet(), "rolePartition")
    }

    private fun checkField(cell: RecoveryCell, lesson: Int, role: RecoveryRole, field: RecoveryField, body: List<String>) {
        val present = field.state == RecoveryValueState.present && inOrder(field.evidence)
        val blank = field.value.isEmpty() && field.evidence.isEmpty() && role != RecoveryRole.subject
        if (cell.bindingMode == RecoveryBindingMode.fixed) {
            val ids = cell.lessonBindings.getOrNull(lesson)?.ids(role).orEmpty()
            if (field.state == RecoveryValueState.empty) {
                require(ids.isEmpty() && blank && role.name in cell.blankFields, "falseBlankField")
            } else {
                require(present && field.evidence == ids && evidence(field.evidence, ids, field.value), "fieldEvidence")
            }
            return
        }
        val scope = cell.roleScopes.firstOrNull { it.lessonIndex == lesson && it.role == role }
        when {
            scope == null -> require(false, "roleScope")
            field.state == RecoveryValueState.empty -> require(blank && scope.emptyVerified, "falseBlankField")
            else -> {
                val inside = field.evidence.all { id -> at(id) { scope.box.contains(it.box) } }
                require(present && evidence(field.evidence, body, field.value) && inside, "fieldEvidence")
            }
        }
    }

    private companion object {
        val sha256 = Regex("[a-f0-9]{64}")
        val clockRange = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]〜(?:[01][0-9]|2[0-3]):[0-5][0-9]")
        val clockText = Regex("([0-9]{1,2}):([0-9]{1,2})〜([0-9]{1,2}):([0-9]{1,2})")
    }
}
