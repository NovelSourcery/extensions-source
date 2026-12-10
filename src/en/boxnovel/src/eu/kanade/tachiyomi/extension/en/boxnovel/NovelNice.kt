package eu.kanade.tachiyomi.novelextension.en.boxnovel

import eu.kanade.tachiyomi.source.NovelSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Entities
import org.jsoup.nodes.TextNode
import kotlin.time.Duration.Companion.seconds

@Source
abstract class NovelNice :
    KeiSource(),
    NovelSource {

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 3, period = 1.seconds)

    override suspend fun getPopularManga(page: Int): MangasPage = getListing(page, sort = "views")

    override suspend fun getLatestUpdates(page: Int): MangasPage = getListing(page, sort = "latest")

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage = getListing(
        page = page,
        query = query.trim(),
        sort = filters.firstInstanceOrNull<SortFilter>()?.toValue() ?: "views",
        genre = filters.firstInstanceOrNull<GenreFilter>()?.toValue().orEmpty(),
        status = filters.firstInstanceOrNull<StatusFilter>()?.toValue().orEmpty(),
    )

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        SortFilter(),
        GenreFilter(),
        StatusFilter(),
    )

    private suspend fun getListing(page: Int, sort: String, query: String = "", genre: String = "", status: String = ""): MangasPage {
        val listingUrl = "$baseUrl/novels".toHttpUrl().newBuilder().apply {
            if (query.isNotEmpty()) addQueryParameter("q", query)
            if (genre.isNotEmpty()) addQueryParameter("genre", genre)
            if (status.isNotEmpty()) addQueryParameter("status", status)
            addQueryParameter("sort", sort)
            if (page > 1) addQueryParameter("page", page.toString())
        }.build()
        val document = client.get(listingUrl, Fetch.DOCUMENT).asJsoup()
        val mangas = document.select("main a[href^=/read/]:has(img)").mapNotNull { card ->
            val slug = card.attr("href").removePrefix("/read/").substringBefore('/').takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            SManga.create().apply {
                url = slug
                title = card.selectFirst("h3")?.text() ?: card.selectFirst("img")!!.attr("alt")
                thumbnail_url = card.selectFirst("img")?.absUrl("src")
            }
        }.distinctBy { it.url }
        val hasNextPage = document.selectFirst("main a[href*=page=${page + 1}]:containsOwn(Next)") != null
        return MangasPage(mangas, hasNextPage)
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/read/${manga.slug()}"

    // Entries imported from a page url carry the full "/read/<slug>" path instead of the bare slug.
    private fun SManga.slug(): String = url.substringBefore('?').trim('/').substringAfter("read/").substringAfter("novel/").substringBefore('/')

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.pathSegments.firstOrNull() !in NOVEL_PATHS) return null
        val slug = url.pathSegments.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return null
        return parseDetails(client.get("$baseUrl/read/$slug", Fetch.DOCUMENT).asJsoup()).apply { this.url = slug }
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = coroutineScope {
        val details = if (fetchDetails) async { parseDetails(client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()) } else null
        val updatedChapters = if (fetchChapters) fetchChapterList(manga.slug()) else chapters
        SMangaUpdate(details?.await()?.apply { url = manga.url } ?: manga, updatedChapters)
    }

    private fun parseDetails(document: Document): SManga = SManga.create().apply {
        val main = document.selectFirst("main") ?: document
        title = main.selectFirst("h1")!!.text()
        thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: main.selectFirst("img")?.absUrl("src")
        author = main.select("a[href^=/novel-author/]").map { it.text() }.filter { it.isNotBlank() }.distinct()
            .joinToString().takeIf { it.isNotEmpty() }
        genre = main.select("a[href^=/novel-genre/]").map { it.text() }.filter { it.isNotBlank() }.distinct()
            .joinToString().takeIf { it.isNotEmpty() }

        // Stats are value/label pairs: <div>Ongoing</div><div>Status</div>
        val statusText = main.select("div:matchesOwn(^Status$)").firstNotNullOfOrNull { it.previousElementSibling()?.text() }
        status = when (statusText?.lowercase()) {
            "ongoing" -> SManga.ONGOING
            "completed" -> SManga.COMPLETED
            "hiatus", "on hold" -> SManga.ON_HIATUS
            else -> SManga.UNKNOWN
        }

        description = main.selectFirst("h2:matchesOwn(^Synopsis$) + div")?.let { synopsis ->
            synopsis.select("button").remove()
            synopsis.wholeText().trim()
        }?.takeIf { it.isNotEmpty() }
    }

    private suspend fun fetchChapterList(slug: String): List<SChapter> = buildList {
        var page = 1
        while (page <= MAX_CHAPTER_PAGES) {
            val url = "$baseUrl/api/novels/$slug/chapters".toHttpUrl().newBuilder()
                .addQueryParameter("page", page.toString())
                .addQueryParameter("limit", CHAPTER_PAGE_SIZE.toString())
                .addQueryParameter("sort", "desc")
                .build()
            val response = client.get(url, Fetch.XHR).parseAs<ChaptersResponse>()
            if (response.chapters.isEmpty()) break
            response.chapters.mapTo(this) { it.toSChapter(slug) }
            if (response.chapters.size < CHAPTER_PAGE_SIZE || size >= response.total) break
            page++
        }
    }

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/read/${chapter.url.trim('/').removePrefix("read/").removePrefix("novel/")}"

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, getChapterUrl(chapter)))

    override suspend fun fetchPageText(page: Page): String {
        val content = client.get(page.url, Fetch.DOCUMENT).asJsoup().selectFirst(".chapter-prose")
            ?: throw Exception("Chapter content not found")
        content.select("script, style, iframe, object, embed").remove()
        content.select("*").forEach { element ->
            element.attributes().map { it.key }.filter { it.startsWith("on", ignoreCase = true) }.forEach(element::removeAttr)
        }
        // Older imported chapters keep their text as newline separated lines inside .cha-words instead of <p> tags.
        val paragraphs = content.selectFirst(".cha-words")?.let(::lineParagraphs)
            ?: content.select("p").map { it.outerHtml() to it.text() }
        return paragraphs
            .filterNot { (html, text) ->
                (text.isBlank() && "<img" !in html) || text.trim().startsWith("If you find any errors", ignoreCase = true)
            }
            .joinToString("") { it.first }
    }

    private fun lineParagraphs(container: Element): List<Pair<String, String>> {
        val paragraphs = mutableListOf<Pair<String, String>>()
        val html = StringBuilder()
        val text = StringBuilder()
        fun flush() {
            paragraphs += "<p>${html.toString().trim()}</p>" to text.toString()
            html.clear()
            text.clear()
        }
        for (node in container.childNodes()) {
            when {
                node is TextNode -> node.wholeText.split(LINE_BREAK).forEachIndexed { i, line ->
                    if (i > 0) flush()
                    html.append(Entities.escape(line))
                    text.append(line)
                }
                node is Element && node.isBlock -> {
                    flush()
                    paragraphs += node.outerHtml() to node.text()
                }
                node is Element -> {
                    html.append(node.outerHtml())
                    text.append(node.text())
                }
            }
        }
        flush()
        return paragraphs
    }

    companion object {
        // The chapters endpoint caps limit at 200.
        private const val CHAPTER_PAGE_SIZE = 200

        // 100k chapters, far past any novel on the site, in case the total never adds up.
        private const val MAX_CHAPTER_PAGES = 500
        private val LINE_BREAK = Regex("""\s*\n\s*""")

        // BoxNovel links used /novel/ before the site moved to novelnice.com.
        private val NOVEL_PATHS = setOf("read", "novel")
    }
}
