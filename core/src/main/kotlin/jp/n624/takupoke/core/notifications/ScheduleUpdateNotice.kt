package jp.n624.takupoke.core.notifications

import java.security.MessageDigest
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** Lowercase hexadecimal. String.format would take most of the time when every changed row is hashed. */
val ByteArray.hexadecimal: String
    get() {
        val text = StringBuilder(size * 2)
        for (byte in this) {
            text.append(Character.forDigit((byte.toInt() shr 4) and 15, 16))
            text.append(Character.forDigit(byte.toInt() and 15, 16))
        }
        return text.toString()
    }

internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).hexadecimal

internal fun isoDate(value: String): LocalDate? =
    if (value.length != 10) null
    else try {
        LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE)
    } catch (_: DateTimeParseException) {
        null
    }

/** What a timetable, exam or exam return notification points to. It is read from untrusted intent extras. */
class ScheduleUpdateNotice private constructor(
    val kind: Kind,
    val revision: String?,
    val documentRevision: String?,
    val classRevision: String?,
    val days: List<LocalDate>,
) {
    enum class Kind(val rawValue: String) {
        CHANGES("changes"), EXAM("exam"), EXAM_RETURN("examReturn");

        val identifier: String get() = "takupoke.$rawValue"
    }

    enum class Edition { SAME, REPLACED, UNAVAILABLE }

    /** The day to open: a remembered day while file, classes and rules are unchanged, else the nearest current one. */
    fun date(
        today: LocalDate, upcoming: Set<LocalDate>, edition: Edition, selectedClasses: Set<String>,
        allowsRememberedDates: Boolean, international: Boolean = false, mappingRevision: String = "no-mapping",
    ): LocalDate? {
        if (edition == Edition.SAME && allowsRememberedDates &&
            classRevision == selectedClassesRevision(selectedClasses, international, mappingRevision)
        ) {
            days.firstOrNull { it >= today }?.let { return it }
        }
        return upcoming.filter { it >= today }.minOrNull()
    }

    fun edition(currentRevision: String?): Edition {
        val expected = (if (kind == Kind.CHANGES) documentRevision else revision) ?: return Edition.UNAVAILABLE
        val current = verifiedRevision(currentRevision) ?: return Edition.UNAVAILABLE
        return if (expected == current) Edition.SAME else Edition.REPLACED
    }

    private fun fields() = listOf(kind, revision, documentRevision, classRevision, days)
    override fun equals(other: Any?): Boolean = other is ScheduleUpdateNotice && fields() == other.fields()
    override fun hashCode(): Int = fields().hashCode()

    companion object {
        /** Null when the identifier belongs to another notification. */
        operator fun invoke(
            identifier: String, revision: String?, documentRevision: String? = null,
            classRevision: String? = null, days: List<String> = emptyList(),
        ): ScheduleUpdateNotice? {
            val kind = Kind.entries.firstOrNull { it.identifier == identifier } ?: return null
            return ScheduleUpdateNotice(
                kind, verifiedRevision(revision), verifiedRevision(documentRevision), verifiedRevision(classRevision),
                days.take(366).mapNotNull(::isoDate).distinct().sorted(),
            )
        }

        fun digest(value: String): String = sha256(value.toByteArray())

        fun selectedClassesRevision(
            classes: Set<String>, international: Boolean = false, mappingRevision: String = "no-mapping",
        ): String = digest((classes.sorted() + listOf(international.toString(), mappingRevision)).joinToString("|"))

        private fun verifiedRevision(value: String?): String? =
            value?.takeIf { text -> text.length == 64 && text.all { it in '0'..'9' || it in 'a'..'f' } }
    }
}
