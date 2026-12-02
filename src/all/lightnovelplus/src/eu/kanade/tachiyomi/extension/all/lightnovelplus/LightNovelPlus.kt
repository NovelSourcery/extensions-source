package eu.kanade.tachiyomi.novelextension.all.lightnovelplus

import eu.kanade.tachiyomi.source.NovelSource
import eu.kanade.tachiyomi.source.model.Filter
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
import keiyoushi.source.KeiSource
import keiyoushi.utils.firstInstanceOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.GzipSource
import okio.buffer
import org.jsoup.nodes.Document

@Source
abstract class LightNovelPlus :
    KeiSource(),
    NovelSource {

    override val supportsLatest = true

    // The site's proxy sends the chunked, gzipped upstream body as-is, without the matching headers.
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor { chain ->
        chain.proceed(chain.request()).unwrapProxiedBody()
    }

    private fun Response.unwrapProxiedBody(): Response {
        val source = body.source()
        if (!source.request(HEAD_PEEK) || !PROXIED_BODY.matches(source.peek().readByteString(HEAD_PEEK).utf8().substringBefore('\n') + "\n")) {
            return this
        }
        val chunks = Buffer()
        while (true) {
            val size = source.readUtf8LineStrict().substringBefore(';').trim().toLong(16)
            if (size == 0L) break
            source.readFully(chunks, size)
            source.readUtf8LineStrict()
        }
        val decoded = if (chunks.size >= 2 && chunks[0] == 0x1f.toByte() && chunks[1] == 0x8b.toByte()) {
            GzipSource(chunks).buffer().readByteArray()
        } else {
            chunks.readByteArray()
        }
        return newBuilder()
            .removeHeader("Content-Length")
            .body(decoded.toResponseBody(body.contentType()))
            .build()
    }

    override suspend fun getPopularManga(page: Int): MangasPage = listing("hot_novel", null, page)

    override suspend fun getLatestUpdates(page: Int): MangasPage = listing("last_release", null, page)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isNotBlank()) {
            val url = "$baseUrl/$lang/search".toHttpUrl().newBuilder()
                .addQueryParameter("keyword", query.trim())
                .addQueryParameter("page_num", page.toString())
                .build()
            return parseList(client.get(url, headers, Fetch.DOCUMENT).asJsoup(), page)
        }
        val category = filters.firstInstanceOrNull<CategoryFilter>()?.selected
        if (category != null) return listing("category_novel", category, page)
        return listing(filters.firstInstanceOrNull<ListFilter>()?.selected ?: "hot_novel", null, page)
    }

    private suspend fun listing(type: String, categoryId: String?, page: Int): MangasPage {
        val url = "$baseUrl/$lang/class".toHttpUrl().newBuilder()
            .addQueryParameter("type", type)
            .addQueryParameter("id", categoryId ?: "0")
            .addQueryParameter("page_num", page.toString())
            .build()
        return parseList(client.get(url, headers, Fetch.DOCUMENT).asJsoup(), page)
    }

    private fun parseList(document: Document, page: Int): MangasPage {
        val mangas = document.select(".list-truyen .row").mapNotNull { row ->
            val link = row.selectFirst("h3.truyen-title a") ?: return@mapNotNull null
            val id = link.attr("href").novelId() ?: return@mapNotNull null
            SManga.create().apply {
                url = id
                title = link.attr("title").ifBlank { link.text() }
                thumbnail_url = row.selectFirst("img.cover")?.absUrl("src")
                author = row.selectFirst(".author")?.text()?.trim()?.ifBlank { null }
            }
        }
        val hasNext = document.select(".pagination a[href*=page_num=${page + 1}]").isNotEmpty()
        return MangasPage(mangas, hasNext)
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/$lang/detail/${manga.url.novelId()}"

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val segments = url.pathSegments.filter { it.isNotEmpty() }
        val id = when {
            segments.size >= 3 && segments[0] == lang && segments[1] == "detail" -> segments[2]
            lang == "en" && segments.size >= 2 && segments[0] == "book" -> segments[1].removeSuffix(".html")
            else -> return null
        }.takeIf { it.all(Char::isDigit) } ?: return null
        return parseDetails(fetchDetailPage(id, 1)).apply { this.url = id }
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val id = manga.url.novelId() ?: throw Exception("Unsupported novel url: ${manga.url}")
        val firstPage = fetchDetailPage(id, 1)
        val details = if (fetchDetails) parseDetails(firstPage) else manga
        val chapterList = if (fetchChapters) keepStoredUrls(fetchChapterList(id, firstPage), chapters) else chapters
        return SMangaUpdate(details, chapterList)
    }

    private suspend fun fetchDetailPage(id: String, page: Int): Document {
        val path = if (page == 1) "$baseUrl/$lang/detail/$id" else "$baseUrl/$lang/detail/$id/page/$page"
        return client.get(path, headers, Fetch.DOCUMENT).asJsoup()
    }

    private fun parseDetails(document: Document): SManga = SManga.create().apply {
        title = document.selectFirst(".books img.detail-cover")?.attr("alt")
            ?: document.selectFirst(".breadcrumb li.active")?.text()
            ?: throw Exception("Novel not found")
        thumbnail_url = document.selectFirst(".books img.detail-cover")?.absUrl("src")
        description = document.selectFirst(".desc-text")?.wholeText()?.trim()
        val info = document.select(".info > div")
        author = info.firstOrNull { it.selectFirst("h3")?.text()?.startsWith("Author") == true }
            ?.selectFirst("a")?.text()?.ifBlank { null }
        val statusText = info.firstOrNull { it.selectFirst("h3")?.text()?.startsWith("Status") == true }
            ?.select("h3")?.lastOrNull()?.text().orEmpty()
        status = when {
            statusText.contains("Completed", ignoreCase = true) || statusText.contains("Tamat", ignoreCase = true) -> SManga.COMPLETED
            statusText.contains("Ongoing", ignoreCase = true) || statusText.contains("Berlanjut", ignoreCase = true) -> SManga.ONGOING
            else -> SManga.UNKNOWN
        }
    }

    private suspend fun fetchChapterList(id: String, firstPage: Document): List<SChapter> = coroutineScope {
        val lastPage = firstPage.select(".pagination a[href*=/detail/$id/page/]")
            .mapNotNull { it.attr("href").substringAfterLast("/page/").toIntOrNull() }
            .maxOrNull() ?: 1
        val rest = (2..lastPage).chunked(CHAPTER_PAGE_PARALLEL).flatMap { batch ->
            batch.map { page -> async { fetchDetailPage(id, page) } }.awaitAll()
        }
        (listOf(firstPage) + rest)
            .flatMap { it.select("#list-chapter ul.list-chapter li a") }
            .mapNotNull { link ->
                val chapterId = link.attr("href").substringAfter("/book/$id/", "").substringBefore('?').takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                val label = link.selectFirst(".chapter-text")?.text().orEmpty()
                val number = CHAPTER_NUMBER.find(label)?.groupValues?.get(1)?.toFloatOrNull()
                SChapter.create().apply {
                    url = "$id/$chapterId"
                    name = link.attr("title").trim().ifBlank { label.substringAfter(':').trim().ifBlank { label } }
                    chapter_number = number ?: -1f
                }
            }
            .distinctBy { it.url }
            .reversed()
    }

    // Reusing the stored url makes the app update existing chapters in place, keeping their history.
    private fun keepStoredUrls(chapters: List<SChapter>, existing: List<SChapter>): List<SChapter> {
        val legacy = existing.filter { it.url.startsWith("/") }
        if (legacy.isEmpty()) return chapters
        val storedByKey = legacy.associateBy { stored ->
            LEGACY_CHAPTER.find(stored.url)?.let { "${it.groupValues[1]}/${it.groupValues[2]}" } ?: stored.url
        }
        chapters.forEach { chapter -> storedByKey[chapter.url]?.let { chapter.url = it.url } }
        return chapters
    }

    // The old extension stored "/book/<id>/<chapter>.html", which the site still serves.
    override fun getChapterUrl(chapter: SChapter): String = if (chapter.url.startsWith("/")) {
        baseUrl + chapter.url
    } else {
        "$baseUrl/$lang/book/${chapter.url}"
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, getChapterUrl(chapter)))

    override suspend fun fetchPageText(page: Page): String {
        val content = client.get(page.url, headers, Fetch.DOCUMENT).asJsoup().selectFirst("#chapter-content")
            ?: throw Exception("Chapter text not found")
        content.select("script, style, button, noscript, .c_title").remove()
        content.select("p, div").filter { it.ownText().startsWith("If you find any errors") }.forEach { it.remove() }
        return content.html()
    }

    // Stored urls are the bare novel id. Entries saved by the old extension kept "<id>.html" or a whole path.
    private fun String.novelId(): String? = substringBefore('?').trimEnd('/').substringAfterLast('/').removeSuffix(".html").takeIf { it.isNotEmpty() && it.all(Char::isDigit) }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Search text ignores the filters"),
        ListFilter(),
        CategoryFilter(if (lang == "id") ID_CATEGORIES else EN_CATEGORIES),
    )

    private open class SelectFilter(name: String, private val options: List<Pair<String, String?>>) : Filter.Select<String>(name, options.map { it.first }.toTypedArray()) {
        val selected: String? get() = options[state].second
    }

    private class ListFilter :
        SelectFilter(
            "List",
            listOf(
                "Hot" to "hot_novel",
                "Latest release" to "last_release",
                "Completed" to "completed_novel",
            ),
        )

    private class CategoryFilter(categories: List<Pair<String, String>>) : SelectFilter("Category (overrides list)", listOf("Any" to null) + categories)

    companion object {
        private const val HEAD_PEEK = 16L
        private const val CHAPTER_PAGE_PARALLEL = 4
        private val PROXIED_BODY = Regex("""^[0-9a-fA-F]{1,8}(;[^\r\n]*)?\r?\n$""")
        private val CHAPTER_NUMBER = Regex("""^\s*(\d+(?:\.\d+)?)\s*:""")
        private val LEGACY_CHAPTER = Regex("""/book/(\d+)/(\d+)""")

        private val EN_CATEGORIES = listOf(
            "Action" to "523",
            "Adult" to "540",
            "Adventure" to "116",
            "Comedy" to "522",
            "Contemporary Romance" to "344",
            "Drama" to "538",
            "Eastern" to "534",
            "Eastern Fantasy" to "334",
            "Fan-fic" to "548",
            "Fantasy" to "70",
            "Fantasy Romance" to "134",
            "Game" to "529",
            "Harem" to "517",
            "Historical" to "532",
            "Historical Romance" to "256",
            "Horror" to "545",
            "Josei" to "530",
            "LGBT+" to "182",
            "Magical Realism" to "331",
            "Martial Arts" to "535",
            "Mature" to "547",
            "Modern" to "66",
            "Mystery" to "77",
            "Psychological" to "539",
            "Romance" to "68",
            "School Life" to "546",
            "Sci-fi" to "75",
            "Sci-fi Romance" to "252",
            "Seinen" to "541",
            "Shounen" to "542",
            "Slice of Life" to "537",
            "Sports" to "536",
            "Supernatural" to "544",
            "Video Games" to "243",
            "Wuxia" to "543",
            "Xianxia" to "531",
            "Xuanhuan" to "76",
            "Yaoi" to "533",
        )

        private val ID_CATEGORIES = listOf(
            "Action" to "188",
            "Fantasi" to "89",
            "Historis" to "91",
            "LGBT+" to "151",
            "Misteri" to "94",
            "Novel" to "528",
            "Petualangan" to "81",
            "Romantis" to "87",
            "Sci-Fi" to "92",
            "Sejarah" to "207",
            "Xuanhuan" to "93",
        )
    }
}
