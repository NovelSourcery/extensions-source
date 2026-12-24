package eu.kanade.tachiyomi.novelextension.en.wuxiaworldsite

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
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.asJsoup
import keiyoushi.utils.extractNextJs
import keiyoushi.utils.firstInstanceOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import kotlin.time.Duration.Companion.seconds

@Source
abstract class WuxiaWorldSite :
    KeiSource(),
    NovelSource {

    override fun OkHttpClient.Builder.configureClient() = rateLimit(permits = 4, period = 1.seconds)

    override suspend fun getPopularMangaList(page: Int): MangasPage = fetchNovels(page, "", FilterList())

    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val result = client.get("$baseUrl/latest-updates?page=$page", headers, Fetch.DOCUMENT).asJsoup()
            .extractNextJs<UpdateListDto>() ?: throw Exception("Latest updates not found")
        return MangasPage(result.updates.map { it.novel.toSManga(baseUrl) }.distinctBy { it.url }, page < result.totalPages)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage = fetchNovels(page, query.trim(), filters)

    private suspend fun fetchNovels(page: Int, query: String, filters: FilterList): MangasPage {
        val url = "$baseUrl/novels-list".toHttpUrl().newBuilder().apply {
            val (sortBy, sortOrder) = filters.firstInstanceOrNull<SortFilter>()?.selected ?: ("rating" to "desc")
            addQueryParameter("sortBy", sortBy)
            addQueryParameter("sortOrder", sortOrder)
            filters.filterIsInstance<CheckBoxGroup>().forEach { group ->
                val selected = group.state.filter { it.state }.joinToString(",") { it.value }
                if (selected.isNotEmpty()) addQueryParameter(group.parameter, selected)
            }
            if (query.isNotEmpty()) addQueryParameter("search", query)
            addQueryParameter("page", page.toString())
        }.build()
        val result = client.get(url, headers, Fetch.DOCUMENT).asJsoup().extractNextJs<NovelListDto>()
            ?: throw Exception("Novel list not found")
        return MangasPage(result.novels.map { it.toSManga(baseUrl) }, page < result.totalPages)
    }

    override fun getFilterList(data: JsonElement?) = FilterList(
        SortFilter(),
        StatusFilter(),
        TypeFilter(),
        OriginFilter(),
        GenreFilter(),
    )

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host || url.pathSegments.firstOrNull() != "novel") return null
        val slug = url.pathSegments.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return null
        return fetchDetails(slug)
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/novel/${manga.slug()}"

    override fun getChapterUrl(chapter: SChapter): String = baseUrl + chapter.url.trimEnd('/')

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = coroutineScope {
        val slug = manga.slug()
        val details = async { if (fetchDetails) fetchDetails(slug) else manga }
        val chapterList = async { if (fetchChapters) fetchChapters(slug) else chapters }
        SMangaUpdate(details.await(), chapterList.await())
    }

    private suspend fun fetchDetails(slug: String): SManga = parseDetails(client.get("$baseUrl/novel/$slug", headers, Fetch.DOCUMENT).asJsoup(), slug)

    private fun parseDetails(document: Document, slug: String): SManga = SManga.create().apply {
        url = "$slug/"
        initialized = true
        title = document.selectFirst("h1")!!.text()
        author = document.select("a[href*=\"/novels-list?author=\"]").eachText().distinct().joinToString().ifEmpty { null }
        genre = document.select("a[href*=\"/novels-list?genre=\"]").eachText().distinct().joinToString().ifEmpty { null }
        thumbnailUrl = document.selectFirst("meta[property=og:image]")?.attr("content")?.let { coverUrl(baseUrl, it) }
        description = MarkdownDescription.Builder()
            .description(document.extractNextJs<SynopsisDto>()?.description)
            .build()
        status = when (document.selectFirst("span[data-slot=badge]")?.text()?.lowercase()) {
            "ongoing" -> SManga.Status.ONGOING
            "completed" -> SManga.Status.COMPLETED
            "hiatus" -> SManga.Status.ON_HIATUS
            "cancelled" -> SManga.Status.CANCELLED
            else -> SManga.Status.UNKNOWN
        }
    }

    private suspend fun fetchChapters(slug: String): List<SChapter> = coroutineScope {
        val first = fetchChapterPage(slug, 1)
        val rest = (2..first.totalPages).chunked(CHAPTER_PARALLELISM).flatMap { pages ->
            pages.map { async { fetchChapterPage(slug, it) } }.awaitAll()
        }
        (listOf(first) + rest).flatMap { it.chapters }.map { it.toSChapter(slug) }.asReversed()
    }

    private suspend fun fetchChapterPage(slug: String, page: Int): ChapterListDto = client.get("$baseUrl/novel/$slug/chapters?page=$page", headers, Fetch.DOCUMENT).asJsoup()
        .extractNextJs<ChapterListDto>() ?: throw Exception("Chapter list not found")

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, getChapterUrl(chapter)))

    override suspend fun fetchPageText(page: Page): String {
        val content = client.get(page.url, headers, Fetch.DOCUMENT).asJsoup().selectFirst("div.content-rendered")
            ?: throw Exception("Chapter content not found")
        content.select("script, style, noscript, ins, iframe, button, form").remove()
        return content.html()
    }

    private fun SManga.slug(): String = url.trim('/').substringAfterLast('/')

    companion object {
        private const val CHAPTER_PARALLELISM = 4
    }
}
