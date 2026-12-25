package jp.n624.takupoke.core.changes

import jp.n624.takupoke.core.l10n.tr
import kotlinx.serialization.Serializable

@Serializable
data class ChangeParseError(
    val code: Code,
    val row: Int? = null,
    val printedWeekday: String? = null,
    val calculatedWeekday: String? = null,
    val column: Int? = null,
    val competingColumn: Int? = null,
    val unresolvedScope: ChangeUnresolvedTargets.Scope? = null,
) : Exception() {
    /** The names are stored; do not rename them. */
    enum class Code {
        invalidArchive, limit, invalidXML, missingSheet, unsupported, headers,
        date, defaultYear, year, classes, unknownAll, empty, cancelled, storage, staleConfirmation,
        formula, formulaCache, weekdayMismatch, weekdayOnly, mergedCells, dateSystem, cellType, conflictingColumns,
    }

    val canCorrectWeekday: Boolean
        get() = code == Code.weekdayMismatch && printedWeekday?.let(ChangeNormalizer::knownWeekday) == true && calculatedWeekday != null

    val permitsPreview: Boolean
        get() = code == Code.formulaCache || code == Code.weekdayMismatch || code == Code.weekdayOnly

    override val message: String get() = errorDescription

    val errorDescription: String
        get() = if (row == null) detail else tr("%lld行目：%@", row, detail)

    private val detail: String
        get() = when (code) {
            Code.invalidArchive -> tr("XLSXの構造を読み取れません。破損・暗号化されたファイルは解析できません。")
            Code.limit -> tr("ファイルが解析可能なサイズ・行数・件数の上限を超えています。")
            Code.invalidXML -> tr("XLSX内の表の構造が不正です。")
            Code.missingSheet -> tr("「時間割変更」シートが見つからないか、重複しています。")
            Code.unsupported -> tr("このXLSXには未対応の構造や外部参照が含まれています。")
            Code.formula -> tr("見出し、または曜日以外の列に数式があります。この箇所の数式は解析できません。")
            Code.formulaCache -> tr("曜日の計算結果が保存されていません。内容を確認して修正できます。")
            Code.weekdayMismatch -> tr("曜日と月日が一致しないか、曜日の表記を確認できません。内容を確認して修正できます。")
            Code.weekdayOnly -> tr("曜日以外の値がない行があります。内容を確認して、その行を除外できます。")
            Code.mergedCells -> tr("見出しや表の行に結合セルがあります。結合された値は推測して補えません。")
            Code.dateSystem -> tr("ブックの日付システムを確認できません。")
            Code.cellType -> tr("表に未対応のセル形式やExcelのエラー値があります。")
            Code.headers -> tr("必要な見出し（学 年・学科・クラス・月日）がないか、見出しが重複しています。")
            Code.date -> tr("日付を確定できません。年なし日付の場合は補完する年を指定してください。")
            Code.defaultYear -> tr("西暦1900〜9998の学校年度を入力してください。")
            Code.year -> tr("学年の指定を読み取れません。")
            Code.classes -> tr("クラスの指定を読み取れません。")
            Code.unknownAll ->
                if (unresolvedScope != null) tr("「全」の一部または全部を確認してください。%@。", unresolvedScope.label)
                else tr("「全」の対象クラスを確認し、この行に入力してください。")
            Code.conflictingColumns -> tr("同じ項目の列に異なる値があります。元の記載を確認し、使う値を入力してください。")
            Code.empty -> tr("時間割変更の行がありません。空の結果では前回の解析結果を置き換えません。")
            Code.cancelled -> tr("解析を中止しました。")
            Code.staleConfirmation -> tr("資料・補完年度・確認内容が変わりました。現在の資料を解析して、内容を確認し直してください。")
            Code.storage -> tr("解析結果を保存できません。")
        }
}
