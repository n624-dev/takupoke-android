package jp.n624.takupoke.core.syllabus

import jp.n624.takupoke.core.common.InstantSerializer
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.links.LinkText
import jp.n624.takupoke.core.links.SyllabusLinkPolicy
import jp.n624.takupoke.core.mapping.MappingRules
import kotlinx.serialization.Required
import kotlinx.serialization.Serializable
import java.net.URI
import java.time.Instant

/** Public syllabus subjects by department and opening year. */
@Serializable
data class SyllabusData(val schemaVersion: Int, val schoolId: Int, val departments: List<Department>) {
    @Serializable
    data class Subject(
        val subjectCode: String,
        val linkParameter: String,
        val name: String,
        val category: String,
        val requirement: String,
        val grades: List<Int>,
        val quarters: List<String>,
        val linkYear: Int,
        @Required val teachers: List<String> = emptyList(),
    )

    @Serializable
    data class Department(val departmentId: String, val openingYear: Int, val subjects: List<Subject>) {
        val key: String get() = "$departmentId/$openingYear"
    }

    fun validated(): SyllabusData {
        val valid = schemaVersion == 2 && schoolId > 0 && departments.size <= 100 &&
            departments.distinctBy { it.key }.size == departments.size &&
            departments.sumOf { it.subjects.size } <= 5000 &&
            departments.all { department -> isValid(department) && department.subjects.all { isValid(it) } }
        if (!valid) throw SyllabusError(SyllabusError.Code.invalidData)
        return this
    }

    private fun isValid(department: Department) =
        department.departmentId.length in 1..6 && department.departmentId.all { it in '0'..'9' } &&
            department.openingYear in years

    private fun isValid(subject: Subject): Boolean {
        val quarters = subject.quarters.map { quarterNames.indexOf(it) }
        return LinkText.isID(subject.subjectCode, 32) && subject.linkParameter in linkParameters &&
            validText(subject.name, 200) && validText(subject.category, 40) && validText(subject.requirement, 40) &&
            subject.linkYear in years && subject.teachers.size <= 30 &&
            subject.teachers.distinct().size == subject.teachers.size && subject.teachers.all { validText(it, 80) } &&
            subject.grades.isNotEmpty() && subject.grades.all { it in 1..5 } && ascending(subject.grades) &&
            -1 !in quarters && ascending(quarters)
    }

    private fun validText(value: String, maximum: Int) =
        LinkText.isText(value, maximum) && value.none { it.category == CharCategory.CONTROL }

    private fun ascending(values: List<Int>) = values.zipWithNext().all { (first, second) -> first < second }

    companion object {
        const val maximumBytes = 1024 * 1024
        internal val linkParameters = setOf("subject_code", "subject_id")
        private val quarterNames = listOf("1Q", "2Q", "3Q", "4Q")
        internal val years = 1990..2100

        fun decode(data: ByteArray): SyllabusData = try {
            if (data.size > maximumBytes) throw SyllabusError(SyllabusError.Code.invalidData)
            LinkText.json.decodeFromString(serializer(), LinkText.utf8(data)).validated()
        } catch (error: IllegalArgumentException) {
            throw SyllabusError(SyllabusError.Code.invalidData, error)
        }
    }
}

class SyllabusError(val code: Code, cause: Throwable? = null) : Exception(code.name, cause) {
    enum class Code { invalidData, unavailable, storage, changed }

    val localizedDescription: String
        get() = when (code) {
            Code.invalidData -> tr("シラバスの科目データの形式を確認できませんでした。")
            Code.unavailable -> tr("シラバスの科目データを取得できませんでした。")
            Code.storage -> tr("シラバスの科目データを保存できませんでした。")
            Code.changed -> tr("取得中にシラバスの科目データが更新されました。もう一度お試しください。")
        }

    override fun equals(other: Any?) = other is SyllabusError && other.code == code
    override fun hashCode() = code.hashCode()
}

@Serializable
data class SavedSyllabus(
    val revision: String,
    @Serializable(with = InstantSerializer::class) val fetchedAt: Instant,
    val data: SyllabusData,
)

/** Where "Open Syllabus" goes for one lesson. */
sealed interface SyllabusDestination {
    data class Candidate(val name: String, val url: URI, val label: String) {
        val id: String get() = url.toString()
    }

    /** The subject was found; open its syllabus. */
    data class Subject(val url: URI) : SyllabusDestination

    /** The timetable names several elective subjects; let the user choose. */
    data class Candidates(val candidates: List<Candidate>) : SyllabusDestination

    /** No subject matches (activities, or the data lacks the department or year): open the subject list. */
    data class SubjectList(val url: URI) : SyllabusDestination

    /** The syllabus data is not on this device yet; guide to its download, and offer the subject list. */
    data class NeedsData(val url: URI) : SyllabusDestination

    /** No syllabus department is selected; guide to Settings. */
    data object NeedsDepartment : SyllabusDestination
}

object SyllabusLookup {
    const val host = "syllabus.kosen-k.go.jp"

