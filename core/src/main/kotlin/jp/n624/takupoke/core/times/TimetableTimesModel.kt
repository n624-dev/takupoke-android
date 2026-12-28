package jp.n624.takupoke.core.times

import jp.n624.takupoke.core.common.DocumentStore
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.API_BASE_URL
import jp.n624.takupoke.core.mapping.AccountDataSource
import jp.n624.takupoke.core.mapping.DistributedDataModel
import jp.n624.takupoke.core.mapping.DistributedRevisionConfirmation.Installation
import jp.n624.takupoke.core.mapping.MappingError
import jp.n624.takupoke.core.mapping.MappingRevisionResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/** Lesson times (授業時刻). */
class TimetableTimesModel(
    documents: DocumentStore,
    scope: CoroutineScope,
    network: HttpNetwork,
    private val baseURL: String = API_BASE_URL,
    storage: CoroutineDispatcher = Dispatchers.IO,
) : DistributedDataModel<SavedTimetableTimes>(
    documents, scope, network, "times", SavedTimetableTimes.serializer(), storage,
), AccountDataSource {
    override val readWarning get() = tr("保存済みの授業時刻を読み込めませんでした。学校アカウントで取得し直してください。")
    override val currentMessage get() = tr("授業時刻は最新です。")
    override val updatedMessage get() = tr("授業時刻を更新しました。")

    override fun installation(value: SavedTimetableTimes) = Installation(value.revision, value.fetchedAt)

    override fun validate(value: SavedTimetableTimes) {
        if (!MappingRevisionResult.isValidRevision(value.revision)) throw TimetableTimesError.Storage()
        value.data.validated()
    }

    override suspend fun fetchRevision(installed: String?, network: HttpNetwork) =
        TimetableTimesService(network, baseURL).revision(installed)

    override suspend fun fetch(token: String, revision: String, network: HttpNetwork) =
        TimetableTimesService(network, baseURL).download(token, revision)

    override fun storageError() = TimetableTimesError.Storage()

    override fun description(error: Throwable, checkingRevision: Boolean): String =
        (error as? MappingError)?.authenticationFailureDescription
            ?: (error as? TimetableTimesError)?.message
            ?: if (checkingRevision) tr("授業時刻の更新を確認できませんでした。") else TimetableTimesError.Unavailable().message
}
