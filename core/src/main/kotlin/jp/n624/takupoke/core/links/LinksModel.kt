package jp.n624.takupoke.core.links

import jp.n624.takupoke.core.common.BoundedHTTPResponse
import jp.n624.takupoke.core.common.DocumentStore
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.PreferenceStore
import jp.n624.takupoke.core.common.read
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.API_BASE_URL
import jp.n624.takupoke.core.mapping.DistributedDataState
import jp.n624.takupoke.core.mapping.DistributedRevisionConfirmation.Installation
import jp.n624.takupoke.core.mapping.MappingError
import jp.n624.takupoke.core.mapping.MappingRevisionResult
import jp.n624.takupoke.core.mapping.MappingService
import jp.n624.takupoke.core.mapping.PublicDataModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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

class LinksFeed internal constructor(
    val access: LinkAccess,
    documents: DocumentStore,
    scope: CoroutineScope,
    storage: CoroutineDispatcher,
    private val network: HttpNetwork,
    private val baseURL: String,
    now: () -> Double,
    changed: () -> Unit,
) : PublicDataModel<SavedLinks>(
    documents, scope, storage, "links/$access", SavedLinks.serializer(), LinksPayload.maximumBytes + 100_000, now, changed,
) {
    private val path = "v2/links/$access"
    override val openFailureMessage get() = tr("一覧の保存先を開けませんでした。再試行してください。")
    override val readWarning get() = tr("保存済みの一覧を読み込めませんでした。更新を試してください。")
    override val currentMessage get() = tr("一覧は最新です。")
    override val updatedMessage get() = tr("一覧を更新しました。")
    override fun installation(value: SavedLinks) = Installation(value.revision, value.checkedAt)
    override fun storageError() = LinksError(LinksError.Code.storage)

    override fun validate(value: SavedLinks) {
        if (value.validated().payload.access != access || value.revision?.let { !MappingRevisionResult.isValidRevision(it) } == true) {
            throw LinksError(LinksError.Code.invalidResponse)
        }
    }

    override suspend fun revision(installed: String): MappingRevisionResult =
        MappingService(network, baseURL).checkRevision(installed, "$path/revision", LinksResponse.refusalMaximum) { status, data ->
            LinksResponse.failure(access, status, data)
        }

    public override suspend fun download(expected: String?): SavedLinks {
        val request = HttpRequest("$baseURL/$path", mapOf("Accept" to "application/json"), refusalMaximum = LinksResponse.refusalMaximum)
        val response = BoundedHTTPResponse.read(request, network, LinksPayload.maximumBytes)
        if (response.statusCode != 200) throw LinksResponse.failure(access, response.statusCode, response.body)
        val received = response.header("X-Links-Revision")
        if (received == null || !MappingRevisionResult.isValidRevision(received)) throw LinksError(LinksError.Code.invalidResponse)
        if (expected != null && received != expected) throw MappingError.ChangedDuringDownload()
        return withContext(Dispatchers.Default) {
            LinksResponse.decode(200, response.body, response.header("ETag"), null).copy(revision = received).also(::validate)
        }
    }

    override fun outsideSchool(error: Throwable) = (error as? LinksError)?.code == LinksError.Code.outsideSchoolNetwork

    override fun description(error: Throwable) =
        if (error is MappingError.ChangedDuringDownload) tr("取得中に一覧が更新されました。もう一度お試しください。")
        else (error as? LinksError ?: LinksError(LinksError.Code.unavailable)).localizedDescription

    override fun failureMessage(text: String) =
        if (current == null) text else tr("%@ 保存済みの一覧を表示しています。", text)
}

