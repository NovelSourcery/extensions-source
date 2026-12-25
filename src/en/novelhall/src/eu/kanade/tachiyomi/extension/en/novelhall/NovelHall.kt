package eu.kanade.tachiyomi.novelextension.en.novelhall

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
import keiyoushi.utils.SlugPath
import keiyoushi.utils.asJsoup
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup

@Source
abstract class NovelHall :
    KeiSource(),
    NovelSource {

    override val supportsLatest = true

    /**
     * The site's novel detail URL shape is a bare root-level path (no fixed prefix/suffix).
     * [SManga.url] is stored as the bare slug (see [SlugPath]); a stored value starting with
     * "/" is a pre-existing full-path entry from before this source adopted slug storage, and
     * is resolved unchanged regardless of this template.
     */
    protected open val mangaPathTemplate: SlugPath = SlugPath("/")

    // Auto-detected genre slug from page 1 pagination links
    // e.g. /genre/action/ shows pagination with /genre/action3/2/ → slug = "action3"
    private var lastGenreSlug: String? = null
    private var lastGenreName: String? = null

    protected open fun buildPopularMangaRequest(page: Int): Request = Request.Builder().url(if (page <= 1) "$baseUrl/all2022.html" else "$baseUrl/all2022-$page.html").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val popularRequest = buildPopularMangaRequest(page)
        val response = client.get(popularRequest.url, popularRequest.headers, Fetch.DOCUMENT)
        val document = response.asJsoup()
        return parseNovelList(document, response.request.url.toString())
    }

    private fun parseNovelList(document: org.jsoup.nodes.Document, requestUrl: String = ""): MangasPage {
        // Try list format first (li.btm)
        var novels = document.select("li.btm").mapNotNull { element ->
            val link = element.selectFirst("a") ?: return@mapNotNull null
            val href = novelPath(link.attr("href")) ?: return@mapNotNull null

            SManga.create().apply {
                url = mangaPathTemplate.slug(href)
                title = element.text()
                thumbnailUrl = null // No cover in list view
            }
        }

        // If no results from list format, try table format
        if (novels.isEmpty()) {
            novels = document.select(".section3 table tr, table.table tbody tr, table tr").mapNotNull { row ->
                val (link, href) = row.select("td a[href]").firstNotNullOfOrNull { a ->
                    novelPath(a.attr("href"))?.let { a to it }
                } ?: return@mapNotNull null

                SManga.create().apply {
                    url = mangaPathTemplate.slug(href)
                    title = link.text()
                    thumbnailUrl = null
                }
            }.distinctBy { it.url }
        }

        // Only page when the site exposes a real "next" pagination link. The all2022 list and
        // genre pages render a `.pagination`/`.page` block; absence means a single static page.
        val currentPage = Regex("(?:all2022-|/)(\\d+)(?:\\.html|/?$)").find(requestUrl)
            ?.groupValues?.get(1)?.toIntOrNull() ?: 1
        // NovelHall renders pagination as `.page-nav` with a rel=next anchor and a "last page" link.
        val nextByLink = document.selectFirst("div.page-nav a[rel=next], div.pagination a[rel=next]") != null ||
            document.select("div.page-nav a, div.pagination a, ul.pagination a").any { a ->
                val text = a.text()
                text.equals("next page", true) || text.equals("Next", true) || text.contains(">") ||
                    (text.toIntOrNull()?.let { it > currentPage } == true)
            }
        val hasNextPage = nextByLink && novels.isNotEmpty()

        return MangasPage(novels, hasNextPage)
    }

    // Older entries may hold absolute urls on the bare host, which no longer serves novel pages.
    private fun siteUrl(stored: String): String = baseUrl + stored.replace(HOST_PREFIX_REGEX, "")

    private fun novelPath(href: String): String? = href.replace(HOST_PREFIX_REGEX, "").takeIf { NOVEL_PATH_REGEX.matches(it) }

    protected open fun buildLatestUpdatesRequest(page: Int): Request = if (page <= 1) Request.Builder().url("$baseUrl/lastupdate.html").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build() else buildPopularMangaRequest(page - 1)

    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val latestRequest = buildLatestUpdatesRequest(page)
        val response = client.get(latestRequest.url, latestRequest.headers, Fetch.DOCUMENT)
        val document = response.asJsoup()
        if (page > 1) return parseNovelList(document, response.request.url.toString())
        val novels = parseNovelList(document).mangas
        return MangasPage(novels, novels.isNotEmpty())
    }

    protected open fun buildSearchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        if (query.isNotBlank()) {
            val url = "$baseUrl/index.php?s=so&module=book&keyword=${java.net.URLEncoder.encode(query, "UTF-8")}"
            return Request.Builder().url(url).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
        }

        filters.forEach { filter ->
            when (filter) {
                is GenreFilter -> {
                    val selectedGenre = filter.getSelectedGenre()
                    if (selectedGenre != null) {
                        return if (page == 1) {
                            Request.Builder().url("$baseUrl/genre/$selectedGenre/").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
                        } else {
                            Request.Builder().url("$baseUrl/genre/$selectedGenre/$page/").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
                        }
                    }
                }

                is SortFilter -> {
                    val selectedSort = filter.getSelectedSort()
                    if (selectedSort != null) {
                        return Request.Builder().url("$baseUrl/$selectedSort").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
                    }
                }

                else -> {}
            }
        }

        return buildPopularMangaRequest(page)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val request = buildSearchMangaRequest(page, query, filters)
        val requestUrl = request.url.toString()
        val response = client.get(request.url, request.headers, Fetch.DOCUMENT)

        if (requestUrl.contains("/genre/") || requestUrl.contains("/type/") ||
            requestUrl.contains("/lastupdate") || requestUrl.contains("all2022")
        ) {
            val document = response.asJsoup()
            return parseNovelList(document, requestUrl)
        }

        val document = response.asJsoup()

        val novels = document.select("table tr").mapNotNull { row ->
            val link = row.selectFirst("td:nth-child(2) a") ?: return@mapNotNull null
            val href = link.attr("href")
            if (href.isBlank()) return@mapNotNull null

            val name = row.selectFirst("td:nth-child(2)")?.text()
                ?.replace(Regex("\\t+"), "")
                ?.replace("\n", " ")
                ?.trim() ?: return@mapNotNull null

            SManga.create().apply {
                url = mangaPathTemplate.slug(href)
                title = name
                thumbnailUrl = null
            }
        }

        return MangasPage(novels, false)
    }

    protected open fun buildMangaDetailsRequest(manga: SManga): Request {
        val resolved = mangaPathTemplate.resolve(manga.url)
        val url = siteUrl(resolved)
        return Request.Builder().url(url).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        // Details and the chapter list both live on the same novel page - fetch it once.
        val mangaDetailsRequest = buildMangaDetailsRequest(manga)
        val response = client.get(mangaDetailsRequest.url, mangaDetailsRequest.headers, Fetch.DOCUMENT)
        val document = response.asJsoup()

        val updatedManga = if (fetchDetails) parseMangaDetails(document, response) else manga
        val updatedChapters = if (fetchChapters) parseChapterList(document) else chapters

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private fun parseMangaDetails(document: org.jsoup.nodes.Document, response: Response): SManga = SManga.create().apply {
        url = mangaPathTemplate.slug(response.request.url.encodedPath)

        title = document.selectFirst(".book-info h1")?.text()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.substringBeforeLast(" - Novelhall")?.trim()?.takeIf { it.isNotBlank() }
            ?: throw Exception("Novel title not found")

        thumbnailUrl = document.selectFirst("meta[property=og:image]")?.attr("content")

        // The full untruncated synopsis lives in the hidden js-close-wrap span
        description = (
            document.selectFirst("span.js-close-wrap")
                ?: document.selectFirst(".intro")
            )?.let { el ->
            el.select("br").forEach { it.after("\\n") }
            el.select("p").forEach { it.after("\\n\\n") }
            el.text()
                .replace("\\n", "\n")
                .replace(Regex(" *\n *"), "\n")
                .replace(Regex("\n{3,}"), "\n\n")
                .trim()
        }

        // Parse author - remove "Author：" prefix
        val totalSection = document.selectFirst(".total")
        totalSection?.select("p")?.remove() // Remove p elements that might interfere

        author = totalSection?.select("span")?.find { it.text().contains("Author") }?.text()?.replace("Author：", "")?.trim()

        // Parse status
        val statusText = totalSection?.select("span")?.find { it.text().contains("Status") }?.text()?.replace("Status：", "")?.replace("Active", "Ongoing")?.trim()?.lowercase() ?: ""

        status = when {
            statusText.contains("ongoing") -> SManga.Status.ONGOING
            statusText.contains("completed") -> SManga.Status.COMPLETED
            statusText.contains("hiatus") -> SManga.Status.ON_HIATUS
            else -> SManga.Status.UNKNOWN
        }

        // Parse genres
        genre = totalSection?.select("a")?.map { it.text() }?.joinToString()
    }

    private fun parseChapterList(document: org.jsoup.nodes.Document): List<SChapter> {
        val chapters = document.select("#morelist ul > li").mapNotNull { element ->
            val link = element.selectFirst("a") ?: return@mapNotNull null
            val href = link.attr("href")
            if (href.isBlank()) return@mapNotNull null

            SChapter.create().apply {
                url = href
                name = link.text()
            }
        }

        // Chapters on NovelHall are in ascending order (oldest first)
        // Return in descending order (newest first) for consistency
        return chapters.reversed()
    }

    override fun getMangaUrl(manga: SManga): String = siteUrl(mangaPathTemplate.resolve(manga.url))

    override fun getChapterUrl(chapter: SChapter): String = siteUrl(chapter.url)

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val manga = SManga.create().apply { this.url = mangaPathTemplate.slug(url.encodedPath) }
        val mangaDetailsRequest = buildMangaDetailsRequest(manga)
        val response = client.get(mangaDetailsRequest.url, mangaDetailsRequest.headers, Fetch.DOCUMENT, ensureSuccess = false)
        if (!response.isSuccessful) return null
        val document = response.asJsoup()
        return parseMangaDetails(document, response)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapter.url))

    override suspend fun fetchPageText(page: Page): String {
        val pageUrl = siteUrl(page.url)
        val response = client.get(pageUrl, headers, Fetch.DOCUMENT)
        val document = response.asJsoup()

        // Parse chapter content from #htmlContent div
        val contentSection = document.selectFirst("#htmlContent")

        return buildString {
            contentSection?.let { section ->
                // Process all children
                section.children().forEach { element ->
                    when (element.tagName()) {
                        "p" -> {
                            val text = element.text()
                            if (!text.isNullOrEmpty()) {
                                append("<p>$text</p>\n")
                            }
                        }

                        "br" -> {
                            // Ignore line breaks, they're handled by paragraph structure
                        }

                        "h1", "h2", "h3", "h4" -> {
                            append("<h3>${element.text()}</h3>\n")
                        }

                        "img" -> {
                            val src = element.absUrl("src")
                            if (src.isNotEmpty()) {
                                append("<img src=\"$src\">\n")
                            }
                        }
                    }
                }

                // If no structured content, get raw HTML and convert to paragraphs
                if (isEmpty()) {
                    val html = section.html()
                    // Split by <br> tags and wrap each segment in paragraphs
                    html.split(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE))
                        .map { it.trim() }
                        .filter { it.isNotBlank() && !it.startsWith("<script") }
                        .forEach { segment ->
                            val cleanText = Jsoup.parse(segment).text()
                            if (cleanText.isNotBlank()) {
                                append("<p>$cleanText</p>\n")
                            }
                        }
                }
            }
        }
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Note: Sort, Genre, and Search are mutually exclusive"),
        Filter.Separator(),
        SortFilter(),
        GenreFilter(),
    )

    class SortFilter : Filter.Select<String>("Sort/List", sortOptions.map { it.first }.toTypedArray()) {
        fun getSelectedSort(): String? = if (state > 0 && state < sortOptions.size) sortOptions[state].second else null
    }

    class GenreFilter : Filter.Select<String>("Genre", genres.map { it.first }.toTypedArray()) {
        fun getSelectedGenre(): String? = if (state > 0 && state < genres.size) genres[state].second else null
    }

    companion object {
        private val HOST_PREFIX_REGEX = Regex("""^(?:https?:)?//[^/]+""")
        private val NOVEL_PATH_REGEX = Regex("""/[^/]+-\d+/?""")

        private val sortOptions = listOf(
            Pair("Default (Popular)", ""),
            Pair("Latest Updates", "lastupdate.html"),
        )

        // Genre paths are specific so we use these values
        private val genres = listOf(
            Pair("All", ""),
            Pair("Fantasy", "fantasy20223"),
            Pair("Romance", "romance20223"),
            Pair("Romantic", "romantic3"),
            Pair("Modern Romance", "modern_romance"),
            Pair("CEO", "ceo2022"),
            Pair("Action", "action3"),
            Pair("Urban", "urban"),
            Pair("Billionaire", "billionaire20223"),
            Pair("Modern Life", "modern_life"),
            Pair("Historical Romance", "historical_romance2023"),
            Pair("Adult", "adult"),
            Pair("Game", "game20233"),
            Pair("Xianxia", "xianxia2022"),
            Pair("Sci-fi", "scifi"),
            Pair("Historical", "historical2023"),
            Pair("Drama", "drama20233"),
            Pair("Urban Life", "urban_life"),
            Pair("Harem", "harem20223"),
            Pair("Fantasy Romance", "fantasy_romance"),
            Pair("Comedy", "comedy3"),
            Pair("Adventure", "adventure"),
            Pair("Farming", "farming2023"),
            Pair("Military", "military2023"),
            Pair("Son-In-Law", "soninlaw2022"),
            Pair("Wuxia", "wuxia"),
            Pair("Games", "games3"),
            Pair("Josei", "josei"),
            Pair("Ecchi", "ecchi"),
            Pair("Mystery", "mystery"),
            Pair("School Life", "school_life"),
        )
    }
}
