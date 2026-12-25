@file:OptIn(ExperimentalSerializationApi::class)

package jp.n624.takupoke.core.pdf

import java.time.Instant
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.recovery.RecoveryAdopted
import jp.n624.takupoke.core.special.TimetableLessonNames
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

@Serializable
data class PDFLesson(
    val className: String,
    val weekday: Int,
    val period: Int,
    val names: TimetableLessonNames,
    val sourceText: String,
    val page: Int,
    /** Original PDF cell class, present only when the effective class moved. */
    val sourceClassName: String? = null,
)

@Serializable
data class PDFSchoolEvent(
    val date: String,
    val scope: String,
    val title: String,
    val page: Int,
    val endDate: String? = null,
    @EncodeDefault val periodNeedsReview: Boolean = false,
    val periodEvidence: String? = null,
    val classification: PDFEventClassification? = null,
    /** Present only for the reviewed events API. */
    val apiTag: String? = null,
)

@Serializable
data class PDFEventClassification(
    val type: EventType,
    val scheduleDay: Int? = null,
    @EncodeDefault val needsReview: Boolean = false,
) {
    @Serializable
    enum class EventType(val rawValue: String) {
        @SerialName("NO_CLASS") noClass("NO_CLASS"),
        @SerialName("WEEKDAY_OVERRIDE") weekdayOverride("WEEKDAY_OVERRIDE"),
        @SerialName("SPECIAL") special("SPECIAL"),
        @SerialName("SUPPLEMENTARY") supplementary("SUPPLEMENTARY"),
        @SerialName("SCHOOL_EVENT_NO_CLASS") schoolEventNoClass("SCHOOL_EVENT_NO_CLASS"),
    }

    val label: String
        get() = when (type) {
            EventType.noClass -> "授業なし"
            EventType.supplementary -> "補講日"
            EventType.schoolEventNoClass -> "校内行事（授業なし）"
            EventType.weekdayOverride ->
                weekdays.getOrNull((scheduleDay ?: 0) - 1)?.let { "曜日振替（${it}曜日授業）" } ?: "曜日振替（要確認）"
            EventType.special -> if (needsReview) "分類を要確認" else "行事（授業の有無は未判定）"
        }

    companion object {
        private const val weekdays = "月火水木金"
        private val override = Regex("(?:^([$weekdays])曜日授業$|【([$weekdays])曜日授業】)")
        private val holidays = listOf(
            "元日", "成人の日", "建国記念の日", "天皇誕生日", "春分の日", "昭和の日", "憲法記念日", "みどりの日", "こどもの日",
            "子どもの日", "海の日", "山の日", "敬老の日", "秋分の日", "スポーツの日", "文化の日", "勤労感謝の日", "振替休日", "国民の休日",
        )
        private val noClassNames = declaration(listOf("臨時休業", "夏季休業", "冬季休業", "学年末休業", "休業日") + holidays)
        private val supplementaryNames = declaration(listOf("補講日"))
        private val schoolEventNames = declaration(
            listOf("体育祭", "体育大会", "春季体育大会", "夏季体育大会", "秋季体育大会", "冬季体育大会", "文化祭", "総合文化祭", "電波祭")
                .flatMap { listOf(it, it + "準備", it + "準備日") },
        )

        // Exact declarations only: a comment that merely mentions a break is not a cancellation.
        private fun declaration(names: List<String>) =
            Regex("^(?:" + names.joinToString("|", transform = Regex::escape) + ")(?=$|[（(/／])")

        fun fromExplicitText(title: String): PDFEventClassification {
            val lines = title.split(Regex("[\\u000A-\\u000D\\u0085\\u2028\\u2029]")).map(PDFSchoolParser::key)
            fun declares(names: Regex) = lines.any(names::containsMatchIn)
            val noClass = declares(noClassNames)
            val supplementary = declares(supplementaryNames)
            val schoolEvent = declares(schoolEventNames)
            val overrides = lines.flatMap { line ->
                override.findAll(line).map { weekdays.indexOf(it.groupValues[1] + it.groupValues[2]) + 1 }
            }
            // A break and an approved school event agree that regular lessons are absent.
            val categories = listOf(noClass || schoolEvent, supplementary, overrides.isNotEmpty()).count { it }
            return when {
                overrides.size > 1 || categories > 1 -> PDFEventClassification(EventType.special, needsReview = true)
                schoolEvent -> PDFEventClassification(EventType.schoolEventNoClass)
                noClass -> PDFEventClassification(EventType.noClass)
                supplementary -> PDFEventClassification(EventType.supplementary)
                overrides.isNotEmpty() -> PDFEventClassification(EventType.weekdayOverride, scheduleDay = overrides.first())
                else -> PDFEventClassification(EventType.special)
            }
        }
    }
}

@Serializable
data class PDFTimetableSlot(val className: String, val weekday: Int, val period: Int)

@Serializable
data class PDFAnalysis(
    // Always written: a later app version must see which parser made this result.
    @EncodeDefault val version: Int = parserVersion,
    val kind: MaterialKind,
    val sourceDigest: String,
    val sourceName: String,
    @Serializable(with = PDFInstantSerializer::class) val parsedAt: Instant,
    val schoolYear: Int,
    val term: String? = null,
    val lessons: List<PDFLesson>,
    val events: List<PDFSchoolEvent>,
    val notices: List<String>,
    val recovery: RecoveryAdopted? = null,
    /** Every cell the strict parser read, including blank ones; null when the full scope is not proven. */
    val strictTimetableSlots: List<PDFTimetableSlot>? = null,
) {
    companion object {
        const val parserVersion = 34

        // Timetable fixes must not ask users to reparse an unchanged calendar.
        fun currentVersion(kind: MaterialKind): Int = if (kind == MaterialKind.events) 4 else parserVersion
    }
}

/** Moves a first-year lesson to its department. It never changes cell slots, source text or names. */
object PDFClassAssignment {
    private val departments = listOf("CN", "ES", "IT").associateWith { Regex("(?<![A-Za-z])$it(?![A-Za-z])") }

    fun destination(sourceClass: String, rawSubject: String): String {
        if (!sourceClass.startsWith("1_")) return sourceClass
        val named = departments.filterValues { it.containsMatchIn(rawSubject) }.keys
        return named.singleOrNull()?.let { "1_$it" } ?: sourceClass
    }

    fun assign(lesson: PDFLesson): PDFLesson {
        val origin = lesson.sourceClassName ?: lesson.className
        val className = destination(origin, lesson.names.subject)
        return lesson.copy(className = className, sourceClassName = origin.takeIf { it != className })
    }
}

internal object PDFInstantSerializer : KSerializer<Instant> {
    override val descriptor = PrimitiveSerialDescriptor("PDFInstant", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): Instant = Instant.parse(decoder.decodeString())
}