/** All consumers use the same merged snapshot. Only the individual feeds are persisted. */
class LinksModel(
    private val documents: DocumentStore,
    preferences: PreferenceStore,
    private val scope: CoroutineScope,
    network: HttpNetwork,
    private val storage: CoroutineDispatcher = Dispatchers.IO,
    baseURL: String = API_BASE_URL,
    private val searchDispatcher: CoroutineDispatcher = Dispatchers.Default,
    now: () -> Double = { System.nanoTime() / 1e9 },
) {
    val feeds = LinkAccess.entries.associateWith { LinksFeed(it, documents, scope, storage, network, baseURL, now, ::publish) }
    private val mutableState = MutableStateFlow(DistributedDataState<SavedLinks>())
    val state = mutableState.asStateFlow()
    val current get() = state.value.current
    private var legacy: SavedLinks? = null
    private var legacyWarning: String? = null
    private var loaded = false
    private var loading: Job? = null
    @Volatile private var generation: Any? = Any()
    private var displayed = emptyList<SavedLinks>()
    val needsSchoolNetwork: Boolean
        get() = feeds.getValue(LinkAccess.campus).let { it.outsideSchoolNetwork && it.current == null && legacy == null }

    val campusUnavailable: Boolean
        get() = feeds.getValue(LinkAccess.campus).let { it.state.value.failed && it.current == null && legacy == null }

    private val preferencesStore = LinkPreferencesStore(preferences)
    private val mutablePreferences = MutableStateFlow(LinkPreferencesState())
    val preferences: StateFlow<LinkPreferencesState> = mutablePreferences.asStateFlow()

    init {
        reloadPreferences()
    }

    private fun publish() {
        val publicList = feeds.getValue(LinkAccess.public).state.value
        val campus = feeds.getValue(LinkAccess.campus).state.value
        val complete = publicList.current != null && campus.current != null
        val lists = listOfNotNull(publicList.current, campus.current, legacy.takeUnless { complete })
        val merged = if (displayed == lists) current else {
            displayed = lists
            lists.firstOrNull()?.let { first ->
                first.copy(payload = first.payload.copy(categories = LinksPayload.merged(lists.map { it.payload })))
            }
        }
        val warning = legacyWarning.takeIf { lists.isEmpty() }
        mutableState.value = DistributedDataState(
            current = merged, ready = loaded && publicList.ready && campus.ready,
            // The account and status summaries reflect the list that can be checked anywhere.
            busy = publicList.busy || campus.busy, failed = warning != null || publicList.failed,
            message = warning ?: publicList.message?.takeIf { publicList.failed },
            revisionConfirmation = publicList.revisionConfirmation,
        )
    }

    fun loadIfNeeded() {
        val owner = generation ?: return
        if (!preferences.value.ready) reloadPreferences()
        feeds.values.forEach { it.loadIfNeeded() }
        if (loaded || loading?.isActive == true) return
        loading = scope.launch {
            val result = runCatching {
                withContext(storage) {
                    documents.read("links/saved", SavedLinks.serializer())?.validated()?.also { require(it.payload.access == null) }
                }
            }
            if (generation !== owner) return@launch
            legacy = result.getOrNull()
            legacyWarning = if (result.isFailure) tr("保存済みの一覧を読み込めませんでした。更新を試してください。") else null
            loaded = true
            publish()
        }
    }

    suspend fun waitForLoad() {
        loading?.join()
        feeds.values.forEach { it.waitForLoad() }
    }

    suspend fun refresh(force: Boolean = false) = withContext(scope.coroutineContext.minusKey(Job)) {
        val owner = generation ?: return@withContext
        loadIfNeeded()
        waitForLoad()
        if (owner !== generation) return@withContext
        coroutineScope {
            feeds.values.forEach { feed -> launch { if (owner === generation) feed.refresh(force) } }
        }
        if (owner === generation && feeds.values.all { it.current != null } && (legacy != null || legacyWarning != null)) {
            val removed = withContext(storage) {
                runCatching {
                    documents.transaction {
                        if (owner !== generation) return@transaction
                        documents.remove("links/saved")
                        documents.remove("links/revision-check")
                    }
                }.isSuccess
            }
            if (owner === generation && removed) {
                legacy = null
                legacyWarning = null
                publish()
            }
        }
    }

    fun resetForRetention() {
        generation = null
        loading?.cancel()
        loading = null
        loaded = false
        legacy = null
        legacyWarning = null
        feeds.values.forEach { it.resetForRetention() }
    }

    fun resumeAfterRetention() {
        if (generation == null) generation = Any()
        feeds.values.forEach { it.resumeAfterRetention() }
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
