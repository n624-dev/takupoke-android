package jp.n624.takupoke.core.recovery

import java.util.concurrent.CancellationException
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFParseError.Stage

/** One bounded budget for everything that reads or checks a document. [check] throws when the work must stop. */
class RecoveryValidationWork(private val check: () -> Unit = {}) {
    private var count = 0L

    fun charge(amount: Int = 1) = charge(amount.toLong())

    fun charge(amount: Long) {
        if (amount < 0 || amount > maximum - count) throw overLimit()
        val old = count
        count += amount
        if (old == 0L || old / 128 != count / 128) check()
    }

    fun stopIfNeeded() = check()

    companion object {
        const val maximum = 32_000_000L
    }
}

/** Sources by ID, by cell in document order, and by position on each page. */
internal class RecoverySourceIndex(sources: List<RecoverySource>, private val work: RecoveryValidationWork) {
    /** Sorted by top edge, with the lowest bottom edge so far, so that a tall source is never skipped. */
    private class Page(val sources: List<RecoverySource>) {
        val bottoms = sources.runningFold(Double.NEGATIVE_INFINITY) { lowest, source -> maxOf(lowest, source.box.bottom) }.drop(1)
    }

    val byId: Map<String, RecoverySource>
    val order: Map<String, Int>
    private val byCell: Map<String, List<RecoverySource>>
    private val pages: Map<Int, Page>

    init {
        if (sources.size > 100_000) throw overLimit()
        sources.forEach { work.charge(RecoveryText.bytes(it.text) + it.id.length + it.cellId.length + 1) }
        byId = sources.associateBy { it.id }
        order = buildMap { sources.forEachIndexed { index, source -> if (source.id !in this) put(source.id, index) } }
        byCell = sources.groupBy { it.cellId }
        pages = sources.groupBy { it.page }.mapValues { (_, all) ->
            work.charge(all.size * (2L + (31 - all.size.countLeadingZeroBits())))
            Page(all.sortedBy { it.box.y })
        }
    }

    fun ofCell(id: String): List<RecoverySource> = byCell[id].orEmpty()

    /** The printed text of the sources, or null when one is missing. */
    fun original(ids: List<String>): String? {
        work.charge(ids.size)
        val text = StringBuilder()
        for (id in ids) {
            val source = byId[id] ?: return null
            work.charge(RecoveryText.bytes(source.text) + id.length + 1)
            text.append(source.text)
        }
        return text.toString()
    }

    /** Whether every source that intersects the box is accepted. */
    fun allInside(page: Int, box: RecoveryBox, accept: (RecoverySource) -> Boolean): Boolean {
        val entry = pages[page] ?: return true
        if (!box.valid) return false
        fun bound(end: Int, before: (Int) -> Boolean): Int {
            var low = 0
            var high = end
            while (low < high) {
                work.charge()
                val middle = low + (high - low) / 2
                if (before(middle)) low = middle + 1 else high = middle
            }
            return low
        }
        val end = bound(entry.sources.size) { entry.sources[it].box.y < box.bottom }
        for (index in bound(end) { entry.bottoms[it] <= box.y } until end) {
            work.charge()
            val source = entry.sources[index]
            if (source.box.overlapsColumns(box) && source.box.overlapsRows(box) && !accept(source)) return false
        }
        return true
    }
}

/** Why a recovery ended without a usable result. The texts never contain anything from the PDF. */
sealed interface RecoveryFailure {
    data object SourceNeedsAnalysis : RecoveryFailure
    data object SelectionChanged : RecoveryFailure
    data object OriginalRevalidation : RecoveryFailure
    data object Cancelled : RecoveryFailure
    data object SettingsDisabled : RecoveryFailure
    data object DifferentPeriod : RecoveryFailure
    data object ProcessingLimit : RecoveryFailure
    data class Unreadable(val stage: Stage?) : RecoveryFailure
    data class Unsupported(val stage: Stage?) : RecoveryFailure
    data class Ambiguous(val stage: Stage?) : RecoveryFailure

