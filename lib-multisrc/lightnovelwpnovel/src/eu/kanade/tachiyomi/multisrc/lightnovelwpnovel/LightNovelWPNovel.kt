package eu.kanade.tachiyomi.multisrc.lightnovelwpnovel

import eu.kanade.tachiyomi.network.HttpException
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
import keiyoushi.utils.formattedText
import keiyoushi.utils.setAltTitles
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Base class for LightNovelWP Engine powered novel sites.
 * Handles common parsing and request logic.
 */
abstract class LightNovelWPNovel :
    KeiSource(),
    NovelSource {

    override val supportsLatest = true

    protected open val seriesPath = "series"
    protected open val reverseChapters: Boolean = false

    /**
     * The site's novel detail URL shape, as `/<seriesPath>/<slug>`. [SManga.url] is stored as
     * the bare slug (see [SlugPath]); a stored value starting with "/" is a pre-existing
     * full-path entry from before this source adopted slug storage, and is resolved unchanged
     * regardless of this template.
     */
    protected open val mangaPathTemplate: SlugPath get() = SlugPath("/$seriesPath/")

    protected open fun buildPopularMangaRequest(page: Int): Request {
        val url = "$baseUrl/$seriesPath?page=$page"
        return Request.Builder().url(url).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    }

    override suspend fun getPopularMangaList(page: Int): MangasPage = parseMangaListResponse(client.newCall(buildPopularMangaRequest(page)).execute())

    protected open fun buildLatestUpdatesRequest(page: Int): Request {
        val url = "$baseUrl/$seriesPath?page=$page&order=latest"
        return Request.Builder().url(url).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    }

    override suspend fun getLatestMangaList(page: Int): MangasPage = parseMangaListResponse(client.newCall(buildLatestUpdatesRequest(page)).execute())

    protected open fun buildSearchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        var url = if (query.isNotBlank()) {
            val pagePath = if (page > 1) "/page/$page" else ""
            "$baseUrl/$seriesPath$pagePath/?s=${query.replace(" ", "+")}"
        } else {
            "$baseUrl/$seriesPath?page=$page"
        }

        filters.forEach { filter ->
            when (filter) {
                is StatusFilter -> {
                    if (filter.state != 0) {
                        url += "&status=${filter.toUriPart()}"
                    }
                }

                is SortFilter -> {
                    if (filter.state != 0) {
                        url += "&order=${filter.toUriPart()}"
                    }
                }

                else -> {}
            }
        }

        return Request.Builder().url(url).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage = parseMangaListResponse(client.newCall(buildSearchMangaRequest(page, query, filters)).execute())

    protected open fun parseMangaListResponse(response: Response): MangasPage {
        val doc = response.asJsoup()
        val mangas = parseNovels(doc)
        val hasNextPage = doc.selectFirst(".pagination .next, .pagination a.next, .hpage a.r") != null
        return MangasPage(mangas, hasNextPage)
    }

    /**
     * Helper function to extract image URL from element with various attribute fallbacks
     */
    protected fun parseImageUrl(element: org.jsoup.nodes.Element?): String? = element?.attr("data-lazy-src")?.takeIf { it.isNotBlank() }
        ?: element?.attr("data-src")?.takeIf { it.isNotBlank() }
        ?: element?.attr("src")?.takeIf { it.isNotBlank() }
        ?: element?.attr("data-lazy-srcset")?.takeIf { it.isNotBlank() }?.split(" ")?.firstOrNull()

    protected fun parseNovels(doc: Document): List<SManga> {
        return doc.select("article").mapNotNull { element ->
            try {
                val titleElement = element.selectFirst("a[title]") ?: return@mapNotNull null
                val title = titleElement.attr("title")
                val url = titleElement.attr("href")
                // Try multiple image selectors - ts-post-image is used by LightNovelWP
                val image = element.selectFirst(".ts-post-image img, .ts-post-image, img.ts-post-image, img")
                val cover = parseImageUrl(image) ?: ""

                SManga.create().apply {
                    this.title = title
                    // Ensure URL is relative path, then store as a bare slug
                    val relativeUrl = when {
                        url.startsWith(baseUrl) -> url.removePrefix(baseUrl)

                        url.startsWith("http://") || url.startsWith("https://") -> {
                            try {
                                java.net.URI(url).path
                            } catch (e: Exception) {
                                url
                            }
                        }

                        url.startsWith("/") -> url

                        else -> "/$url"
                    }
                    this.url = mangaPathTemplate.slug(relativeUrl)
                    thumbnailUrl = cover
                }
            } catch (e: Exception) {
                null
            }
        }
    }

    protected open fun buildMangaDetailsRequest(manga: SManga): Request = Request.Builder().url(mangaPathTemplate.absolute(baseUrl, manga.url)).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        // Details and the chapter list both live on the same novel page - fetch it once.
        val doc = fetchNovelPage(buildMangaDetailsRequest(manga))

        val updatedManga = if (fetchDetails) parseMangaDetails(doc) else manga
        val updatedChapters = if (fetchChapters) parseChapterList(doc) else chapters

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    protected fun fetchNovelPage(request: Request): Document = client.newCall(request).execute().use { response ->
        val doc = response.asJsoup()
        checkBlocked(doc)
        if (!response.isSuccessful) throw HttpException(response.code)
        doc
    }

    protected fun checkBlocked(doc: Document) {
        val title = doc.title().trim()
        if (blockedTitles.any { title.equals(it, ignoreCase = true) } ||
            title.contains("Cloudflare", ignoreCase = true) ||
            doc.selectFirst("#challenge-form, #cf-wrapper, #challenge-running") != null
        ) {
            throw Exception("Blocked by site protection, open in WebView")
        }
    }

    protected open fun parseMangaDetails(doc: Document): SManga = SManga.create().apply {
        // Get cover from detail page
        val thumbImg = doc.selectFirst(".thumb img, .thumbook img, img.ts-post-image")
        thumbnailUrl = parseImageUrl(thumbImg)

        // Parse title from multiple sources - always set it since it's lateinit
        title = thumbImg?.attr("title")?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst(".entry-title")?.text()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")
                ?.substringBefore(" - ")?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("title")?.text()
                ?.substringBefore(" - ")?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst(".post-title h1")?.text()?.takeIf { it.isNotBlank() }
            ?: "Unknown Title"

        description = doc.selectFirst(".entry-content, [itemprop=description]")?.formattedText()?.trim() ?: ""

        val authorElement = doc.select(".spe span:contains(Author), .serl:contains(Author)").first()
        author = authorElement?.nextElementSibling()?.text()
            ?: authorElement?.parent()?.text()?.substringAfter("Author")?.replace(":", "")?.trim()
            ?: ""

        val artistElement = doc.select(".spe span:contains(Artist), .serl:contains(Artist)").first()
        artist = artistElement?.nextElementSibling()?.text()
            ?: artistElement?.parent()?.text()?.substringAfter("Artist")?.replace(":", "")?.trim()
            ?: ""

        genre = doc.select(".genxed a, .sertogenre a").joinToString { it.text() }

        // Parse alternative titles from info section
        val altNameText = doc.select(
            ".spe span:contains(Alternative), .spe span:contains(Alt), .infox .alternative, .seriestualt",
        ).firstOrNull()?.let { el ->
            el.nextElementSibling()?.text()?.takeIf { it.isNotBlank() }
                ?: el.parent()?.text()
                    ?.substringAfter("Alternative")?.substringAfter("Alt")
                    ?.replace(":", "")?.trim()?.takeIf { it.isNotBlank() }
        }
        if (!altNameText.isNullOrBlank()) {
            val titles = altNameText.split(",", ";")
                .map { it.trim() }
                .filter { it.isNotBlank() }
            setAltTitles(titles)
        }

        status = when {
            doc.select(".sertostat, .spe, .serl").text().contains("Completed", ignoreCase = true) -> SManga.Status.COMPLETED
            doc.select(".sertostat, .spe, .serl").text().contains("Ongoing", ignoreCase = true) -> SManga.Status.ONGOING
            doc.select(".sertostat, .spe, .serl").text().contains("Hiatus", ignoreCase = true) -> SManga.Status.ON_HIATUS
            else -> SManga.Status.UNKNOWN
        }
    }

    protected open fun parseChapterList(doc: Document): List<SChapter> {
        val chapters = mutableListOf<SChapter>()

        doc.select(".eplister li").forEach { element ->
            try {
                val linkElement = element.selectFirst("a") ?: return@forEach
                val url = linkElement.attr("href")

                // epl-num structure: <div class="epl-num"><span>Ch. 50</span><span><i class="fas fa-lock"></i></span></div>
                // The chapter number is in the FIRST span, second span may contain lock icon
                val eplNumElement = element.selectFirst(".epl-num")
                val chapterNum = eplNumElement?.selectFirst("span")?.text()
                    ?: eplNumElement?.ownText()
                    ?: ""
                val chapterTitle = element.selectFirst(".epl-title")?.text() ?: ""
                val dateStr = element.selectFirst(".epl-date")?.text() ?: ""

                // Check for locked status - look for lock icon or price indicator
                val isLocked = element.selectFirst(".fa-lock, .fas.fa-lock, i[class*='lock']") != null ||
                    element.select(".epl-price").text().let {
                        !it.contains("Free", ignoreCase = true) && it.isNotEmpty()
                    } || chapterNum.contains("🔒")

                var name = if (chapterTitle.isNotEmpty()) chapterTitle else "Chapter $chapterNum"
                if (isLocked) {
                    name = "🔒 $name"
                }

                // Extract chapter number from epl-num text (trailing digits)
                val extractedNumber = chapterNum.replace("🔒", "").trim()
                    .let { Regex("(\\d+)$").find(it)?.groupValues?.get(1)?.toFloatOrNull() }

                chapters.add(
                    SChapter.create().apply {
                        this.url = url.replace(baseUrl, "")
                        this.name = name
                        dateUpload = parseDate(dateStr)
                        if (extractedNumber != null) {
                            chapterNumber = extractedNumber
                        }
                    },
                )
            } catch (e: Exception) {
                // Skip problematic chapters
            }
        }

        return if (reverseChapters) chapters.reversed() else chapters
    }

    override fun getMangaUrl(manga: SManga): String = mangaPathTemplate.absolute(baseUrl, manga.url)

    override suspend fun getMangaByUrl(url: HttpUrl): SManga {
        val manga = SManga.create().apply { this.url = mangaPathTemplate.slug(url.encodedPath) }
        val doc = fetchNovelPage(buildMangaDetailsRequest(manga))
        return parseMangaDetails(doc).apply { this.url = manga.url }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapter.url))

    override suspend fun fetchPageText(page: Page): String {
        val response = client.newCall(Request.Builder().url(baseUrl + page.url).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()).execute()
        val html = response.body.string()
        val doc = Jsoup.parse(html)
        checkBlocked(doc)

        // Remove unwanted elements first
        doc.select(
            ".unlock-buttons, .ads, script, style, .sharedaddy, .code-block, .su-spoiler-title, " +
                "noscript, ins, .adsbygoogle, iframe, [id*=google], [class*=google]",
        ).remove()

        // LightNovelWP sites may have multiple .epcontent.entry-content divs
        // The actual content is usually the one with the most paragraphs
        val contentCandidates = doc.select(".epcontent.entry-content, .epcontent, .entry-content")

        // Find the content div with the most paragraph text
        val bestContent = contentCandidates
            .toList()
            .filter { it.select("p").isNotEmpty() }
            .maxByOrNull { element -> element.select("p").sumOf { p -> p.text().length } }

        if (bestContent != null && bestContent.text().length > 100) {
            return bestContent.html()
        }

        // Fallback: Try other selectors
        val fallbackSelectors = listOf(
            "#chapter-content",
            ".reading-content",
            ".text-left",
            ".chapter-content",
            "article .entry-content",
        )

        for (selector in fallbackSelectors) {
            val content = doc.selectFirst(selector)
            if (content != null && content.text().length > 100) {
                return content.html()
            }
        }

        // Last resort: LNReader regex approach
        val contentMatch = Regex("""<div[^>]*class="epcontent[^"]*"[^>]*>([\s\S]*?)<div[^>]*class="?bottomnav""")
            .find(html)?.groupValues?.get(1)

        if (contentMatch != null) {
            val paragraphs = Regex("""<p[^>]*>([\s\S]*?)</p>""")
                .findAll(contentMatch)
                .map { "<p>${it.groupValues[1]}</p>" }
                .joinToString("\n")
            if (paragraphs.isNotEmpty()) return paragraphs
        }

        return ""
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        StatusFilter(),
        SortFilter(),
    )

    protected fun parseDate(dateStr: String): Long {
        val date = dateStr.trim()
        if (date.isEmpty()) return 0L

        // Try common date formats used by LightNovelWP sites
        val formats = listOf(
            "MMMM dd, yyyy", // January 5, 2025
            "MMM dd, yyyy", // Jan 5, 2025
            "MMMM d, yyyy", // January 5, 2025 (single digit)
            "MMM d, yyyy", // Jan 5, 2025 (single digit)
            "dd MMMM yyyy", // 05 January 2025
            "dd MMM yyyy", // 05 Jan 2025
            "yyyy-MM-dd", // 2025-01-05
            "dd/MM/yyyy", // 05/01/2025
            "MM/dd/yyyy", // 01/05/2025
        )

        for (format in formats) {
            try {
                return SimpleDateFormat(format, Locale.US).parse(date)?.time ?: continue
            } catch (_: ParseException) {
                // Try next format
            }
        }

        return 0L
    }

    protected fun Response.asJsoup(): Document = Jsoup.parse(body.string())

    private val blockedTitles = listOf(
        "Account Suspended",
        "Just a moment...",
        "Attention Required!",
        "Access denied",
        "Security check",
        "Please wait...",
        "DDoS-Guard",
    )

    private class StatusFilter :
        Filter.Select<String>(
            "Status",
            arrayOf("All", "Ongoing", "Completed", "Hiatus"),
        ) {
        fun toUriPart() = when (state) {
            0 -> ""
            1 -> "ongoing"
            2 -> "completed"
            3 -> "hiatus"
            else -> ""
        }
    }

    private class SortFilter :
        Filter.Select<String>(
            "Sort",
            arrayOf("Default", "A-Z", "Z-A", "Latest Update", "Latest Added", "Popular", "Rating"),
        ) {
        fun toUriPart() = when (state) {
            0 -> ""
            1 -> "title"
            2 -> "titlereverse"
            3 -> "update"
            4 -> "latest"
            5 -> "popular"
            6 -> "rating"
            else -> ""
        }
    }
}
