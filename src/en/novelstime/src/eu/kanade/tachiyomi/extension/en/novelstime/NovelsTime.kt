package eu.kanade.tachiyomi.novelextension.en.novelstime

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
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.stripChapterNumberPrefix
import keiyoushi.utils.tryParseDate
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.time.format.DateTimeFormatter
import java.util.Locale

// manga.url is the "<slug>_<id>" path segment. The chapter list API takes the numeric id.
@Source
abstract class NovelsTime :
    KeiSource(),
    NovelSource {

    override val supportsLatest = true

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = protocols(listOf(Protocol.HTTP_1_1))
        .rateLimit(permits = 1)

    private val dateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)

    override suspend fun getPopularManga(page: Int): MangasPage = browse(page, "popular", "", "")

    override suspend fun getLatestUpdates(page: Int): MangasPage = browse(page, "updated", "", "")

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isNotBlank()) {
            val url = "$baseUrl/search".toHttpUrl().newBuilder()
                .addQueryParameter("q", query.trim())
                .addQueryParameter("page", page.toString())
                .build()
            return parseList(client.get(url, headers, Fetch.DOCUMENT).asJsoup(), page)
        }
        return browse(
            page,
            filters.firstInstanceOrNull<SortFilter>()?.value() ?: "popular",
            filters.firstInstanceOrNull<StatusFilter>()?.value().orEmpty(),
            filters.firstInstanceOrNull<GenreFilter>()?.value().orEmpty(),
        )
    }

    private suspend fun browse(page: Int, sort: String, status: String, genre: String): MangasPage {
        val url = "$baseUrl/browse".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            addQueryParameter("sortby", sort)
            if (status.isNotEmpty()) addQueryParameter("status", status)
            if (genre.isNotEmpty()) addQueryParameter("genre", genre)
        }.build()
        return parseList(client.get(url, headers, Fetch.DOCUMENT).asJsoup(), page)
    }

    private fun parseList(document: Document, page: Int): MangasPage {
        val mangas = document.select("h3 a[href^=/novel/]").mapNotNull { link ->
            val slug = link.attr("href").removePrefix("/novel/").trim('/')
            if (slug.isEmpty() || '/' in slug) return@mapNotNull null
            SManga.create().apply {
                url = slug
                title = link.text()
                thumbnail_url = document.selectFirst("a[href=/novel/$slug] img")?.attr("abs:src")
            }
        }.distinctBy { it.url }
        val last = document.select("a[href*=page=]")
            .mapNotNull { it.attr("abs:href").toHttpUrl().queryParameter("page")?.toIntOrNull() }
            .maxOrNull()
        return MangasPage(mangas, if (last != null) page < last else mangas.size >= PAGE_SIZE)
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/novel/${manga.url}"

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.pathSegments.firstOrNull() != "novel") return null
        val slug = url.pathSegments.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return null
        return parseDetails(client.get("$baseUrl/novel/$slug", headers, Fetch.DOCUMENT).asJsoup()).apply { this.url = slug }
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val details = if (fetchDetails) parseDetails(client.get(getMangaUrl(manga), headers, Fetch.DOCUMENT).asJsoup()) else manga
        val chapterList = if (fetchChapters) fetchChapterList(manga.url) else chapters
        return SMangaUpdate(details, chapterList)
    }

    private fun parseDetails(document: Document): SManga = SManga.create().apply {
        title = document.selectFirst("h1")?.text().orEmpty()
        thumbnail_url = document.selectFirst("img.shadow-lg")?.attr("abs:src")
        author = document.infoValue("Author:")
        status = when (document.infoValue("Status:")?.lowercase()) {
            "ongoing" -> SManga.ONGOING
            "completed" -> SManga.COMPLETED
            else -> SManga.UNKNOWN
        }
        genre = document.select("a[href*=genre=]").map { it.text() }.filter { it.isNotEmpty() }.distinct().joinToString()
        description = document.selectFirst("[data-content=overview] .prose")?.wholeText()?.trim()
    }

    private fun Document.infoValue(label: String): String? = select("span").firstOrNull { it.text().trim() == label }
        ?.nextElementSibling()?.text()?.trim()?.ifEmpty { null }

    private suspend fun fetchChapterList(slug: String): List<SChapter> {
        val id = slug.substringAfterLast('_')
        val chapters = mutableListOf<SChapter>()
        var page = 1
        while (true) {
            val html = client.get("$baseUrl/api/novel/$id/chapters?page=$page&pageSize=$CHAPTER_PAGE", headers, Fetch.XHR)
                .parseAs<ChapterPageDto>().data
            if (html.isNullOrBlank()) break
            val links = Jsoup.parseBodyFragment(html, baseUrl).select("a[href*=/chapter-]")
            if (links.isEmpty()) break
            links.forEach { link ->
                val spans = link.select("span")
                val rawName = spans.firstOrNull()?.text() ?: link.text()
                chapters += SChapter.create().apply {
                    url = link.attr("href").substringAfter("/novel/").trim('/')
                    name = rawName.stripChapterNumberPrefix()
                    chapter_number = CHAPTER_NUMBER.find(rawName)?.groupValues?.get(1)?.toFloatOrNull() ?: -1f
                    date_upload = dateFormat.tryParseDate(spans.getOrNull(1)?.text())
                }
            }
            if (links.size < CHAPTER_PAGE) break
            page++
        }
        return chapters.distinctBy { it.url }.reversed()
    }

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/novel/${chapter.url}"

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, getChapterUrl(chapter)))

    override suspend fun fetchPageText(page: Page): String {
        val content = client.get(page.url, headers, Fetch.DOCUMENT).asJsoup().selectFirst("#chapter-page .prose")
            ?: throw Exception("Chapter text not found")
        content.select("script, style, ins").remove()
        return content.html()
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Filters are ignored when searching by text"),
        SortFilter(),
        StatusFilter(),
        GenreFilter(),
    )

    private open class ValueFilter(name: String, private val options: List<Pair<String, String>>) : Filter.Select<String>(name, options.map { it.first }.toTypedArray()) {
        fun value(): String = options[state].second
    }

    private class SortFilter : ValueFilter("Sort", listOf("Popular" to "popular", "Updated" to "updated", "New" to "new", "Ratings" to "ratings", "Collections" to "collections"))

    private class StatusFilter : ValueFilter("Status", listOf("All" to "", "Ongoing" to "ongoing", "Completed" to "completed"))

    private class GenreFilter : ValueFilter("Genre", listOf("All" to "") + GENRES)

    @Serializable
    class ChapterPageDto(val data: String? = null)

    companion object {
        private const val PAGE_SIZE = 10
        private const val CHAPTER_PAGE = 100
        private val CHAPTER_NUMBER = Regex("""Chapter\s+(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
        private val GENRES = listOf(
            "Action" to "action",
            "Adult" to "adult",
            "Adventure" to "adventure",
            "Anime & comics" to "anime-and-comics",
            "Comedy" to "comedy",
            "Comedyslice of life" to "comedyslice-of-life",
            "Drama" to "drama",
            "Eastern" to "eastern",
            "Easterni" to "easterni",
            "Ecchi" to "ecchi",
            "Fan-fiction" to "fan-fiction",
            "Fanfiction" to "fanfiction",
            "Fantasy" to "fantasy",
            "female" to "female",
            "Game" to "game",
            "Games" to "games",
            "Gender bender" to "gender-bender",
            "General" to "general",
            "Harem" to "harem",
            "Historical" to "historical",
            "history" to "history",
            "Horror" to "horror",
            "Isekai" to "isekai",
            "Josei" to "josei",
            "Lgbt+" to "lgbt",
            "Lice of life" to "lice-of-life",
            "Litrpg" to "litrpg",
            "Magic" to "magic",
            "Magical realism" to "magical-realism",
            "Martial arts" to "martial-arts",
            "Mature" to "mature",
            "Mecha" to "mecha",
            "Military" to "military",
            "Modern life" to "modern-life",
            "Mystery" to "mystery",
            "Other" to "other",
            "others" to "others",
            "Psychological" to "psychological",
            "Reincarnation" to "reincarnation",
            "Romance" to "romance",
            "Romanceadventure" to "romanceadventure",
            "School life" to "school-life",
            "Sci-fi" to "sci-fi",
            "Seinen" to "seinen",
            "Shoujo" to "shoujo",
            "Shoujo ai" to "shoujo-ai",
            "Shounen" to "shounen",
            "Shounen ai" to "shounen-ai",
            "Slice of life" to "slice-of-life",
            "Smut" to "smut",
            "Sports" to "sports",
            "Supernatural" to "supernatural",
            "suspense" to "suspense",
            "System" to "system",
            "Thriller" to "thriller",
            "Tragedy" to "tragedy",
            "Urban" to "urban",
            "Urban life" to "urban-life",
            "Video games" to "video-games",
            "War" to "war",
            "Wuxia" to "wuxia",
            "Xianxia" to "xianxia",
            "Xuanhuan" to "xuanhuan",
            "Yaoi" to "yaoi",
            "Yuri" to "yuri",
        )
    }
}
