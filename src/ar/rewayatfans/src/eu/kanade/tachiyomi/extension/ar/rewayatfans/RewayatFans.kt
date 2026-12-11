package eu.kanade.tachiyomi.novelextension.ar.rewayatfans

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
import keiyoushi.source.model.UpdateStrategy
import keiyoushi.utils.SlugPath
import keiyoushi.utils.asJsoup
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class RewayatFans :
    KeiSource(),
    NovelSource {

    override val supportsLatest = true

    private companion object {
        /**
         * WordPress.com's edge answers 403 to the app's default (OkHttp / random mobile)
         * User-Agent for this host. Forcing a desktop Chrome UA and the matching navigation
         * headers keeps every request on the 200 path. See [BrowserHeadersInterceptor].
         */
        const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"

        const val HTML_ACCEPT =
            "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"

        const val ACCEPT_LANGUAGE = "ar,en-US;q=0.9,en;q=0.8"

        const val CLIENT_HINTS = "\"Chromium\";v=\"140\", \"Not=A?Brand\";v=\"24\", \"Google Chrome\";v=\"140\""
    }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor(BrowserHeadersInterceptor())

    private class BrowserHeadersInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): okhttp3.Response = chain.proceed(
            chain.request().newBuilder()
                .header("User-Agent", BROWSER_USER_AGENT)
                .header("Accept", HTML_ACCEPT)
                .header("Accept-Language", ACCEPT_LANGUAGE)
                .header("sec-ch-ua", CLIENT_HINTS)
                .header("sec-ch-ua-mobile", "?0")
                .header("sec-ch-ua-platform", "\"Windows\"")
                .header("Upgrade-Insecure-Requests", "1")
                .build(),
        )
    }

    override fun Headers.Builder.configureHeaders(): Headers.Builder = set("User-Agent", BROWSER_USER_AGENT)
        .set("Accept", HTML_ACCEPT)
        .set("Accept-Language", ACCEPT_LANGUAGE)
        .set("sec-ch-ua", CLIENT_HINTS)
        .set("sec-ch-ua-mobile", "?0")
        .set("sec-ch-ua-platform", "\"Windows\"")
        .set("Upgrade-Insecure-Requests", "1")

    /** [SManga.url] stored as a bare slug (root-level WP post permalink, no fixed prefix). */
    private val mangaPathTemplate = SlugPath("/")

    private fun String.toRelativeUrl(): String = when {
        startsWith("http://rewayatfans.com") -> removePrefix("http://rewayatfans.com")
        startsWith("https://rewayatfans.com") -> removePrefix("https://rewayatfans.com")
        startsWith("/") -> this
        else -> "/$this"
    }

    private fun Element.thumbnailUrl(): String = selectFirst("img")?.let { img ->
        img.attr("data-orig-file")
            .takeIf { it.isNotEmpty() }
            ?: img.attr("data-large-file")
                .takeIf { it.isNotEmpty() }
            ?: img.attr("src")
                .takeIf { it.isNotEmpty() }
            ?: ""
    } ?: ""

    private fun parseNovelList(document: Document): List<SManga> {
        return document.select("figure.wp-block-image").mapNotNull { figure ->
            val captionLink = figure.selectFirst("figcaption a[href]")
            val link = captionLink ?: figure.selectFirst("a[href]") ?: return@mapNotNull null
            val href = link.attr("href")
            val relativeUrl = href.toRelativeUrl()
            if (relativeUrl.isEmpty()) return@mapNotNull null
            // A handful of figures on the archive omit the caption; their title is the heading
            // rendered right after the figure, or the decoded slug as a last resort.
            val heading = figure.nextElementSibling()?.selectFirst("h3 a[href], h2 a[href]")
            val title = captionLink?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: heading?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: decodeSlug(relativeUrl)
            SManga.create().apply {
                url = mangaPathTemplate.slug(relativeUrl)
                this.title = title
                thumbnailUrl = figure.thumbnailUrl()
            }
        }.distinctBy { it.url }
    }

    private fun decodeSlug(path: String): String = runCatching {
        java.net.URLDecoder.decode(path.trim('/'), "UTF-8")
    }.getOrDefault(path.trim('/'))
        .replace('-', ' ')
        .trim()

    private fun buildPopularMangaRequest(page: Int): Request {
        val url = if (page == 1) {
            "$baseUrl/%d9%82%d8%a7%d8%a6%d9%85%d8%a9-%d8%a7%d9%84%d8%b1%d9%88%d8%a7%d9%8a%d8%a7%d8%aa/"
        } else {
            "$baseUrl/%d9%82%d8%a7%d8%a6%d9%85%d8%a9-%d8%a7%d9%84%d8%b1%d9%88%d8%a7%d9%8a%d8%a7%d8%aa/page/$page/"
        }
        return Request.Builder().url(url).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    }

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val request = buildPopularMangaRequest(page)
        val response = client.get(request.url, request.headers, Fetch.DOCUMENT)
        val document = response.asJsoup()
        val novels = parseNovelList(document)
        val hasNextPage = document.selectFirst(".page-links a.post-page-numbers") != null
        return MangasPage(novels, hasNextPage)
    }

    private fun buildLatestUpdatesRequest(page: Int): Request {
        val url = if (page == 1) {
            baseUrl
        } else {
            "$baseUrl/page/$page/"
        }
        return Request.Builder().url(url).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    }

    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val request = buildLatestUpdatesRequest(page)
        val response = client.get(request.url, request.headers, Fetch.DOCUMENT)
        val document = response.asJsoup()
        val novels = parseNovelList(document)
        val hasNextPage = document.selectFirst(".page-links a.post-page-numbers") != null
        return MangasPage(novels, hasNextPage)
    }

    private fun buildSearchMangaRequest(page: Int, query: String, filters: FilterList): Request = Request.Builder().url("$baseUrl/?s=$query").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val request = buildSearchMangaRequest(page, query, filters)
        val response = client.get(request.url, request.headers, Fetch.DOCUMENT)
        val document = response.asJsoup()
        val novels = document.select("article.entry, article").mapNotNull { item ->
            val titleLink = item.selectFirst("h2.entry-title a[href]")
                ?: item.selectFirst("header a[href]")
                ?: return@mapNotNull null
            val imgElement = item.selectFirst("figure.post-thumbnail img, figure img")
            val href = titleLink.attr("href")
            val title = titleLink.text()
            val relativeUrl = href.toRelativeUrl()
            if (relativeUrl.isNotEmpty() && title.isNotEmpty()) {
                SManga.create().apply {
                    url = mangaPathTemplate.slug(relativeUrl)
                    this.title = title
                    thumbnailUrl = imgElement?.attr("data-orig-file")
                        ?: imgElement?.attr("data-large-file")
                        ?: imgElement?.attr("src")
                        ?: ""
                }
            } else {
                null
            }
        }.distinctBy { it.url }
        val hasNextPage = document.selectFirst(".page-links a.post-page-numbers") != null
        return MangasPage(novels, hasNextPage)
    }

    private fun buildMangaDetailsRequest(manga: SManga): Request = Request.Builder().url(mangaPathTemplate.absolute(baseUrl, manga.url)).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()

    override fun getMangaUrl(manga: SManga): String = mangaPathTemplate.absolute(baseUrl, manga.url)

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val manga = SManga.create().apply { this.url = mangaPathTemplate.slug(url.encodedPath) }
        val request = buildMangaDetailsRequest(manga)
        val response = client.get(request.url, request.headers, Fetch.DOCUMENT)
        if (!response.isSuccessful) return null
        return parseMangaDetails(response.asJsoup()).apply { this.url = manga.url }
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val request = buildMangaDetailsRequest(manga)
        val response = client.get(request.url, request.headers, Fetch.DOCUMENT)
        val document = response.asJsoup()

        val updatedManga = if (fetchDetails) parseMangaDetails(document) else manga
        val updatedChapters = if (fetchChapters) parseChapterList(document) else chapters

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private fun parseMangaDetails(document: Document): SManga = SManga.create().apply {
        title = document.selectFirst("h1.entry-title")
            ?.text()
            ?: document.selectFirst("header.entry-header h2.entry-title")
                ?.text()
            ?: document.selectFirst("meta[property=og:title]")
                ?.attr("content")
                ?.substringBefore(" – روايات فانز")
                ?.trim()
            ?: ""
        thumbnailUrl = document.select("meta[property=og:image]").attr("content")
        description = document.select("meta[property=og:description]").attr("content").trim()
        if (description.isNullOrBlank()) {
            description = document.select(".entry-content p").firstOrNull()?.text()
        }
        status = SManga.Status.UNKNOWN
        updateStrategy = UpdateStrategy.ALWAYS_UPDATE
    }

    private fun parseChapterList(document: Document): List<SChapter> {
        val chapters = mutableListOf<SChapter>()

        document.select(".entry-content ul.wp-block-list li a[href], .entry-content p a[href]").forEach { link ->
            val href = link.attr("href")
            val text = link.text()
            val relativeUrl = href.toRelativeUrl()

            if (relativeUrl.isNotEmpty() && text.matches(Regex("^\\d+.*")) && !relativeUrl.contains("/page/")) {
                val exists = chapters.any { it.url == relativeUrl }
                if (!exists) {
                    chapters.add(
                        SChapter.create().apply {
                            url = relativeUrl
                            name = "الفصل $text"
                            chapterNumber = text.replace(Regex("[^0-9.]"), "").toFloatOrNull() ?: 0f
                        },
                    )
                }
            }
        }

        return chapters.reversed()
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapter.url))

    override suspend fun fetchPageText(page: Page): String {
        val response = client.get(baseUrl + page.url, headers, Fetch.DOCUMENT)
        val document = response.asJsoup()
        val content = document.selectFirst(".entry-content") ?: return ""
        content.select(
            ".wp-block-spacer, .wp-block-buttons, .wp-block-image, " +
                "script, style, .sharedaddy, .jetpack-related-posts",
        ).remove()
        val paragraphs = content.select("p").filter { p ->
            val text = p.text()
            text.isNotEmpty() && !text.startsWith("السابق") && !text.startsWith("التالي")
        }
        return paragraphs.joinToString("<br><br>") { it.html() }
    }
}
