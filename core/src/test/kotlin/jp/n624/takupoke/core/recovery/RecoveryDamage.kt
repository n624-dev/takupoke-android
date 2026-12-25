package jp.n624.takupoke.core.recovery

/** Changes one fact of a proven result at a time, under the names of the iOS exporter. */
internal class RecoveryDamage(var document: RecoveryDocument, var result: RecoveryResult) {
    private var cell: RecoveryCell
        get() = document.cells.first { !it.confirmedEmpty }
        set(value) {
            document = document.copy(cells = document.cells.replacing(document.cells.indexOfFirst { !it.confirmedEmpty }, value))
        }
    private var recovered: RecoveredCell
        get() = result.cells.first { it.lessons.isNotEmpty() }
        set(value) {
            result = result.copy(cells = result.cells.replacing(result.cells.indexOfFirst { it.lessons.isNotEmpty() }, value))
        }
    private var lesson: RecoveryLesson
        get() = recovered.lessons[0]
        set(value) {
            recovered = recovered.copy(lessons = recovered.lessons.replacing(0, value))
        }
    private var source: RecoverySource
        get() = document.sources.first { it.id == cell.sourceIds[0] }
        set(value) {
            document = document.copy(sources = document.sources.replacing(document.sources.indexOf(source), value))
        }

    private fun scope(change: (List<RecoveryRoleScope>) -> RecoveryRoleScope) {
        if (cell.roleScopes.isNotEmpty()) cell = cell.copy(roleScopes = cell.roleScopes.replacing(0, change(cell.roleScopes)))
    }

    private fun proof(change: (RecoveryOrderedRowProof) -> RecoveryOrderedRowProof) {
        cell.orderedRowProof?.let { cell = cell.copy(orderedRowProof = change(it)) }
    }

    private fun time(key: String?, change: RecoveryDocument.(String) -> RecoveryDocument) {
        if (key != null) document = document.change(key)
    }

    private val firstTime get() = document.times.keys.minOrNull()
    private val firstSpan get() = document.spanTimes.keys.minOrNull()

