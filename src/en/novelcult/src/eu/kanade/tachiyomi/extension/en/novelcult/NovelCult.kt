package eu.kanade.tachiyomi.novelextension.en.novelcult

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
import keiyoushi.utils.stripChapterNumberPrefix
import keiyoushi.utils.tryParseDate
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import java.time.format.DateTimeFormatter

// Next.js site: page data is only available in the React Server Components payload
// (self.__next_f.push chunks), so lists, details and chapters are read from there.
@Source
abstract class NovelCult :
    KeiSource(),
    NovelSource {

    override val supportsLatest = true

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun getPopularManga(page: Int): MangasPage = explore(page, "", "sort" to "views", "", "")

    override suspend fun getLatestUpdates(page: Int): MangasPage = explore(page, "", "ordering" to "-updated_at", "", "")

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage = explore(
        page,
        query.trim(),
        filters.firstInstanceOrNull<SortFilter>()?.value() ?: ("sort" to "trending"),
        filters.firstInstanceOrNull<StatusFilter>()?.value().orEmpty(),
        filters.firstInstanceOrNull<GenreFilter>()?.value().orEmpty(),
    )

    private suspend fun explore(page: Int, query: String, sort: Pair<String, String>, status: String, genre: String): MangasPage {
        val url = "$baseUrl/explore".toHttpUrl().newBuilder().apply {
            if (query.isNotEmpty()) addQueryParameter("search", query)
            addQueryParameter(sort.first, sort.second)
            if (status.isNotEmpty()) addQueryParameter("status", status)
            if (genre.isNotEmpty()) addQueryParameter("genre", genre)
            addQueryParameter("page", page.toString())
        }.build()
        val payload = client.get(url, headers, Fetch.DOCUMENT).asJsoup().flightPayload()
        val novels = payload.extractJson("\"initialNovels\":")?.let { json.decodeFromString<List<NovelCardDto>>(it) }.orEmpty()
        val total = TOTAL_COUNT.find(payload)?.groupValues?.get(1)?.toIntOrNull()
        val mangas = novels.filter { it.slug.isNotEmpty() }.map { novel ->
            SManga.create().apply {
                this.url = novel.slug
                title = novel.title
                thumbnail_url = novel.cover_url
            }
        }
        val hasNext = if (total != null) page * PAGE_SIZE < total else mangas.size >= PAGE_SIZE
        return MangasPage(mangas, mangas.isNotEmpty() && hasNext)
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/novels/${manga.url}"

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.pathSegments.firstOrNull() != "novels") return null
        val slug = url.pathSegments.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return null
        return fetchDetails(slug).apply { this.url = slug }
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val details = if (fetchDetails) fetchDetails(manga.url) else manga
        val chapterList = if (fetchChapters) fetchChapterList(manga.url) else chapters
        return SMangaUpdate(details, chapterList)
    }

    private suspend fun fetchDetails(slug: String): SManga {
        val payload = client.get("$baseUrl/novels/$slug", headers, Fetch.DOCUMENT).asJsoup().flightPayload()
        val novel = payload.extractJson("\"novel\":{\"id\"", objectStart = true)?.let { json.decodeFromString<NovelDto>(it) }
            ?: throw Exception("Novel data not found")
        return SManga.create().apply {
            title = novel.title
            author = novel.author
            description = novel.description
            thumbnail_url = novel.cover
            genre = (novel.categories + novel.tags).distinct().joinToString()
            status = when (novel.status?.lowercase()) {
                "ongoing" -> SManga.ONGOING
                "completed" -> SManga.COMPLETED
                "hiatus" -> SManga.ON_HIATUS
                else -> SManga.UNKNOWN
            }
        }
    }

    private suspend fun fetchChapterList(slug: String): List<SChapter> {
        val payload = client.get("$baseUrl/novels/$slug/chapters", headers, Fetch.DOCUMENT).asJsoup().flightPayload()
        val items = payload.extractJson("\"chapterItems\":")?.let { json.decodeFromString<List<ChapterItemDto>>(it) }.orEmpty()
        return items.filter { !it.isLocked && it.status == "PUBLISHED" }
            .sortedByDescending { it.orderIndex }
            .map { item ->
                SChapter.create().apply {
                    url = "$slug/chapters/${item.id}"
                    name = item.title?.stripChapterNumberPrefix()?.ifBlank { null } ?: "Chapter ${item.orderIndex}"
                    chapter_number = item.orderIndex.toFloat()
                    date_upload = DateTimeFormatter.ISO_OFFSET_DATE_TIME.tryParseDate(item.publishedAt)
                }
            }
    }

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/novels/${chapter.url}"

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, getChapterUrl(chapter)))

    override suspend fun fetchPageText(page: Page): String {
        val content = client.get(page.url, headers, Fetch.DOCUMENT).asJsoup().selectFirst(".chapter-content")
            ?: throw Exception("Chapter text not found")
        content.select("script, style, button, noscript").remove()
        return content.html()
    }

    private fun Document.flightPayload(): String = buildString {
        select("script").forEach { script ->
            val data = script.data().trim()
            if (!data.startsWith(FLIGHT_PREFIX)) return@forEach
            val literal = data.removePrefix(FLIGHT_PREFIX).substringBeforeLast("])").trim()
            if (literal.startsWith('"')) append(json.decodeFromString<String>(literal))
        }
    }

    // Returns the JSON array or object that follows the key, matching brackets outside of strings.
    private fun String.extractJson(key: String, objectStart: Boolean = false): String? {
        val keyIndex = indexOf(key).takeIf { it >= 0 } ?: return null
        val start = if (objectStart) indexOf('{', keyIndex) else indexOfAny(charArrayOf('[', '{'), keyIndex + key.length)
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until length) {
            val c = this[i]
            when {
                escaped -> escaped = false
                inString && c == '\\' -> escaped = true
                c == '"' -> inString = !inString
                inString -> {}
                c == '[' || c == '{' -> depth++
                c == ']' || c == '}' -> if (--depth == 0) return substring(start, i + 1)
            }
        }
        return null
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        SortFilter(),
        StatusFilter(),
        GenreFilter(),
    )

    private open class ValueFilter<T>(name: String, private val options: List<Pair<String, T>>) : Filter.Select<String>(name, options.map { it.first }.toTypedArray()) {
        fun value(): T = options[state].second
    }

    private class SortFilter :
        ValueFilter<Pair<String, String>>(
            "Sort",
            listOf(
                "Trending" to ("sort" to "trending"),
                "Most viewed" to ("sort" to "views"),
                "Top rated" to ("sort" to "rating"),
                "Newest" to ("sort" to "latest"),
                "Recently updated" to ("ordering" to "-updated_at"),
                "Title" to ("ordering" to "title"),
            ),
        )

    private class StatusFilter : ValueFilter<String>("Status", listOf("All" to "", "Ongoing" to "ONGOING", "Completed" to "COMPLETED"))

    private class GenreFilter : ValueFilter<String>("Genre", listOf("All" to "") + GENRES)

    @Serializable
    @Suppress("PropertyName")
    class NovelCardDto(val slug: String = "", val title: String = "", val cover_url: String? = null)

    @Serializable
    class NovelDto(
        val title: String = "",
        val author: String? = null,
        val description: String? = null,
        val cover: String? = null,
        val status: String? = null,
        val categories: List<String> = emptyList(),
        val tags: List<String> = emptyList(),
    )

    @Serializable
    class ChapterItemDto(
        val id: String = "",
        val orderIndex: Int = 0,
        val title: String? = null,
        val publishedAt: String? = null,
        val status: String? = null,
        val isLocked: Boolean = false,
    )

    companion object {
        private const val PAGE_SIZE = 20
        private const val FLIGHT_PREFIX = "self.__next_f.push([1,"
        private val TOTAL_COUNT = Regex(""""initialTotalCount":(\d+)""")
        private val GENRES = listOf(
            "Action" to "action",
            "Adventure" to "adventure",
            "Apocalypse" to "apocalypse",
            "Comedy" to "comedy",
            "Drama" to "drama",
            "Eastern Fantasy" to "eastern-fantasy",
            "Fanfiction" to "fanfiction",
            "Fantasy" to "fantasy",
            "Historical" to "historical",
            "Horror" to "horror",
            "Litrpg" to "litrpg",
            "Magical Realism" to "magical-realism",
            "Martial Arts" to "martial-arts",
            "Mature" to "mature",
            "Mecha" to "mecha",
            "Mystery" to "mystery",
            "Psychological" to "psychological",
            "Romance" to "romance",
            "School Life" to "school-life",
            "Sci Fi" to "sci-fi",
            "Seinen" to "seinen",
            "Shoujo" to "shoujo",
            "Shounen" to "shounen",
            "Slice Of Life" to "slice-of-life",
            "Supernatural" to "supernatural",
            "Thriller" to "thriller",
            "Tragedy" to "tragedy",
            "Urban" to "urban",
            "Urban Fantasy" to "urban-fantasy",
            "Yaoi" to "yaoi",
            "Yuri" to "yuri",
        )
    }
}
