package jp.n624.takupoke.core.changes

object SchoolClassCatalog {
    val firstYearHomerooms = listOf("1_1", "1_2", "1_3")
    val departments = listOf("CN", "ES", "IT")
    val advancedClasses = listOf("AI_1", "AI_2")
    val departmentClasses: List<List<String>> = (1..5).map { year -> departments.map { "${year}_$it" } }

    /** The 17 classes of the special schedule PDF. */
    val specialClasses: List<String> = firstYearHomerooms + departmentClasses.drop(1).flatten() + advancedClasses
    val selectable: List<String> = firstYearHomerooms + departmentClasses.flatten() + advancedClasses

    /** Increase this whenever a confirmed edition changes. */
    const val xlsxParserVersion = 18

    data class Edition(val version: Int, val targetsByGrade: Map<String, List<String>>)

    val xlsxEditions: Map<Int, Edition> = mapOf(
        2026 to Edition(
            version = 17,
            targetsByGrade = mapOf(
                "1" to listOf("1_1", "1_2", "1_3", "1_CN", "1_ES", "1_IT"),
                "2" to listOf("2_CN", "2_ES", "2_IT"),
                "3" to listOf("3_CN", "3_ES", "3_IT"),
                "4" to listOf("4_CN", "4_ES", "4_IT"),
                "5" to listOf("5_CN", "5_ES", "5_IT"),
                "AI" to listOf("AI_1", "AI_2"),
            ),
        ),
    )

    data class Resolution(
        val confirmed: List<String>,
        val pending: ChangeUnresolvedTargets.Scope? = null,
        val catalogVersion: Int? = null,
    )

    fun allTargets(grades: List<String>, schoolYear: Int, editions: Map<Int, Edition>): Resolution {
        val edition = editions[schoolYear]
        val (defined, undefined) = grades.partition { !edition?.targetsByGrade?.get(it).isNullOrEmpty() }
        val reason =
            if (edition == null) ChangeUnresolvedTargets.Scope.Reason.undefinedSchoolYear
            else ChangeUnresolvedTargets.Scope.Reason.undefinedGrade
        return Resolution(
            confirmed = defined.flatMap { edition!!.targetsByGrade.getValue(it) }.distinct(),
            pending = if (undefined.isEmpty()) null else ChangeUnresolvedTargets.Scope(schoolYear, undefined, reason),
            catalogVersion = edition?.version,
        )
    }
}
