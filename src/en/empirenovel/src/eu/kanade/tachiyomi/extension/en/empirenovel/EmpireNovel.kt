package eu.kanade.tachiyomi.novelextension.en.empirenovel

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
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

// Laravel site behind a Cloudflare managed challenge. The novel page lists only 30 chapters, but the
// reader's chapter selector (/select-partial/<novel>/<chapter>) lists all of them, newest first.
@Source
abstract class EmpireNovel :
    KeiSource(),
    NovelSource {

    override val supportsLatest = true

    override suspend fun getPopularManga(page: Int): MangasPage = catalogue(page, "", "")

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        val document = client.get("$baseUrl/?page=$page", headers, Fetch.DOCUMENT).asJsoup()
        val mangas = document.select(".home_release .col_home").mapNotNull { item ->
            val link = item.selectFirst("h4 a") ?: return@mapNotNull null
            card(link.attr("abs:href"), link.text(), item)
        }
        return MangasPage(mangas, mangas.isNotEmpty() && document.hasNextPage(page))
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isBlank()) {
            return catalogue(
                page,
                filters.firstInstanceOrNull<CategoryFilter>()?.value().orEmpty(),
                filters.firstInstanceOrNull<StatusFilter>()?.value().orEmpty(),
            )
        }
        // search-live returns every match in one response
        if (page > 1) return MangasPage(emptyList(), false)
        val url = "$baseUrl/search-live".toHttpUrl().newBuilder().addQueryParameter("q", query.trim()).build()
        val results = client.get(url, headers, Fetch.XHR).parseAs<List<SearchResultDto>>()
        return MangasPage(
            results.map { result ->
                SManga.create().apply {
                    this.url = result.slug
                    title = result.name
                    thumbnail_url = "$baseUrl/uploads/novel/${result.slug}/cover/cover_thumb.jpg".takeIf { result.cover != null && result.cover != 0 }
                }
            },
            false,
        )
    }

    private suspend fun catalogue(page: Int, category: String, status: String): MangasPage {
        val url = "$baseUrl/novels-list".toHttpUrl().newBuilder().apply {
            if (category.isNotEmpty()) addQueryParameter("category", category)
            if (status.isNotEmpty()) addQueryParameter("status", status)
            addQueryParameter("page", page.toString())
        }.build()
        val document = client.get(url, headers, Fetch.DOCUMENT).asJsoup()
        val mangas = document.select(".novellist_item").mapNotNull { item ->
            val link = item.selectFirst("a:has(h2)") ?: return@mapNotNull null
            card(link.attr("abs:href"), link.selectFirst("h2")!!.text(), item)
        }
        return MangasPage(mangas, mangas.isNotEmpty() && document.hasNextPage(page))
    }

    private fun card(href: String, name: String, item: Element): SManga? {
        val slug = href.toHttpUrl().pathSegments.let { if (it.firstOrNull() == "novel") it.getOrNull(1) else null } ?: return null
        return SManga.create().apply {
            url = slug
            title = name.trim()
            thumbnail_url = item.selectFirst("img")?.let { it.attr("abs:data-src").ifEmpty { it.attr("abs:src") } }
        }
    }

    private fun Document.hasNextPage(page: Int): Boolean = select("a[href*=page=]").any { link ->
        (link.attr("abs:href").toHttpUrl().queryParameter("page")?.toIntOrNull() ?: 0) > page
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
        val document = client.get(getMangaUrl(manga), headers, Fetch.DOCUMENT).asJsoup()
        val chapterList = if (fetchChapters) fetchChapterList(manga.url, document) else chapters
        return SMangaUpdate(parseDetails(document), chapterList)
    }

    private fun parseDetails(document: Document): SManga = SManga.create().apply {
        title = document.selectFirst("h1[itemprop]")?.text().orEmpty()
        thumbnail_url = document.selectFirst("img.show_image")?.let { it.attr("abs:data-src").ifEmpty { it.attr("abs:src") } }
        author = document.select("[itemprop=author]").text().ifEmpty { null }
        genre = document.select("[itemprop=genre]").joinToString { it.text() }
        // The summary is split into a visible part, a "..." span and a hidden remainder.
        description = document.selectFirst("[itemprop=description]")?.clone()?.apply {
            select("#read_more, #dots").remove()
        }?.wholeText()?.replace(Regex(""" +\n"""), "\n")?.trim()
        val statusText = document.select(".show_details > div").firstOrNull { it.text().trim().startsWith("Status") }?.select("span")?.text()?.trim()
        status = when (statusText) {
            "Ongoing" -> SManga.ONGOING
            "Completed" -> SManga.COMPLETED
            "Abandoned" -> SManga.CANCELLED
            else -> SManga.UNKNOWN
        }
    }

    private suspend fun fetchChapterList(slug: String, document: Document): List<SChapter> {
        val anyChapter = document.selectFirst("a.chapter_link")?.attr("abs:href")?.toHttpUrl()?.pathSegments?.lastOrNull()
            ?: return emptyList()
        val options = client.get("$baseUrl/select-partial/$slug/$anyChapter", headers, Fetch.XHR).asJsoup().select("option[value]")
        return options.mapNotNull { option ->
            val path = option.absUrl("value").ifEmpty { return@mapNotNull null }.toHttpUrl().pathSegments.takeLast(2)
            if (path.size < 2 || path[0] != slug) return@mapNotNull null
            val name = option.text().trim()
            SChapter.create().apply {
                url = "$slug/${path[1]}"
                this.name = name.stripChapterNumberPrefix()
                chapter_number = path[1].toFloatOrNull() ?: -1f
            }
        }
    }

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/novel/${chapter.url}"

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, getChapterUrl(chapter)))

    override suspend fun fetchPageText(page: Page): String {
        val content = client.get(page.url, headers, Fetch.DOCUMENT).asJsoup().selectFirst("#read-novel")
            ?: throw Exception("Chapter text not found")
        content.select("script, style, iframe, object, embed, form, noscript, ins").remove()
        return content.html()
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Filters are ignored when searching by text"),
        CategoryFilter(),
        StatusFilter(),
    )

    private open class ValueFilter(name: String, private val options: List<Pair<String, String>>) : Filter.Select<String>(name, options.map { it.first }.toTypedArray()) {
        fun value(): String = options[state].second
    }

    private class CategoryFilter : ValueFilter("Category", listOf("All" to "") + CATEGORIES)

    private class StatusFilter : ValueFilter("Status", listOf("All" to "", "Ongoing" to "1", "Completed" to "2", "Abandoned" to "3"))

    @Serializable
    class SearchResultDto(val name: String = "", val slug: String = "", val cover: Int? = null)

    companion object {
        private val CATEGORIES = listOf(
            "Action" to "action",
            "Adult" to "adult",
            "Adventure" to "adventure",
            "Animals" to "animals",
            "Arts" to "arts",
            "Bender" to "bender",
            "Biographies" to "biographies",
            "Business" to "business",
            "Chinese" to "chinese",
            "Comedy" to "comedy",
            "Drama" to "drama",
            "Eastern" to "eastern",
            "Ecchi" to "ecchi",
            "Education" to "education",
            "Entertainment" to "entertainment",
            "Fanfiction" to "fanfiction",
            "Fantasy" to "fantasy",
            "Fiction" to "fiction",
            "Game" to "game",
            "Gender" to "gender",
            "Gender Bender" to "gender-bender",
            "H" to "h",
            "Harem" to "harem",
            "Historical" to "historical",
            "History" to "history",
            "Home" to "home",
            "Horror" to "horror",
            "Humor" to "humor",
            "Isekai" to "isekai",
            "Josei" to "josei",
            "Korean" to "korean",
            "Martial Arts" to "martial-arts",
            "Mature" to "mature",
            "Mecha" to "mecha",
            "Memoirs" to "memoirs",
            "Modern Life" to "modern-life",
            "Mystery" to "mystery",
            "Original" to "original",
            "Other Books" to "other-books",
            "Philosophy" to "philosophy",
            "Photography" to "photography",
            "Politics" to "politics",
            "Professional" to "professional",
            "Psychological" to "psychological",
            "Reincarnation" to "reincarnation",
            "Religion" to "religion",
            "Romance" to "romance",
            "School Life" to "school-life",
            "School Stories" to "school-stories",
            "Sci-Fi" to "sci-fi",
            "Seinen" to "seinen",
            "Short Stories" to "short-stories",
            "Shoujo" to "shoujo",
            "Shoujo Ai" to "shoujo-ai",
            "Shounen" to "shounen",
            "Shounen Ai" to "shounen-ai",
            "Slice Of Life" to "slice-of-life",
            "Smut" to "smut",
            "Social Science" to "social-science",
            "Spirituality" to "spirituality",
            "Sports" to "sports",
            "Supernatural" to "supernatural",
            "System" to "system",
            "Technical" to "technical",
            "Technology" to "technology",
            "Thriller" to "thriller",
            "Tragedy" to "tragedy",
            "Transmigration" to "transmigration",
            "Urban" to "urban",
            "Virtual Reality" to "virtual-reality",
            "Wuxia" to "wuxia",
            "Xianxia" to "xianxia",
            "Xuanhuan" to "xuanhuan",
            "Yaoi" to "yaoi",
            "Yuri" to "yuri",
        )
    }
}
