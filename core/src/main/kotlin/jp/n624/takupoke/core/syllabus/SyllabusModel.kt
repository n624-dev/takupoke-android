package jp.n624.takupoke.core.syllabus

import jp.n624.takupoke.core.common.DocumentStore
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.API_BASE_URL
import jp.n624.takupoke.core.mapping.DistributedRevisionConfirmation.Installation
import jp.n624.takupoke.core.mapping.MappingRevisionResult
import jp.n624.takupoke.core.mapping.PublicDataModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

class SyllabusModel(
    documents: DocumentStore,
    scope: CoroutineScope,
    network: HttpNetwork,
    storage: CoroutineDispatcher = Dispatchers.IO,
    baseURL: String = API_BASE_URL,
    now: () -> Double = { System.nanoTime() / 1e9 },
) : PublicDataModel<SavedSyllabus>(
    documents, scope, storage, "syllabus", SavedSyllabus.serializer(), SyllabusData.maximumBytes + 64 * 1024, now,
) {
    private val service = SyllabusService(network, baseURL)
    override val readWarning get() = tr("保存済みのシラバスの科目データを読み込めませんでした。自動で取得し直します。")
    override val currentMessage get() = tr("シラバスの科目データは最新です。")
    override val updatedMessage get() = tr("シラバスの科目データを更新しました。")

    override fun obsolete(bytes: ByteArray) = runCatching {
        Json.parseToJsonElement(bytes.decodeToString()).jsonObject["data"]?.jsonObject?.get("schemaVersion").toString() == "1"
    }.getOrDefault(false)

    override fun installation(value: SavedSyllabus) = Installation(value.revision, value.fetchedAt)
    override fun storageError() = SyllabusError(SyllabusError.Code.storage)

    override fun validate(value: SavedSyllabus) {
        if (!MappingRevisionResult.isValidRevision(value.revision)) throw storageError()
        value.data.validated()
    }

    override suspend fun revision(installed: String) = service.revision(installed)
    override suspend fun download(expected: String?) = service.download(expected)
    override fun description(error: Throwable) =
        (error as? SyllabusError ?: SyllabusError(SyllabusError.Code.unavailable)).localizedDescription
}
