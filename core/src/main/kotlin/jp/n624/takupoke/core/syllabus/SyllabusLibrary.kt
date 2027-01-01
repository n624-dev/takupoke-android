package jp.n624.takupoke.core.syllabus

import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.links.LinkSearch
import java.net.URI

/** One subject to show, with what its page on the public site needs. */
data class SyllabusEntry(
    val schoolId: Int, val departmentId: String, val openingYear: Int, val subject: SyllabusDepartmentData.Subject,
) {
    val id: String get() = "$departmentId/${subject.linkParameter}/${subject.subjectCode}/${subject.linkYear}"
    val url: URI? get() = SyllabusLookup.subjectURL(schoolId, departmentId, subject.listed)
}

/** What the syllabus data for the subject names holds of this subject. */
private val SyllabusDepartmentData.Subject.listed: SyllabusData.Subject
    get() = SyllabusData.Subject(subjectCode, linkParameter, name, category, requirement, grades, emptyList(), linkYear, teachers)

/** The syllabus of one department and school year, ready to be shown. */
class SyllabusLibrary(val saved: SavedSyllabusDepartment) {
    val schoolId: Int get() = saved.data.schoolId
    val departmentId: String get() = saved.data.departmentId
    val openingYear: Int get() = saved.data.openingYear

    /** In the order of the public list. */
    val entries: List<SyllabusEntry> =
        saved.data.subjects.map { SyllabusEntry(schoolId, departmentId, openingYear, it) }.distinctBy { it.id }

    /** The grades that have subjects, in order. */
    val grades: List<Int> = entries.flatMap { it.subject.grades }.distinct().sorted()

    private val terms by lazy { entries.map { it to LinkSearch.prepareTerms(it.subject.name) } }

    fun entries(grade: Int): List<SyllabusEntry> = entries.filter { grade in it.subject.grades }

    /** Subjects of every grade by name only, compared and ordered like the links. */
    fun search(query: String): List<SyllabusEntry> {
        val normalized = LinkSearch.normalize(query)
        if (normalized.isEmpty()) return emptyList()
        return terms.map { (entry, names) -> entry to LinkSearch.score(names, normalized) }
            .filter { it.second >= 0 }
            .sortedByDescending { it.second } // stable: equal scores keep the list order
            .map { it.first }
    }

    /** The data of another department or school year is not used. */
    internal fun belongs(departmentID: String?, schoolYear: Int) = departmentId == departmentID && openingYear == schoolYear
}

/** Where the syllabus section of one lesson leads. */
sealed interface SyllabusLessonMatch {
    data class Candidate(val entry: SyllabusEntry, val label: String) {
        val id: String get() = entry.id
    }

    data class Subject(val entry: SyllabusEntry) : SyllabusLessonMatch

    /** The timetable names several subjects; let the user choose. */
    data class Candidates(val candidates: List<Candidate>) : SyllabusLessonMatch

    /** No subject matches: open the subject list of the public site. */
    data class SubjectList(val url: URI) : SyllabusLessonMatch
}

/** Matches as [SyllabusLookup.destination] does; a class of the other course prefers no grade. */
fun SyllabusLookup.match(subject: String, className: String, library: SyllabusLibrary): SyllabusLessonMatch {
    val listed = SyllabusData.Department(library.departmentId, library.openingYear, library.entries.map { it.subject.listed })
    val data = SyllabusData(2, library.schoolId, listOf(listed))
    val entries = library.entries.associateBy { it.url }
    val list = SyllabusLessonMatch.SubjectList(subjectListURL(library.schoolId, library.departmentId, library.openingYear))
    val own = if (grade(className, library.departmentId) != null) className else ""
    return when (val found = destination(subject, own, library.departmentId, library.openingYear, data)) {
        is SyllabusDestination.Subject -> entries[found.url]?.let { SyllabusLessonMatch.Subject(it) } ?: list
        is SyllabusDestination.Candidates -> SyllabusLessonMatch.Candidates(
            found.candidates.mapNotNull { choice ->
                entries[choice.url]?.let { SyllabusLessonMatch.Candidate(it, label(it, choice)) }
            },
        )
        else -> list
    }
}

/** In the advanced course the grades 1 and 2 are its own years, not those of the regular course. */
fun advancedCourseGrade(grade: Int): String = when (grade) {
    1 -> tr("専1")
    2 -> tr("専2")
    else -> "専$grade"
}

/** In the advanced course the candidates name its own years. */
private fun label(entry: SyllabusEntry, choice: SyllabusDestination.Candidate): String {
    val subject = entry.subject
    if (entry.departmentId != "38" || choice.label == choice.name) return choice.label
    val grades = subject.grades.joinToString(tr("、")) { advancedCourseGrade(it) }
    val code = if (subject.linkParameter == "subject_id") tr("科目ID %@", subject.subjectCode)
    else tr("科目コード %@", subject.subjectCode)
    return tr("%@（%@・%@年度・%@）", subject.name, grades, subject.linkYear.toString(), code)
}
