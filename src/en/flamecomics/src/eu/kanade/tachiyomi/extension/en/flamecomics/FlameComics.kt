package eu.kanade.tachiyomi.novelextension.en.flamecomics

import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.NovelSource
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.DEFAULT_CACHE_CONTROL
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.SlugPath
import keiyoushi.utils.asJsoup
import keiyoushi.utils.getPreferencesLazy
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup

// Ported from keiyoushi (Flame Comics); novels live under their own /novel/{id} namespace.
@Source
abstract class FlameComics :
    KeiSource(),
    NovelSource,
    ConfigurableSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val cdn = "https://cdn.flamecomics.xyz"
    private val json = Json { ignoreUnknownKeys = true }
    private val novelTypes = setOf("Novel", "Web Novel")

    /** [SManga.url] stored as bare novel id via [mangaPathTemplate]. */
    private val mangaPathTemplate = SlugPath("/novel/")

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor(::buildIdOutdatedInterceptor)

    @Volatile
    private var cachedBuildId: String? = null
    private val buildIdLock = Any()

    private fun fetchBuildId(): String {
        // Stays synchronous: called from buildIdOutdatedInterceptor, a synchronous OkHttp Interceptor.
        val response = client.newCall(Request.Builder().url(baseUrl).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()).execute()
        val nextData = response.asJsoup().selectFirst("#__NEXT_DATA__")?.data()
            ?: throw Exception("Could not find __NEXT_DATA__")
        return json.parseToJsonElement(nextData).jsonObject["buildId"]
            ?.jsonPrimitive?.contentOrNull
            ?: throw Exception("Could not extract buildId")
    }

    private fun getBuildId(): String {
        cachedBuildId?.let { return it }
        synchronized(buildIdLock) {
            cachedBuildId?.let { return it }
            val id = fetchBuildId()
            cachedBuildId = id
            return id
        }
    }

    // Single retry per stale buildId: invalidate only if nobody else already refreshed it, then
    // rebuild the failing request's path segment in place.
    private fun buildIdOutdatedInterceptor(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!request.url.encodedPath.contains("/_next/data/")) return chain.proceed(request)

        val usedBuildId = request.url.pathSegments.getOrNull(2)
        val response = chain.proceed(request)
        if (response.code != 404 || usedBuildId == null) return response

        response.close()
        synchronized(buildIdLock) {
            if (cachedBuildId == usedBuildId) cachedBuildId = null
        }
        val freshId = runCatching { getBuildId() }.getOrNull()
        if (freshId == null || freshId == usedBuildId) {
            return chain.proceed(request)
        }
        val newUrl = request.url.newBuilder().setPathSegment(2, freshId).build()
        return chain.proceed(request.newBuilder().url(newUrl).build())
    }

    private fun dataApiUrl(path: String): String = "$baseUrl/_next/data/${getBuildId()}$path"

    private fun thumbnailUrl(novelId: Int, cover: String, lastEdit: Long? = null): String {
        val url = "$cdn/uploads/images/novels/$novelId/$cover".toHttpUrl().newBuilder()
        if (lastEdit != null) url.addQueryParameter(lastEdit.toString(), null)
        return url.build().toString()
    }

    private fun NovelListItem.toSManga(): SManga {
        val id = novel_id!!
        return SManga.create().apply {
            title = this@toSManga.title
            url = mangaPathTemplate.slug("/novel/$id")
            thumbnailUrl = cover?.let { thumbnailUrl(id, it, last_edit) }
        }
    }

    // The API has no server-side novel filter, so all listings filter/sort browse.json client-side;
    // search carries the query in the URL fragment so the parser can recover it.

    private fun browseRequest(): Request = Request.Builder().url(dataApiUrl("/browse.json")).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()

    private fun searchBrowseRequest(query: String): Request = Request.Builder().url(dataApiUrl("/browse.json").toHttpUrl().newBuilder().fragment(query).build()).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()

    private fun novelsFrom(response: Response): List<NovelListItem> {
        val data = json.decodeFromString<BrowsePageData>(response.body.string())
        return data.pageProps.series.filter { it.type in novelTypes && it.novel_id != null }
    }

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val request = browseRequest()
        val novels = novelsFrom(client.get(request.url, request.headers, Fetch.DOCUMENT)).sortedByDescending { it.likes ?: 0 }
        return MangasPage(novels.map { it.toSManga() }, false)
    }

    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val request = browseRequest()
        val novels = novelsFrom(client.get(request.url, request.headers, Fetch.DOCUMENT)).sortedByDescending { it.last_edit ?: 0L }
        return MangasPage(novels.map { it.toSManga() }, false)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val request = searchBrowseRequest(query)
        val response = client.get(request.url, request.headers, Fetch.DOCUMENT)
        val requestedQuery = response.request.url.fragment.orEmpty()
        val novels = novelsFrom(response).filter { it.title.contains(requestedQuery, ignoreCase = true) }
        return MangasPage(novels.map { it.toSManga() }, false)
    }

    override fun getMangaUrl(manga: SManga): String = mangaPathTemplate.absolute(baseUrl, manga.url)

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val manga = SManga.create().apply { this.url = mangaPathTemplate.slug(url.encodedPath) }
        val response = client.get(getMangaUrl(manga), headers, Fetch.DOCUMENT, ensureSuccess = false)
        if (!response.isSuccessful) return null
        val data = parseNovelPage(response)
        return parseMangaDetails(data.details.novels).apply { this.url = manga.url }
    }

    private class NovelPageData(val details: NovelDetailsProps, val lockedTokens: Set<String>)

    // The novel page has the same pageProps as the JSON endpoint plus a per-chapter data-locked
    // attribute; the JSON's price/public_release fields are placeholders, not real paywall state.
    private fun parseNovelPage(response: Response): NovelPageData {
        val doc = response.asJsoup()
        val nextData = doc.selectFirst("#__NEXT_DATA__")?.data()
            ?: throw Exception("Could not find __NEXT_DATA__")
        val details = json.decodeFromString<NovelDetailsNextData>(nextData).props.pageProps
        val lockedTokens = doc.select("a[data-locked=true]")
            .mapNotNull { it.attr("href").substringAfterLast('/', "").ifEmpty { null } }
            .toSet()
        return NovelPageData(details, lockedTokens)
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val response = client.get(getMangaUrl(manga), headers, Fetch.DOCUMENT)
        val data = parseNovelPage(response)

        val updatedManga = if (fetchDetails) parseMangaDetails(data.details.novels) else manga
        val updatedChapters = if (fetchChapters) parseChapterList(data.details, data.lockedTokens) else chapters

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private fun parseMangaDetails(data: NovelDetails): SManga = SManga.create().apply {
        title = data.title
        thumbnailUrl = data.cover?.let { thumbnailUrl(data.novel_id, it, data.last_edit) }

        val synopsis = data.description?.let { Jsoup.parseBodyFragment(it).wholeText() }.orEmpty()
        val altNames = data.altTitles.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
        description = buildString {
            append(synopsis)
            if (altNames.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append("Alternative Names:")
                altNames.forEach { append("\n- $it") }
            }
        }.takeIf { it.isNotEmpty() }

        genre = data.tags?.joinToString()
        author = data.author?.joinToString()
        artist = data.artist?.joinToString()
        status = when (data.status?.lowercase()) {
            "ongoing" -> SManga.Status.ONGOING
            "completed" -> SManga.Status.COMPLETED
            "hiatus" -> SManga.Status.ON_HIATUS
            "dropped", "cancelled" -> SManga.Status.CANCELLED
            else -> SManga.Status.UNKNOWN
        }
    }

    private fun parseChapterList(data: NovelDetailsProps, lockedTokens: Set<String>): List<SChapter> {
        val novelId = data.novels.novel_id
        val showLocked = preferences.getBoolean(PREF_SHOW_PAID, false)
        return data.chapters.mapNotNull { ch ->
            val locked = ch.token in lockedTokens
            if (locked && !showLocked) return@mapNotNull null
            SChapter.create().apply {
                url = "/novel/$novelId/${ch.token}"
                chapterNumber = ch.chapter.toFloatOrNull() ?: -1f
                dateUpload = ch.release_date * 1000
                name = buildString {
                    if (locked) append("🔒 ")
                    append("Chapter ${ch.chapter.removeSuffix(".00").removeSuffix(".0")}")
                    if (!ch.title.isNullOrBlank()) append(" - ${ch.title}")
                }
            }
        }.sortedByDescending { it.chapterNumber }
    }

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl${chapter.url}"

    // Single metadata page per chapter; the real fetch happens in fetchPageText.

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapter.url))

    override suspend fun fetchPageText(page: Page): String {
        val response = client.get(dataApiUrl("${page.url}.json"), headers, Fetch.XHR)
        val data = json.decodeFromString<ChapterContentPageData>(response.body.string()).pageProps.chapter
        return data.content
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList()

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_SHOW_PAID
            title = "Show paid chapters"
            summary = "Include locked/early-access chapters in the chapter list (shown with a 🔒 prefix)."
            setDefaultValue(false)
        }.also(screen::addPreference)
    }

    companion object {
        private const val PREF_SHOW_PAID = "pref_show_paid_chapters"
    }
}