    companion object {
        private fun <T> List<T>.replacing(index: Int, value: T): List<T> = toMutableList().also { it[index] = value }
        private fun change(block: RecoveryDamage.() -> Unit) = block
        private fun doc(block: RecoveryDocument.() -> RecoveryDocument) = change { document = document.block() }

        val changes: Map<String, RecoveryDamage.() -> Unit> = mapOf(
            "none" to change { },
            "year" to doc { copy(schoolYear = schoolYear + 1) },
            "year-both" to change {
                document = document.copy(schoolYear = document.schoolYear + 1)
                result = result.copy(schoolYear = result.schoolYear + 1)
            },
            "term" to change {
                document = document.copy(term = "後期")
                result = result.copy(term = "後期")
            },
            "hash" to doc { copy(pdfHash = "A") },
            "result-hash" to change { result = result.copy(pdfHash = "b".repeat(64)) },
            "version" to change { result = result.copy(metadata = result.metadata.copy(validatorVersion = 8)) },
            "class-removed" to doc { copy(classes = classes.dropLast(1)) },
            "day-removed" to doc { copy(days = days.dropLast(1)) },
            "slot-removed" to doc { copy(requiredSlots = requiredSlots.dropLast(1)) },
            "cell-removed" to change {
                val id = document.cells.last().id
                document = document.copy(cells = document.cells.dropLast(1))
                result = result.copy(cells = result.cells.filter { it.cellId != id })
            },
            "cell-repeated" to doc { copy(cells = cells + cells[0]) },
            "result-removed" to change { result = result.copy(cells = result.cells.dropLast(1)) },
            "result-repeated" to change { result = result.copy(cells = result.cells + result.cells[0]) },
            "source-text" to change { source = source.copy(text = "別") },
            "source-moved" to change { source = source.copy(box = source.box.copy(x = 1.0)) },
            "source-removed" to change {
                val id = cell.sourceIds[0]
                document = document.copy(sources = document.sources.filter { it.id != id })
            },
            "source-owner" to change { source = source.copy(cellId = "") },
            "source-order" to doc { copy(sources = sources.reversed()) },
            "source-added" to doc { copy(sources = sources + RecoverySource("new", "", 1, "架空", sources[0].box)) },
            "source-id" to doc { copy(sources = sources + sources[0]) },
            "empty-false" to change { cell = cell.copy(confirmedEmpty = true) },
            "empty-text" to change {
                val index = document.cells.indexOfFirst { it.confirmedEmpty }
                val filled = RecoveredCell(document.cells[index].id, RecoveryValueState.present, recovered.lessons)
                result = result.copy(cells = result.cells.replacing(index, filled))
            },
            "lesson-empty" to change { recovered = recovered.copy(state = RecoveryValueState.empty, lessons = emptyList()) },
            "lesson-text" to change { lesson = lesson.copy(subject = lesson.subject.copy(value = "別")) },
            "lesson-space" to change { lesson = lesson.copy(subject = lesson.subject.copy(value = lesson.subject.value + " ")) },
            "lesson-swapped" to change { lesson = lesson.copy(subject = lesson.teacher, teacher = lesson.subject) },
            "lesson-room" to change { lesson = lesson.copy(room = RecoveryField(RecoveryValueState.empty, "", emptyList())) },
            "lesson-repeated" to change { recovered = recovered.copy(lessons = recovered.lessons + recovered.lessons[0]) },
            "lesson-long" to change { lesson = lesson.copy(subject = lesson.subject.copy(value = "別".repeat(1025))) },
            "lesson-date" to change { lesson = lesson.copy(dateEvidence = emptyList()) },
            "lesson-period" to change { lesson = lesson.copy(periodEvidence = lesson.dateEvidence) },
            "cell-box" to change { cell = cell.copy(box = cell.box.copy(width = cell.box.width + 60)) },
            "cell-page" to change { cell = cell.copy(page = 2) },
            "cell-class" to change { cell = cell.copy(classRegion = null) },
            "cell-day-region" to change {
                val region = cell.dayRegion!!
                cell = cell.copy(dayRegion = region.copy(box = region.box.copy(x = region.box.x + 9000)))
            },
            "cell-period" to change { cell = cell.copy(periodHeaderIds = emptyList()) },
            "cell-slot" to change { cell = cell.copy(slots = cell.slots.replacing(0, cell.slots[0].copy(period = 7))) },
            "parallel-count" to change { cell = cell.copy(parallelCount = 2) },
            "bindings-removed" to change { cell = cell.copy(lessonBindings = emptyList()) },
            "scope-removed" to change { cell = cell.copy(roleScopes = cell.roleScopes.dropLast(1)) },
            "scope-role" to change { scope { it[0].copy(role = RecoveryRole.room) } },
            "scope-box" to change { scope { it[0].copy(box = it[1].box) } },
            "separator-removed" to change { cell = cell.copy(parallelSeparators = cell.parallelSeparators - "room") },
            "proof-version" to change { proof { it.copy(version = 2) } },
            "proof-row" to change { proof { it.copy(rows = it.rows.replacing(0, it.rows[0].dropLast(1))) } },
            "year-evidence" to doc { copy(yearEvidence = emptyList()) },
            "term-evidence" to doc { copy(termEvidence = yearEvidence) },
            "day-evidence" to doc { copy(dayEvidence = dayEvidence + (days[0] to dayEvidence.getValue(days[1]))) },
            "class-evidence" to doc { copy(classEvidence = classEvidence - classes[0]) },
            "period-evidence" to doc { copy(periodEvidence = periodEvidence + ("1" to periodEvidence.getValue("2"))) },
            "annotation-removed" to doc { copy(annotations = annotations.dropLast(1)) },
            "annotation-inside" to doc {
                if (annotations.isEmpty()) this
                else copy(annotations = annotations.replacing(0, annotations[0].copy(box = cells[0].box)))
            },
            "span-keys" to doc { copy(explicitSpanTimeKeys = listOf("x")) },
            "time-changed" to change { time(firstTime) { copy(times = times + (it to "06:00〜06:30")) } },
            "time-removed" to change { time(document.times.keys.maxOrNull()) { copy(times = times - it) } },
            "time-order" to change { time(firstTime) { copy(times = times + (it to "09:00〜08:00")) } },
            "clock-evidence" to change { time(firstTime) { copy(clockEvidence = clockEvidence + (it to emptyList())) } },
            "clock-binding" to change { time(firstTime) { copy(clockBindings = clockBindings - it) } },
            "clock-day" to change {
                time(firstTime) { copy(clockBindings = clockBindings + (it to clockBindings.getValue(it).copy(day = "2026-04-09"))) }
            },
            "clock-region" to doc { copy(commonClockRegions = commonClockRegions - "1") },
            "span-time" to change { time(firstSpan) { copy(spanTimes = spanTimes + (it to "06:00〜09:00")) } },
            "span-removed" to change { time(firstSpan) { copy(spanTimes = spanTimes - it) } },
            "span-binding" to change {
                time(firstSpan) { key ->
                    val binding = clockBindings.getValue(key)
                    copy(clockBindings = clockBindings + (key to binding.copy(derivedSpan = !binding.derivedSpan)))
                }
            },
            "note-removed" to doc { copy(normalTimeNoteEvidence = emptyList()) },
            "time-evidence" to doc { copy(timeEvidence = emptyList()) },
            "replica-removed" to change { time(document.clockReplicas.keys.minOrNull()) { copy(clockReplicas = clockReplicas - it) } },
        )
    }
}
