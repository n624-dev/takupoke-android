package jp.n624.takupoke.core.links

import jp.n624.takupoke.core.common.BoundedHTTPResponse
import jp.n624.takupoke.core.common.DocumentStore
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.PreferenceStore
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.API_BASE_URL
import jp.n624.takupoke.core.mapping.DistributedDataModel
import jp.n624.takupoke.core.mapping.DistributedRevisionConfirmation.Installation
import jp.n624.takupoke.core.mapping.MappingError
import jp.n624.takupoke.core.mapping.MappingPackage
import jp.n624.takupoke.core.mapping.MappingRevisionResult
import jp.n624.takupoke.core.mapping.MappingService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/** The user's own favourites, hidden links and colours; [ready] is false while they cannot be read. */
data class LinkPreferencesState(
    val preferences: LinkPreferences = LinkPreferences(),
    val ready: Boolean = true,
    val error: String? = null,
) {
    fun isFavorite(id: String) = id in preferences.favoriteIDs
    fun isHidden(id: String) = id in preferences.hiddenIDs

    /** A saved colour this version does not know falls back to the published one. */
    fun color(item: LinkItem): String =
        preferences.colorOverrides[item.id]?.takeIf { it in LinksPayload.colors } ?: item.displayColor

    fun visibleFavorites(saved: SavedLinks?): List<LinkItem> = saved?.payload?.categories.orEmpty()
        .flatMap { it.buttons }.filter { it.visible && !isHidden(it.id) && isFavorite(it.id) }

    fun visibleRecommendations(saved: SavedLinks?): List<LinkItem> =
        saved?.payload?.recommendations(preferences.hiddenIDs).orEmpty()
}

/** The distributed links list with the user's settings for it. Use it on the thread of [scope]. */
class LinksModel(
    documents: DocumentStore,
    preferences: PreferenceStore,
    scope: CoroutineScope,
    network: HttpNetwork,
    storage: CoroutineDispatcher = Dispatchers.IO,
    private val baseURL: String = API_BASE_URL,
    private val searchDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : DistributedDataModel<SavedLinks>(documents, scope, network, "links", SavedLinks.serializer(), storage) {
    private val preferencesStore = LinkPreferencesStore(preferences)
    private val mutablePreferences = MutableStateFlow(LinkPreferencesState())
    val preferences: StateFlow<LinkPreferencesState> = mutablePreferences.asStateFlow()

    init {
        reloadPreferences()
    }

    override val readWarning get() = tr("保存済みの一覧を読み込めませんでした。更新を試してください。")
    override val currentMessage get() = tr("一覧は最新です。")
    override val updatedMessage get() = tr("一覧を更新しました。")
    override val openFailureMessage get() = tr("一覧の保存先を開けませんでした。再試行してください。")
    override val updateAvailableMessage
        get() = if (current == null) {
            tr("認証して一覧を取得してください。学内ネットワークではMicrosoft認証を省略できます。")
        } else {
            tr("一覧に更新があります。")
        }

    override fun installation(value: SavedLinks) = Installation(value.revision, value.checkedAt)
    override fun storageError() = LinksError(LinksError.Code.storage)

    override fun validate(value: SavedLinks) {
        value.validated()
    }

    override suspend fun fetchRevision(installed: String?, network: HttpNetwork): MappingRevisionResult =
        MappingService(network, baseURL).checkRevision(installed, "links-revision")

    override suspend fun fetch(token: String, revision: String, network: HttpNetwork): SavedLinks {
        val request = HttpRequest(
            "$baseURL/links", mapOf("Authorization" to "Bearer $token", "Accept" to "application/json"),
        )
        val response = BoundedHTTPResponse.read(request, network, LinksPayload.maximumBytes)
        if (response.statusCode == 401 || response.statusCode == 403) throw MappingError.Authentication()
        if (response.statusCode != 200) throw LinksError(LinksError.Code.unavailable)
        val received = response.header("X-Links-Revision")
        if (received == null || !MappingPackage.validRevision(received)) throw LinksError(LinksError.Code.invalidResponse)
        if (received != revision) throw MappingError.ChangedDuringDownload()
        // Up to 3 MB of JSON: not on the main thread.
        return withContext(Dispatchers.Default) {
            LinksResponse.decode(200, response.body, response.header("ETag"), null).copy(revision = revision)
        }
    }

    override fun description(error: Throwable, checkingRevision: Boolean): String =
        (error as? MappingError)?.authenticationFailureDescription
            ?: if (error is MappingError.ChangedDuringDownload) tr("取得中に一覧が更新されました。もう一度お試しください。")
            else (error as? LinksError ?: LinksError(LinksError.Code.unavailable)).localizedDescription

    override fun failureMessage(text: String): String =
        if (current == null) text else tr("%@ 保存済みの一覧を表示しています。", text)

    override fun loadIfNeeded() {
        if (!preferences.value.ready) reloadPreferences()
        super.loadIfNeeded()
    }

    /** Checks the public revision, at most every five minutes unless [force]. */
    suspend fun refresh(force: Boolean = false) {
        try {
            revision(force)
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (error !is CancellationException) report(error)
        }
    }

    /** Null while there is no list, and for an empty query. */
    suspend fun search(normalizedQuery: String, excluding: Set<String>): List<LinkSearch.Hit>? {
        val saved = current ?: return null
        if (normalizedQuery.isEmpty()) return null
        val prepared = saved.searchIndex
        val (search, hits) = withContext(searchDispatcher) {
            val search = prepared ?: LinkSearch.Index(saved.payload.categories) { ensureActive() }
            search to search.search(normalizedQuery, excluding) { ensureActive() }
        }
        if (current !== saved) return null
        saved.searchIndex = search
        return hits
    }

    fun reloadPreferences() {
        mutablePreferences.value = try {
            LinkPreferencesState(preferencesStore.load())
        } catch (_: Exception) {
            val recovered = runCatching { preferencesStore.recoverReadableValues() }.getOrNull()
            if (recovered != null) {
                LinkPreferencesState(recovered, error = tr("読み取れた一覧設定を引き継ぎ、元の設定を端末に保全しました。"))
            } else {
                LinkPreferencesState(
                    mutablePreferences.value.preferences, ready = false,
                    error = tr("一覧の設定を読み込めませんでした。保存済みの設定は変更していません。"),
                )
            }
        }
    }

    fun toggleFavorite(id: String) = changePreferences {
        it.copy(favoriteIDs = if (id in it.favoriteIDs) it.favoriteIDs - id else it.favoriteIDs + id)
    }

    fun hide(id: String) = changePreferences { it.copy(hiddenIDs = it.hiddenIDs + id) }
    fun restore(id: String) = changePreferences { it.copy(hiddenIDs = it.hiddenIDs - id) }

    /** Null returns to the published colour. */
    fun setColor(color: String?, id: String) = changePreferences {
        val others = it.colorOverrides - id
        it.copy(colorOverrides = if (color != null && color in LinksPayload.colors) others + (id to color) else others)
    }

    private fun changePreferences(edit: (LinkPreferences) -> LinkPreferences) {
        if (!preferences.value.ready) return
        val draft = edit(preferences.value.preferences)
        try {
            preferencesStore.save(draft)
            mutablePreferences.value = LinkPreferencesState(draft)
        } catch (_: Exception) {
            mutablePreferences.update {
                it.copy(error = tr("一覧の設定を保存できませんでした。保存済みの設定は変更していません。"))
            }
        }
    }
}
