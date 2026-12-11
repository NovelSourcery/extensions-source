package eu.kanade.tachiyomi.multisrc.readwn

import eu.kanade.tachiyomi.source.NovelSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.network.DEFAULT_CACHE_CONTROL
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.SlugPath
import keiyoushi.utils.asJsoup
import keiyoushi.utils.setNameWithoutNumber
import kotlinx.serialization.json.JsonElement
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * ReadWN multisrc base class.
 * Ported from LNReader TypeScript plugin.
 *
 * Sites using this template:
 * - readwn.com
 * - fansmtl.com
 * - wuxiaspace.com
 */
abstract class ReadWN :
    KeiSource(),
    NovelSource {

    override val supportsLatest = true

    override fun Headers.Builder.configureHeaders(): Headers.Builder = this
        .add("Referer", "$baseUrl/")

    /**
     * The site's novel detail URL shape, as `/novel/<slug>.html`. [SManga.url] is stored as
     * the bare slug (see [SlugPath]); a stored value starting with "/" is a pre-existing
     * full-path entry from before this source adopted slug storage, and is resolved unchanged
     * regardless of this template.
     */
    protected open val mangaPathTemplate: SlugPath = SlugPath("/novel/", ".html")

    protected open val chapterPathTemplate: SlugPath = SlugPath("/novel/", ".html")

    private fun storedChapterUrl(path: String): String = if (path.startsWith("/novel/") && path.endsWith(".html") && path.length > "/novel/.html".length) {
        chapterPathTemplate.slug(path)
    } else {
        path
    }

    /** Stores [SManga.url] as a bare slug via [mangaPathTemplate]. */
    protected fun SManga.setSlugUrl(href: String) = setSlugUrl(mangaPathTemplate, href)

    // ======================== Popular ========================

    protected open fun buildPopularMangaRequest(page: Int): Request {
        // /list/all/all-newstime-{page-1}.html
        val url = "$baseUrl/list/all/all-newstime-${page - 1}.html"
        return Request.Builder().url(url).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    }

    override suspend fun getPopularMangaList(page: Int): MangasPage = parseMangaListResponse(client.newCall(buildPopularMangaRequest(page)).execute(), popularMangaSelector(), popularMangaNextPageSelector(), ::popularMangaFromElement)

    protected fun parseMangaListResponse(
        response: Response,
        selector: String,
        nextPageSelector: String?,
        fromElement: (Element) -> SManga,
    ): MangasPage {
        val document = response.asJsoup()
        val mangas = document.select(selector).map { fromElement(it) }
        val hasNextPage = nextPageSelector?.let { document.selectFirst(it) != null } ?: false
        return MangasPage(mangas, hasNextPage)
    }

    protected open fun popularMangaSelector() = "li.novel-item"

    protected open fun popularMangaFromElement(element: Element): SManga = SManga.create().apply {
        val link = element.selectFirst("a[href]")
        if (link != null) {
            val href = link.attr("abs:href")
            if (href.isNotBlank()) {
                setSlugUrl(href)
            }
        }
        title = element.selectFirst("h4")?.text() ?: ""
        thumbnailUrl = element.selectFirst(".novel-cover img")?.let {
            val src = it.attr("data-src").ifEmpty { it.attr("src") }
            if (src.startsWith("/")) "$baseUrl$src" else src
        }
    }

    protected open fun popularMangaNextPageSelector(): String? = ".pagination a.next"

    // ======================== Latest ========================

    protected open fun buildLatestUpdatesRequest(page: Int): Request {
        val url = "$baseUrl/list/all/all-lastdotime-${page - 1}.html"
        return Request.Builder().url(url).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    }

    override suspend fun getLatestMangaList(page: Int): MangasPage = parseMangaListResponse(client.newCall(buildLatestUpdatesRequest(page)).execute(), latestUpdatesSelector(), latestUpdatesNextPageSelector(), ::latestUpdatesFromElement)

    protected open fun latestUpdatesSelector() = popularMangaSelector()

    protected open fun latestUpdatesFromElement(element: Element) = popularMangaFromElement(element)

    protected open fun latestUpdatesNextPageSelector(): String? = popularMangaNextPageSelector()

    // ======================== Search ========================

    protected open fun buildSearchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        // If there's a search query, use POST search
        if (query.isNotBlank()) {
            val body = FormBody.Builder()
                .add("show", "title")
                .add("tempid", "1")
                .add("tbname", "news")
                .add("keyboard", query)
                .build()

            return Request.Builder().url("$baseUrl/e/search/index.php").headers(
                headers.newBuilder()
                    .add("Content-Type", "application/x-www-form-urlencoded")
                    .add("Referer", "$baseUrl/search.html")
                    .add("Origin", baseUrl)
                    .build(),
            ).post(body).build()
        }

        // Otherwise, use filters with list URL
        // URL format: /list/{genre}/{status}-{sort}-{page}.html
        var genre = "all"
        var status = "all"
        var sort = "newstime"

        filters.forEach { filter ->
            when (filter) {
                is GenreFilter -> {
                    if (filter.state > 0) {
                        genre = genreValues[filter.state].lowercase().replace(" ", "-")
                    }
                }

                is StatusFilter -> {
                    if (filter.state > 0) {
                        status = when (filter.state) {
                            1 -> "ongoing"
                            2 -> "completed"
                            else -> "all"
                        }
                    }
                }

                is SortFilter -> {
                    sort = when (filter.state) {
                        0 -> "lastdotime"

                        // Latest
                        1 -> "newstime"

                        // Popular (new)
                        2 -> "allvisit"

                        // Views
                        else -> "newstime"
                    }
                }

                else -> {}
            }
        }

        val url = "$baseUrl/list/$genre/$status-$sort-${page - 1}.html"
        return Request.Builder().url(url).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage = parseMangaListResponse(client.newCall(buildSearchMangaRequest(page, query, filters)).execute(), searchMangaSelector(), searchMangaNextPageSelector(), ::searchMangaFromElement)

    protected open fun searchMangaSelector() = popularMangaSelector()

    protected open fun searchMangaFromElement(element: Element) = popularMangaFromElement(element)

    protected open fun searchMangaNextPageSelector(): String? = null // Search doesn't have pagination

    // ======================== Details + Chapters ========================

    protected open fun buildMangaDetailsRequest(manga: SManga): Request = Request.Builder().url(mangaPathTemplate.absolute(baseUrl, manga.url)).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        // Details and the chapter list both live on the same novel page - fetch it once.
        val response = client.newCall(buildMangaDetailsRequest(manga)).execute().requireSuccess()
        val novelPath = response.request.url.encodedPath
        val document = response.asJsoup()

        val updatedManga = if (fetchDetails) mangaDetailsParse(document) else manga
        val updatedChapters = if (fetchChapters) parseChapterList(document, novelPath) else chapters

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    protected open fun mangaDetailsParse(document: Document): SManga = SManga.create().apply {
        title = document.selectFirst("h1.novel-title")?.text() ?: ""
        author = document.selectFirst("span[itemprop=author]")?.text()
        thumbnailUrl = document.selectFirst("figure.cover img")?.let {
            val src = it.attr("data-src").ifEmpty { it.attr("src") }
            if (src.startsWith("/")) "$baseUrl$src" else src
        }
        description = document.selectFirst(".summary")?.text()
            ?.replace("Summary", "")?.trim()
        genre = document.select("div.categories ul li").joinToString { it.text() }

        // Get status from header stats
        document.select("div.header-stats span").forEach { span ->
            if (span.selectFirst("small")?.text() == "Status") {
                status = when (span.selectFirst("strong")?.text()?.lowercase()) {
                    "ongoing" -> SManga.Status.ONGOING
                    "completed" -> SManga.Status.COMPLETED
                    else -> SManga.Status.UNKNOWN
                }
            }
        }
    }

    protected open fun parseChapterList(document: Document, novelPath: String): List<SChapter> {
        val chapters = parseChapterElements(document).toMutableList()

        // the header count and "Latest Release" repeat stray chapters with bogus numbers, so read the real tail from the last list page
        val lastPageLink = document.select("#chpagedlist .pagination a[href*=fy.php]")
            .maxByOrNull { pageIndex(it.attr("href")) ?: -1 }
        val lastPage = lastPageLink?.let { pageIndex(it.attr("href")) } ?: 0
        if (lastPage == 0 || chapters.isEmpty()) return chapters.reversed()

        val lastListedNo = chapterNo(chapters.last().url) ?: chapters.size
        val tail = client.newCall(Request.Builder().url(lastPageLink!!.attr("abs:href")).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()).execute().requireSuccess().asJsoup()
            .let(::parseChapterElements)
            .mapNotNull { chapter -> chapterNo(chapter.url)?.takeIf { it > lastListedNo }?.let { it to chapter } }
            .sortedBy { it.first }

        val positionLimit = (lastPage + 1) * chapters.size + MAX_NUMBER_JUMP
        var regularMax = tail.firstOrNull()?.first?.takeIf { it <= positionLimit } ?: lastListedNo
        for ((number, _) in tail) {
            if (number - regularMax > MAX_NUMBER_JUMP) break
            regularMax = number
        }
        val regular = tail.filter { it.first <= regularMax }
        val strays = tail.filter { it.first > regularMax }

        val firstTailNo = regular.firstOrNull()?.first ?: (regularMax + 1)
        for (i in (lastListedNo + 1) until firstTailNo) {
            chapters.add(generatedChapter(novelPath, i))
        }
        regular.forEach { (number, chapter) -> chapters.add(chapter.apply { chapterNumber = number.toFloat() }) }
        strays.forEach { (_, chapter) -> chapters.add(chapter.apply { chapterNumber = -1f }) }

        return chapters.reversed()
    }

    private fun parseChapterElements(document: Document): List<SChapter> = document.select(".chapter-list li").mapIndexed { index, element ->
        SChapter.create().apply {
            element.selectFirst("a")?.let {
                setUrlWithoutDomain(it.attr("abs:href"))
                url = storedChapterUrl(url)
            }
            chapterNumber = (chapterNo(url) ?: index + 1).toFloat()
            setNameWithoutNumber(element.selectFirst("a .chapter-title")?.text().orEmpty())

            val releaseTime = element.selectFirst("a .chapter-update")?.text()
            dateUpload = releaseTime?.let { parseRelativeDate(it) } ?: 0L
        }
    }

    private fun Response.requireSuccess(): Response {
        if (!isSuccessful) {
            close()
            throw IOException("HTTP error $code")
        }
        return this
    }

    private fun pageIndex(href: String): Int? = href.substringAfter("page=", "").substringBefore("&").toIntOrNull()

    private fun chapterNo(path: String): Int? = path.substringAfterLast("_").substringBefore(".html").toIntOrNull()

    private fun generatedChapter(novelPath: String, number: Int) = SChapter.create().apply {
        url = storedChapterUrl(novelPath.replace(".html", "_$number.html"))
        name = ""
        chapterNumber = number.toFloat()
    }

    private fun parseRelativeDate(dateStr: String): Long {
        if (!dateStr.contains("ago")) {
            return try {
                DATE_FORMAT.parse(dateStr)?.time ?: 0L
            } catch (e: Exception) {
                0L
            }
        }

        val number = dateStr.substringBefore(" ").toIntOrNull() ?: return 0L
        val calendar = Calendar.getInstance()

        when {
            dateStr.contains("hour") -> calendar.add(Calendar.HOUR_OF_DAY, -number)
            dateStr.contains("day") -> calendar.add(Calendar.DAY_OF_MONTH, -number)
            dateStr.contains("month") -> calendar.add(Calendar.MONTH, -number)
            dateStr.contains("year") -> calendar.add(Calendar.YEAR, -number)
        }

        return calendar.timeInMillis
    }

    override fun getMangaUrl(manga: SManga): String = mangaPathTemplate.absolute(baseUrl, manga.url)

    override fun getChapterUrl(chapter: SChapter): String = chapterPathTemplate.absolute(baseUrl, chapter.url)

    override suspend fun getMangaByUrl(url: HttpUrl): SManga {
        val manga = SManga.create().apply { this.url = mangaPathTemplate.slug(url.encodedPath) }
        val doc = client.newCall(buildMangaDetailsRequest(manga)).execute().asJsoup()
        return mangaDetailsParse(doc).apply { this.url = manga.url }
    }

    // ======================== Pages ========================

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapter.url))

    // ======================== Novel Content ========================

    override suspend fun fetchPageText(page: Page): String {
        val response = client.newCall(Request.Builder().url(chapterPathTemplate.absolute(baseUrl, page.url)).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()).execute()
        val content = response.asJsoup().selectFirst(".chapter-content") ?: return ""
        content.select("script, div[align=center]:has(script)").remove()
        return content.html()
    }

    // ======================== Filters ========================

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Note: Filters are ignored when searching by text"),
        Filter.Separator(),
        GenreFilter(),
        StatusFilter(),
        SortFilter(),
    )

    protected open val genreValues = arrayOf(
        "All", "Action", "Adult", "Adventure", "Comedy", "Drama",
        "Ecchi", "Fantasy", "Gender Bender", "Harem", "Historical",
        "Horror", "Josei", "Martial Arts", "Mature", "Mecha",
        "Mystery", "Psychological", "Romance", "School Life",
        "Sci-fi", "Seinen", "Shoujo", "Shounen", "Slice of Life",
        "Smut", "Sports", "Supernatural", "Tragedy", "Wuxia", "Xianxia", "Xuanhuan", "Yaoi",
    )

    protected class GenreFilter(genres: Array<String> = defaultGenres) : Filter.Select<String>("Genre", genres, 0) {
        companion object {
            val defaultGenres = arrayOf(
                "All", "Action", "Adult", "Adventure", "Comedy", "Drama",
                "Ecchi", "Fantasy", "Gender Bender", "Harem", "Historical",
                "Horror", "Josei", "Martial Arts", "Mature", "Mecha",
                "Mystery", "Psychological", "Romance", "School Life",
                "Sci-fi", "Seinen", "Shoujo", "Shounen", "Slice of Life",
                "Smut", "Sports", "Supernatural", "Tragedy", "Wuxia", "Xianxia", "Xuanhuan", "Yaoi",
            )
        }
    }

    protected class StatusFilter :
        Filter.Select<String>(
            "Status",
            arrayOf("All", "Ongoing", "Completed"),
            0,
        )

    protected class SortFilter :
        Filter.Select<String>(
            "Sort by",
            arrayOf("Latest", "New", "Views"),
            0,
        )

    companion object {
        private val DATE_FORMAT = SimpleDateFormat("MMM dd, yyyy", Locale.US)
        private const val MAX_NUMBER_JUMP = 1000
    }
}
