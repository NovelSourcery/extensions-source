package eu.kanade.tachiyomi.novelextension.all.asianfanfics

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
import keiyoushi.utils.firstInstanceOrNull
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Entities

@Source
abstract class Asianfanfics :
    KeiSource(),
    NovelSource {

    override suspend fun getPopularMangaList(page: Int): MangasPage = browse(page, "trending", null)

    override suspend fun getLatestMangaList(page: Int): MangasPage = browse(page, "latest", null)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val language = filters.firstInstanceOrNull<LanguageFilter>()?.selected?.ifEmpty { null }
        if (query.isBlank()) {
            val sort = filters.firstInstanceOrNull<SortFilter>()?.selected ?: "trending"
            // Trending is picked before the language filter, which leaves only a handful of stories.
            return browse(page, if (sort == "trending" && language != null) "views" else sort, language)
        }
        val url = "$baseUrl/htmx/browse/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("page", page.toString())
            .build()
        val referer = "$baseUrl/browse/search".toHttpUrl().newBuilder().encodedQuery(url.encodedQuery).build()
        return parseList(client.get(url, Fetch.XHR.from(referer)).asJsoup())
    }

    private suspend fun browse(page: Int, sort: String, language: String?): MangasPage {
        val url = "$baseUrl/htmx/browse/en/$sort".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            language?.let { addQueryParameter("language", it) }
        }.build()
        return parseList(client.get(url, Fetch.XHR.from("$baseUrl/browse")).asJsoup())
    }

    private fun parseList(document: Document): MangasPage {
        val articles = document.select("article")
        val stories = articles.mapNotNull { article ->
            val link = article.selectFirst("h3 a[href*=/story/view/]") ?: return@mapNotNull null
            // Stories in another language, machine translated by the site on request
            if (link.absUrl("href").toHttpUrl().queryParameter("tl") != null) return@mapNotNull null
            SManga(
                url = link.absUrl("href").toHttpUrl().encodedPath,
                title = link.text(),
                thumbnailUrl = article.selectFirst("img")?.absUrl("src"),
            )
        }
        return MangasPage(stories, articles.isNotEmpty())
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        SortFilter(),
        LanguageFilter(),
        Filter.Header("Trending with a language sorts by views"),
    )

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val segments = url.pathSegments
        if (segments.getOrNull(0) != "story" || segments.getOrNull(1) != "view") return null
        val id = segments.getOrNull(2)?.toIntOrNull() ?: return null
        // A chapter link carries the chapter index before the slug.
        val slug = segments.drop(3).lastOrNull { it.isNotEmpty() && it.toIntOrNull() == null } ?: return null
        val manga = SManga(url = "/story/view/$id/$slug", title = "")
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()
        return parseDetails(document, manga).apply { initialized = true }
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()
        return SMangaUpdate(
            if (fetchDetails) parseDetails(document, manga) else manga,
            if (fetchChapters) parseChapters(document) else chapters,
        )
    }

    private suspend fun parseDetails(document: Document, manga: SManga): SManga {
        val header = document.selectFirst("main header")!!
        val badges = header.select("span.rounded-full").map { it.text() }
        val summary = document.selectFirst("#bodyText [hx-get^=/htmx/story/]")?.absUrl("hx-get")
            ?.let { client.get(it, Fetch.XHR.from(getMangaUrl(manga))).asJsoup().selectFirst("#story-description") }
        return SManga(
            url = manga.url,
            title = header.selectFirst("h1")!!.ownText(),
            thumbnailUrl = header.selectFirst("img")?.absUrl("src"),
            author = header.select("a[href^=/profile/]").joinToString { it.text() }.ifEmpty { null },
            genre = header.select("a[href^=/browse/tag/]").joinToString { it.text() }.ifEmpty { null },
            status = if (badges.any { it.equals("completed", ignoreCase = true) }) SManga.Status.COMPLETED else SManga.Status.ONGOING,
            description = MarkdownDescription.Builder()
                .info(*badges.filterNot { it.equals("completed", ignoreCase = true) }.toTypedArray())
                .info(header.selectFirst("p:has(a[href*=language=])")?.text())
                .separator()
                .description(summary)
                .build(),
        )
    }

    // The table of contents is rendered twice (sidebar and mobile sheet), and entry 0 is the foreword.
    private fun parseChapters(document: Document): List<SChapter> = document.select("a[data-toc-chapter]:not([data-toc-chapter=0])")
        .distinctBy { it.attr("data-toc-chapter") }
        .map { link ->
            val index = link.attr("data-toc-chapter")
            SChapter(
                url = link.absUrl("href").toHttpUrl().encodedPath,
                name = link.selectFirst("span.truncate")!!.text(),
                chapterNumber = index.toFloat(),
            )
        }
        .reversed()

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, getChapterUrl(chapter)))

    override suspend fun fetchPageText(page: Page): String {
        val body = client.get(page.url, Fetch.DOCUMENT).asJsoup().selectFirst("#bodyText")
            ?: throw Exception("Chapter not found")
        body.selectFirst("[hx-get^=/htmx/chapter/]")?.let {
            return fetchFragment(it, page.url) ?: throw Exception("Chapter text not found")
        }

        // Members-, subscribers- and friends-only chapters show a notice and sometimes a public teaser.
        val notice = body.selectFirst("div.border-dashed:not(#content-load-error)")?.text()
            ?: "This chapter is not publicly available."
        val teaser = body.selectFirst("[hx-get^=/htmx/teaser/]")?.let { fetchFragment(it, page.url) }.orEmpty()
        return buildString {
            append("<p><strong>")
            append(Entities.escape("$notice Log in through WebView with an account that has access to read it."))
            append("</strong></p>")
            if (teaser.isNotBlank()) append("<p><em>Teaser:</em></p>").append(teaser)
        }
    }

    private suspend fun fetchFragment(trigger: Element, referer: String): String? {
        val content = client.get(trigger.absUrl("hx-get"), Fetch.XHR.from(referer)).asJsoup()
            .selectFirst("#user-submitted-body") ?: return null
        content.select("script, style, link, meta, iframe, object, embed, form, svg, math").remove()
        content.select("*").forEach { element ->
            element.attributes().asList()
                .filter { it.key == "style" || it.key.startsWith("on") || it.value.trim().startsWith("javascript:", ignoreCase = true) }
                .forEach { element.removeAttr(it.key) }
        }
        // Pasted text arrives wrapped in layers of styling spans that are empty once the styles are gone.
        content.select("span:not([class]):not([id])").forEach { it.unwrap() }
        return content.html()
    }
}
