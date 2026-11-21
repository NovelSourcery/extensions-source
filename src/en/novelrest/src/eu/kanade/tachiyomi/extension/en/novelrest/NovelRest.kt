package eu.kanade.tachiyomi.novelextension.en.novelrest

import eu.kanade.tachiyomi.source.NovelSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.stripChapterNumberPrefix
import keiyoushi.utils.tryParseDate
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.time.format.DateTimeFormatter

// The site exposes a JSON API meant for reader apps under /api/lnreader.
@Source
abstract class NovelRest :
    KeiSource(),
    NovelSource {

    override val supportsLatest = true

    private val apiUrl get() = "$baseUrl/api/lnreader"

    override suspend fun getPopularManga(page: Int): MangasPage = listNovels(page, "", "popular", "")

    override suspend fun getLatestUpdates(page: Int): MangasPage = listNovels(page, "", "latest", "")

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage = listNovels(
        page,
        query.trim(),
        filters.firstInstanceOrNull<SortFilter>()?.value() ?: "popular",
        filters.firstInstanceOrNull<StatusFilter>()?.value().orEmpty(),
    )

    private suspend fun listNovels(page: Int, query: String, sort: String, status: String): MangasPage {
        val url = "$apiUrl/novels".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            addQueryParameter("limit", PAGE_SIZE.toString())
            if (query.isNotEmpty()) addQueryParameter("q", query) else addQueryParameter("sort", sort)
            if (status.isNotEmpty()) addQueryParameter("status", status)
        }.build()
        val result = client.get(url, headers, Fetch.XHR).parseAs<NovelListDto>()
        val mangas = result.novels.map { novel ->
            SManga.create().apply {
                this.url = novel.slug
                title = novel.title
                thumbnail_url = novel.coverImage
            }
        }
        return MangasPage(mangas, result.pagination?.hasMore ?: (mangas.size >= PAGE_SIZE))
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/novels/${manga.url}"

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.pathSegments.firstOrNull() != "novels") return null
        val slug = url.pathSegments.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return null
        return fetchNovel(slug).toSManga().apply { this.url = slug }
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val novel = fetchNovel(manga.url)
        val chapterList = if (fetchChapters) {
            novel.chapters.map { chapter ->
                SChapter.create().apply {
                    url = "${manga.url}/${chapter.number}"
                    name = chapter.title?.stripChapterNumberPrefix()?.ifBlank { null } ?: "Chapter ${chapter.number}"
                    chapter_number = chapter.number.toFloat()
                    date_upload = DateTimeFormatter.ISO_OFFSET_DATE_TIME.tryParseDate(chapter.createdAt)
                }
            }.reversed()
        } else {
            chapters
        }
        return SMangaUpdate(novel.toSManga(), chapterList)
    }

    private suspend fun fetchNovel(slug: String): NovelDto = client.get("$apiUrl/novels/$slug", headers, Fetch.XHR).parseAs()

    private fun NovelDto.toSManga(): SManga {
        val novel = this
        return SManga.create().apply {
            title = novel.title
            author = novel.author
            thumbnail_url = novel.coverImage
            description = novel.description
            genre = novel.genres.mapNotNull { it.name() }.joinToString()
            status = when (novel.status) {
                "ONGOING" -> SManga.ONGOING
                "COMPLETED" -> SManga.COMPLETED
                "HIATUS" -> SManga.ON_HIATUS
                else -> SManga.UNKNOWN
            }
        }
    }

    // Genres come either as plain names or as {name} objects.
    private fun JsonElement.name(): String? = (this as? JsonPrimitive)?.contentOrNull ?: jsonObject["name"]?.jsonPrimitive?.contentOrNull

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/novels/${chapter.url}"

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapter.url))

    override suspend fun fetchPageText(page: Page): String {
        val slug = page.url.substringBeforeLast('/')
        val number = page.url.substringAfterLast('/')
        return client.get("$apiUrl/novels/$slug/chapters/$number", headers, Fetch.XHR).parseAs<ChapterDto>().contentHtml
            ?: throw Exception("Chapter text not found")
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        SortFilter(),
        StatusFilter(),
    )

    private open class ValueFilter(name: String, private val options: List<Pair<String, String>>) : Filter.Select<String>(name, options.map { it.first }.toTypedArray()) {
        fun value(): String = options[state].second
    }

    private class SortFilter : ValueFilter("Sort", listOf("Popular" to "popular", "Latest" to "latest", "Rating" to "rating", "Updated" to "updated"))

    private class StatusFilter : ValueFilter("Status", listOf("All" to "", "Ongoing" to "ONGOING", "Completed" to "COMPLETED", "Hiatus" to "HIATUS"))

    @Serializable
    class NovelListDto(val novels: List<NovelSummaryDto> = emptyList(), val pagination: PaginationDto? = null)

    @Serializable
    class PaginationDto(val hasMore: Boolean? = null)

    @Serializable
    class NovelSummaryDto(val slug: String = "", val title: String = "", val coverImage: String? = null)

    @Serializable
    class NovelDto(
        val title: String = "",
        val author: String? = null,
        val description: String? = null,
        val coverImage: String? = null,
        val status: String? = null,
        val genres: List<JsonElement> = emptyList(),
        val chapters: List<ChapterSummaryDto> = emptyList(),
    )

    @Serializable
    class ChapterSummaryDto(val number: Int = 0, val title: String? = null, val createdAt: String? = null)

    @Serializable
    class ChapterDto(val contentHtml: String? = null)

    companion object {
        private const val PAGE_SIZE = 20
    }
}
