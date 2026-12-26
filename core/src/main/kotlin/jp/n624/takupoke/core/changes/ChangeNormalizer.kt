package jp.n624.takupoke.core.changes

import java.time.LocalDate
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import jp.n624.takupoke.core.changes.ChangeParseError.Code
import jp.n624.takupoke.core.common.schoolYear

object ChangeNormalizer {
    const val maximumRows = 10_000
    const val maximumColumns = 128
    const val maximumRecords = 20_000
    const val maximumTextBytes = 16 * 1024 * 1024
    const val maximumCellBytes = 4096
    const val schoolYearSettingKey = "changeDefaultSchoolYear"
    val schoolYears = 1900..9998

    const val sheetName = "時間割変更"
    const val gradeHeader = "学 年"
    const val classHeader = "学科・クラス"
    const val dateHeader = "月日"
    val requiredHeaders = listOf(gradeHeader, classHeader, dateHeader)

    private val weekdayHeaders = setOf("曜日", "曜")
    private val patterns = ConcurrentHashMap<String, Regex>()
    private fun regex(pattern: String): Regex = patterns.getOrPut(pattern) { Regex(pattern) }

    /** An empty setting means the school year of today; null means the setting is not a valid year. */
    fun effectiveSchoolYear(configured: String?, today: LocalDate): Int? {
        val value = configured.orEmpty().trimSpaces()
        if (value.isEmpty()) return today.schoolYear
        return if (value.all { it in '0'..'9' }) value.asciiInt()?.takeIf { it in schoolYears } else null
    }

    fun replace(text: String, pattern: String, replacement: String): String = regex(pattern).replace(text, replacement)

    fun matches(text: String, pattern: String): Boolean = regex(pattern).containsMatchIn(text)

    /** A number as an Excel date is stored. */
    internal fun isSerial(value: String): Boolean = matches(value, "^[0-9]+(?:\\.[0-9]+)?$")

    fun text(value: String): String {
        val normalized = value.nfkc().replace("\r\n", "\n").replace("\r", "\n")
        return replace(replace(normalized, "[ \\t\\f\\x0B]+", " "), "\\n+", "\n").trimSpaces()
    }

    fun token(value: String): String = text(value).replace(" ", "").uppercase(Locale.ROOT)

    fun number(value: String): String {
        val text = text(value)
        return if (matches(text, "^-?[0-9]+\\.0+$")) text.substringBefore('.') else text
    }

    fun isWeekdayHeader(header: String): Boolean = token(header) in weekdayHeaders

    fun originalText(cells: List<String>, headers: List<String>): String = labelled(cells, headers) { _, value -> value }

    internal fun labelled(cells: List<String>, headers: List<String>, shown: (Int, String) -> String): String =
        cells.withIndex().filter { it.value.isNotEmpty() }.joinToString(" | ") { (column, value) ->
            columnTitle(headers, column) + ":" + shown(column, value)
        }

    internal fun columnTitle(headers: List<String>, column: Int): String =
        headers.getOrNull(column).orEmpty().ifEmpty { "列${column + 1}" }

    fun years(value: String): List<String> {
        val text = text(value)
        val compact = token(text)
        // The source also uses AI in the grade column. The columns are not swapped.
        if (compact == "AI") return listOf("AI")
        if (matches(text, "^[0-9]+\\s*[～〜~-]\\s*[0-9]+$")) {
            val ends = text.split('～', '〜', '~', '-').map { it.trimSpaces().asciiInt() }
            val first = ends.first()
            val last = ends.last()
            if (first == null || last == null || first !in 1..9 || last !in 1..9) throw ChangeParseError(Code.year)
            return (if (first <= last) first..last else first downTo last).map(Int::toString)
        }
        if ("," in text || "、" in text) {
            val fields = text.split(',', '、').map(::text)
            if (!fields.all { matches(it, "^[1-9]$") } || fields.distinct().size != fields.size) throw ChangeParseError(Code.year)
            return fields
        }
        val year = if (matches(compact, "^[0-9]+$")) compact.asciiInt() else null
        if (year == null || year !in 1..9) throw ChangeParseError(Code.year)
        return listOf(year.toString())
    }

    sealed interface ClassScope {
        data object All : ClassScope
        data class Explicit(val classes: List<String>) : ClassScope

        fun targets(grades: List<String>, schoolYear: Int, editions: Map<Int, SchoolClassCatalog.Edition>): SchoolClassCatalog.Resolution =
            when (this) {
                is All -> SchoolClassCatalog.allTargets(grades, schoolYear, editions)
                is Explicit -> SchoolClassCatalog.Resolution(
                    confirmed = grades.flatMap { grade -> classes.map { canonicalClassName(grade + "_" + it) } },
                )
            }
    }

    fun classScope(value: String): ClassScope {
        if (token(value) == "全") return ClassScope.All
        val parts = text(value).split(',', '，', '、', '・', '･', '•', '·').map(::token)
        if (!parts.all { matches(it, "^[A-Z0-9]{1,12}$") }) throw ChangeParseError(Code.classes)
        return ClassScope.Explicit(parts.distinct())
    }

    /** 1_AI and AI_1 name the same class. */
    fun canonicalClassName(identifier: String): String {
        val parts = identifier.split("_")
        val year = if (parts.size == 2 && parts[1] == "AI" && matches(parts[0], "^[0-9]+$")) parts[0].asciiInt() else null
        return if (year != null && year in 1..9) "AI_${parts[0]}" else identifier
    }

