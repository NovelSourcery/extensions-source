package eu.kanade.tachiyomi.novelextension.en.novelhi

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
import keiyoushi.utils.jsonInstance
import keiyoushi.utils.stripChapterNumberPrefix
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.jsoup.Jsoup

@Source
abstract class NovelHi :
    KeiSource(),
    NovelSource {

    override val supportsLatest = false

    /**
     * The site's novel detail URL shape, as `/s/<slug>`. [SManga.url] is stored as the bare
     * slug (see [SlugPath]); a stored value starting with "/" is a pre-existing full-path
     * entry from before this source adopted slug storage, and is resolved unchanged regardless
     * of this template.
     */
    protected open val mangaPathTemplate: SlugPath = SlugPath("/s/")

    @Serializable
    private class ListResponse(val data: ListData? = null)

    @Serializable
    private class ListData(val list: List<NovelData> = emptyList())

    @Serializable
    private class NovelData(
        val bookName: String = "",
        val simpleName: String = "",
        val picUrl: String = "",
        val bookDesc: String = "",
        val authorName: String = "",
        val bookStatus: String = "",
        val genres: List<GenreData> = emptyList(),
    )

    @Serializable
    private class GenreData(val genreName: String = "")

    private fun listRequest(page: Int, keyword: String?, genre: String?, status: String?, period: String?): Request {
        val url = "$baseUrl/book/searchByPageInShelf".toHttpUrl().newBuilder()
            .addQueryParameter("curr", page.toString())
            .addQueryParameter("limit", "10")
        if (!keyword.isNullOrBlank()) url.addQueryParameter("keyword", keyword)
        if (!genre.isNullOrBlank()) url.addQueryParameter("bookGenres[]", genre)
        if (!status.isNullOrBlank()) url.addQueryParameter("bookStatus", status)
        if (!period.isNullOrBlank()) url.addQueryParameter("updatePeriod", period)
        return Request.Builder().url(url.build()).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    }

    private fun parseList(response: okhttp3.Response): MangasPage {
        val data = jsonInstance.decodeFromString<ListResponse>(response.body.string()).data
        val novels = data?.list.orEmpty().map { item ->
            SManga.create().apply {
                title = item.bookName
                url = item.simpleName
                thumbnailUrl = item.picUrl.takeIf { it.isNotBlank() }
                author = item.authorName
                genre = item.genres.joinToString { it.genreName }
                description = Jsoup.parse(item.bookDesc.replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")).text()
                status = if (item.bookStatus == "1") SManga.Status.COMPLETED else SManga.Status.ONGOING
            }
        }
        return MangasPage(novels, novels.isNotEmpty())
    }

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val request = listRequest(page, null, null, null, null)
        return parseList(client.get(request.url, request.headers, Fetch.XHR))
    }

    override suspend fun getLatestMangaList(page: Int): MangasPage = getPopularMangaList(page)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val genre = filters.filterIsInstance<GenreFilter>().firstOrNull()?.selected()
        val status = filters.filterIsInstance<StatusFilter>().firstOrNull()?.selected()
        val period = filters.filterIsInstance<PeriodFilter>().firstOrNull()?.selected()
        val request = listRequest(page, query.takeIf { it.isNotBlank() }, genre, status, period)
        return parseList(client.get(request.url, request.headers, Fetch.XHR))
    }

    protected open fun buildMangaDetailsRequest(manga: SManga): Request = Request.Builder().url(mangaPathTemplate.absolute(baseUrl, manga.url)).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        // Details and the chapter list's bookId both live on the same novel page - fetch it once.
        val detailsRequest = buildMangaDetailsRequest(manga)
        val doc = client.get(detailsRequest.url, detailsRequest.headers, Fetch.DOCUMENT).asJsoup()

        val updatedManga = if (fetchDetails) parseMangaDetails(doc) else manga

        val updatedChapters = if (fetchChapters) parseChaptersForManga(manga, doc) else chapters

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private fun parseMangaDetails(doc: org.jsoup.nodes.Document): SManga = SManga.create().apply {
        title = doc.selectFirst("b.layui-icon")?.text().orEmpty()
            .ifBlank { doc.selectFirst(".tit h1")?.text().orEmpty() }
        thumbnailUrl = doc.selectFirst(".cover, .decorate-img")?.attr("abs:src")
        author = doc.selectFirst("a[href*=author], .author a")?.text()
        description = doc.selectFirst(".desc, .book-desc, #bookIntro")?.text()
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val slug = mangaPathTemplate.slug(url.encodedPath)
        val response = client.get(mangaPathTemplate.absolute(baseUrl, slug), headers, Fetch.DOCUMENT, ensureSuccess = false)
        if (!response.isSuccessful) return null
        val doc = response.asJsoup()
        return parseMangaDetails(doc).apply { this.url = slug }
    }

    @Serializable
    private class ChapterResponse(val data: ChapterData? = null)

    @Serializable
    private class ChapterData(val list: List<ChapterItem> = emptyList())

    @Serializable
    private class ChapterItem(
        val indexName: String = "",
        val indexNum: String = "",
        val createTime: String = "",
    )

    private suspend fun parseChaptersForManga(manga: SManga, detailsDoc: org.jsoup.nodes.Document): List<SChapter> {
        val novelPath = mangaPathTemplate.resolve(manga.url).trim('/')
        val bookId = detailsDoc.selectFirst("#bookId")?.attr("value")?.takeIf { it.isNotBlank() }
            ?: return emptyList()

        val url = "$baseUrl/book/queryIndexList".toHttpUrl().newBuilder()
            .addQueryParameter("bookId", bookId)
            .addQueryParameter("curr", "1")
            .addQueryParameter("limit", "42121")
            .build()
        val data = jsonInstance.decodeFromString<ChapterResponse>(client.get(url, headers, Fetch.XHR).body.string()).data

        return data?.list.orEmpty().mapNotNull { ch ->
            val num = ch.indexNum.ifBlank { return@mapNotNull null }
            SChapter.create().apply {
                name = ch.indexName.stripChapterNumberPrefix()
                this.url = "/$novelPath/$num"
                chapterNumber = num.toFloatOrNull() ?: -1f
            }
        }.sortedByDescending { it.chapterNumber }
    }

    override fun getMangaUrl(manga: SManga): String = mangaPathTemplate.absolute(baseUrl, manga.url)

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapter.url))

    @Serializable
    private class ContentResponse(val data: ContentData? = null)

    @Serializable
    private class ContentData(val content: String = "")

    override suspend fun fetchPageText(page: Page): String {
        val chapterUrl = baseUrl + "/" + page.url.trimStart('/')
        val doc = client.get(chapterUrl, headers, Fetch.DOCUMENT).asJsoup()
        val path = doc.selectFirst("#chapterContentPath")?.attr("value")
        val token = doc.selectFirst("#chapterContentToken")?.attr("value")
        if (path.isNullOrBlank() || token.isNullOrBlank()) return ""

        val contentUrl = if (path.startsWith("http")) path else baseUrl + "/" + path.trimStart('/')
        val contentHeaders = headers.newBuilder()
            .add("Referer", chapterUrl)
            .add("X-Requested-With", "XMLHttpRequest")
            .build()
        val raw = jsonInstance.decodeFromString<ContentResponse>(client.get("$contentUrl?token=$token", contentHeaders, Fetch.XHR).body.string())
            .data?.content ?: return ""

        // Site encodes letters with ROT13 (HTML tags left intact).
        val decoded = Regex("(<[^>]+>)|([a-zA-Z])").replace(raw) { m ->
            val tag = m.groupValues[1]
            if (tag.isNotEmpty()) {
                tag
            } else {
                val c = m.groupValues[2][0]
                val base = if (c <= 'Z') 'A'.code else 'a'.code
                ((c.code - base + 13) % 26 + base).toChar().toString()
            }
        }
        return decoded
            .replace(Regex("<sent\\b", RegexOption.IGNORE_CASE), "<p")
            .replace(Regex("</sent>", RegexOption.IGNORE_CASE), "</p>")
            .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "")
    }

    override fun getFilterList(data: JsonElement?) = FilterList(
        GenreFilter(),
        StatusFilter(),
        PeriodFilter(),
    )

    private class Pair2(val label: String, val value: String)

    private open class UriSelect(name: String, private val opts: List<Pair2>) : Filter.Select<String>(name, opts.map { it.label }.toTypedArray()) {
        fun selected(): String? = opts.getOrNull(state)?.value?.takeIf { it.isNotBlank() }
    }

    private class GenreFilter :
        UriSelect(
            "Genre",
            listOf(
                Pair2("All", ""), Pair2("Action", "action"), Pair2("Adventure", "adventure"),
                Pair2("Comedy", "comedy"), Pair2("Light Novel", "light-novel"), Pair2("Fanfiction", "fanfiction"),
                Pair2("Fantasy", "fantasy"), Pair2("Game", "game"), Pair2("Gender Bender", "gender-bender"),
                Pair2("Harem", "harem"), Pair2("Historical", "historical"), Pair2("Horror", "horror"),
                Pair2("Martial Arts", "martial-arts"), Pair2("Mature", "mature"), Pair2("Mecha", "mecha"),
                Pair2("Military", "military"), Pair2("Mystery", "mystery"), Pair2("Romance", "romance"),
                Pair2("School Life", "school-life"), Pair2("Sci-fi", "sci-fi"), Pair2("Slice of Life", "slice-of-life"),
                Pair2("Sports", "sports"), Pair2("Supernatural", "supernatural"), Pair2("Tragedy", "tragedy"),
                Pair2("Urban Life", "urban-life"), Pair2("Wuxia", "wuxia"), Pair2("Xianxia", "xianxia"),
                Pair2("Xuanhuan", "xuanhuan"), Pair2("Yaoi", "yaoi"), Pair2("Yuri", "yuri"),
            ),
        )

    private class StatusFilter :
        UriSelect(
            "Status",
            listOf(Pair2("All", ""), Pair2("Ongoing", "0"), Pair2("Completed", "1")),
        )

    private class PeriodFilter :
        UriSelect(
            "Update Period",
            listOf(
                Pair2("All", ""),
                Pair2("3 Days", "3"),
                Pair2("7 Days", "7"),
                Pair2("15 Days", "15"),
                Pair2("30 Days", "30"),
            ),
        )
}
