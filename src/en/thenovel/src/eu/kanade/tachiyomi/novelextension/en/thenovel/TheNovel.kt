package eu.kanade.tachiyomi.novelextension.en.thenovel

import eu.kanade.tachiyomi.source.NovelSource
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.asJsoup
import keiyoushi.utils.extractNextJs
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonElement
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import kotlin.time.Duration.Companion.seconds

@Source
abstract class TheNovel :
    KeiSource(),
    NovelSource {

    override val supportsFilterFetching = true

    override fun OkHttpClient.Builder.configureClient() = rateLimit(permits = 3, period = 1.seconds)

    override suspend fun getPopularMangaList(page: Int): MangasPage = fetchNovels(page)

    override suspend fun getLatestMangaList(page: Int): MangasPage = fetchNovels(page, sort = "latest")

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage = fetchNovels(page, query.trim(), filters = filters)

    private suspend fun fetchNovels(page: Int, query: String = "", sort: String = "", filters: FilterList = FilterList()): MangasPage {
        val url = "$baseUrl/browse".toHttpUrl().newBuilder().apply {
            if (query.isNotEmpty()) addQueryParameter("q", query)
            if (sort.isNotEmpty()) addQueryParameter("sort", sort)
            filters.filterIsInstance<OptionFilter>().forEach { filter ->
                if (filter.selected.isNotEmpty()) addQueryParameter(filter.parameter, filter.selected)
            }
            if (page > 1) addQueryParameter("page", page.toString())
        }.build()
        val result = client.get(url, headers, Fetch.DOCUMENT).asJsoup().extractNextJs<BrowseDto>()
            ?: throw Exception("Novel list not found")
        return MangasPage(result.initialMovies.map { it.toSManga(baseUrl) }, page * PAGE_SIZE < result.initialTotal)
    }

    override suspend fun fetchFilterData(): JsonElement = client.get("$baseUrl/browse", headers, Fetch.DOCUMENT).asJsoup()
        .extractNextJs<GenreListDto>()!!.initialGenres.sortedBy { it.name }.toJsonElement()

    override fun getFilterList(data: JsonElement?): FilterList {
        val genres = data?.parseAs<List<GenreDto>>().orEmpty()
        return FilterList(
            listOfNotNull(
                SortFilter(),
                GenreFilter(genres).takeIf { genres.isNotEmpty() },
                StatusFilter(),
                TypeFilter(),
                OriginFilter(),
                LeadFilter(),
                TranslationFilter(),
                RatingFilter(),
            ),
        )
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.pathSegments.firstOrNull() != "novel") return null
        val slug = url.pathSegments.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return null
        return fetchNovel(slug).toSManga(baseUrl)
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/novel/${manga.url}"

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/novel/${chapter.url}"

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val novel = fetchNovel(manga.url)
        return SMangaUpdate(novel.toSManga(baseUrl), if (fetchChapters) fetchChapters(novel) else chapters)
    }

    private suspend fun fetchNovel(slug: String): NovelDto = client.get("$baseUrl/novel/$slug", headers, Fetch.DOCUMENT).asJsoup().extractNextJs<NovelDto>()
        ?: throw Exception("Novel not found")

    private suspend fun fetchChapters(novel: NovelDto): List<SChapter> {
        val first = fetchChapterPage(novel.id, 1)
        val chapters = first.chapters + (2..first.totalPages).flatMap { fetchChapterPage(novel.id, it).chapters }
        return chapters.distinctBy { it.chapterNumber }.map { it.toSChapter(novel.slug) }.asReversed()
    }

    private suspend fun fetchChapterPage(id: String, page: Int): ChapterListDto = client.get("$baseUrl/api/novel/$id/chapters?page=$page&limit=200&sort=asc", headers, Fetch.XHR).parseAs()

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, getChapterUrl(chapter)))

    override suspend fun fetchPageText(page: Page): String {
        val text = client.get(page.url, headers, Fetch.DOCUMENT).asJsoup()
            .extractNextJs<ChapterPageDto>()?.initialChapterData?.content
        if (text.isNullOrBlank()) throw Exception("TheNovel has no text for this chapter")
        if (!HTML_TAG.containsMatchIn(text)) {
            return text.lines().filter { it.isNotBlank() }.joinToString("") { "<p>${it.trim()}</p>" }
        }
        val content = Jsoup.parseBodyFragment(text, baseUrl).body()
        content.select("script, style, noscript, ins, iframe, button, form").remove()
        return content.html()
    }

    companion object {
        private const val PAGE_SIZE = 28
        private val HTML_TAG = Regex("""<(?:p|div|br)\b""", RegexOption.IGNORE_CASE)
    }
}
