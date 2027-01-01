package jp.n624.takupoke.core.syllabus

import jp.n624.takupoke.core.common.InstantSerializer
import jp.n624.takupoke.core.links.LinkText
import kotlinx.serialization.Serializable
import java.time.Instant

/** The public syllabus of one department as written there. A missing value is empty; nothing is calculated or guessed. */
@Serializable
data class SyllabusDepartmentData(
    val schemaVersion: Int,
    val schoolId: Int,
    val departmentId: String,
    val openingYear: Int,
    val subjects: List<Subject>,
) {
    @Serializable
    data class Subject(
        val subjectCode: String,
        val linkParameter: String,
        val linkYear: Int,
        val name: String,
        val category: String,
        val requirement: String,
        val grades: List<Int>,
        /** In the order of the public list. */
        val teachers: List<String>,
        val creditType: String,
        val credits: Double,
        val term: String,
        val weeklyHours: String,
        val classFormat: String,
        val overview: String,
        val method: String,
        val notes: String,
        val textbook: String,
        val goals: String,
        val plan: List<PlanRow>,
        val evaluation: Table,
        val rubric: Table,
        /** The names of the fields that differ from the text of the public page. */
        val alteredFields: List<String> = emptyList(),
    )

    @Serializable
    data class PlanRow(val term: String, val quarter: String, val week: String, val content: String, val goal: String)

    /** As written: column names may repeat or be blank, and are never merged. */
    @Serializable
    data class Table(val columns: List<String>, val rows: List<Row>)

    @Serializable
    data class Row(val name: String, val values: List<String>)

    fun validated(): SyllabusDepartmentData {
        val valid = schemaVersion == 3 && schoolId > 0 && openingYear in SyllabusData.years && isDepartmentID(departmentId) &&
            subjects.size <= 2000 && subjects.all(::isValid)
        if (!valid) throw SyllabusError(SyllabusError.Code.invalidData)
        return this
    }

    private fun isValid(subject: Subject): Boolean =
        LinkText.isID(subject.subjectCode, 32) && subject.linkParameter in SyllabusData.linkParameters &&
            subject.linkYear in SyllabusData.years && isLine(subject.name, 200) &&
            subject.grades.isNotEmpty() && subject.grades.all { it in 1..5 } &&
            subject.grades.zipWithNext().all { (first, second) -> first < second } &&
            subject.teachers.size <= 30 && subject.teachers.all { isLine(it, 80) } &&
            subject.credits.isFinite() && subject.credits in 0.0..1000.0 &&
            subject.plan.size <= 500 && isTable(subject.evaluation) && isTable(subject.rubric) && subject.alteredFields.size <= 100

    private fun isTable(table: Table) =
        table.columns.size <= 100 && table.rows.size <= 500 && table.rows.all { it.values.size <= 100 }

    private fun isLine(value: String, maximum: Int) =
        LinkText.isText(value, maximum) && value.none { it.category == CharCategory.CONTROL }

    companion object {
        const val maximumBytes = 4 * 1024 * 1024

        private fun isDepartmentID(value: String) = value.length in 1..6 && value.all { it in '0'..'9' }

        fun decode(data: ByteArray): SyllabusDepartmentData = try {
            if (data.size > maximumBytes) throw SyllabusError(SyllabusError.Code.invalidData)
            LinkText.json.decodeFromString(serializer(), LinkText.utf8(data)).validated()
        } catch (error: IllegalArgumentException) {
            throw SyllabusError(SyllabusError.Code.invalidData, error)
        }
    }
}

@Serializable
data class SavedSyllabusDepartment(
    val revision: String,
    @Serializable(with = InstantSerializer::class) val fetchedAt: Instant,
    val data: SyllabusDepartmentData,
)
