package jp.n624.takupoke.core.links

import jp.n624.takupoke.core.common.MemoryDocumentStore
import jp.n624.takupoke.core.common.MemoryPreferences
import jp.n624.takupoke.core.common.read
import jp.n624.takupoke.core.common.write
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.net.URI
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Made-up links only; short-URL paths start with `fictional-`. */
class LinksTests {
    private val tag = "W/\"fictional-links-etag\""

    private fun item(
        id: String = "fictional-link", href: String = "https://example.invalid/path", visible: Boolean = true,
        label: String = "架空リンクA", sortOrder: Int = 1, recommended: Boolean = false, recommendationOrder: Int = 0,
        color: String = "sky", terms: String = "かくうりんく|fictional",
    ) = LinkItem(
        id, "fictional-category", label, href, color, visible, sortOrder, recommended, recommendationOrder,
        listOf("架空別名A"), terms,
    )

    private fun payload(items: List<LinkItem>, version: String = "v1") = LinksPayload(
        version, "sha256-" + "a".repeat(64), listOf(LinkCategory("fictional-category", "架空カテゴリA", 1, items)),
    )

    private fun encode(payload: LinksPayload) = Json.encodeToString(LinksPayload.serializer(), payload).encodeToByteArray()
    private fun saved(items: List<LinkItem>) = SavedLinks(payload(items), tag, Instant.ofEpochSecond(1))
    private fun invalid(block: () -> Unit) =
        assertEquals(LinksError(LinksError.Code.invalidResponse), assertFailsWith<LinksError> { block() })

    @Test fun lateSearchTermsRemainMatchesWithExactPrefixAndSubstringPriority() {
        val terms = (0..1000).joinToString("|") { "q$it" } + "|needle"
        LinksPayload.decode(encode(payload(listOf(item(terms = terms)))))
        assertTrue(terms.length <= 5000)
        val exact = LinkSearch.score(terms, "needle")
        val prefix = LinkSearch.score(terms, "need")
        val substring = LinkSearch.score(terms, "eed")
        assertTrue(substring >= 0)
        assertTrue(exact > prefix)
        assertTrue(prefix > substring)
        assertEquals(-1, LinkSearch.score(terms, "absent"))
        val kana = (0..333).joinToString("|") { "あ$it" } + "|finalmatch"
        assertTrue(LinkSearch.score(kana, "finalmatch") >= 0)
        assertTrue(LinkSearch.score("needle|needless", "needle") > LinkSearch.score("another|needle", "needle"))
    }

    @Test fun preparedSearchPreservesRankingOrderAndCurrentVisibilityAcrossQueries() {
        val terms = (0 until 350).joinToString("|") { "alias$it" }
        val items = listOf(
            item("prefix", terms = "chugoku.example"), item("late", terms = "$terms|chugoku"),
            item("kana", terms = "チューゴク"), item("exact", terms = "chugoku"), item("exact-next", terms = "chugoku"),
            item("hidden-in-api", terms = "chugoku", visible = false), item("substring", terms = "archugokux"),
        )
        val index = LinkSearch.Index(LinksPayload.decode(encode(payload(items))).categories)
        val query = LinkSearch.normalize("ＣＨＵＧＯＫＵ")
        val expected = listOf("exact", "exact-next", "kana", "late", "prefix", "substring")
        assertEquals(expected, index.search(query, emptySet()).map { it.id })
        assertEquals(expected - setOf("exact", "late"), index.search(query, setOf("exact", "late")).map { it.id })
        assertEquals(listOf("late"), index.search(LinkSearch.normalize("alias349"), emptySet()).map { it.id })
        assertTrue(index.search(LinkSearch.normalize(" ！"), emptySet()).isEmpty())
        val replacement = LinkSearch.Index(payload(listOf(item("new", terms = "chugoku"))).categories)
        assertEquals(listOf("new"), replacement.search(query, emptySet()).map { it.id })
    }

