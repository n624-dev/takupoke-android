package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.common.InstantSerializer
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.special.TimetableLessonNames
import kotlinx.serialization.Serializable
import java.time.Instant

sealed class MappingRevisionResult {
    data object Unchanged : MappingRevisionResult()
    data class Available(val revision: String) : MappingRevisionResult()

    companion object {
        private val pattern = Regex("[A-Za-z0-9_-]{43}")

        fun isValidRevision(value: String): Boolean = pattern.matches(value)
    }
}

sealed class MappingError(private val key: String) : Exception() {
    class InvalidPackage : MappingError("名称データの形式または整合性を確認できませんでした。")
    class InvalidResponse : MappingError("名称データの配信応答を確認できませんでした。")
    class Authentication : MappingError("認証を完了できませんでした。")
    class AuthenticationTimedOut : MappingError("認証の待ち時間を超えました。")
    class AuthenticationNetwork : MappingError("認証サービスに接続できませんでした。")
    class Unavailable : MappingError("名称データを取得できませんでした。")
    class Storage : MappingError("名称データを保存できませんでした。")
    class ChangedDuringDownload : MappingError("取得中に名称データが更新されました。もう一度お試しください。")

    override val message: String get() = tr(key)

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

@Serializable
data class SavedMapping(
    val revision: String,
    val version: String,
    val schemaVersion: Int,
    val archiveETag: String,
    val archiveSHA256: String,
    val publishedAt: String,
    @Serializable(with = InstantSerializer::class) val fetchedAt: Instant,
    val rules: MappingRules,
)
