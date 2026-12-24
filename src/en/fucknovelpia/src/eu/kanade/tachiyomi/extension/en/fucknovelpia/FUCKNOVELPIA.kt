package eu.kanade.tachiyomi.novelextension.en.fucknovelpia

import eu.kanade.tachiyomi.source.NovelSource
import eu.kanade.tachiyomi.source.model.Filter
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
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.SlugPath
import keiyoushi.utils.asJsoup
import keiyoushi.utils.parseAs
import keiyoushi.utils.runWebView
import keiyoushi.utils.setAltTitles
import keiyoushi.utils.textOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import kotlin.time.Duration.Companion.seconds

@Source
abstract class FUCKNOVELPIA :
    KeiSource(),
    NovelSource {

    /** [SManga.url] is stored as the bare slug under `/novel/`; a stored value starting with
     * "/" is a pre-existing full-path entry and is resolved unchanged. */
    private val mangaPath = SlugPath("/novel/")

    override suspend fun getPopularMangaList(page: Int): MangasPage = fetchNovels(page, sort = "popular")

    override suspend fun getLatestMangaList(page: Int): MangasPage = fetchNovels(page, sort = "updated")

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage = fetchNovels(page, query = query.trim(), filters = filters)

    private suspend fun fetchNovels(page: Int, sort: String = "", query: String = "", filters: FilterList = FilterList()): MangasPage {
        val url = "$baseUrl/search.php".toHttpUrl().newBuilder().apply {
            addQueryParameter("q", query)
            if (sort.isNotEmpty()) addQueryParameter("sort", sort)
            filters.filterIsInstance<UrlFilter>().forEach { it.addTo(this) }
            addQueryParameter("page", page.toString())
        }.build()
        val document = client.get(url, headers, Fetch.DOCUMENT).asJsoup()
        val novels = document.select(".card-book > a").map { card ->
            SManga.create().apply {
                this.url = mangaPath.slug(card.attr("href"))
                title = card.selectFirst(".book__title")!!.text()
                thumbnailUrl = card.selectFirst("img")?.absUrl("src")
            }
        }
        return MangasPage(novels, document.selectFirst("a[rel=next]") != null)
    }

    // ======================== Details + Chapters ========================

    private fun buildMangaDetailsRequest(manga: SManga): Request = Request.Builder().url(mangaPath.absolute(baseUrl, manga.url)).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val detailsRequest = buildMangaDetailsRequest(manga)
        val document = client.get(detailsRequest.url, detailsRequest.headers, Fetch.DOCUMENT).asJsoup()

        val updatedManga = if (fetchDetails) parseMangaDetails(document) else manga
        val updatedChapters = if (fetchChapters) keepStoredUrls(fetchChapterList(document), chapters) else chapters

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private fun parseMangaDetails(document: Document): SManga = SManga.create().apply {
        initialized = true
        title = document.selectFirst("h1.novel-title")!!.text()
        thumbnailUrl = document.selectFirst(".novel-hero__cover img")?.absUrl("src")
        author = document.select(".novel-by a").eachText().joinToString().ifEmpty { null }
        genre = document.select(".novel-tags a").eachText().map { it.removePrefix("#") }
            .distinctBy { it.lowercase() }.joinToString().ifEmpty { null }
        status = when (document.selectFirst(".status-badge")?.text()?.lowercase()) {
            "ongoing" -> SManga.Status.ONGOING
            "completed" -> SManga.Status.COMPLETED
            "hiatus" -> SManga.Status.ON_HIATUS
            "dropped" -> SManga.Status.CANCELLED
            else -> SManga.Status.UNKNOWN
        }

        val altTitles = listOfNotNull(document.selectFirst(".novel-alt")?.textOrNull())
        if (altTitles.isNotEmpty()) setAltTitles(altTitles)
        description = MarkdownDescription.Builder()
            .description(document.selectFirst(".novel-desc-clamp"))
            .altTitles(altTitles)
            .build()
    }

    private suspend fun fetchChapterList(document: Document): List<SChapter> {
        val hash = document.selectFirst("[data-novel-hash]")!!.attr("data-novel-hash")
        return client.get("$baseUrl/v2/api_chapter_list.php?hash=$hash", headers, Fetch.XHR)
            .parseAs<ChapterListDto>().chapters.map { it.toSChapter(hash) }.asReversed()
    }

    // Reusing the stored url makes the app update existing chapters in place, keeping their history.
    private fun keepStoredUrls(chapters: List<SChapter>, existing: List<SChapter>): List<SChapter> {
        if (existing.isEmpty()) return chapters
        val storedByShort = existing.associateBy { stored ->
            chapterPathRegex.find(stored.url)?.let { "${it.groupValues[1]}/${it.groupValues[2]}" } ?: stored.url
        }
        chapters.forEach { chapter -> storedByShort[chapter.url]?.let { chapter.url = it.url } }
        return chapters
    }

    override fun getMangaUrl(manga: SManga): String = mangaPath.absolute(baseUrl, manga.url)

    override fun getChapterUrl(chapter: SChapter): String = chapterAbsoluteUrl(chapter.url)

    /** [SChapter.url] is stored as `<hash>/<ch>`, older entries keep the full `/chapter.php?...` path. */
    private fun chapterAbsoluteUrl(url: String): String = when {
        url.startsWith("http") -> url
        url.contains("chapter.php") -> baseUrl + "/" + url.removePrefix("/")
        else -> url.split("/", limit = 2).let { (hash, ch) -> "$baseUrl/chapter.php?hash=$hash&ch=$ch" }
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val path = url.encodedPath
        val response = client.get(baseUrl + path, headers, Fetch.DOCUMENT, ensureSuccess = false)
        if (!response.isSuccessful) return null
        val document = response.asJsoup()
        return parseMangaDetails(document).apply { this.url = mangaPath.slug(path) }
    }

    // ======================== Pages ========================

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapter.url))

    // ======================== Page Text (Novel) ========================
    // The Cloudflare interceptor can loop on chapter pages (its clearance is rejected on retry),
    // so a challenge is tried with it once and then read from a WebView.
    private val chapterClient: OkHttpClient by lazy {
        client.newBuilder().apply {
            interceptors().removeAll { it.javaClass.simpleName == "CloudflareInterceptor" }
        }.build()
    }

    override suspend fun fetchPageText(page: Page): String {
        val url = chapterAbsoluteUrl(page.url)
        val response = chapterClient.get(url, headers, Fetch.DOCUMENT, ensureSuccess = false)
        val html = when {
            response.isSuccessful -> response.body.string()
            response.code == 403 && response.header("cf-mitigated").equals("challenge", ignoreCase = true) -> {
                response.close()
                runCatching { client.get(url, headers, Fetch.DOCUMENT).body.string() }.getOrElse { error ->
                    if (error is CancellationException) throw error
                    fetchChapterHtmlViaWebView(url)
                }
            }
            else -> {
                response.close()
                throw Exception("HTTP error ${response.code}")
            }
        }
        val document = Jsoup.parse(html, url)

        val contentContainer = document.selectFirst(CONTENT_SELECTOR) ?: throw Exception("Chapter content not found")

        // Remove unwanted elements that are not part of the novel content
        contentContainer.select(
            "script, style, iframe, .ads, .advertisement, " +
                ".toolbar, .topbar, .reader-controls, .toolbar-actions, " +
                ".chapter-meta, .back-link, .chapter-kicker, .chapter-title, " +
                ".chapter-subtitle, button, form, input, nav, .pagination",
        ).remove()

        // Convert relative image URLs to absolute so they load correctly
        contentContainer.select("img").forEach { img ->
            val src = img.attr("src")
            if (src.isNotBlank() && !src.startsWith("http")) {
                val absoluteSrc = if (src.startsWith("//")) "https:$src" else "$baseUrl$src"
                img.attr("src", absoluteSrc)
            }
        }

        // Return the cleaned inner HTML (preserves all tags, including images)
        return contentContainer.html()
    }

    private suspend fun fetchChapterHtmlViaWebView(url: String): String = runCatching {
        runWebView<String>(timeout = 60.seconds) {
            blockImages = true
            poll(1.seconds) {
                evaluateJs("document.querySelector('$CONTENT_SELECTOR') ? document.documentElement.outerHTML : null") { result ->
                    if (result != "null") resolve(result.parseAs<String>())
                }
            }
            loadUrl(url)
        }
    }.getOrElse { error ->
        if (error is CancellationException) throw error
        throw Exception("Couldn't pass the Cloudflare check. Open the chapter in WebView, then retry.")
    }

    // ======================== Filters ========================

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        SortFilter(),
        StatusFilter(),
        GenreModeFilter(),
        GenreFilter(),
        Filter.Header("Separate tags with commas, put - before a tag to exclude it"),
        TagFilter(),
        CountryFilter(),
        SearchInFilter(),
        TextFilter("Author", "author"),
        TextFilter("Translator group", "translator_group"),
        TextFilter("Uploader", "uploader"),
        TextFilter("Minimum chapters", "chapters_min"),
        TextFilter("Maximum chapters", "chapters_max"),
        LetterFilter(),
        LowQualityFilter(),
        ImagesFilter(),
    )

    // ======================== Helpers ========================

    private val chapterPathRegex = Regex("""chapter\.php\?hash=([0-9a-f]+)&ch=(\w+)""")

    companion object {
        private const val CONTENT_SELECTOR = "div.reader, div.chapter-content, div.content, div.chapter-body"
    }
}