    @Test fun searchMatchesKanaRomajiAndRanking() {
        assertEquals("かたかな", LinkSearch.normalize("ｶﾀｶﾅ！"))
        assertEquals("shakkuri", LinkSearch.romaji("しゃっくり"))
        assertTrue(LinkSearch.score("しら|しらばす", "sira") >= 0)
        assertTrue(LinkSearch.score("かくう|かくうりんく", "かくう") > LinkSearch.score("かくうりんく", "かくう"))
        for (term in listOf("ちゅうごく", "チュウゴク", "ﾁｭｳｺﾞｸ")) {
            assertTrue(LinkSearch.score(term, "chugoku") >= 0, term)
            assertTrue(LinkSearch.score(term, "chuugoku") >= 0, term)
        }
        assertTrue(LinkSearch.score("ＡＢＣ", "abc") >= 0)
        assertEquals(-1, LinkSearch.score("かくうりんく", "unrelated"))
    }

    @Test fun syllabusDepartmentAddsDepartmentToDistributedLinkByID() {
        fun resolve(item: LinkItem, department: String = "49", year: Int = 2033) =
            SyllabusLinkPolicy.resolve(item, assertNotNull(item.url), department, year).toString()

        val syllabus = item(SyllabusLinkPolicy.linkID, "https://l.n624.jp/fictional-syllabus?keep=1&year=1999&department_id=1")
        for (department in SyllabusLinkPolicy.departments) {
            assertEquals(
                "https://l.n624.jp/fictional-syllabus?keep=1&department_id=${department.id}&year=2033",
                resolve(syllabus, department.id),
            )
        }
        // The title is not used to find the link, and a new short path is followed.
        assertEquals(
            "https://l.n624.jp/fictional-renewed?department_id=49&year=2033",
            resolve(item(SyllabusLinkPolicy.linkID, "https://l.n624.jp/fictional-renewed", label = "改名した架空リンク")),
        )
        for (department in listOf("", "unknown")) assertEquals(syllabus.href, resolve(syllabus, department))
        assertEquals(syllabus.href, resolve(syllabus, year = 1899))
        val sameTitle = item("fictional-other", "https://l.n624.jp/fictional-other", label = "高専Webシラバス")
        assertEquals(sameTitle.href, resolve(sameTitle))
        for (href in listOf(
            "http://l.n624.jp/fictional-syllabus", "https://example.invalid/fictional-syllabus",
            "https://user:secret@l.n624.jp/fictional-syllabus", "https://l.n624.jp:8443/fictional-syllabus",
            "https://l.n624.jp/fictional-syllabus#part", "https://l.n624.jp/", "https://L.N624.JP.example.invalid/x",
        )) assertEquals(href, resolve(item(SyllabusLinkPolicy.linkID, href)))
    }

