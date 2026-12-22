package eu.kanade.tachiyomi.multisrc.vinenovel

import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.NovelSource
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.KeiSourceTracker
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.extractNextJs
import keiyoushi.utils.extractNextJsRsc
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.stringOrNull
import keiyoushi.utils.toJsonElement
import keiyoushi.utils.toJsonRequestBody
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonElement
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.Jsoup

/** Novels of sites on the Vine Next.js CMS, the novel side of keiyoushi's `vinetheme`. */
abstract class VineNovel :
    KeiSource(),
    NovelSource,
    ConfigurableSource,
    KeiSourceTracker {

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(3)

    private val rscHeaders: Headers get() = headersBuilder().set("rsc", "1").build()

    override suspend fun getPopularMangaList(page: Int): MangasPage = getSearchMangaList(page, "", FilterList())

    override suspend fun getLatestMangaList(page: Int): MangasPage = getSeries(page) { addQueryParameter("sort", "updated") }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage = getSeries(page) {
        if (query.isNotBlank()) addQueryParameter("q", query)
        filters.filterIsInstance<UriQueryFilter>().forEach { it.addToQuery(this) }
        if (filters.none { it is SortFilter }) addQueryParameter("sort", "popular")
    }

    private suspend fun getSeries(page: Int, params: HttpUrl.Builder.() -> Unit): MangasPage {
        val url = "$baseUrl/api/series".toHttpUrl().newBuilder()
            .addQueryParameter("contentMode", "novels")
            .addQueryParameter("limit", "24")
            .apply(params)
            .addQueryParameter("page", page.toString())
            .build()
        val data = client.get(url, Fetch.XHR).parseAs<ApiSeriesResponse>()
        return MangasPage(data.data.map { it.toSManga(baseUrl) }, data.meta?.hasMore == true)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val segments = url.pathSegments
        if (segments.getOrNull(0) != "series" || segments.getOrNull(1) != "novel") return null
        val slug = segments.getOrNull(2)?.takeIf { it.isNotEmpty() } ?: return null
        val body = getRsc("$baseUrl/series/novel/$slug".toHttpUrl())
        return body.extractNextJsRsc<DetailDto>(DetailDto::nextJsFilter)?.series?.toSManga(baseUrl, body.parseAuthor())
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val body = getRsc(detailsUrl(manga.memo["slug"]!!.stringOrNull!!))
        val details = body.extractNextJsRsc<DetailDto>(DetailDto::nextJsFilter)
            ?: throw Exception("Novel not found")
        val updatedManga = if (fetchDetails) details.series.toSManga(baseUrl, body.parseAuthor()) else manga
        val updatedChapters = if (fetchChapters) fetchChapters(details) else chapters
        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private suspend fun fetchChapters(details: DetailDto): List<SChapter> {
        val slug = details.series.canonicalSlug
        val rest = coroutineScope {
            (2..details.totalPages).map { page ->
                async {
                    getRsc(detailsUrl(slug).newBuilder().addQueryParameter("page", page.toString()).build())
                        .extractNextJsRsc<DetailDto>(DetailDto::nextJsFilter)
                        ?.chapters
                        ?: throw Exception("Chapter page $page not found")
                }
            }.awaitAll().flatten()
        }
        val hideLocked = preferences.getBoolean(HIDE_LOCKED_PREF, true)
        return (details.chapters + rest)
            .filterNot { hideLocked && it.isLocked }
            .map { it.toSChapter(slug, details.series.team?.name) }
            .distinctBy { it.url }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, getChapterUrl(chapter)))

    override suspend fun fetchPageText(page: Page): String {
        val chapter = getRsc(page.url.toHttpUrl()).extractNextJsRsc<ChapterDetailDto>(ChapterDetailDto::nextJsFilter)?.chapter
            ?: throw Exception("Chapter not found")
        val content = chapter.content?.takeIf { it.isNotBlank() }
        if (content != null) {
            val body = Jsoup.parseBodyFragment(content.replaceMarkdownEmphasis(), baseUrl).body()
            body.select("script, style, iframe").remove()
            return body.html()
        }
        // Some series publish their chapters as image pages (contentFormat IMAGES).
        val images = chapter.pages.mapNotNull { it.imageUrl?.toAbsoluteUrl(baseUrl) }
        if (images.isNotEmpty()) return images.joinToString("\n") { """<p><img src="$it"></p>""" }
        if (chapter.isLocked) throw Exception("This chapter is locked. Unlock it on the site, logged in through WebView.")
        throw Exception("Chapter has no content")
    }

    override val supportsFilterFetching: Boolean get() = true

    override suspend fun fetchFilterData(): JsonElement = client.get("$baseUrl/series?contentMode=novels", Fetch.DOCUMENT)
        .extractNextJs<GenreTagListDto>(GenreTagListDto::nextJsFilter)
        ?.toFilterData()
        .toJsonElement()

    override fun getFilterList(data: JsonElement?): FilterList {
        val filterData = data?.parseAs<FilterData?>()
        return FilterList(
            listOfNotNull(
                SortFilter(),
                filterData?.genres?.takeIf { it.isNotEmpty() }?.let(::GenreFilter),
                filterData?.tags?.takeIf { it.isNotEmpty() }?.let(::TagFilter),
                TypeFilter(),
                StatusFilter(),
                OriginFilter(),
                SaleFilter(),
                ChapterFilter(),
            ),
        )
    }

    override val supportsChapterTracking: Boolean
        get() = preferences.getBoolean(SYNC_READ_PREF, false)

    override suspend fun onChaptersRead(manga: SManga, changedChapters: List<SChapter>, allChapters: List<SChapter>, categories: List<String>) {
        if (!supportsChapterTracking) return
        val seriesId = manga.memo["id"]?.stringOrNull ?: return
        val progress = changedChapters.mapNotNull { chapter ->
            chapter.memo["id"]?.stringOrNull?.let { ChapterProgressDto(it, 100) }
        }
        if (progress.isEmpty()) return
        // Unauthenticated (not logged in through WebView) calls are answered with 401; nothing to sync then.
        client.post(
            "$baseUrl/api/chapters/reading-position",
            fetch = Fetch.XHR,
            body = ReadingPositionDto(seriesId, progress).toJsonRequestBody(),
            ensureSuccess = false,
        ).close()
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = HIDE_LOCKED_PREF
            title = "Hide locked chapters"
            summary = "Hide chapters that require coins to read"
            setDefaultValue(true)
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = SYNC_READ_PREF
            title = "Sync read chapters to $name"
            summary = "Mark chapters as read on $name when you read them in the app. Requires being logged in via WebView."
            setDefaultValue(false)
        }.also(screen::addPreference)
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/series/novel/${manga.memo["slug"]?.stringOrNull.orEmpty()}"

    override fun getChapterUrl(chapter: SChapter): String {
        val slug = chapter.memo["slug"]!!.stringOrNull
        val number = chapter.memo["number"]!!.stringOrNull
        return "$baseUrl/series/novel/$slug/chapter/$number"
    }

    private fun detailsUrl(slug: String): HttpUrl = "$baseUrl/series/novel/$slug".toHttpUrl().newBuilder()
        .addQueryParameter("sort", "desc")
        .build()

    // A bare _rsc parameter, without which the site redirects every RSC fetch. A renamed series answers with a
    // redirect marker in the payload instead of an HTTP redirect.
    private suspend fun getRsc(url: HttpUrl): String {
        var current = url
        repeat(MAX_REDIRECTS) {
            val body = client.get(current.newBuilder().addQueryParameter("_rsc", null).build(), rscHeaders, Fetch.XHR)
                .use { it.body.string() }
            val target = REDIRECT_REGEX.find(body)?.groupValues?.get(1) ?: return body
            val next = current.resolve(target)?.takeIf { it.host == current.host } ?: throw Exception("Unexpected redirect to $target")
            current = next.newBuilder().encodedQuery(current.encodedQuery).build()
        }
        throw Exception("Too many redirects")
    }

    private fun String.parseAuthor(): String? = extractNextJsRsc<JsonLdScriptDto>(JsonLdScriptDto::nextJsFilter)
        ?.html
        ?.parseAs<JsonLdBookDto>()
        ?.author
        ?.name

    // The site writes emphasis as Markdown inside its HTML paragraphs.
    private fun String.replaceMarkdownEmphasis(): String = replace(BOLD_REGEX, "<strong>$1</strong>")
        .replace(ITALIC_REGEX, "<em>$1</em>")

    companion object {
        private const val HIDE_LOCKED_PREF = "pref_hide_locked_chapters"
        private const val SYNC_READ_PREF = "pref_sync_read_chapters"
        private const val MAX_REDIRECTS = 3
        private val REDIRECT_REGEX = Regex("""REDIRECT;\w+;([^;]+);\d+;""")
        private val BOLD_REGEX = Regex("""\*\*(?=\S)([^*<>]+?)(?<=\S)\*\*""")
        private val ITALIC_REGEX = Regex("""(?<![*\w])\*(?=\S)([^*<>]+?)(?<=\S)\*(?![*\w])""")
    }
}
