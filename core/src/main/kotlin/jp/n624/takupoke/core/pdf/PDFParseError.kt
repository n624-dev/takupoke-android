package jp.n624.takupoke.core.pdf

import java.time.Instant
import jp.n624.takupoke.core.common.InstantSerializer
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.recovery.RecoveryJob
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json

@Serializable
data class PDFParseAttempt(
    @Serializable(with = InstantSerializer::class) val date: Instant,
    val sourceDigest: String? = null,
    val failure: PDFParseError? = null,
    val recoveryJob: RecoveryJob? = null,
    val parserVersion: Int? = null,
) {
    companion object {
        fun needsAnalysis(
            digest: String,
            parserVersion: Int,
            analysisDigest: String?,
            analysisVersion: Int?,
            attemptDigest: String?,
            failure: PDFParseError?,
            attemptVersion: Int?,
        ): Boolean {
            if (analysisDigest == digest && analysisVersion == parserVersion) return false
            val final = failure != null && failure.code != PDFParseError.Code.cancelled && failure.code != PDFParseError.Code.storage
            return !(final && attemptDigest == digest && attemptVersion == parserVersion)
        }
    }
}

/** Holds fixed labels and numbers only: never source text, file names, URLs or personal data. */
@Serializable
data class PDFParseError(
    val code: Code,
    val page: Int? = null,
    val stage: Stage? = null,
    val cell: Cell? = null,
    val geometry: PDFCellGeometryDiagnostic? = null,
    val trace: PDFDiagnosticSnapshot? = null,
    val branch: Branch? = null,
) : Exception() {
    @Serializable
    enum class Code { unreadable, unsupported, ambiguous, limit, cancelled, storage }

    @Serializable
    enum class Stage(val diagnosticCode: String, val label: String) {
        characterMapping("P01", "文字と位置の対応（P01）"),
        pageRotation("P02", "ページの向き（P02）"),
        yearHeading("P03", "年度の見出し（P03）"),
        documentHeading("P04", "資料名・学期・ページ数（P04）"),
        periodHeading("P05", "時限の見出し（P05）"),
        gridColumn("P06", "表の列の罫線（P06）"),
        gridRow("P07", "日付の行の罫線（P07）"),
        gridCell("P08", "表のセルの罫線（P08）"),
        eventColumns("P09", "共通・高松・詫間の見出し（P09）"),
        calendarDates("P10", "日付の列（P10）"),
        monthHeading("P11", "月の見出し（P11）"),
        vectorObjects("P12", "未対応の埋め込み描画（P12）"),
        textOrder("P13", "文字の行と読み順（P13）"),
        classLabel("P14", "クラス欄（P14）"),
        gradeLabel("P15", "学年欄（P15）"),
        duplicateClass("P16", "クラス行の重複（P16）"),
        lessonLines("P17", "授業欄の行分け（P17）"),
        parallelLessons("P18", "並記された授業の対応（P18）"),
        emptySubject("P19", "並記された科目の空欄（P19）"),
        fragmentOverlap("P20", "文字列断片の位置と読み順（P20）"),
        fragmentAlignment("P21", "文字列断片が属する行（P21）"),
        rasterInput("P22", "画像からの文字認識が必要（P22）"),
        paintVisibility("P23", "文字・罫線・背景の表示（P23）"),
        clippingBounds("P24", "表示範囲内の文字と罫線（P24）"),
        contentTags("P25", "PDFの表示に関わる情報（P25）"),
        ;

        val userLabel: String get() = tr(label)
    }

    @Serializable
    data class Cell(val classRow: Int, val weekday: Int, val period: Int, val detectedLines: Int? = null) {
        val label: String
            get() = "表の上から${classRow}番目のクラス・${"月火水木金".getOrElse(weekday - 1) { '?' }}曜${period}限" +
                detectedLines?.let { "・検出${it}行" }.orEmpty()
    }

    /**
     * Fixed identifiers of the places that reject a PDF, shared with iOS ("R001" and so on).
     * Never use a number for another condition. 423 is reserved.
     */
    @Serializable(with = BranchSerializer::class)
    enum class Branch {
        b001, b002, b003, b004, b005, b006, b007, b008, b009, b010, b011, b012, b013, b014, b015, b016,
        b017, b018, b019, b020, b021, b022, b023, b024, b025, b026, b027, b028, b029, b030, b031, b032,
        b033, b034, b035, b036, b037, b038, b039, b040, b041, b042, b043, b044, b045, b046, b047, b048,
        b049, b050, b051, b052, b053, b054, b055, b056, b057, b058, b059, b060, b061, b062, b063, b064,
        b065, b066, b067, b068, b069, b070, b071, b072, b073, b074, b075, b076, b077, b078, b079, b080,
        b081, b082, b083, b084, b085, b086, b087, b088, b089, b090, b091, b092, b093, b094, b095, b096,
        b097, b098, b099, b100, b101, b102, b103, b104, b105, b106, b107, b108, b109, b110, b111, b112,
        b113, b114, b115, b116, b117, b118, b119, b120, b121, b122, b123, b124, b125, b126, b127, b128,
        b129, b130, b131, b132, b133, b134, b135, b136, b137, b138, b139, b140, b141, b142, b143, b144,
        b145, b146, b147, b148, b149, b150, b151, b152, b153, b154, b155, b156, b157, b158, b159, b160,
        b161, b162, b163, b164, b165, b166, b167, b168, b169, b170, b171, b172, b173, b174, b175, b176,
        b177, b178, b179, b180, b181, b182, b183, b184, b185, b186, b187, b188, b189, b190, b191, b192,
        b193, b194, b195, b196, b197, b198, b199, b200, b201, b202, b203, b204, b205, b206, b207, b208,
        b209, b210, b211, b212, b213, b214, b215, b216, b217, b218, b219, b220, b221, b222, b223, b224,
        b225, b226, b227, b228, b229, b230, b231, b232, b233, b234, b235, b236, b237, b238, b239, b240,
        b241, b242, b243, b244, b245, b246, b247, b248, b249, b250, b251, b252, b253, b254, b255, b256,
        b257, b258, b259, b260, b261, b262, b263, b264, b265, b266, b267, b268, b269, b270, b271, b272,
        b273, b274, b275, b276, b277, b278, b279, b280, b281, b282, b283, b284, b285, b286, b287, b288,
        b289, b290, b291, b292, b293, b294, b295, b296, b297, b298, b299, b300, b301, b302, b303, b304,
        b305, b306, b307, b308, b309, b310, b311, b312, b313, b314, b315, b316, b317, b318, b319, b320,
        b321, b322, b323, b324, b325, b326, b327, b328, b329, b330, b331, b332, b333, b334, b335, b336,
        b337, b338, b339, b340, b341, b342, b343, b344, b345, b346, b347, b348, b349, b350, b351, b352,
        b353, b354, b355, b356, b357, b358, b359, b360, b361, b362, b363, b364, b365, b366, b367, b368,
        b369, b370, b371, b372, b373, b374, b375, b376, b377, b378, b379, b380, b381, b382, b383, b384,
        b385, b386, b387, b388, b389, b390, b391, b392, b393, b394, b395, b396, b397, b398, b399, b400,
        b401, b402, b403, b404, b405, b406, b407, b408, b409, b410, b411, b412, b413, b414, b415, b416,
        b417, b418, b419, b420, b421, b422, b424, b425, b426, b427, b428, b429, b430, b431, b432, b433,
        b434, b435, b436, b437, b438,
        ;

        val rawValue: String get() = "R" + name.drop(1)
    }

    /** The whole failure as copyable JSON, if it has a trace or a geometry. */
    val diagnosticReport: String?
        get() {
            if (trace == null && geometry == null) return null
            val title = if (trace == null) "TAKUPOKE-PDF-GEOMETRY-1" else "TAKUPOKE-PDF-TRACE-1"
            return title + "\n" + Json.encodeToString(serializer(), this)
        }

    val userMessage: String
        get() = tr(
            when (code) {
                Code.unreadable -> "PDFを読み取れませんでした。"
                Code.unsupported -> "PDFを解析できませんでした。対応していない書式が含まれています。"
                Code.ambiguous -> "PDFの内容を確実に読み取れないため、解析を停止しました。"
                Code.limit -> "PDFの解析上限を超えています。"
                Code.cancelled -> "PDF解析を中止しました。"
                Code.storage -> "PDF解析結果を保存できませんでした。"
            },
        )
    val retentionMessage: String get() = tr("前回の正常な解析結果は保持しています。")

    val userCode: String?
        get() {
            val code = listOfNotNull(stage?.diagnosticCode, branch?.rawValue).joinToString(" / ")
            return when {
                page == null -> code.ifEmpty { null }
                code.isEmpty() -> tr("%lldページ目", page)
                else -> tr("%@（%lldページ目）", code, page)
            }
        }
    override val message: String get() = userCode?.let { tr("%@ エラーコード：%@", userMessage, it) } ?: userMessage

    internal object BranchSerializer : KSerializer<Branch> {
        private val values = Branch.entries.associateBy { it.rawValue }
        override val descriptor = PrimitiveSerialDescriptor("PDFParseError.Branch", PrimitiveKind.STRING)
        override fun serialize(encoder: Encoder, value: Branch) = encoder.encodeString(value.rawValue)
        override fun deserialize(decoder: Decoder): Branch =
            values[decoder.decodeString()] ?: throw SerializationException("Unknown PDF branch")
    }
}
