package jp.n624.takupoke.core.syllabus

import jp.n624.takupoke.core.changes.SchoolClassCatalog
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.links.SyllabusLinkPolicy
import jp.n624.takupoke.core.mapping.SchoolNameMatching
import java.time.LocalDate

/**
 * Whose syllabus is shown. The department chosen in Settings always comes first; without one it follows from the
 * class, and from the additional class in the first year. The grade always comes from the class.
 */
data class SyllabusScope(
    val departmentID: String?, val grade: Int?, val schoolYear: Int, val needs: Needs?,
    /** [grade] in the list of [departmentID]; null when the class belongs to the other course. */
    val gradeInDepartment: Int? = grade,
) {
    /** [department]: a first-year homeroom alone does not tell the department. */
    enum class Needs { primaryClass, department }

    companion object {
        fun of(primaryClass: String, additionalClasses: List<String>, departmentSetting: String, today: LocalDate): SyllabusScope {
            val year = today.schoolYear
            val grade = SyllabusLookup.grade(primaryClass)
            val department = chosen(departmentSetting) ?: ofClasses(primaryClass, additionalClasses, year)
            val needs = when {
                grade == null -> Needs.primaryClass
                department != null -> null
                else -> if (grade == 1) Needs.department else Needs.primaryClass
            }
            val own = if (department == null) grade else SyllabusLookup.grade(primaryClass, department)
            return SyllabusScope(department, grade, year, needs, own)
        }

        /** The same rules for a lesson's own class and school year. The other chosen class explains only the user's own homeroom. */
        fun forLesson(
            className: String, primaryClass: String, additionalClasses: List<String>, departmentSetting: String, date: LocalDate,
        ): SyllabusScope {
            val own = listOf(primaryClass) + additionalClasses
            return of(className, if (className in own) own - className else emptyList(), departmentSetting, date)
        }

        /** A department of the first year, for asking whether any syllabus is distributed yet. */
        internal fun sampleDepartmentID(schoolYear: Int): String? = SchoolNameMatching.departmentIDs("1_1", schoolYear).minOrNull()

        private fun chosen(setting: String) = SyllabusLinkPolicy.departments.firstOrNull { it.id == setting }?.id

        private fun ofClasses(primaryClass: String, additionalClasses: List<String>, schoolYear: Int): String? {
            val classes = if (SyllabusLookup.grade(primaryClass) == 1) listOf(primaryClass) + additionalClasses else listOf(primaryClass)
            return classes.firstNotNullOfOrNull { ofClass(it, schoolYear) }
        }

        /** The single department of a class such as `1_CN`, `3_IT` or `AI_1`; null for `1_2`. */
        private fun ofClass(className: String, schoolYear: Int): String? {
            val departments = SchoolNameMatching.departmentIDs(className, schoolYear).sorted()
            if (departments.size <= 1) return departments.firstOrNull()
            // A first-year class is given every department of its entry year, in the order of the catalog.
            return departments.getOrNull(SchoolClassCatalog.departments.indexOf(className.substringAfter('_')))
        }
    }
}
