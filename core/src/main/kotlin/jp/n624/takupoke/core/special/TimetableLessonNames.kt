package jp.n624.takupoke.core.special

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/**
 * Names for one lesson, after parallel lessons have been separated.
 * The unmodified cell text remains available in PDFLesson.sourceText.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class TimetableLessonNames(
    val subject: String,
    // iOS always writes both, also when empty.
    @EncodeDefault val teacher: String = "",
    @EncodeDefault val room: String = "",
    val subjectFullName: String? = null,
    val teacherFullName: String? = null,
    val roomFullName: String? = null,
) {
    // Cells show the source names, details the full names. The stored strings
    // keep parentheses and whitespace even when a cell hides them.
    val cellSubject: String get() = subject.trim()
    val cellTeacher: String get() = cellMetadata(teacher)
    val cellRoom: String get() = cellMetadata(room)
    val detailSubject: String get() = detail(subjectFullName, subject)
    val detailTeacher: String get() = detail(teacherFullName, teacher)
    val detailRoom: String get() = detail(roomFullName, room)

    private companion object {
        val parentheses = Regex("[()（）]")
        val repeatedSpace = Regex("[\\s\\p{Z}]{2,}")

        fun detail(fullName: String?, fallback: String): String =
            fullName.orEmpty().trim().ifEmpty { fallback.trim() }

        fun cellMetadata(value: String): String =
            value.replace(parentheses, "").replace(repeatedSpace, " ").trim()
    }
}
