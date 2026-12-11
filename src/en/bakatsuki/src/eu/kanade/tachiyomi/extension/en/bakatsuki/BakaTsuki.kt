package eu.kanade.tachiyomi.novelextension.en.bakatsuki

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
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup

@Source
abstract class BakaTsuki :
    KeiSource(),
    NovelSource {

    private val apiUrl = "$baseUrl/project/api.php"
    private val pagePrefix = "$baseUrl/project/index.php?title="

    // manga.url already stores the bare MediaWiki page title (no path prefix ever
    // gets stored), so this only formalizes getMangaUrl's resolution, not the storage itself.
    private val mangaPathTemplate = SlugPath("/project/index.php?title=")

    override val supportsLatest = true

    override fun Headers.Builder.configureHeaders(): Headers.Builder = this.set("Referer", "$baseUrl/")

    private var lastKey = ""
    private val continueByKey = mutableMapOf<String, String>()

    private fun categoryRequest(page: Int, category: String): Request {
        lastKey = "$category#$page"
        val url = apiUrl.toHttpUrl().newBuilder()
            .addQueryParameter("action", "query")
            .addQueryParameter("list", "categorymembers")
            .addQueryParameter("cmtitle", category)
            .addQueryParameter("cmtype", "page")
            .addQueryParameter("cmlimit", "100")
            .addQueryParameter("format", "json")
        continueByKey[lastKey]?.let { url.addQueryParameter("cmcontinue", it) }
        return Request.Builder().url(url.build()).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    }

    private fun parseCategoryResponse(response: Response): MangasPage {
        val result = response.parseAs<CategoryResponse>()
        val cmcontinue = result.continueData?.cmcontinue
        if (cmcontinue != null) {
            val (cat, pageStr) = lastKey.split("#")
            continueByKey["$cat#${pageStr.toInt() + 1}"] = cmcontinue
        }
        val mangas = result.query.categorymembers.map { member ->
            SManga.create().apply {
                title = member.title
                url = member.title.replace(" ", "_")
            }
        }
        return MangasPage(mangas, cmcontinue != null)
    }

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val request = categoryRequest(page, "Category:Completed Project")
        return parseCategoryResponse(client.get(request.url, request.headers, Fetch.XHR))
    }

    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val request = categoryRequest(page, "Category:Active Projects")
        return parseCategoryResponse(client.get(request.url, request.headers, Fetch.XHR))
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isBlank()) return getPopularMangaList(page)
        val requestUrl = apiUrl.toHttpUrl().newBuilder()
            .addQueryParameter("action", "opensearch")
            .addQueryParameter("search", query)
            .addQueryParameter("limit", "50")
            .addQueryParameter("namespace", "0")
            .addQueryParameter("format", "json")
        val array = client.get(requestUrl.build(), headers, Fetch.XHR).parseAs<JsonArray>()
        val titles = array.getOrNull(1)?.jsonArray ?: return MangasPage(emptyList(), false)
        val mangas = titles.mapNotNull { it.jsonPrimitive.content }
            .filter { !it.contains(":") }
            .map { t ->
                SManga.create().apply {
                    title = t
                    url = t.replace(" ", "_")
                }
            }
        return MangasPage(mangas, false)
    }

    private fun ParseResponse.orThrow(title: String): ParseData = parse ?: throw Exception(
        error?.let { "Baka-Tsuki: ${it.info} ($title)" } ?: "Baka-Tsuki: empty response for $title",
    )

    private fun parseRequest(title: String): Request {
        val url = apiUrl.toHttpUrl().newBuilder()
            .addQueryParameter("action", "parse")
            .addQueryParameter("page", normalizedTitle(title).replace("_", " "))
            .addQueryParameter("prop", "text")
            .addQueryParameter("format", "json")
        return Request.Builder().url(url.build()).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    }

    private fun normalizedTitle(raw: String): String {
        val title = if (raw.contains("title=")) raw.substringAfter("title=").substringBefore('&') else raw
        return title.removePrefix("/").replace(" ", "_").substringBefore('#')
    }

    private fun withBalancedParentheses(title: String): String {
        val open = title.count { it == '(' }
        val close = title.count { it == ')' }
        return if (open > close) title + ")".repeat(open - close) else title
    }

    private fun titleCandidates(rawTitle: String): List<String> {
        val normalized = normalizedTitle(rawTitle)
        val balanced = withBalancedParentheses(normalized)
        return if (balanced == normalized) listOf(normalized) else listOf(normalized, balanced)
    }

    override fun getMangaUrl(manga: SManga): String = mangaPathTemplate.absolute(baseUrl, manga.url)

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val rawTitle = url.queryParameter("title") ?: return null
        for (candidate in titleCandidates(rawTitle)) {
            val request = parseRequest(candidate)
            val response = client.get(request.url, request.headers, Fetch.XHR, ensureSuccess = false)
            if (!response.isSuccessful) continue
            val manga = runCatching { parseMangaDetails(response) }.getOrNull() ?: continue
            manga.url = candidate
            return manga
        }
        return null
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        // Details and the chapter list both come from the same MediaWiki "parse" call - parse the
        // body once and share the result, since the response can only be consumed once.
        val request = parseRequest(manga.url)
        val response = client.get(request.url, request.headers, Fetch.XHR)
        val result = response.parseAs<ParseResponse>().orThrow(request.url.queryParameter("page").orEmpty())

        val updatedManga = if (fetchDetails) parseMangaDetails(result) else manga
        val updatedChapters = if (fetchChapters) parseChapterList(result) else chapters

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private fun parseMangaDetails(response: Response): SManga = parseMangaDetails(
        response.parseAs<ParseResponse>().orThrow(response.request.url.queryParameter("page").orEmpty()),
    )

    private fun parseMangaDetails(result: ParseData): SManga {
        val doc = Jsoup.parse(result.text.content, "$baseUrl/project/")
        return SManga.create().apply {
            title = result.title
            thumbnailUrl = doc.selectFirst("img")?.absUrl("src")
                ?.replace(Regex("""(width|height)=\d+"""), "width=800")
            author = doc.select(".mw-headline").firstOrNull { it.text().contains(" by ", ignoreCase = true) }
                ?.text()?.substringAfter(" by ")?.trim()
            description = doc.selectFirst("#Story_Synopsis")?.parent()
                ?.let { heading ->
                    heading.nextElementSiblings().takeWhile { it.tagName() != "h2" }
                        .filter { it.tagName() == "p" }
                        .joinToString("\n\n") { it.text() }
                        .trim()
                }?.takeIf { it.isNotEmpty() }
        }
    }

    private fun parseChapterList(result: ParseData): List<SChapter> {
        val projectTitle = result.title.replace(" ", "_")
        val doc = Jsoup.parse(result.text.content, "$baseUrl/project/")

        val chapters = mutableListOf<SChapter>()
        val seen = mutableSetOf<String>()
        var counter = 0

        doc.select("a[href*=title=]").forEach { a ->
            val chapterTitle = a.absUrl("href").toHttpUrlOrNull()?.queryParameter("title")
                ?: return@forEach
            val normalizedChapterTitle = withBalancedParentheses(normalizedTitle(chapterTitle))
            if (!normalizedChapterTitle.startsWith("$projectTitle:")) return@forEach
            if (chapterTitle.contains("Illustrations", ignoreCase = true)) return@forEach
            val text = a.text()
            if (!CHAPTER_REGEX.containsMatchIn(text)) return@forEach
            if (!seen.add(normalizedChapterTitle)) return@forEach

            val volume = VOLUME_REGEX.find(normalizedChapterTitle)?.groupValues?.get(1)
            counter++
            chapters.add(
                SChapter.create().apply {
                    name = if (volume != null) "Volume $volume - $text" else text
                    url = normalizedChapterTitle
                    chapterNumber = counter.toFloat()
                },
            )
        }
        return chapters.asReversed()
    }

    override fun getChapterUrl(chapter: SChapter): String = pagePrefix + chapter.url.replace(" ", "_")

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapter.url))

    override suspend fun fetchPageText(page: Page): String {
        val title = if (page.url.contains("api.php")) {
            page.url.toHttpUrl().queryParameter("page") ?: page.url
        } else {
            page.url
        }
        val request = parseRequest(title)
        val result = client.get(request.url, request.headers, Fetch.XHR).parseAs<ParseResponse>().orThrow(title)
        val doc = Jsoup.parse(result.text.content, "$baseUrl/project/")
        doc.select(".wikitable, .mw-editsection, .printfooter, #toc, .toc, .navbox, .reference, style, script").remove()
        doc.select("img").forEach { img ->
            img.attr("src", img.absUrl("src").replace(Regex("""(width|height)=\d+"""), "width=800"))
        }
        return doc.selectFirst(".mw-parser-output")?.html().orEmpty()
    }

    companion object {
        private val CHAPTER_REGEX = Regex(
            """(?i)\b(prologue|chapter|epilogue|afterword|interlude|side[\s_]story|part|final)\b""",
        )
        private val VOLUME_REGEX = Regex("""Volume[_\s](\d+)""")
    }
}
