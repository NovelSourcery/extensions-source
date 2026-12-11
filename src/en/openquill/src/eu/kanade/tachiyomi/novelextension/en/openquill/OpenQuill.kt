package eu.kanade.tachiyomi.novelextension.en.openquill

import eu.kanade.tachiyomi.source.NovelSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.formattedText
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import org.jsoup.Jsoup
import kotlin.time.Instant

@Source
abstract class OpenQuill :
    KeiSource(),
    NovelSource {

    override val supportsLatest = true

    override suspend fun getPopularMangaList(page: Int): MangasPage = paginate(fetchAllStories().sortedByDescending { it.realViewCount }, page)

    override suspend fun getLatestMangaList(page: Int): MangasPage = paginate(fetchAllStories().sortedByDescending { it.lastChapterPublishedAt?.let { d -> Instant.parseOrNull(d) } }, page)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val genre = filters.filterIsInstance<GenreFilter>().firstOrNull()?.toUriPart().orEmpty()
        var stories = fetchAllStories()
        if (query.isNotBlank()) stories = stories.filter { it.title.contains(query, ignoreCase = true) }
        if (genre.isNotEmpty()) stories = stories.filter { story -> story.genres.any { it.genre.name == genre } }
        return paginate(stories, page)
    }

    private suspend fun fetchAllStories(): List<StoryDto> {
        val stories = mutableListOf<StoryDto>()
        var page = 1
        do {
            val response = client.get("$baseUrl/api/stories?page=$page&limit=$API_LIMIT", headers, Fetch.XHR).parseAs<StoryListResponse>()
            stories += response.stories
            page++
        } while (response.stories.isNotEmpty() && page <= response.totalPages)
        return stories.distinctBy { it.slug }
    }

    private fun paginate(stories: List<StoryDto>, page: Int): MangasPage {
        val from = (page - 1) * PAGE_SIZE
        val mangas = stories.drop(from).take(PAGE_SIZE).map { it.toSManga(baseUrl) }
        return MangasPage(mangas, from + PAGE_SIZE < stories.size)
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/stories/${manga.url}"

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val story = client.get("$baseUrl/api/stories/${manga.url}", headers, Fetch.XHR).parseAs<StoryDto>()

        val updatedManga = if (fetchDetails) story.toSManga(baseUrl) else manga
        val updatedChapters = if (fetchChapters) {
            story.chapters.filter { it.isPublished }
                .sortedByDescending { it.chapterNumber }
                .map { it.toSChapter(story.slug) }
        } else {
            chapters
        }

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val slug = url.pathSegments.getOrNull(1) ?: return null
        val response = client.get("$baseUrl/api/stories/$slug", headers, Fetch.XHR, ensureSuccess = false)
        if (!response.isSuccessful) return null
        return response.parseAs<StoryDto>().toSManga(baseUrl)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapter.url))

    override suspend fun fetchPageText(page: Page): String {
        val match = CHAPTER_URL_REGEX.find(page.url) ?: throw Exception("Malformed chapter url: ${page.url}")
        val (slug, chapterNumber) = match.destructured

        val response = client.get("$baseUrl/api/stories/$slug/chapters/$chapterNumber", headers, Fetch.XHR)
            .parseAs<ChapterContentResponse>()
        val doc = Jsoup.parseBodyFragment(response.chapter.content, baseUrl)
        doc.selectFirst("h1")?.remove()
        return doc.body().html()
    }

    override fun getFilterList(data: JsonElement?) = FilterList(GenreFilter())

    private class GenreFilter :
        Filter.Select<String>(
            "Genre",
            arrayOf(
                "All", "Action", "Adult", "Adventure", "Boys Love", "Comedy", "Drama", "Ecchi", "Fanfiction",
                "Fantasy", "Gender Bender", "Girls Love", "Harem", "Historical", "Horror", "Isekai", "Josei",
                "LitRPG", "Martial Arts", "Mature", "Mecha", "Mystery", "Psychological", "Romance", "School Life",
                "Sci-fi", "Seinen", "Slice of Life", "Smut", "Sports", "Supernatural", "Tragedy",
            ),
        ) {
        fun toUriPart() = if (state == 0) "" else values[state]
    }

    @Serializable
    private class StoryListResponse(val stories: List<StoryDto> = emptyList(), val totalPages: Int = 1)

    @Serializable
    private class ChapterContentResponse(val chapter: ChapterContentDto)

    @Serializable
    private class ChapterContentDto(val content: String)

    @Serializable
    private class NameDto(val name: String)

    @Serializable
    private class GenreWrapper(val genre: NameDto)

    @Serializable
    private class TagWrapper(val tag: NameDto)

    @Serializable
    private class AuthorDto(val username: String? = null)

    @Serializable
    private class ChapterDto(
        val chapterNumber: Int,
        private val title: String,
        val isPublished: Boolean = true,
        private val createdAt: String? = null,
    ) {
        fun toSChapter(storySlug: String): SChapter = SChapter.create().apply {
            url = "/stories/$storySlug/chapter/${this@ChapterDto.chapterNumber}"
            name = title
            chapterNumber = this@ChapterDto.chapterNumber.toFloat()
            dateUpload = createdAt?.let { Instant.parseOrNull(it)?.toEpochMilliseconds() } ?: 0L
        }
    }

    @Serializable
    private class StoryDto(
        val title: String,
        val slug: String,
        private val description: String? = null,
        private val coverImageUrl: String? = null,
        private val status: String? = null,
        private val author: AuthorDto? = null,
        val genres: List<GenreWrapper> = emptyList(),
        private val tags: List<TagWrapper> = emptyList(),
        val chapters: List<ChapterDto> = emptyList(),
        val realViewCount: Int = 0,
        private val averageRating: Double? = null,
        private val ratingCount: Int? = null,
        private val followerCount: Int? = null,
        private val readerCount: Int? = null,
        val lastChapterPublishedAt: String? = null,
    ) {
        fun toSManga(baseUrl: String): SManga = SManga.create().apply {
            url = slug
            title = this@StoryDto.title
            author = this@StoryDto.author?.username
            thumbnailUrl = coverImageUrl
            genre = (genres.map { it.genre.name } + tags.map { it.tag.name }).distinct().joinToString()
            description = buildString {
                averageRating?.takeIf { it > 0 }?.let {
                    append("Rating: $it")
                    ratingCount?.let { c -> append(" ($c ratings)") }
                    append("\n")
                }
                if (realViewCount > 0) append("Views: $realViewCount\n")
                followerCount?.takeIf { it > 0 }?.let { append("Follows: $it\n") }
                readerCount?.takeIf { it > 0 }?.let { append("Readers: $it\n") }
                val desc = this@StoryDto.description?.let { html -> Jsoup.parseBodyFragment(html, baseUrl).body().formattedText() }?.trim()
                if (!desc.isNullOrBlank()) {
                    if (isNotEmpty()) append("\n")
                    append(desc)
                }
            }.trim().ifBlank { null }
            status = when (this@StoryDto.status) {
                "COMPLETED" -> SManga.Status.COMPLETED
                "ONGOING" -> SManga.Status.ONGOING
                "HIATUS" -> SManga.Status.ON_HIATUS
                "CANCELLED", "DROPPED" -> SManga.Status.CANCELLED
                else -> SManga.Status.UNKNOWN
            }
        }
    }

    companion object {
        private const val PAGE_SIZE = 20
        private const val API_LIMIT = 50
        private val CHAPTER_URL_REGEX = Regex("""/stories/([^/]+)/chapter/(\d+)""")
    }
}
