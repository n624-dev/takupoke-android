package jp.n624.takupoke.core.recovery

import java.time.Instant
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/*
 * The rule-based recovery of iOS. Fields that exist there only for character recognition
 * (confidences, raster proofs, transcriptions) have no counterpart here.
 */

@Serializable
enum class RecoveryDocumentKind {
    timetable,
    exam,

    @SerialName("return")
    `return`,
}

@Serializable
enum class RecoveryValueState { present, empty, unreadable, missing, ambiguous }

@Serializable
enum class RecoveryInputState { complete, partial, rasterOnly }

@Serializable
enum class RecoveryJobState { pending, preparing, awaitingModel, running, awaitingConfirmation, adopted, failed, superseded }

@Serializable
data class RecoveryBox(val x: Double, val y: Double, val width: Double, val height: Double) {
    val right: Double get() = x + width
    val bottom: Double get() = y + height
    val valid: Boolean
        get() = listOf(x, y, width, height, right, bottom).all { it.isFinite() } && x >= 0 && y >= 0 && width > 0 && height > 0

    fun contains(other: RecoveryBox): Boolean = valid && other.valid && other.x >= x && other.y >= y &&
        other.right <= right && other.bottom <= bottom

    fun overlapsRows(other: RecoveryBox): Boolean = minOf(bottom, other.bottom) > maxOf(y, other.y)
    fun overlapsColumns(other: RecoveryBox): Boolean = minOf(right, other.right) > maxOf(x, other.x)
}

@Serializable
data class RecoverySource(
    val id: String,
    val cellId: String,
    val page: Int,
    val text: String,
    val box: RecoveryBox,
    val sourceLine: Int? = null,
    val sourceOrder: Int? = null,
)

@Serializable
data class RecoveryField(val state: RecoveryValueState, val value: String, val evidence: List<String>)

@Serializable
data class RecoverySlot(val className: String, val day: String, val period: Int)

@Serializable
enum class RecoveryHeaderAxis { above, left }

@Serializable
data class RecoveryHeaderRegion(val page: Int, val box: RecoveryBox, val axis: RecoveryHeaderAxis)

@Serializable
data class RecoveryClockBinding(
    val page: Int,
    val box: RecoveryBox,
    val day: String,
    val spanStart: Int,
    val spanEnd: Int,
    val dayHeaderIds: List<String>,
    val dayRegion: RecoveryHeaderRegion? = null,
    val periodHeaderIds: List<String>,
    val periodRegion: RecoveryHeaderRegion,
    val commonScope: Boolean = false,
    val derivedSpan: Boolean = false,
)

@Serializable
data class RecoveryLessonBinding(
    val subject: List<String> = emptyList(),
    val teacher: List<String> = emptyList(),
    val room: List<String> = emptyList(),
) {
    fun ids(role: RecoveryRole): List<String> = when (role) {
        RecoveryRole.subject -> subject
        RecoveryRole.teacher -> teacher
        RecoveryRole.room -> room
    }
}

@Serializable
enum class RecoveryBindingMode { fixed, roleProposal }

@Serializable
enum class RecoveryRole(val labels: List<String>) {
    subject(listOf("科目", "科目名", "授業", "授業名", "授業科目")),
    teacher(listOf("教員", "教員名", "教師", "教師名", "担当", "担当者", "担当教員")),
    room(listOf("教室", "教室名", "授業教室", "場所", "会場"));

    companion object {
        private val prefixes = entries.flatMap { it.labels }.flatMap { listOf("$it:", "$it：") }

        fun hasLabelPrefix(value: String): Boolean =
            value.filterNot { it.isWhitespace() }.replace("･", "・").split("・").any { part -> prefixes.any(part::startsWith) }
    }
}

@Serializable
enum class RecoveryRoleProof { inlineLabel, columnHeader }

@Serializable
data class RecoveryRoleScope(
    val lessonIndex: Int,
    val role: RecoveryRole,
    val page: Int,
    val box: RecoveryBox,
    val labelSourceIds: List<String>,
    val labelRegion: RecoveryHeaderRegion,
    val proof: RecoveryRoleProof,
    val emptyVerified: Boolean,
)