    /** Short paths come only from the authenticated data, so a real one must never appear in this public repository. */
    @Test fun sourceHasNoRealShortLinkPaths() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }
        val pattern = Regex("""l\.n624\.jp/(?!fictional[-/])[A-Za-z0-9_-]""", RegexOption.IGNORE_CASE)
        val files = listOf("app/src", "core/src", "scripts").flatMap { File(root, it).walkTopDown().toList() } +
            root.listFiles().orEmpty().filter { it.extension == "md" }
        val text = files.filter { it.isFile && it.extension in setOf("kt", "java", "xml", "json", "md", "txt", "py", "sh", "mjs") }
        assertTrue(text.size > 50)
        assertEquals(emptyList(), text.filter { pattern.containsMatchIn(it.readText()) }.map { it.name })
    }

    @Test fun linkOpeningModeUsesHTTPSOnlyAndKeepsOverrideTemporary() {
        val web = URI("https://example.invalid/path")
        val app = URI("jrshikoku://fictional")
        assertEquals(LinkOpeningMode.external, LinkOpeningMode.external.destination(web))
        assertEquals(LinkOpeningMode.inApp, LinkOpeningMode.external.destination(web, opposite = true))
        assertEquals(LinkOpeningMode.inApp, LinkOpeningMode.inApp.destination(web))
        assertEquals(LinkOpeningMode.external, LinkOpeningMode.inApp.destination(web, opposite = true))
        assertEquals(LinkOpeningMode.external, LinkOpeningMode.inApp.destination(app, opposite = true))
        assertEquals(LinkOpeningMode.external, LinkOpeningMode.inApp.destination(app))
        assertEquals(LinkOpeningMode.inApp, LinkOpeningMode.of(null))
        assertEquals(LinkOpeningMode.external, LinkOpeningMode.of("external"))
    }

    @Test fun recommendationsRespectVisibilityAndAstroOrdering() {
        val links = payload(
            listOf(
                item("later", recommended = true, recommendationOrder = 20),
                item("name-second", label = "架空リンクい", sortOrder = 20, recommended = true, recommendationOrder = 10),
                item("name-first", label = "架空リンクあ", sortOrder = 20, recommended = true, recommendationOrder = 10),
                item("first", sortOrder = 90, recommended = true, recommendationOrder = 0),
                item("sort-first", sortOrder = 10, recommended = true, recommendationOrder = 10),
                item("hidden-by-user", recommended = true),
                item("hidden-by-api", visible = false, recommended = true),
                item("not-recommended"),
            ),
        )
        val decoded = LinksPayload.decode(encode(links))
        assertEquals(
            listOf("first", "sort-first", "name-first", "name-second", "later"),
            decoded.recommendations(setOf("hidden-by-user")).map { it.id },
        )
        assertTrue(decoded.recommendations(links.categories[0].buttons.map { it.id }.toSet()).isEmpty())
    }

    @Test fun validatesResponseBeforeAdoptingIt() {
        val valid = payload(listOf(item(), item("fictional-hidden", visible = false)))
        assertEquals(valid, LinksPayload.decode(encode(valid)))
        invalid { LinksPayload.decode(encode(payload(listOf(item()), version = "v2"))) }
        invalid { LinksPayload.decode(encode(payload(listOf(item(), item())))) }
        invalid { LinksPayload.decode("fictional".encodeToByteArray()) }
        invalid { LinksPayload.decode(byteArrayOf(-1, -2)) }
        for (href in listOf("http://example.invalid", "https://user:pass@example.invalid", "https://", "https://example.invalid/a b")) {
            invalid { LinksPayload.decode(encode(payload(listOf(item(href = href))))) }
        }
        LinksPayload.decode(encode(payload(listOf(item(href = "jrshikoku://open")))))
    }

    @Test fun addressesBrowsersAcceptDoNotRejectTheWholeList() {
        val hrefs = listOf(
            "https://example.invalid/?q=a|b{c}", "https://example.invalid/架空?名前=値", "https://example_host.invalid/",
            "https://example.invalid/100%", "HTTPS://example.invalid/", "https://example.invalid:8443/x",
        )
        val items = hrefs.mapIndexed { index, href -> item("fictional-$index", href) }
        assertEquals(hrefs, LinksPayload.decode(encode(payload(items))).categories[0].buttons.map { it.href })
        assertTrue(items.all { it.url != null })
        assertEquals("https://example.invalid/?q=a%7Cb%7Bc%7D", items[0].url.toString())
        assertEquals("https://example.invalid/100%25", items[3].url.toString())
    }

    @Test fun largeListsAreAcceptedUpToThePublishedLimits() {
        fun links(count: Int) = payload((0 until count).map { item("fictional-$it") })
        assertEquals(800, LinksPayload.decode(encode(links(800))).categories[0].buttons.size)
        invalid { LinksPayload.decode(encode(links(801))) }
        // One reader-visible character may take several UTF-16 units.
        LinksPayload.decode(encode(payload(listOf(item(label = "𠮟".repeat(80))))))
        invalid { LinksPayload.decode(encode(payload(listOf(item(label = "𠮟".repeat(81)))))) }
    }

    @Test fun weakETagComparisonPreservesOpaqueEmbeddedMarker() {
        val saved = saved(listOf(item())).copy(apiETag = "\"abcW/def\"")
        invalid { LinksResponse.decode(304, ByteArray(0), "\"abcdef\"", saved) }
        LinksResponse.decode(304, ByteArray(0), "W/\"abcW/def\"", saved)
        assertTrue(LinksResponse.validETag("\"" + "a".repeat(254) + "\""))
        for (tag in listOf("\"\"", "W/\"\"", "plain", "\"a\"b\"", "\"" + "a".repeat(255) + "\"")) {
            assertTrue(!LinksResponse.validETag(tag), tag)
        }
    }

    @Test fun status200And304AndFailureKeepPreviousResult() {
        val first = LinksResponse.decode(200, encode(payload(listOf(item()))), tag, null, Instant.ofEpochSecond(1))
        val unchanged = LinksResponse.decode(304, ByteArray(0), tag, first, Instant.ofEpochSecond(2))
        assertEquals(first.payload, unchanged.payload)
        assertEquals(Instant.ofEpochSecond(2), unchanged.checkedAt)
        invalid { LinksResponse.decode(304, ByteArray(0), tag, null) }
        invalid { LinksResponse.decode(304, "x".encodeToByteArray(), tag, first) }
        invalid { LinksResponse.decode(304, ByteArray(0), "W/\"other\"", first) }
        assertEquals(
            LinksError(LinksError.Code.unavailable),
            assertFailsWith<LinksError> { LinksResponse.decode(503, ByteArray(0), tag, first) },
        )
    }

    @Test fun savedListsAreValidatedAndKeepUnknownPublishedColors() {
        val rawColor = "fictional-future-color"
        val etag = "\"fictional-new-edition\""
        val published = payload(listOf(item(), item("fictional-future", color = rawColor)))
        val adopted = LinksResponse.decode(200, encode(published), etag, null, Instant.ofEpochSecond(2))
        val documents = MemoryDocumentStore()
        documents.write("links/saved", SavedLinks.serializer(), adopted)
        val restored = assertNotNull(documents.read("links/saved", SavedLinks.serializer())).validated()
        assertEquals(adopted, restored)
        val buttons = restored.payload.categories[0].buttons
        assertEquals(listOf("sky", rawColor), buttons.map { it.color })
        assertEquals(listOf("sky", "gray"), buttons.map { it.displayColor })
        assertEquals(published, LinksResponse.decode(304, ByteArray(0), etag, restored).payload)

        for (link in listOf(item(href = "http://example.invalid", color = rawColor), item(color = " \n"))) {
            invalid { adopted.copy(payload = payload(listOf(link))).validated() }
        }
        invalid { adopted.copy(payload = payload(listOf(item()), version = "v2")).validated() }
        invalid { adopted.copy(apiETag = "plain").validated() }
    }

    @Test fun acceptedLinkResponseWithUnescapedSlashesSurvivesReload() {
        val items = (0 until 550).map {
            item("fictional-$it", sortOrder = it, terms = "架空検索|" + "a/".repeat(2_450))
        }
        val body = encode(payload(items))
        assertTrue(body.size <= LinksPayload.maximumBytes)
        val accepted = LinksResponse.decode(200, body, tag, null)
        val documents = MemoryDocumentStore()
        documents.write("links/saved", SavedLinks.serializer(), accepted)
        assertEquals(accepted, documents.read("links/saved", SavedLinks.serializer())?.validated())
    }

    @Test fun preferencesFollowIDAndRetainMissingItems() {
        val defaults = MemoryPreferences()
        val store = LinkPreferencesStore(defaults)
        assertEquals(LinkPreferences(), store.load())
        val unexpected = JsonArray(listOf(JsonPrimitive("fictional-saved-favorite")))
        defaults.put(LinkPreferencesStore.key, unexpected)
        invalid { store.load() }
        assertEquals(unexpected, defaults.element(LinkPreferencesStore.key))
        defaults.put(LinkPreferencesStore.key, null)
        val value = LinkPreferences(setOf("fictional-link"), setOf("temporarily-absent"), mapOf("fictional-link" to "teal"))
        store.save(value)
        assertEquals(value, LinkPreferencesStore(defaults).load())
        invalid { store.save(value.copy(colorOverrides = mapOf("fictional-link" to "not-a-color"))) }
        assertEquals("teal", store.load().colorOverrides["fictional-link"])
    }

    @Test fun damagedLinkPreferencesRestoreEachReadableValueAndKeepTheOriginal() {
        val key = LinkPreferencesStore.key
        val damaged = Json.parseToJsonElement(
            """{"favoriteIDs":["fictional-a",1],"hiddenIDs":["fictional-b"],
               "colorOverrides":{"fictional-c":"blue","fictional-d":false,"fictional-e":"future-color"}}""",
        )
        val written = mutableListOf<String>()
        val defaults = object : jp.n624.takupoke.core.common.PreferenceStore() {
            val memory = MemoryPreferences(mapOf(key to damaged))
            override fun element(key: String) = memory.element(key)
            override fun put(key: String, value: kotlinx.serialization.json.JsonElement?) {
                written += key
                memory.put(key, value)
            }
        }
        val store = LinkPreferencesStore(defaults)
        invalid { store.save(LinkPreferences()) }
        val recovered = assertNotNull(store.recoverReadableValues())
        val colors = mapOf("fictional-c" to "blue", "fictional-e" to "future-color")
        assertEquals(LinkPreferences(setOf("fictional-a"), setOf("fictional-b"), colors), recovered)
        assertEquals(recovered, store.load())
        val archive = written.single { it.startsWith("$key.retained.") }
        assertEquals(damaged, defaults.element(archive))
        assertNull(store.recoverReadableValues())
        // The carried colour of a newer version survives another change.
        store.save(recovered.copy(favoriteIDs = emptySet()))
        assertEquals(colors, store.load().colorOverrides)

        val unknown = Json.parseToJsonElement("""{"version":2,"favoriteIDs":["fictional-f"]}""")
        defaults.put(key, unknown)
        invalid { store.recoverReadableValues() }
        assertEquals(unknown, defaults.element(key))
    }

    @Test fun audienceAndOptionalNoteSurviveCacheAndWireValidation() {
        val documents = MemoryDocumentStore()
        for (access in LinkAccess.entries) {
            val empty = LinksPayload("v2", "sha256-" + "b".repeat(64), emptyList(), access)
            assertEquals(empty, LinksPayload.decode(encode(empty)))
            invalid { LinksPayload.decode(encode(empty.copy(version = "v1"))) }
            invalid { LinksPayload.decode(encode(empty.copy(access = null))) }
            val unknown = encode(empty).decodeToString().replace(access.name, "fictional")
            invalid { LinksPayload.decode(unknown.encodeToByteArray()) }
            fun noted(note: String?) = payload(listOf(item().copy(note = note)), "v2").copy(access = access)
            for (note in listOf(null, "架空の注意", "架".repeat(60))) {
                val body = encode(noted(note))
                if (note == null) assertTrue("\"note\"" !in body.decodeToString())
                val saved = LinksResponse.decode(200, body, tag, null)
                documents.write("links/$access/saved", SavedLinks.serializer(), saved)
                assertEquals(saved, documents.read("links/$access/saved", SavedLinks.serializer())?.validated())
                assertEquals(note, saved.payload.categories.single().buttons.single().note)
            }
            for (bad in listOf("", " 架空", "架空 ", "架空\u0007注意", "架空\n注意", "架".repeat(61))) {
                invalid { LinksPayload.decode(encode(noted(bad))) }
            }
        }
    }

    @Test fun mergedListUsesStableSortAndFirstOccurrenceAcrossCategories() {
        val first = payload(listOf(item("shared", sortOrder = 2), item("first")))
        val second = payload(listOf(item("later"), item("shared", label = "架空の重複")))
        val other = LinkCategory("other", "架空", 0, listOf(item("last").copy(categoryId = "other")))
        val empty = LinkCategory("empty", "架空", 2, emptyList())
        val result = LinksPayload.merged(listOf(first, second.copy(categories = second.categories + other + empty)))
        assertEquals(listOf("other", "fictional-category"), result.map { it.id })
        assertEquals(listOf("first", "later", "shared"), result.last().buttons.map { it.id })
        assertEquals("架空リンクA", result.last().buttons.last().label)
    }
}