    /** The grade of a timetable class such as `3_IT`, `1_2` or `AI_1`. */
    fun grade(className: String): Int? {
        val parts = className.split('_', limit = 2)
        if (parts.size != 2 || parts.any { it.isEmpty() }) return null
        parts[0].toIntOrNull()?.takeIf { it in 1..5 }?.let { return it }
        return if (parts[0] == "AI") parts[1].toIntOrNull()?.takeIf { it in 1..2 } else null
    }

    /** The grade in the list of a department. Grade 2 of the main course and of the advanced course are different years. */
    fun grade(className: String, departmentID: String): Int? =
        if (className.startsWith("AI_") == (departmentID in setOf("38", "27"))) grade(className) else null

    fun destination(
        subject: String, className: String, departmentID: String, schoolYear: Int, data: SyllabusData?, schoolID: Int = 39,
    ): SyllabusDestination {
        if (SyllabusLinkPolicy.departments.none { it.id == departmentID }) return SyllabusDestination.NeedsDepartment
        val school = data?.schoolId ?: schoolID
        val list = subjectListURL(school, departmentID, schoolYear)
        if (data == null) return SyllabusDestination.NeedsData(list)
        val department = data.departments.firstOrNull { it.departmentId == departmentID && it.openingYear == schoolYear }
            ?: return SyllabusDestination.SubjectList(list)

        val grade = grade(className)
        // Prefer the class's grade; a subject listed only for another grade still counts.
        val inGrade = department.subjects.filter { grade == null || grade in it.grades }
        val name = MappingRules.comparable(subject)
        if (name.isEmpty()) return SyllabusDestination.SubjectList(list)

        fun candidates(subjects: List<SyllabusData.Subject>): List<SyllabusDestination.Candidate> {
            val choices = subjects.mapNotNull { found ->
                subjectURL(school, departmentID, found)?.let { found to it }
            }.distinctBy { it.second }
            val counts = choices.groupingBy { MappingRules.comparable(it.first.name) }.eachCount()
            return choices.map { (found, url) ->
                val label = if (counts[MappingRules.comparable(found.name)] == 1) found.name else {
                    val grades = found.grades.joinToString(tr("、"))
                    val code = if (found.linkParameter == "subject_id") tr("科目ID %@", found.subjectCode)
                    else tr("科目コード %@", found.subjectCode)
                    tr("%@（%@年生・%@年度・%@）", found.name, grades, found.linkYear.toString(), code)
                }
                SyllabusDestination.Candidate(found.name, url, label)
            }
        }

        fun named(subjects: List<SyllabusData.Subject>) = subjects.filter { MappingRules.comparable(it.name) == name }

        val exact = candidates(named(inGrade).ifEmpty { named(department.subjects) })
        if (exact.size == 1) return SyllabusDestination.Subject(exact[0].url)
        if (exact.size > 1) return SyllabusDestination.Candidates(exact)

        // Electives: "芸術" lists every "芸術（…）"; "芸術（美術・書道）" lists the named ones.
        val (base, options) = electiveParts(name)
        val electives = inGrade.ifEmpty { department.subjects }
        val matching = if (options.isEmpty()) {
            electives.filter {
                val parts = electiveParts(MappingRules.comparable(it.name))
                parts.base == base && parts.options.isNotEmpty()
            }
        } else {
            options.flatMap { option -> electives.filter { MappingRules.comparable(it.name) == "$base($option)" } }
        }
        val found = candidates(matching)
        return when (found.size) {
            0 -> SyllabusDestination.SubjectList(list)
            1 -> SyllabusDestination.Subject(found[0].url)
            else -> SyllabusDestination.Candidates(found)
        }
    }

    data class ElectiveParts(val base: String, val options: List<String>)

    /** Splits a compatibility-normalized name such as `芸術(美術・書道)` into `芸術` and `[美術, 書道]`. */
    fun electiveParts(name: String): ElectiveParts {
        val open = name.lastIndexOf('(')
        if (!name.endsWith(")") || open <= 0) return ElectiveParts(name, emptyList())
        val options = name.substring(open + 1, name.length - 1).split('・', ',', '、', '/')
            .map { it.trim() }.filter { it.isNotEmpty() }
        return ElectiveParts(name.substring(0, open).trim(), options)
    }

    /** The codes and IDs of validated data hold only letters, digits, `-` and `_`. */
    fun subjectURL(school: Int, departmentID: String, subject: SyllabusData.Subject): URI? {
        if (subject.linkParameter !in SyllabusData.linkParameters || !LinkText.isID(subject.subjectCode, 32)) return null
        return URI(
            "https://$host/Pages/PublicSyllabus?school_id=$school&department_id=$departmentID" +
                "&${subject.linkParameter}=${subject.subjectCode}&year=${subject.linkYear}&lang=ja",
        )
    }

    fun subjectListURL(school: Int, departmentID: String, year: Int): URI =
        URI("https://$host/Pages/PublicSubjects?school_id=$school&department_id=$departmentID&year=$year&lang=ja")

    /** Only https pages of the syllabus site are opened. */
    fun allowed(url: URI): Boolean =
        url.scheme == "https" && url.rawAuthority == host && url.path in setOf("/Pages/PublicSyllabus", "/Pages/PublicSubjects")
}