/** [tableBox] is the independently bounded table; an annotation always lies outside it. */
@Serializable
data class RecoveryAnnotation(
    val page: Int,
    val box: RecoveryBox,
    val sourceIds: List<String>,
    val tableBox: RecoveryBox,
)

@Serializable
data class RecoveryOrderedRowPiece(
    val text: String,
    val box: RecoveryBox,
    val sourceLine: Int? = null,
    val sourceOrder: Int? = null,
)

/** Proof of the subject/teacher/room row order of the normal timetable, taken from the PDF itself. */
@Serializable
data class RecoveryOrderedRowProof(
    val version: Int,
    val sourceIds: List<String>,
    val rows: List<List<RecoveryOrderedRowPiece>>,
) {
    companion object {
        fun singleRow(pieces: List<RecoveryOrderedRowPiece>, source: RecoverySource? = null): Boolean {
            if (pieces.isEmpty() || pieces.size > 256) return false
            if (!pieces.all { singleCharacter(it.text) && it.box.valid && (it.sourceLine ?: -1) >= 0 && (it.sourceOrder ?: -1) >= 0 }) {
                return false
            }
            if (pieces.map { it.sourceLine }.toSet().size != 1) return false
            val inOrder = pieces.zipWithNext().all { (a, b) -> a.sourceOrder!! < b.sourceOrder!! && a.box.right <= b.box.x + 0.1 }
            if (!inOrder) return false
            // Printed blanks do not close a wide gap: it may separate two columns.
            val ink = pieces.filter { it.text.isNotBlank() }
            if (ink.isEmpty()) return false
            if (!ink.zipWithNext().all { (a, b) -> b.box.x - a.box.x - a.box.width <= maxOf(a.box.height, b.box.height) * 1.5 }) {
                return false
            }
            if (source == null) return true
            return pieces.joinToString("") { it.text } == source.text && source.sourceLine == pieces[0].sourceLine &&
                source.sourceOrder == pieces[0].sourceOrder && source.box == boundingBox(pieces.map { it.box })
        }
    }
}

/** Another class or day sharing the same printed weekly lesson. */
@Serializable
data class RecoverySpan(
    val slots: List<RecoverySlot>,
    val classHeaderIds: List<String>,
    val dayHeaderIds: List<String>,
    val periodHeaderIds: List<String>,
    val classRegion: RecoveryHeaderRegion?,
    val dayRegion: RecoveryHeaderRegion?,
    val periodRegions: Map<String, RecoveryHeaderRegion>,
)

@Serializable
data class RecoveryCell(
    val id: String,
    val page: Int,
    val box: RecoveryBox,
    val inputState: RecoveryInputState,
    val slots: List<RecoverySlot>,
    val sourceIds: List<String>,
    val blankFields: List<String>,
    val confirmedEmpty: Boolean = false,
    val parallelCount: Int = 1,
    val classHeaderIds: List<String> = emptyList(),
    val dayHeaderIds: List<String> = emptyList(),
    val periodHeaderIds: List<String> = emptyList(),
    val lessonBindings: List<RecoveryLessonBinding> = emptyList(),
    val classRegion: RecoveryHeaderRegion? = null,
    val dayRegion: RecoveryHeaderRegion? = null,
    val periodRegions: Map<String, RecoveryHeaderRegion> = emptyMap(),
    val bindingMode: RecoveryBindingMode = RecoveryBindingMode.fixed,
    val roleScopes: List<RecoveryRoleScope> = emptyList(),
    val parallelSeparators: Map<String, String> = emptyMap(),
    val orderedRowProof: RecoveryOrderedRowProof? = null,
    // Omit the empty list even when fingerprinting previously accepted documents.
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val sharedSpans: List<RecoverySpan> = emptyList(),
) {
    fun spans(): List<RecoverySpan> {
        val first = slots.firstOrNull()
        val primary = if (first == null) emptyList() else slots.takeWhile { it.className == first.className && it.day == first.day }
        return listOf(RecoverySpan(primary, classHeaderIds, dayHeaderIds, periodHeaderIds, classRegion, dayRegion, periodRegions)) + sharedSpans
    }

    val allDayIds get() = if (sharedSpans.isEmpty()) dayHeaderIds else spans().flatMap { it.dayHeaderIds }.distinct()
    val allPeriodIds get() = if (sharedSpans.isEmpty()) periodHeaderIds else spans().flatMap { it.periodHeaderIds }.distinct()
}