    /** The table is sound, but labels and rows do not decide the roles in a cell. Other platforms may ask further here. */
    data object RolesUnresolved : RecoveryFailure
    data object ResultUnverified : RecoveryFailure
    data object Storage : RecoveryFailure
    data object AdoptionTargetChanged : RecoveryFailure
    data object AdoptionCancelled : RecoveryFailure
    data object AdoptionStorageFailure : RecoveryFailure

    val canRetrySameInput: Boolean get() = this == AdoptionStorageFailure
    val canRestartRecovery: Boolean
        get() = this == SelectionChanged || this == OriginalRevalidation || this == Cancelled || this == AdoptionTargetChanged

    val message: String
        get() = when (this) {
            SourceNeedsAnalysis ->
                tr("最新の通常解析の失敗を確認できませんでした。この画面を閉じ、資料の解析画面で再解析してから復旧を開始してください。")
            SelectionChanged -> tr("資料の選択や保存状態が変わりました。元のPDFから再試行してください。")
            OriginalRevalidation -> tr("元のPDFを再確認できませんでした。")
            Cancelled -> tr("復旧を中止しました。")
            SettingsDisabled -> tr("復旧はOFFです。")
            DifferentPeriod -> tr("PDFの年度・学期とアプリの対象期間が一致しません。対象期間の資料を確認してください。")
            ProcessingLimit -> tr("資料の読み取りが処理上限を超えました。元のPDFを確認してください。")
            is Unreadable ->
                if (stage == null) tr("PDFを読み取れませんでした。元のPDFを確認してください。")
                else tr("PDFを読み取れませんでした。確認できなかった箇所は%@です。元のPDFを確認してください。", stage.userLabel)
            is Unsupported ->
                if (stage == null) tr("対応していないPDFの構造です。元のPDFを確認してください。")
                else tr("対応していないPDFの構造です。確認できなかった箇所は%@です。元のPDFを確認してください。", stage.userLabel)
            is Ambiguous ->
                if (stage == null) tr("資料の内容と位置を安全に確認できませんでした。")
                else tr("資料の内容と位置を安全に確認できませんでした。確認できなかった箇所は%@です。", stage.userLabel)
            RolesUnresolved ->
                tr("授業欄の見出しと行の位置だけでは、科目・教員・教室を確定できませんでした。元のPDFを確認してください。")
            ResultUnverified -> tr("原文に基づいて結果を確認できませんでした。")
            Storage -> tr("端末に保存された元のPDFを確認できませんでした。資料の解析画面で状態を確認してください。")
            AdoptionTargetChanged -> tr("資料の選択や保存状態が変わったため採用できませんでした。元のPDFから再試行してください。")
            AdoptionCancelled -> tr("採用を中止しました。")
            AdoptionStorageFailure -> tr("復旧結果を保存できませんでした。確認済みの内容を保持しています。もう一度採用をお試しください。")
        }

    companion object {
        fun of(error: Throwable): RecoveryFailure = when (error) {
            is RecoveryException -> error.failure
            is CancellationException -> Cancelled
            is PDFParseError -> when (error.code) {
                PDFParseError.Code.unreadable -> Unreadable(error.stage)
                PDFParseError.Code.unsupported -> Unsupported(error.stage)
                PDFParseError.Code.ambiguous -> Ambiguous(error.stage)
                PDFParseError.Code.limit -> ProcessingLimit
                PDFParseError.Code.cancelled -> Cancelled
                PDFParseError.Code.storage -> Storage
            }
            else -> Unreadable(null)
        }

        fun ofValidation(codes: List<String>): RecoveryFailure =
            if (codes.any { it == "inputLimit" || it == "sourceLimit" || it == "fieldLimit" }) ProcessingLimit else ResultUnverified
    }
}

class RecoveryException(val failure: RecoveryFailure) : Exception(failure.message)

