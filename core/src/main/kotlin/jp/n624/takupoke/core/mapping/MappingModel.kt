package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.common.DocumentStore
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.DistributedRevisionConfirmation.Installation
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.special.TimetableLessonNames
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Name data (名称データ). */
class MappingModel(
    documents: DocumentStore,
    private val scope: CoroutineScope,
    network: HttpNetwork,
    private val baseURL: String = API_BASE_URL,
    storage: CoroutineDispatcher = Dispatchers.IO,
) : DistributedDataModel<SavedMapping>(documents, scope, network, "mapping", SavedMapping.serializer(), storage) {
    private var checkedAtStartup = false

    override val readWarning get() = tr("保存した名称データを読み込めません。学校アカウントで取得し直してください。")
    override val currentMessage get() = tr("名称データは最新です。")
    override val updatedMessage get() = tr("名称データを更新しました。")

    override fun installation(value: SavedMapping) = Installation(value.revision, value.fetchedAt)

    override fun validate(value: SavedMapping) {
        if (!MappingPackage.validRevision(value.revision)) throw MappingError.InvalidPackage()
        MappingPackage.validate(value.rules, value.schemaVersion)
    }

    override suspend fun fetchRevision(installed: String?, network: HttpNetwork) =
        MappingService(network, baseURL).checkRevision(installed)

    override suspend fun fetch(token: String, revision: String, network: HttpNetwork) =
        MappingService(network, baseURL).download(token, revision)

    override fun storageError() = MappingError.Storage()

    override fun description(error: Throwable, checkingRevision: Boolean): String =
        (error as? MappingError ?: MappingError.Unavailable()).message

    /** A failed check always has the same text. */
    override fun cause(error: Throwable, checkingRevision: Boolean): String =
        if (checkingRevision) tr("名称データの更新を確認できませんでした。") else super.cause(error, checkingRevision)

    override fun failureMessage(text: String): String =
        if (current == null) text else tr("%@保存済みの対応表を使用します。", text)

    /** Once per start, after the saved data was read. */
    fun checkAtStartup() {
        if (!state.value.ready || checkedAtStartup || busy) return
        checkedAtStartup = true
        scope.launch { check() }
    }

    override fun resetForRetention() {
        super.resetForRetention()
        checkedAtStartup = false
    }

    fun names(lesson: PDFLesson): TimetableLessonNames = current?.rules?.applying(lesson.names, lesson.className) ?: lesson.names

    fun names(change: ScheduleChange): ChangePresentation = current?.rules?.presenting(change) ?: ChangePresentation.source(change)
}
