package jp.n624.takupoke.core.changes

import jp.n624.takupoke.core.changes.ChangeNormalizer.OptionalColumn
import jp.n624.takupoke.core.changes.ChangeParseError.Code
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.schoolYear

/** Expands the rows below one header into the changes of each class. */
internal class ChangeRowResolver(
    private val headers: List<String>,
    private val defaultYear: Int?,
    private val sourceRows: List<List<String>>?,
    private val sourceHeaders: List<String>?,
    private val workbook: ChangeEditTable?,
    private val edits: Map<Int, ChangeRowEdit>,
    private val editions: Map<Int, SchoolClassCatalog.Edition>,
    private val check: () -> Unit,
) {
    class Row(val number: Int, val cells: List<String>, val years: List<String>, val scope: ChangeNormalizer.ClassScope)

    private val dateIndex = headers.indexOf(ChangeNormalizer.dateHeader)
    private val yearIndex = headers.indexOf(ChangeNormalizer.gradeHeader)
    private val classIndex = headers.indexOf(ChangeNormalizer.classHeader)
    private val candidateColumns = OptionalColumn.columns(headers)
    private val records = mutableListOf<ScheduleChange>()
    private val unresolved = mutableListOf<ChangeUnresolvedTargets>()
    private val occurrences = mutableMapOf<List<String>, Int>()
    private var textBytes = 0L

    fun result() = ChangeResolution(records, unresolved)

    /** Null for a blank row. */
    fun read(source: List<String>, number: Int): Row? {
        // Never drop values to the right of the header silently.
        if (source.drop(headers.size).any { ChangeNormalizer.text(it).isNotEmpty() }) throw ChangeParseError(Code.headers, row = number)
        val cells = MutableList(headers.size) { ChangeNormalizer.number(source.getOrElse(it) { "" }) }
        if (cells.all { it.isEmpty() }) return null
        return atRow(number) {
            cells[dateIndex] = ChangeNormalizer.serialDate(cells[dateIndex])
            Row(number, cells, ChangeNormalizer.years(cells[yearIndex]), ChangeNormalizer.classScope(cells[classIndex]))
        }
    }

    fun add(item: Row) {
        val edit = edits[item.number] ?: ChangeRowEdit()
        val timestamp = { column: Int ->
            if (workbook != null) workbook.timestamp(item.number, column, edit) else ChangeTimestamp.parse(item.cells[column])
        }
        val columns = OptionalColumn.entries.associateWith {
            it.resolve(candidateColumns.getValue(it), item.cells, item.number, timestamp)
        }
        fun value(field: OptionalColumn): String = columns[field]?.let { item.cells[it] }.orEmpty()

        val date = atRow(item.number) { ChangeNormalizer.date(item.cells[dateIndex], defaultYear) }
        val period = ChangeNormalizer.withoutPeriodSuffix(value(OptionalColumn.period))
        val content = value(OptionalColumn.kind)
        val note = value(OptionalColumn.note).ifEmpty { content }
        var before = value(OptionalColumn.before)
        var after = value(OptionalColumn.after)
        if (before.isEmpty() && after.isEmpty()) {
            val subject = value(OptionalColumn.subject)
            if (ChangeNormalizer.token(content) == "休講") before = subject else after = subject
        }
        val teacher = value(OptionalColumn.teacher)
        val room = value(OptionalColumn.room)

        val (raw, readable) = originalTexts(item)
        val dedicatedReason = value(OptionalColumn.reason)
        val reason = ChangeNormalizer.reason(dedicatedReason, value(OptionalColumn.note))
        val reasonColumn = columns[if (dedicatedReason.isEmpty()) OptionalColumn.note else OptionalColumn.reason]
        val updatedColumn = columns[OptionalColumn.updated]
        val schoolYear = SchoolDate(iso8601 = date)?.schoolYear
            ?: throw ChangeParseError(Code.date, row = item.number, column = dateIndex)

        val resolved = item.scope.targets(item.years, schoolYear, editions)
        val targets = resolved.confirmed
        val fingerprint = workbook?.originalRowFingerprint(item.number)
        if (resolved.pending != null) {
            reserve(raw.utf8Size + readable.utf8Size)
            unresolved += ChangeUnresolvedTargets(
                sourceRow = item.number, date = date, period = period, scope = resolved.pending, confirmed = targets,
                catalogVersion = resolved.catalogVersion, original = raw, readableOriginal = readable,
                originalRowFingerprint = fingerprint,
            )
        }
        val expansion = if (item.scope is ChangeNormalizer.ClassScope.All && resolved.catalogVersion != null) {
            ScheduleChange.AllTargets(targets, resolved.catalogVersion, resolved.pending)
        } else null

        val kind = if (content == "休講" || content == "補講") content else "変更"
        val signature = listOf(date, ScheduleChange.notificationPeriod(period), before, after, teacher, room, note, kind) + targets.sorted()
        val occurrence = (occurrences[signature] ?: 0) + 1
        occurrences[signature] = occurrence

        val shared = ScheduleChange(
            changeDate = date, className = "", period = period, beforeSubject = before, afterSubject = after,
            teacher = teacher, room = room, note = note, rawText = raw, canonicalText = "", changeKind = content,
            readableOriginal = if (workbook != null || readable != raw) readable else null,
            sourceRow = if (workbook != null || targets.size > 1 || expansion != null) item.number else null,
            originalRowFingerprint = fingerprint,
            allTargets = expansion,
            explicitTargets = if (expansion == null && targets.size > 1) targets else null,
            notificationOccurrence = occurrence.takeIf { it > 1 },
            reasonSource = if (reason.reason != null && reasonColumn != null) headers[reasonColumn] else null,
            reason = reason.reason,
            remainingNote = reason.remaining,
            updated = updatedColumn?.let(timestamp),
            personallyEdited = if (edit.isEmpty) null else true,
            personalReason = if (reasonColumn != null && reasonColumn in edit.values) true else null,
            personalUpdate = if (updatedColumn != null && updatedColumn in edit.values) true else null,
        )
        val targetBytes = if (targets.size > 1) targets.sumOf { it.utf8Size } else 0
        for (name in targets) {
            check()
            val fields = listOf(date, name, period, before, after, teacher, room, note, raw)
            val canonical = fields.map(ChangeNormalizer::text).filter { it.isNotEmpty() }.joinToString(" | ")
            if (records.size >= ChangeNormalizer.maximumRecords) throw ChangeParseError(Code.limit)
            reserve(fields.sumOf { it.utf8Size } + canonical.utf8Size + targetBytes)
            records += shared.copy(className = name, canonicalText = canonical)
        }
    }

    /** The row as written, and the same text with a readable date. */
    private fun originalTexts(item: Row): Pair<String, String> {
        val cells = sourceRows?.getOrNull(item.number - 1) ?: item.cells
        val labels = sourceHeaders ?: headers
        val date = if (workbook != null && defaultYear != null) {
            workbook.displayCell(item.number, dateIndex, year = defaultYear)
        } else {
            ChangeNormalizer.readableDate(item.cells[dateIndex], defaultYear) ?: "月日を確認"
        }
        return ChangeNormalizer.originalText(cells, labels) to
            ChangeNormalizer.labelled(cells, labels) { column, value -> if (column == dateIndex) date else value }
    }

    private fun reserve(bytes: Int) {
        textBytes += bytes
        if (textBytes > ChangeNormalizer.maximumTextBytes) throw ChangeParseError(Code.limit)
    }

    private inline fun <T> atRow(number: Int, body: () -> T): T =
        try {
            body()
        } catch (error: ChangeParseError) {
            throw error.copy(row = number)
        }
}
