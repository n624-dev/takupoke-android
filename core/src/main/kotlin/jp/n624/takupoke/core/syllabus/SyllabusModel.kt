package jp.n624.takupoke.core.syllabus

import jp.n624.takupoke.core.common.DocumentStore
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.API_BASE_URL
import jp.n624.takupoke.core.mapping.DistributedDataModel
import jp.n624.takupoke.core.mapping.DistributedRevisionConfirmation.Installation
import jp.n624.takupoke.core.mapping.MappingError
import jp.n624.takupoke.core.mapping.MappingPackage
import jp.n624.takupoke.core.mapping.MappingRevisionResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

class SyllabusModel(
    documents: DocumentStore,
    scope: CoroutineScope,
    network: HttpNetwork,
    storage: CoroutineDispatcher = Dispatchers.IO,
    private val baseURL: String = API_BASE_URL,
) : DistributedDataModel<SavedSyllabus>(documents, scope, network, "syllabus", SavedSyllabus.serializer(), storage) {
    /** Also shown in a lesson's details: unreadable data is not the same as data never downloaded. */
    override val readWarning get() = tr("保存済みのシラバスの科目データを読み込めませんでした。学校アカウントで取得し直してください。")
    override val currentMessage get() = tr("シラバスの科目データは最新です。")
    override val updatedMessage get() = tr("シラバスの科目データを更新しました。")

    override fun installation(value: SavedSyllabus) = Installation(value.revision, value.fetchedAt)
    override fun storageError() = SyllabusError(SyllabusError.Code.storage)

    override fun validate(value: SavedSyllabus) {
        if (!MappingPackage.validRevision(value.revision)) throw SyllabusError(SyllabusError.Code.storage)
        value.data.validated()
    }

    override suspend fun fetchRevision(installed: String?, network: HttpNetwork): MappingRevisionResult =
        SyllabusService(network, baseURL).revision(installed)

    override suspend fun fetch(token: String, revision: String, network: HttpNetwork): SavedSyllabus =
        SyllabusService(network, baseURL).download(token, revision)

    override fun description(error: Throwable, checkingRevision: Boolean): String =
        (error as? MappingError)?.authenticationFailureDescription
            ?: (error as? SyllabusError)?.localizedDescription
            ?: if (checkingRevision) tr("シラバスの科目データの更新を確認できませんでした。")
            else SyllabusError(SyllabusError.Code.unavailable).localizedDescription
}
