package eu.kanade.tachiyomi.novelextension.en.scrollerspub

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
import keiyoushi.utils.parseAs
import keiyoushi.utils.stripChapterNumberPrefix
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup

// Everything but chapter text comes from the site's JSON API.
@Source
abstract class ScrollersPub :
    KeiSource(),
    NovelSource {

    override val supportsLatest = true

    override suspend fun getPopularManga(page: Int): MangasPage = listNovels(page, "", "popular", "", "")

    override suspend fun getLatestUpdates(page: Int): MangasPage = listNovels(page, "", "updated", "", "")

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage = listNovels(
        page,
        query.trim(),
        filters.firstInstanceOrNull<SortFilter>()?.value() ?: "popular",
        filters.firstInstanceOrNull<StatusFilter>()?.value().orEmpty(),
        filters.firstInstanceOrNull<TagFilter>()?.value().orEmpty(),
    )

    private suspend fun listNovels(page: Int, query: String, sort: String, status: String, tag: String): MangasPage {
        val url = "$baseUrl/api/novels".toHttpUrl().newBuilder()
            .addQueryParameter("search", query)
            .addQueryParameter("offset", ((page - 1) * PAGE_SIZE).toString())
            .addQueryParameter("limit", PAGE_SIZE.toString())
            .addQueryParameter("domain", "")
            .addQueryParameter("tag", tag)
            .addQueryParameter("sort_by", sort)
            .apply { if (status.isNotEmpty()) addQueryParameter("status", status) }
            .build()
        val result = client.get(url, headers, Fetch.XHR).parseAs<NovelListDto>()
        return MangasPage(result.items.map { it.toSManga() }, page * PAGE_SIZE < result.total)
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/novel/${manga.url}"

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.pathSegments.firstOrNull() != "novel") return null
        val slug = url.pathSegments.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return null
        return fetchDetails(slug).toSManga()
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val details = fetchDetails(manga.url)
        val chapterList = if (fetchChapters) fetchChapters(details) else chapters
        return SMangaUpdate(details.toSManga(), chapterList)
    }

    private suspend fun fetchDetails(slug: String): NovelDto = client.get("$baseUrl/api/novel/$slug", headers, Fetch.XHR).parseAs()

    private suspend fun fetchChapters(novel: NovelDto): List<SChapter> {
        val count = novel.chapterCount ?: return emptyList()
        if (count == 0) return emptyList()
        val chapters = mutableListOf<ChapterDto>()
        var offset = 0
        while (offset < count) {
            val url = "$baseUrl/api/novel/${novel.id}/chapters?offset=$offset&limit=$CHAPTER_PAGE"
            val page = client.get(url, headers, Fetch.XHR).parseAs<ChapterListDto>()
            if (page.items.isEmpty()) break
            chapters += page.items
            offset += page.items.size
        }
        return chapters.filter { it.isAvailable }.map { chapter ->
            SChapter.create().apply {
                url = chapter.id
                name = chapter.title.stripChapterNumberPrefix().ifBlank { "Chapter ${chapter.serial}" }
                chapter_number = chapter.serial?.toFloat() ?: -1f
                date_upload = chapter.createdAt ?: 0L
            }
        }.reversed()
    }

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/read/${chapter.url}"

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, getChapterUrl(chapter)))

    override suspend fun fetchPageText(page: Page): String {
        val content = client.get(page.url, headers, Fetch.DOCUMENT).asJsoup().selectFirst("#chapter-content, article")
            ?: throw Exception("Chapter text not found")
        content.select("script, style, nav, .pagination, .ads, .ads-holder, [id*=ads], [class*=ads]").remove()
        return content.html()
    }

    private fun NovelDto.toSManga(): SManga {
        val novel = this
        return SManga.create().apply {
            url = novel.slug
            title = novel.title
            author = novel.authors
            thumbnail_url = novel.coverFile?.let { "$baseUrl/static/$it" } ?: novel.coverUrl
            genre = novel.tags.joinToString { tag -> tag.split('-').joinToString(" ") { it.replaceFirstChar(Char::titlecase) } }
            description = novel.synopsis?.let { Jsoup.parse(it).wholeText().trim() }?.ifEmpty { null }
            status = when (novel.status) {
                "ongoing" -> SManga.ONGOING
                "completed" -> SManga.COMPLETED
                "hiatus" -> SManga.ON_HIATUS
                else -> SManga.UNKNOWN
            }
        }
    }

    override fun getFilterList(data: kotlinx.serialization.json.JsonElement?): FilterList = FilterList(
        Filter.Header("Filters apply to the search too"),
        SortFilter(),
        StatusFilter(),
        TagFilter(),
    )

    private open class ValueFilter(name: String, private val options: List<Pair<String, String>>) : Filter.Select<String>(name, options.map { it.first }.toTypedArray()) {
        fun value(): String = options[state].second
    }

    private class SortFilter : ValueFilter("Sort", listOf("Most Popular" to "popular", "Latest Updates" to "updated", "Newest" to "new", "Rating" to "rating"))

    private class StatusFilter : ValueFilter("Status", listOf("All" to "", "Ongoing" to "ongoing", "Completed" to "completed"))

    private class TagFilter : ValueFilter("Tag", listOf("All" to "") + TAGS.map { tag -> tag.split('-').joinToString(" ") { it.replaceFirstChar(Char::titlecase) } to tag })

    @Serializable
    class NovelListDto(val total: Int = 0, val items: List<NovelDto> = emptyList())

    @Serializable
    class NovelDto(
        val id: String = "",
        val slug: String = "",
        val title: String = "",
        val authors: String? = null,
        val synopsis: String? = null,
        val status: String? = null,
        val tags: List<String> = emptyList(),
        @SerialName("cover_file") val coverFile: String? = null,
        @SerialName("cover_url") val coverUrl: String? = null,
        @SerialName("chapter_count") val chapterCount: Int? = null,
    )

    @Serializable
    class ChapterListDto(val total: Int = 0, val items: List<ChapterDto> = emptyList())

    @Serializable
    class ChapterDto(
        val id: String = "",
        val title: String = "",
        val serial: Int? = null,
        @SerialName("created_at") val createdAt: Long? = null,
        @SerialName("is_available") val isAvailable: Boolean = true,
    )

    companion object {
        private const val PAGE_SIZE = 20
        private const val CHAPTER_PAGE = 500
        private val TAGS = listOf(
            "fantasy", "action", "romance", "adventure", "comedy", "transmigration", "system", "reincarnation", "magic",
            "cultivation", "slice-of-life", "drama", "mystery", "supernatural", "revenge", "martial-arts", "sci-fi",
            "survival", "academy", "harem", "historical", "psychological", "eastern", "superpowers", "monsters",
        )
    }
}
