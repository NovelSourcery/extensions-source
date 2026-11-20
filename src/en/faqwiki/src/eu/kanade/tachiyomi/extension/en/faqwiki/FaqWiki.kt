package eu.kanade.tachiyomi.novelextension.en.faqwiki

import eu.kanade.tachiyomi.source.NovelSource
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
import okhttp3.HttpUrl
import org.jsoup.nodes.Document

// The home page lists the whole catalogue; there is no pagination or server-side search.
@Source
abstract class FaqWiki :
    KeiSource(),
    NovelSource {

    override val supportsLatest = false

    override suspend fun getPopularManga(page: Int): MangasPage = MangasPage(fetchCatalogue(), false)

    override suspend fun getLatestUpdates(page: Int): MangasPage = getPopularManga(page)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val needle = query.trim()
        return MangasPage(fetchCatalogue().filter { it.title.contains(needle, ignoreCase = true) }, false)
    }

    private suspend fun fetchCatalogue(): List<SManga> = client.get(baseUrl, headers, Fetch.DOCUMENT).asJsoup()
        .select(".plt-page-item")
        .mapNotNull { item ->
            val link = item.selectFirst(".plt-title a[href], a[href]") ?: return@mapNotNull null
            val slug = link.attr("abs:href").toSlug() ?: return@mapNotNull null
            SManga.create().apply {
                url = slug
                title = item.selectFirst(".plt-title")?.text()?.cleanTitle() ?: link.text().cleanTitle()
                thumbnail_url = item.selectFirst("img")?.let { img ->
                    img.attr("abs:data-ezsrc").ifEmpty { img.attr("abs:src") }.substringBefore("?ezimgfmt=")
                }
            }
        }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/${manga.url}/"

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val slug = url.pathSegments.singleOrNull { it.isNotEmpty() } ?: return null
        val document = client.get("$baseUrl/$slug/", headers, Fetch.DOCUMENT).asJsoup()
        if (document.selectFirst(".lcp_catlist") == null) return null
        return parseDetails(document).apply { this.url = slug }
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga), headers, Fetch.DOCUMENT).asJsoup()
        return SMangaUpdate(parseDetails(document), parseChapters(document))
    }

    private fun parseDetails(document: Document): SManga = SManga.create().apply {
        title = document.selectFirst("h1.entry-title")?.text()?.cleanTitle().orEmpty()
        thumbnail_url = document.selectFirst(".entry-content figure img, .entry-content .wp-block-image img")?.let { img ->
            img.attr("abs:data-ezsrc").ifEmpty { img.attr("abs:src") }.substringBefore("?ezimgfmt=")
        }
        document.select(".entry-content p:has(strong)").forEach { p ->
            val label = p.selectFirst("strong")?.text()?.trim()?.lowercase() ?: return@forEach
            val value = p.text().substring(minOf(p.text().length, label.length)).trim()
            when (label) {
                "description:" -> description = value
                "author(s):" -> author = value
                "genre:" -> genre = value.split(Regex("""\s*,\s*|\s{2,}""")).filter { it.isNotEmpty() }.joinToString()
            }
        }
        status = if (document.select(".entry-content").text().contains("Status: Completed", ignoreCase = true)) SManga.COMPLETED else SManga.UNKNOWN
    }

    private fun parseChapters(document: Document): List<SChapter> {
        return document.select(".lcp_catlist li a[href]").mapIndexedNotNull { index, link ->
            val slug = link.attr("abs:href").toSlug() ?: return@mapIndexedNotNull null
            val text = link.text().trim()
            // Link texts repeat the novel title, sometimes an older one, before "Chapter N".
            val match = CHAPTER_NUMBER.find(text)
            SChapter.create().apply {
                url = slug
                name = match?.let { text.substring(it.range.first) } ?: text
                chapter_number = match?.groupValues?.get(1)?.toFloatOrNull() ?: (index + 1).toFloat()
            }
        }.reversed()
    }

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/${chapter.url}/"

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, getChapterUrl(chapter)))

    override suspend fun fetchPageText(page: Page): String {
        val content = client.get(page.url, headers, Fetch.DOCUMENT).asJsoup().selectFirst(".entry-content")
            ?: throw Exception("Chapter content not found")
        content.select("span, div, script, style, ins").remove()
        return content.html()
    }

    private fun String.toSlug(): String? = takeIf { it.startsWith(baseUrl) }
        ?.removePrefix(baseUrl)
        ?.trim('/')
        ?.takeIf { it.isNotEmpty() && '/' !in it }

    private fun String.cleanTitle(): String = replace("Novel – All Chapters", "").replace("Novel - All Chapters", "").trim()

    companion object {
        private val CHAPTER_NUMBER = Regex("""Chapter\s+(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
    }
}
