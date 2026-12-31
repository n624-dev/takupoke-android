package jp.n624.takupoke.core.notifications

import java.security.MessageDigest
import java.time.LocalDate
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.special.SpecialScheduleKind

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

/** What a timetable, exam or exam return notification points to. It is read from untrusted intent extras. */
class ScheduleUpdateNotice private constructor(
    val kind: Kind,
    val revision: String?,
    val documentRevision: String?,
    val classRevision: String?,
    val days: List<LocalDate>,
) {
    enum class Kind {
        changes, exam, examReturn;

        val rawValue: String get() = name

        val identifier: String get() = "takupoke.$rawValue"

        /** The key and the identifier of the notice about an updated file that could not be read completely. */
        val unreadableKey: String get() = "unreadable.$rawValue"
        val unreadableIdentifier: String get() = "takupoke.$unreadableKey"
        val identifiers: List<String> get() = listOf(identifier, unreadableIdentifier)

        companion object {
            fun of(kind: SpecialScheduleKind): Kind = when (kind) {
                SpecialScheduleKind.exam -> exam
                SpecialScheduleKind.examReturn -> examReturn
            }
        }
    }

    enum class Edition { same, replaced, unavailable }

    /** The day to open: a remembered day while file, classes and rules are unchanged, else the nearest current one. */
    fun date(
        today: LocalDate, upcoming: Set<LocalDate>, edition: Edition, selectedClasses: Set<String>,
        allowsRememberedDates: Boolean, international: Boolean = false, mappingRevision: String = "no-mapping",
    ): LocalDate? {
        if (edition == Edition.same && allowsRememberedDates &&
            classRevision == selectedClassesRevision(selectedClasses, international, mappingRevision)
        ) {
            days.firstOrNull { it >= today }?.let { return it }
        }
        return upcoming.filter { it >= today }.minOrNull()
    }

    fun edition(currentRevision: String?): Edition {
        val expected = (if (kind == Kind.changes) documentRevision else revision) ?: return Edition.unavailable
        val current = verifiedRevision(currentRevision) ?: return Edition.unavailable
        return if (expected == current) Edition.same else Edition.replaced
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
            val kind = Kind.entries.firstOrNull { identifier in it.identifiers } ?: return null
            return ScheduleUpdateNotice(
                kind, verifiedRevision(revision), verifiedRevision(documentRevision), verifiedRevision(classRevision),
                days.take(366).mapNotNull { SchoolDate(iso8601 = it) }.distinct().sorted(),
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
