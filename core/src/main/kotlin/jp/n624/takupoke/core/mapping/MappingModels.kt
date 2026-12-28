package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.special.TimetableLessonNames
import kotlinx.serialization.Serializable

sealed class MappingRevisionResult {
    data object Unchanged : MappingRevisionResult()
    data class Available(val revision: String) : MappingRevisionResult()

    companion object {
        private val pattern = Regex("[A-Za-z0-9_-]{43}")

        fun isValidRevision(value: String): Boolean = pattern.matches(value)
    }
}

sealed class MappingError(private val key: String? = null) : Exception() {
    class InvalidPackage : MappingError()
    class InvalidResponse : MappingError()
    class Authentication : MappingError("認証を完了できませんでした。")
    class AuthenticationTimedOut : MappingError("認証の待ち時間を超えました。")
    class AuthenticationNetwork : MappingError("認証サービスに接続できませんでした。")
    class Unavailable : MappingError()
    class ChangedDuringDownload : MappingError()

    override val message: String? get() = key?.let { tr(it) }

    /** Set only for sign-in failures, which every data set reports in the same words. */
    val authenticationFailureDescription: String?
        get() = when (this) {
            is Authentication, is AuthenticationTimedOut, is AuthenticationNetwork -> message
            else -> null
        }
}

@Serializable
data class MappingRule(
    val alias: String,
    val fullName: String,
    val classes: List<String>? = null,
    @Serializable(with = WireBoolean::class) val internationalStudent: Boolean? = null,
)

@Serializable
data class TeacherContextRule(
    val alias: String,
    val fullName: String,
    val subject: String,
    val className: String,
    @Serializable(with = WireInt::class) val schoolYear: Int,
)

data class ChangePresentation(val before: TimetableLessonNames, val after: TimetableLessonNames) {
    companion object {
        fun source(change: ScheduleChange): ChangePresentation {
            val before = TimetableLessonNames(change.beforeSubject)
            if (!change.isRoomChange) {
                return ChangePresentation(before, TimetableLessonNames(change.afterSubject, change.teacher, change.room))
            }
            // Without name data a single parenthesis is the room.
            val parsed = MappingRules.empty.separatingRoomChange(change.afterSubject)
            val after = TimetableLessonNames(
                subject = parsed.subject,
                teacher = change.teacher.ifEmpty { parsed.teacher },
                room = change.room.ifEmpty { parsed.room },
            )
            return ChangePresentation(before, after)
        }
    }
}
