package eu.kanade.tachiyomi.novelextension.en.readfromnet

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
import okhttp3.HttpUrl
import okhttp3.Request
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import java.net.URLEncoder

/**
 * ReadFromNet novel source - ported from LN Reader plugin
 * @see https://github.com/LNReader/lnreader-plugins readfrom.ts
 */
@Source
abstract class ReadFromNet :
    KeiSource(),
    NovelSource {

    override val supportsLatest = true

    // Detail-page hrefs are bare filenames at domain root (e.g. "some-book.html"), no site-path
    // prefix.
    private val mangaPathTemplate: SlugPath = SlugPath("/")

    override fun getMangaUrl(manga: SManga): String = mangaPathTemplate.absolute(baseUrl, manga.url)
    // ======================== Popular ========================

    protected open fun buildPopularMangaRequest(page: Int): Request = Request.Builder().url("$baseUrl/allbooks/page/$page/").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val popularRequest = buildPopularMangaRequest(page)
        val doc = client.get(popularRequest.url, popularRequest.headers, Fetch.DOCUMENT).asJsoup()
        val novels = parseNovels(doc, isSearch = false)
        val hasNextPage = doc.selectFirst("div.navigation .page_next a[href]") != null
        return MangasPage(novels, hasNextPage)
    }
    // ======================== Latest ========================

    protected open fun buildLatestUpdatesRequest(page: Int): Request = Request.Builder().url("$baseUrl/last_added_books/page/$page/").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()

    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val latestRequest = buildLatestUpdatesRequest(page)
        val doc = client.get(latestRequest.url, latestRequest.headers, Fetch.DOCUMENT).asJsoup()
        val novels = parseNovels(doc, isSearch = false)
        val hasNextPage = doc.selectFirst("div.navigation .page_next a[href]") != null
        return MangasPage(novels, hasNextPage)
    }
    // ======================== Search ========================

    protected open fun buildSearchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        return Request.Builder().url("$baseUrl/build_in_search/?q=$encodedQuery").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val searchRequest = buildSearchMangaRequest(page, query, filters)
        val doc = client.get(searchRequest.url, searchRequest.headers, Fetch.DOCUMENT).asJsoup()
        // LN Reader: search uses "div.text > article.box" selector
        val novels = parseNovels(doc, isSearch = true)
        return MangasPage(novels, false) // Search doesn't support pagination
    }
    // ======================== Parsing ========================

    private fun parseNovels(doc: Document, isSearch: Boolean): List<SManga> {
        // LN Reader uses different selectors for search vs browse
        val selector = if (isSearch) "div.text > article.box" else "#dle-content > article.box"

        return doc.select(selector).mapNotNull { element ->
            try {
                val titleElement = element.selectFirst("h2.title a") ?: return@mapNotNull null
                val title = titleElement.text()
                val cover = element.selectFirst("img")?.attr("src") ?: ""

                SManga.create().apply {
                    this.title = title
                    setSlugUrl(mangaPathTemplate, titleElement.attr("href"))
                    thumbnailUrl = cover
                }
            } catch (e: Exception) {
                null
            }
        }
    }
    // ======================== Details + Chapters ========================

    protected open fun buildMangaDetailsRequest(manga: SManga): Request = Request.Builder().url(mangaPathTemplate.absolute(baseUrl, manga.url)).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        // Details and the chapter list both live on the same novel page - fetch it once.
        val mangaDetailsRequest = buildMangaDetailsRequest(manga)
        val response = client.get(mangaDetailsRequest.url, mangaDetailsRequest.headers, Fetch.DOCUMENT)
        val novelPath = response.request.url.encodedPath
        val doc = response.asJsoup()

        val updatedManga = if (fetchDetails) parseMangaDetails(doc) else manga
        val updatedChapters = if (fetchChapters) parseChapterList(doc, novelPath) else chapters

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val mangaUrl = mangaPathTemplate.slug(url.encodedPath)
        val response = client.get(url, headers, Fetch.DOCUMENT, ensureSuccess = false)
        if (!response.isSuccessful) return null
        return parseMangaDetails(response.asJsoup()).apply { this.url = mangaUrl }
    }

    private fun parseMangaDetails(doc: Document): SManga = SManga.create().apply {
        // LN Reader: splits by ", \n\n" and takes first part
        title = doc.selectFirst("center > h2.title")?.text()
            ?.split(", \n\n")?.firstOrNull()?.trim() ?: ""

        thumbnailUrl = doc.selectFirst("article.box > div > center > div > a > img")?.attr("src")

        val descElement = doc.selectFirst("div.text3, div.text5")
        descElement?.select(".coll-ellipsis, a")?.remove()
        // Include hidden content (from .coll-hidden span)
        val hiddenContent = descElement?.selectFirst("span.coll-hidden")?.text() ?: ""
        var desc = (descElement?.text() ?: "") + " " + hiddenContent

        // LN Reader: Add series info if present (center > b:has(a) with /series.html link)
        val seriesElement = doc.select("center > b:has(a)").firstOrNull { el ->
            el.selectFirst("a")?.attr("href")?.startsWith("/series.html") == true
        }
        if (seriesElement != null) {
            desc = "${seriesElement.text()}\n\n$desc"
        }
        description = desc.trim()

        author = doc.select("h4 > a").firstOrNull()?.text()
        genre = doc.select("h2 > a")
            .toList()
            .filter { it.attr("title").startsWith("Genre - ") }
            .joinToString { it.text() }

        // LN Reader: checks for status text
        status = when {
            doc.text().contains("Completed", ignoreCase = true) -> SManga.Status.COMPLETED
            doc.text().contains("Ongoing", ignoreCase = true) -> SManga.Status.ONGOING
            else -> SManga.Status.UNKNOWN
        }
    }

    private fun parseChapterList(doc: Document, novelPath: String): List<SChapter> {
        val chapters = mutableListOf<SChapter>()
        // LN Reader: First chapter is the page itself (page 1)
        chapters.add(
            SChapter.create().apply {
                name = "1"
                url = novelPath
                chapterNumber = 1f
            },
        )

        // LN Reader: Get pagination from div.pages > a
        doc.selectFirst("div.pages")?.select("> a")?.forEachIndexed { index, element ->
            // LN Reader: .replace('https://readfrom.net/', '').replace(/^\//, '')
            var chapterUrl = element.attr("href")
                .replace("https://readfrom.net", "")
                .replace(baseUrl, "")

            if (!chapterUrl.startsWith("/")) {
                chapterUrl = "/$chapterUrl"
            }

            val chapterName = element.text()

            chapters.add(
                SChapter.create().apply {
                    name = chapterName
                    url = chapterUrl
                    chapterNumber = (index + 2).toFloat()
                },
            )
        }

        return chapters.reversed()
    }
    // ======================== Pages ========================

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapter.url))
    // ======================== Novel Content ========================

    override suspend fun fetchPageText(page: Page): String {
        val pageUrl = if (page.url.startsWith("http")) page.url else baseUrl + page.url
        val response = client.get(pageUrl, headers, Fetch.DOCUMENT)
        val doc = response.asJsoup()

        val textElement = doc.selectFirst("#textToRead") ?: return ""

        // LN Reader: Remove empty spans and center elements
        textElement.select("span:empty, center").remove()

        var paragraph = StringBuilder()

        return buildString {
            // LN Reader: Process child nodes, accumulating text into paragraphs
            // When hitting an Element node, flush the paragraph and add the element
            textElement.childNodes().forEach { node ->
                when {
                    node is TextNode -> {
                        val content = node.text()
                        if (content.isNotEmpty()) {
                            paragraph.append(content).append(" ")
                        }
                    }

                    node is Element -> {
                        // Flush accumulated text as paragraph
                        if (paragraph.isNotEmpty()) {
                            append("<p>").append(paragraph.toString().trim()).append("</p>")
                            paragraph = StringBuilder()
                        }
                        if (node.tagName() != "br") {
                            append(node.outerHtml())
                        }
                    }
                }
            }

            if (paragraph.isNotEmpty()) {
                append("<p>").append(paragraph.toString().trim()).append("</p>")
            }
        }
    }
}
