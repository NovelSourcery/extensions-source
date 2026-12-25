package eu.kanade.tachiyomi.novelextension.en.zeustranslations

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
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.asJsoup
import keiyoushi.utils.parseAs
import keiyoushi.utils.setAltTitles
import keiyoushi.utils.setNameWithoutNumber
import keiyoushi.utils.tryParse
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlin.time.Instant

// Blogger site. A novel is a post labelled "Series" plus its own numeric label; its chapters are the
// other posts carrying that numeric label. The feeds only hold summaries, so details and text come from the pages.
@Source
abstract class ZeusTranslations :
    KeiSource(),
    NovelSource {

    override val supportsLatest = true

    override suspend fun getPopularMangaList(page: Int): MangasPage = seriesPage(page, null, "published")

    override suspend fun getLatestMangaList(page: Int): MangasPage = seriesPage(page, null, "updated")

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val labels = buildList {
            filters.filterIsInstance<TypeFilter>().firstOrNull()?.let { TYPE_LABELS[it.state] }?.let(::add)
            if (filters.filterIsInstance<CompletedFilter>().firstOrNull()?.state == true) add(COMPLETED_LABEL)
        }
        val text = query.trim()
        if (text.isEmpty()) return seriesPage(page, null, "published", labels)
        // A text search ignores the label path, but label: terms in the query are applied
        val search = (listOf(SERIES_LABEL) + labels).joinToString(" ") { "label:\"$it\"" } + " " + text
        return seriesPage(page, search, "published")
    }

    private suspend fun seriesPage(page: Int, query: String?, order: String, labels: List<String> = emptyList()): MangasPage {
        val url = "$baseUrl/feeds/posts/summary".toHttpUrl().newBuilder()
            .apply { if (query == null) (listOf("-", SERIES_LABEL) + labels).forEach { addPathSegment(it) } }
            .addQueryParameter("alt", "json")
            .addQueryParameter("orderby", order)
            .addQueryParameter("max-results", PAGE_SIZE.toString())
            .addQueryParameter("start-index", ((page - 1) * PAGE_SIZE + 1).toString())
            .apply { query?.let { addQueryParameter("q", it) } }
            .build()
        val feed = client.get(url, headers, Fetch.XHR).parseAs<FeedDto>().feed
        val mangas = feed.entry.orEmpty().filter { SERIES_LABEL in it.labels }.mapNotNull { entry ->
            val path = entry.path ?: return@mapNotNull null
            SManga.create().apply {
                setUrlWithoutDomain(path)
                title = cleanTitle(entry.title?.text.orEmpty(), emptyList())
                thumbnailUrl = entry.thumbnail?.url?.let(::fullSizeImage)
            }
        }
        val total = feed.totalResults?.text?.toIntOrNull() ?: 0
        return MangasPage(mangas, page * PAGE_SIZE < total)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (!url.host.equals(baseUrl.toHttpUrl().host, ignoreCase = true)) return null
        val document = client.get(url.toString(), headers, Fetch.DOCUMENT).asJsoup()
        if (document.selectFirst("article.series-post") != null) {
            return parseDetails(document, null).apply { setUrlWithoutDomain(url.toString()) }
        }
        // A chapter page: find the series post of its label
        val label = seriesLabel(document) ?: return null
        val series = labelFeed(listOf(SERIES_LABEL, label), 1, 1).entry?.firstOrNull() ?: return null
        val seriesUrl = series.path?.toHttpUrl()?.takeIf { it.host == url.host } ?: return null
        val seriesDocument = client.get(seriesUrl.toString(), headers, Fetch.DOCUMENT).asJsoup()
        return parseDetails(seriesDocument, series.labels).apply { setUrlWithoutDomain(seriesUrl.toString()) }
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        if (!fetchDetails && !fetchChapters) return SMangaUpdate(manga, chapters)
        val document = client.get(getMangaUrl(manga), headers, Fetch.DOCUMENT).asJsoup()
        val label = seriesLabel(document) ?: throw Exception("Series label not found")
        if (!fetchChapters) {
            val labels = labelFeed(listOf(SERIES_LABEL, label), 1, 1).entry?.firstOrNull()?.labels.orEmpty()
            return SMangaUpdate(parseDetails(document, labels).apply { url = manga.url }, chapters)
        }
        val posts = labelPosts(label)
        val seriesLabels = posts.firstOrNull { SERIES_LABEL in it.labels }?.labels.orEmpty()
        return SMangaUpdate(
            if (fetchDetails) parseDetails(document, seriesLabels).apply { url = manga.url } else manga,
            parseChapters(posts),
        )
    }

    private fun seriesLabel(document: Document): String? = document.select("[data-label]")
        .map { it.attr("data-label").trim() }
        .firstOrNull { label -> label.isNotEmpty() && label.all { it.isDigit() } }

    private suspend fun labelFeed(labels: List<String>, start: Int, count: Int): FeedContentDto {
        val url = "$baseUrl/feeds/posts/summary/-/".toHttpUrl().newBuilder()
            .apply { labels.forEach { addPathSegment(it) } }
            .addQueryParameter("alt", "json")
            .addQueryParameter("orderby", "published")
            .addQueryParameter("max-results", count.toString())
            .addQueryParameter("start-index", start.toString())
            .build()
        return client.get(url, headers, Fetch.XHR).parseAs<FeedDto>().feed
    }

    private suspend fun labelPosts(label: String): List<FeedEntryDto> {
        val posts = mutableListOf<FeedEntryDto>()
        var start = 1
        while (true) {
            val feed = labelFeed(listOf(label), start, CHAPTER_PAGE_SIZE)
            val entries = feed.entry.orEmpty()
            posts += entries
            val total = feed.totalResults?.text?.toIntOrNull() ?: 0
            if (entries.isEmpty() || posts.size >= total) break
            start += entries.size
        }
        return posts
    }

    private fun parseDetails(document: Document, labels: List<String>?): SManga = SManga.create().apply {
        val info = extraInfo(document)
        val authors = info["Author"].orEmpty()
        val altNames = info["Associated Names"].orEmpty()
        val rawTitle = document.selectFirst(".series-post__title")?.text()
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")
            ?: throw Exception("Novel title not found")
        title = cleanTitle(rawTitle, authors)
        thumbnailUrl = document.selectFirst("img.series-post__image")?.attr("abs:src")
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")
        author = authors.joinToString(", ").ifEmpty { null }
        setAltTitles(altNames)
        val links = document.select("#extra-info p").mapNotNull { p ->
            val name = p.selectFirst("strong")?.text() ?: return@mapNotNull null
            val href = p.selectFirst("a[href]")?.attr("abs:href") ?: return@mapNotNull null
            name to href
        }
        description = MarkdownDescription.Builder()
            .description(document.selectFirst("#synopsis") ?: olderSynopsis(document))
            .field("Year", info["Year"]?.firstOrNull())
            .altTitles(altNames)
            .links(links)
            .build()
        if (labels != null) {
            genre = labels.filter { it in GENRE_LABELS }.joinToString().ifEmpty { null }
            status = if (COMPLETED_LABEL in labels) SManga.Status.COMPLETED else SManga.Status.ONGOING
        } else if (rawTitle.contains(" End", ignoreCase = false)) {
            status = SManga.Status.COMPLETED
        }
    }

    // Newer posts: <p><strong>Name</strong><br/>line<br/>line</p>. Older posts: <div><span class="stext">Name</span><span>line</span></div>
    private fun extraInfo(document: Document): Map<String, List<String>> {
        val newer = document.select("#extra-info p").mapNotNull { p ->
            val name = p.selectFirst("strong")?.text()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val values = p.html().split(BR).drop(1)
                .map { Jsoup.parseBodyFragment(it).text() }
                .filter { it.isNotEmpty() && it != "[ Link ]" }
            name to values
        }
        val older = document.select("#extra-info > div").mapNotNull { div ->
            val name = div.selectFirst("span.stext")?.text()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            name to div.select("span:not(.stext)").map { it.text() }.filter { it.isNotEmpty() }
        }
        return (newer + older).toMap()
    }

    private fun olderSynopsis(document: Document): Element? = document.selectFirst(".series-post__body")?.clone()?.apply {
        select(".series-post__subtitle, #extra-info, script, style, .chapter-list").remove()
    }

    private fun parseChapters(posts: List<FeedEntryDto>): List<SChapter> = posts
        .filter { SERIES_LABEL !in it.labels }
        .mapNotNull { entry ->
            val path = entry.path ?: return@mapNotNull null
            val published = Instant.tryParse(entry.published?.text)
            published to SChapter.create().apply {
                setUrlWithoutDomain(path)
                setNameWithoutNumber(entry.title?.text.orEmpty().trim().ifEmpty { "Untitled" })
                dateUpload = published
            }
        }
        // The site sorts by the chapter number in the title, then by publish date; unnumbered posts go first in reading order
        .sortedWith(compareByDescending<Pair<Long, SChapter>> { it.second.chapterNumber.coerceAtLeast(-1f) }.thenByDescending { it.first })
        .map { it.second }

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, getChapterUrl(chapter)))

    override suspend fun fetchPageText(page: Page): String {
        // .chapter-post__hidden is a decoy filled with filler text; the chapter is in .chapter-post__body
        val url = if (page.url.startsWith("http")) page.url else baseUrl + page.url
        val content = client.get(url, headers, Fetch.DOCUMENT).asJsoup().selectFirst(".chapter-post__body")
            ?: throw Exception("Chapter content not found")
        return content.html()
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        TypeFilter(),
        CompletedFilter(),
    )

    private class TypeFilter : Filter.Select<String>("Type", arrayOf("All", "NTR", "Non-NTR"))

    private class CompletedFilter : Filter.CheckBox("Completed only")

    private fun fullSizeImage(url: String): String = url.replace(THUMB_SIZE, "/s0-rw/")

    private fun cleanTitle(raw: String, authors: List<String>): String {
        var title = raw.trim().replace(CHAPTER_SUFFIX, "").trim()
        title = title.replace(AUTHOR_SUFFIX, "").trim()
        authors.forEach { name -> if (title.endsWith(" $name")) title = title.removeSuffix(name).trim() }
        return title.ifEmpty { raw.trim() }
    }

    companion object {
        private const val PAGE_SIZE = 25
        private const val CHAPTER_PAGE_SIZE = 500
        private const val SERIES_LABEL = "Series"
        private const val COMPLETED_LABEL = "Completed"
        private val TYPE_LABELS = arrayOf(null, "NTR", "Non-NTR")
        private val GENRE_LABELS = setOf("NTR", "Non-NTR", "Completed", "VIP")
        private val BR = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
        private val CHAPTER_SUFFIX = Regex("""\s+Chapter\s+\d.*$""")
        private val AUTHOR_SUFFIX = Regex("""\s*\((?:by\s+)?[^()]*\)$""", RegexOption.IGNORE_CASE)
        private val THUMB_SIZE = Regex("""/s\d+(?:-c)?(?:-rw)?/""")
    }
}
