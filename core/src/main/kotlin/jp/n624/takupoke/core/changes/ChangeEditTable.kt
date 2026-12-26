package jp.n624.takupoke.core.changes

import jp.n624.takupoke.core.changes.ChangeParseError.Code

/** Marks a shared formula whose master could not be determined. */
internal const val UNRESOLVED_SHARED = "unresolved-shared/"

/** One worksheet as the editor sees it: the untouched cells, and the column headers chosen for them. */
data class ChangeEditTable(
    val sheet: String,
    val headers: List<String>,
    val rows: List<List<String>>,
    val headerRow: Int,
    val cellIssues: Map<Int, Map<Int, Code>> = emptyMap(),
    /** Evidence beside the value, such as a formula's source, an Excel error or relative merge offsets. */
    val cellSources: Map<Int, Map<Int, String>> = emptyMap(),
    val originalHeaders: List<String>? = null,
    val headerSources: Map<Int, String>? = null,
    val physicalWidth: Int? = null,
    val uses1904: Boolean = false,
    val numericCells: Map<Int, Set<Int>> = emptyMap(),
    val dateCells: Map<Int, Set<Int>> = emptyMap(),
    /** True when the format includes a clock. */
    val formattedDates: Map<Int, Map<Int, Boolean>> = emptyMap(),
) {
    data class Restored(
        val edits: Map<Int, ChangeRowEdit> = emptyMap(),
        val conflicts: Set<Int> = emptySet(),
        val unmatched: List<ChangeEdits.Entry> = emptyList(),
    )

    internal val dateColumn: Int? by lazy { dateHeaderColumn(headers) }
    internal val weekdayColumn: Int? by lazy { headers.indexOfFirst(ChangeNormalizer::isWeekdayHeader).takeIf { it >= 0 } }

    /** The rows below the header that have a value or other evidence. */
    val rowIDs: List<Int> by lazy {
        if (headerRow <= 0) emptyList()
        else (headerRow + 1..rows.size).filter { number ->
            rows[number - 1].any { it.trimSpaces().isNotEmpty() } ||
                !cellIssues[number].isNullOrEmpty() || !cellSources[number].isNullOrEmpty()
        }
    }

    private val headingFingerprint by lazy {
        val labels = (originalHeaders ?: headers).dropLastWhile { it.isEmpty() }
        sha256(lengthFramed(listOf(sheet.canonical()) + labels.canonical()))
    }

    /** Keep cell boundaries and empty columns without storing the headings again for each expanded class. */
    internal fun originalRowFingerprint(at: Int): String {
        val values = rows[at - 1].dropLastWhile { it.isEmpty() }
        return sha256(headingFingerprint + lengthFramed(values.canonical()))
    }

    fun original(at: Int): ChangeEdits.Original {
        // An omitted trailing cell and an explicit blank are the same input.
        val values = rows[at - 1].dropLastWhile { it.isEmpty() }
        val date = dateColumn?.let(values::getOrNull)
        val date1904 = uses1904 && date != null && ChangeNormalizer.isSerial(ChangeNormalizer.text(date))
        return ChangeEdits.Original(
            values = values,
            issues = cellIssues[at].orEmpty(),
            sources = cellSources[at].orEmpty(),
            date1904 = if (date1904) true else null,
        )
    }

    fun savedEdits(
        sourceIdentity: String,
        digest: String,
        defaultYear: Int,
        edits: Map<Int, ChangeRowEdit>,
        check: () -> Unit = {},
    ): ChangeEdits? {
        check()
        val active = edits.filterValues { !it.isEmpty }.toSortedMap()
        if (active.isEmpty()) return null
        val validValues = active.values.all { edit ->
            edit.values.all { (column, value) -> column in headers.indices && value.utf8Size <= ChangeNormalizer.maximumCellBytes }
        }
        if (sourceIdentity.isEmpty() || digest.isEmpty() || !rowIDs.toSet().containsAll(active.keys) || !validValues) {
            throw ChangeParseError(Code.staleConfirmation)
        }
        val originals = rowIDs.associateWith { row ->
            check()
            original(row)
        }
        val occurrences = originals.values.groupingBy { it }.eachCount()
        val entries = active.map { (number, edit) ->
            check()
            val original = originals.getValue(number)
            val editedDate = dateColumn?.let { edit.values[it] }
            val editedSerial = editedDate != null && ChangeNormalizer.isSerial(ChangeNormalizer.text(editedDate))
            ChangeEdits.Entry(
                row = number, original = original, occurrences = occurrences.getValue(original), edit = edit,
                valueLabels = edit.values.keys.associateWith { headers[it] },
                editedSerialUses1904 = if (editedSerial) uses1904 else null,
                dateColumn = dateColumn, dateSchoolYear = defaultYear,
            )
        }
        return ChangeEdits(
            sourceIdentity = sourceIdentity, digest = digest, defaultYear = defaultYear, sheet = sheet, headers = headers,
            entries = entries, originalHeaders = originalHeaders, headerSources = headerSources,
            reviewedHeaderRow = headerRow, physicalWidth = physicalWidth,
        )
    }

    /**
     * Where each saved column is now. A new source column may shift the columns that only the editor added;
     * those follow their unique label, while the physical columns must keep their meaning.
     */
    private fun restoredColumns(saved: ChangeEdits): Map<Int, Int>? {
        val previous = saved.originalHeaders ?: saved.headers
        val current = originalHeaders ?: headers
        val oldSources = saved.headerSources.orEmpty()
        val newSources = headerSources.orEmpty()
        if (previous.canonical() == current.canonical() && saved.headers.canonical() == headers.canonical() && oldSources == newSources)
            return headers.indices.associateWith { it }
        val oldWidth = saved.physicalWidth ?: return null
        val newWidth = physicalWidth ?: return null
        val extends = oldWidth < newWidth && saved.headers.size >= oldWidth && headers.size >= newWidth &&
            current.take(previous.size).canonical() == previous.canonical() && oldSources == newSources.filterKeys { it < oldWidth } &&
            saved.headers.take(oldWidth).canonical() == headers.take(oldWidth).canonical()
        if (!extends) return null
        val mapping = (0 until oldWidth).associateWith { it }.toMutableMap()
        for (column in oldWidth until saved.headers.size) {
            val candidates = (oldWidth until headers.size).filter { headers[it].canonical() == saved.headers[column].canonical() }
            if (candidates.size == 1) mapping[column] = candidates.single()
        }
        return mapping
    }

    /** Finds the rows of earlier edits again. Rows that cannot be told apart become conflicts. */
    fun restoreDetailed(saved: ChangeEdits?, sourceIdentity: String, digest: String, defaultYear: Int): Restored {
        if (saved == null) return Restored()
        val columns = restoredColumns(saved)
        val comparable = saved.sourceIdentity == sourceIdentity && saved.defaultYear == defaultYear && saved.sheet == sheet &&
            (saved.digest != digest || saved.reviewedHeaderRow == null || saved.reviewedHeaderRow == headerRow)
        val entries = saved.entries.map { it.withDateContext(saved.headers, saved.defaultYear) }
        if (columns == null || !comparable) return Restored(unmatched = entries)

        val edits = mutableMapOf<Int, ChangeRowEdit>()
        val conflicts = mutableSetOf<Int>()
        val (mappable, lost) = entries.partition { columns.keys.containsAll(it.edit.values.keys) }
        val unmatched = lost.toMutableList()
        val mapped = mappable.map { entry ->
            val values = entry.edit.values.mapKeys { columns.getValue(it.key) }
            entry.copy(edit = entry.edit.copy(values = values), valueLabels = values.keys.associateWith { headers[it] })
        }
        val rowsByOriginal = rowIDs.groupBy { original(it) }
        for ((original, previous) in mapped.groupBy { it.original }) {
            val numbers = rowsByOriginal[original]
            if (numbers == null || !previous.all { epochMatches(it, sameFile = saved.digest == digest) }) {
                unmatched += previous
            } else if (saved.digest == digest) {
                for (entry in previous) if (entry.row in numbers) edits[entry.row] = entry.edit
            } else if (decisionCovers(original, previous, numbers, saved.reviewedHeaderRow ?: 0, defaultYear)) {
                numbers.forEach { edits[it] = previous.first().edit }
            } else {
                conflicts += numbers
                unmatched += previous
            }
        }
        return Restored(edits, conflicts, unmatched.sortedBy { it.row })
    }

    fun restore(saved: ChangeEdits?, sourceIdentity: String, digest: String, defaultYear: Int): Restored =
        restoreDetailed(saved, sourceIdentity, digest, defaultYear)

    /** A number typed as a date means another day after the workbook's date system changes. */
    private fun epochMatches(entry: ChangeEdits.Entry, sameFile: Boolean): Boolean {
        if (entry.editedSerialUses1904 != null) return entry.editedSerialUses1904 == uses1904
        val value = dateColumn?.let { entry.edit.values[it] }
        if (sameFile || value == null || !ChangeNormalizer.isSerial(ChangeNormalizer.text(value))) return true
        // Old entries have no date system for a number typed into an empty source cell.
        val sourceIsNumber = entry.original.sources[dateColumn]?.startsWith("/type/n/") == true
        return sourceIsNumber && (entry.original.date1904 == true) == uses1904
    }

    private fun decisionCovers(
        original: ChangeEdits.Original,
        previous: List<ChangeEdits.Entry>,
        numbers: List<Int>,
        reviewedHeaderRow: Int,
        defaultYear: Int,
    ): Boolean {
        val edit = previous.first().edit
        val count = previous.first().occurrences
        val complete = previous.size == count && previous.distinctBy { it.row }.size == count &&
            previous.all { it.row > reviewedHeaderRow && it.occurrences == count && it.edit == edit }
        if (!complete || original.sources.values.any { it.startsWith(UNRESOLVED_SHARED) }) return false
        // When all copies of a weekday-only row were excluded, the remaining copies are excluded wherever they are.
        return numbers.size == count ||
            (numbers.size < count && edit.isExclusionOnly && numbers.all { isOriginalWeekdayOnly(it, defaultYear) })
    }

    /** An earlier edit for this row of the current workbook, or null when a value has no unambiguous column. */
    fun priorEdit(entry: ChangeEdits.Entry, on: Int, defaultYear: Int): ChangeRowEdit? {
        if (on <= headerRow || on !in 1..rows.size || original(on) != entry.original) return null
        val values = mutableMapOf<Int, String>()
        for ((oldColumn, value) in entry.edit.values) {
            val label = entry.valueLabels?.get(oldColumn) ?: return null
            val column = currentColumn(label) ?: return null
            if (column in values || (column == dateColumn && !keepsDateMeaning(entry, column, value, defaultYear))) return null
            values[column] = value
        }
        return entry.edit.copy(values = values)
    }

    private fun currentColumn(savedLabel: String): Int? {
        val label = ChangeNormalizer.text(savedLabel)
        if (label.isEmpty() || ChangeNormalizer.matches(label, "^列[0-9]+$")) return null
        val column = headers.indices.singleOrNull { ChangeNormalizer.text(headers[it]) == label } ?: return null
        val tokens = headers.map { ChangeNormalizer.token(it) }
        val field = ChangeNormalizer.OptionalColumn.entries.firstOrNull { tokens[column] in it.aliases }
        if (field != null && tokens.count { it in field.aliases } != 1) return null
        if (ChangeNormalizer.isWeekdayHeader(label) && headers.count(ChangeNormalizer::isWeekdayHeader) != 1) return null
        return column
    }

    private fun keepsDateMeaning(entry: ChangeEdits.Entry, column: Int, value: String, defaultYear: Int): Boolean {
        if (entry.dateColumn != column || entry.dateSchoolYear != defaultYear) return false
        if (!ChangeNormalizer.isSerial(ChangeNormalizer.text(value))) return true
        val sourceIsNumber = entry.original.sources[column]?.startsWith("/type/n/") == true
        val epoch = entry.editedSerialUses1904 ?: if (sourceIsNumber) entry.original.date1904 == true else null
        return epoch == uses1904
    }
}