    enum class OptionalColumn(val rawValue: String, vararg others: String) {
        period("時限", "校時", "時間", "限"),
        kind("変更種別", "変更内容", "種別"),
        before("変更前", "変更前科目", "旧科目", "変更元"),
        after("変更後", "変更後科目", "新科目", "変更先"),
        teacher("教員", "担当", "担当教員", "担任", "教官"),
        room("教室", "場所"),
        note("備考", "連絡", "メモ", "その他"),
        subject("科目", "科目(担当教員)", "科目・担当教員"),
        reason("変更理由", "理由"),
        updated("更新日時", "最終更新日時");

        val aliases: List<String> = listOf(rawValue) + others

        fun index(headerTokens: List<String>): Int? = headerTokens.indexOfFirst { it in aliases }.takeIf { it >= 0 }

        /** The first filled column in alias order. Filled columns with different values are an error. */
        fun resolve(columns: List<Int>, cells: List<String>, row: Int, timestamp: (Int) -> ChangeTimestamp?): Int? {
            val filled = columns.filter {
                ChangeNormalizer.text(cells[it]).isNotEmpty() && (this != updated || columns.size == 1 || timestamp(it) != null)
            }
            val first = filled.firstOrNull() ?: return null
            if (filled.size == 1) return first
            val expected = comparableValue(cells, first, timestamp)
            val conflict = filled.drop(1).firstOrNull { comparableValue(cells, it, timestamp) != expected }
            if (conflict != null) throw ChangeParseError(Code.conflictingColumns, row = row, column = first, competingColumn = conflict)
            return first
        }

        private fun comparableValue(cells: List<String>, column: Int, timestamp: (Int) -> ChangeTimestamp?): String {
            val value = number(cells[column])
            return when (this) {
                period -> {
                    val shown = withoutPeriodSuffix(value)
                    ScheduleChange.periods(shown)?.sorted()?.joinToString(",") ?: shown
                }
                updated -> timestamp(column)?.let { "date/" + it.display } ?: value
                else -> value
            }
        }

        companion object {
            fun columns(headers: List<String>): Map<OptionalColumn, List<Int>> {
                val tokens = headers.map(ChangeNormalizer::token)
                return entries.associateWith { field ->
                    field.aliases.flatMap { alias -> tokens.indices.filter { tokens[it] == alias } }
                }
            }
        }
    }

    internal fun withoutPeriodSuffix(value: String): String = number(replace(value, "(時限|限目|限)$", ""))

    /** The first row with every required header. */
    fun headerIndex(rows: List<List<String>>): Int {
        val index = rows.indexOfFirst { row -> row.size >= requiredHeaders.size && row.map(::text).containsAll(requiredHeaders) }
        if (index < 0) throw ChangeParseError(Code.headers)
        return index
    }

    fun parse(
        rows: List<List<String>>,
        defaultYear: Int?,
        check: () -> Unit = {},
        allowEmptyPreview: Boolean = false,
        sourceRows: List<List<String>>? = null,
        sourceHeaders: List<String>? = null,
        workbook: ChangeEditTable? = null,
        edits: Map<Int, ChangeRowEdit> = emptyMap(),
    ): List<ScheduleChange> =
        resolve(rows, defaultYear, check, allowEmptyPreview, sourceRows, sourceHeaders, workbook, edits).records

    fun resolve(
        rows: List<List<String>>,
        defaultYear: Int?,
        check: () -> Unit = {},
        allowEmptyPreview: Boolean = false,
        sourceRows: List<List<String>>? = null,
        sourceHeaders: List<String>? = null,
        workbook: ChangeEditTable? = null,
        edits: Map<Int, ChangeRowEdit> = emptyMap(),
        editions: Map<Int, SchoolClassCatalog.Edition> = SchoolClassCatalog.xlsxEditions,
    ): ChangeResolution {
        requireWithinLimits(rows)
        if (defaultYear != null && defaultYear !in schoolYears) throw ChangeParseError(Code.defaultYear)
        val index = headerIndex(rows)
        val headers = rows[index].map { if (text(it) == "時限") it else text(it) }
        val named = headers.filter { it.isNotEmpty() }
        if (named.distinct().size != named.size) throw ChangeParseError(Code.headers, row = index + 1)
        val resolver = ChangeRowResolver(headers, defaultYear, sourceRows, sourceHeaders, workbook, edits, editions, check)
        val table = (index + 1 until rows.size).mapNotNull { position ->
            check()
            resolver.read(rows[position], number = position + 1)
        }
        for (row in table) {
            check()
            resolver.add(row)
        }
        val result = resolver.result()
        if (result.isEmpty && !allowEmptyPreview) throw ChangeParseError(Code.empty)
        return result
    }

    private fun requireWithinLimits(rows: List<List<String>>) {
        if (rows.size > maximumRows || rows.any { it.size > maximumColumns }) throw ChangeParseError(Code.limit)
        var total = 0L
        for (cell in rows.asSequence().flatten()) {
            val size = cell.utf8Size
            total += size
            if (size > maximumCellBytes || total > maximumTextBytes) throw ChangeParseError(Code.limit)
        }
    }
}