/** Takes the lessons out of a proven table. Nothing but the printed rows and labels decides a role. */
object RecoveryRules {
    /** Null when the printed evidence does not give every lesson of the cell. */
    internal fun recover(cell: RecoveryCell, index: RecoverySourceIndex, work: RecoveryValidationWork): RecoveredCell? {
        if (cell.confirmedEmpty) return RecoveredCell(cell.id, RecoveryValueState.empty, emptyList())
        work.charge(cell.sourceIds.size + 1)
        if (cell.parallelCount !in 1..4) return null
        val bindings = if (cell.bindingMode == RecoveryBindingMode.fixed) cell.lessonBindings else assign(cell, index, work)
        if (bindings == null || bindings.size != cell.parallelCount) return null
        val lessons = bindings.map { binding ->
            fun field(role: RecoveryRole): RecoveryField? {
                val ids = binding.ids(role)
                if (ids.isNotEmpty()) return index.original(ids)?.let { RecoveryField(RecoveryValueState.present, it, ids) }
                if (role == RecoveryRole.subject || role.name !in cell.blankFields) return null
                return RecoveryField(RecoveryValueState.empty, "", emptyList())
            }
            RecoveryLesson(
                subject = field(RecoveryRole.subject) ?: return null,
                teacher = field(RecoveryRole.teacher) ?: return null,
                room = field(RecoveryRole.room) ?: return null,
                dateEvidence = cell.dayHeaderIds,
                periodEvidence = cell.periodHeaderIds,
            )
        }
        return RecoveredCell(cell.id, RecoveryValueState.present, lessons)
    }

    /** Every row belongs to exactly one printed label's area. */
    private fun assign(cell: RecoveryCell, index: RecoverySourceIndex, work: RecoveryValidationWork): List<RecoveryLessonBinding>? {
        val labels = cell.roleScopes.flatMap { it.labelSourceIds }.toSet()
        val body = index.ofCell(cell.id).filter { it.id !in labels }
        work.charge(body.size * (cell.roleScopes.size + 1))
        if (cell.roleScopes.size != cell.parallelCount * 3) return null
        if (body.any { source -> cell.roleScopes.count { it.page == source.page && it.box.contains(source.box) } != 1 }) return null
        return (0 until cell.parallelCount).map { lesson ->
            fun ids(role: RecoveryRole): List<String>? {
                val scope = cell.roleScopes.singleOrNull { it.lessonIndex == lesson && it.role == role } ?: return null
                val ids = body.filter { scope.box.contains(it.box) }.map { it.id }
                return ids.takeIf { it.isNotEmpty() || role != RecoveryRole.subject && scope.emptyVerified }
            }
            RecoveryLessonBinding(
                subject = ids(RecoveryRole.subject) ?: return null,
                teacher = ids(RecoveryRole.teacher) ?: return null,
                room = ids(RecoveryRole.room) ?: return null,
            )
        }
    }
}

object RecoveryEngine {
    /** Reads pages the normal parser refused and proves the result, or throws. Nothing is saved here. */
    fun recover(
        pages: List<PDFPageLayout>,
        kind: RecoveryDocumentKind,
        hash: String,
        check: () -> Unit = {},
    ): Pair<RecoveryDocument, RecoveryResult> {
        val document = RecoveryDocumentBuilder.build(pages, kind, hash, check)
        return document to run(document, check)
    }

    fun run(document: RecoveryDocument, check: () -> Unit = {}): RecoveryResult {
        val work = RecoveryValidationWork(check)
        val index = RecoverySourceIndex(document.sources, work)
        val cells = document.cells.map {
            RecoveryRules.recover(it, index, work) ?: throw RecoveryException(RecoveryFailure.RolesUnresolved)
        }
        val result = RecoveryResult(
            document.pdfHash, document.kind, document.schoolYear, document.term, cells, RecoveryValidator.metadata,
        )
        val validation = RecoveryValidator.validate(document, result, work)
        if (!validation.canAdopt) throw RecoveryException(RecoveryFailure.ofValidation(validation.errors))
        return result
    }
}
