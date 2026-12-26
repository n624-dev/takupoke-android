package jp.n624.takupoke.core.materials

import java.io.IOException
import jp.n624.takupoke.core.l10n.tr

/** A result that cannot be stored must not be reported as a file that cannot be read. */
internal inline fun storing(failure: () -> Exception = { MaterialError(MaterialError.Code.invalidState) }, block: () -> Unit) {
    try {
        block()
    } catch (_: IOException) {
        throw failure()
    }
}

/** An acquisition failure. The Japanese key stays stable for diagnostics and stored attempts. */
class MaterialError(val code: Code, cause: Throwable? = null) : Exception(code.diagnosticMessage, cause) {
    enum class Code(val diagnosticMessage: String) {
        unavailable("取得できませんでした。端末のファイルアプリで対象のファイルを開けるか確認し、必要なら選び直してください。前回のファイルは保持しています。"),
        invalidFile("指定した種類のPDFまたはXLSXを選んでください。空のファイルや形式が異なるファイルは取得できません。"),
        tooLarge("1ファイル50 MiBまで取得できます。前回のファイルは保持しています。"),
        invalidState("端末内の保存情報を読み取れません。既存データを保護するため更新を停止しました。"),
        cancelled("取得を中止しました。前回のファイルは保持しています。"),
        accessExpired("ファイルへのアクセス許可を確認できません。ファイルを選び直してください。前回のファイルは保持しています。"),
        bookmarkFailed(
            "ファイルは読み取れましたが、次回のアクセス情報を保存できませんでした。前回のファイルは保持しています。ファイルを選び直してください。",
        ),
        bookmarkUnresolved("保存したファイルの場所を確認できません。ファイルを選び直してください。前回のファイルは保持しています。"),
        providerReadFailed(
            "ファイルの内容を取得できませんでした。OneDriveの通信状態を確認してください。続く場合は端末のファイルアプリで一度開いてから選び直してください。前回のファイルは保持しています。",
        );

        val localizedDescription: String get() = tr(diagnosticMessage)
    }

    val diagnosticMessage: String get() = code.diagnosticMessage
    val localizedDescription: String get() = code.localizedDescription

    override fun equals(other: Any?): Boolean = other is MaterialError && other.code == code
    override fun hashCode(): Int = code.hashCode()

    companion object {
        fun knownDiagnostic(message: String): Code? = Code.entries.firstOrNull { it.diagnosticMessage == message }
        fun userMessage(forLegacyFailure: String): String =
            (knownDiagnostic(forLegacyFailure) ?: Code.unavailable).localizedDescription
    }
}