@Serializable
data class RecoveryDocument(
    val pdfHash: String,
    val kind: RecoveryDocumentKind,
    val schoolYear: Int,
    val term: String? = null,
    val classes: List<String>,
    val days: List<String>,
    val requiredSlots: List<RecoverySlot>,
    val cells: List<RecoveryCell>,
    val sources: List<RecoverySource>,
    val complete: Boolean,
    val yearEvidence: List<String>,
    val termEvidence: List<String>,
    val dayEvidence: Map<String, List<String>>,
    val classEvidence: Map<String, List<String>>,
    val periodEvidence: Map<String, List<String>>,
    val times: Map<String, String>,
    val timeEvidence: List<String>,
    val normalTimeNoteEvidence: List<String>,
    val clockEvidence: Map<String, List<String>> = emptyMap(),
    val spanTimes: Map<String, String> = emptyMap(),
    /** Ranges printed in the time chart, independent of the merged cells of the table. */
    val explicitSpanTimeKeys: List<String>? = null,
    val clockBindings: Map<String, RecoveryClockBinding> = emptyMap(),
    val clockReplicas: Map<String, List<RecoveryClockBinding>> = emptyMap(),
    val annotations: List<RecoveryAnnotation> = emptyList(),
    val commonClockEvidence: List<String> = emptyList(),
    val commonClockRegions: Map<String, RecoveryHeaderRegion> = emptyMap(),
)

@Serializable
data class RecoveryLesson(
    val subject: RecoveryField,
    val teacher: RecoveryField,
    val room: RecoveryField,
    val dateEvidence: List<String>,
    val periodEvidence: List<String>,
) {
    fun field(role: RecoveryRole): RecoveryField = when (role) {
        RecoveryRole.subject -> subject
        RecoveryRole.teacher -> teacher
        RecoveryRole.room -> room
    }
}

@Serializable
data class RecoveredCell(val cellId: String, val state: RecoveryValueState, val lessons: List<RecoveryLesson>)

@Serializable
data class RecoveryMetadata(
    val provider: String,
    val rulesVersion: String,
    val recoverySchemaVersion: Int,
    val validatorVersion: Int,
    val osVersion: String,
    val recoveryVersion: String = "2",
)

@Serializable
data class RecoveryResult(
    val pdfHash: String,
    val kind: RecoveryDocumentKind,
    val schoolYear: Int,
    val term: String? = null,
    val cells: List<RecoveredCell>,
    val metadata: RecoveryMetadata,
)

@Serializable
data class RecoveryJob(
    val pdfHash: String,
    val kind: RecoveryDocumentKind,
    val state: RecoveryJobState,
    @Serializable(with = RecoveryInstantSerializer::class) val createdAt: Instant,
    val resultHash: String? = null,
)

@Serializable
data class RecoveryAcceptance(
    val pdfHash: String,
    val resultHash: String,
    val scopeHash: String,
    val metadata: RecoveryMetadata,
    @Serializable(with = RecoveryInstantSerializer::class) val acceptedAt: Instant,
)

@Serializable
data class RecoveryAdopted(
    val document: RecoveryDocument,
    val result: RecoveryResult,
    val acceptance: RecoveryAcceptance,
    val previousAcceptance: RecoveryAcceptance? = null,
)

data class RecoveryValidation(val errors: List<String>) {
    val canAdopt: Boolean get() = errors.isEmpty()
}

enum class RecoveryAdoptionResult { saved, retryableFailure, invalidated }

internal object RecoveryInstantSerializer : KSerializer<Instant> {
    override val descriptor = PrimitiveSerialDescriptor("RecoveryInstant", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): Instant = Instant.parse(decoder.decodeString())
}

/** One user-visible character, which may take several UTF-16 units. */
internal fun singleCharacter(text: String): Boolean =
    text.length == 1 || text.length in 2..64 && RecoveryText.characters(text).size == 1

internal fun boundingBox(boxes: List<RecoveryBox>): RecoveryBox {
    val x = boxes.minOf { it.x }
    val y = boxes.minOf { it.y }
    return RecoveryBox(x, y, boxes.maxOf { it.right } - x, boxes.maxOf { it.bottom } - y)
}
