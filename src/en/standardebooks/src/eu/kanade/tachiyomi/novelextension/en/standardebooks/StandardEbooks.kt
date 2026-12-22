package eu.kanade.tachiyomi.novelextension.en.standardebooks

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
import keiyoushi.source.model.UpdateStrategy
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstanceOrNull
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class StandardEbooks :
    KeiSource(),
    NovelSource {

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(2)

    override suspend fun getPopularMangaList(page: Int): MangasPage = getSearchMangaList(page, "", FilterList())

    override suspend fun getLatestMangaList(page: Int): MangasPage = search(page, "", "default", emptyList())

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage = search(
        page,
        query,
        filters.firstInstanceOrNull<SortFilter>()?.value ?: "popularity",
        filters.firstInstanceOrNull<SubjectFilter>()?.state.orEmpty().filter { it.state }.map { it.value },
    )

    private suspend fun search(page: Int, query: String, sort: String, subjects: List<String>): MangasPage {
        val url = "$baseUrl/ebooks".toHttpUrl().newBuilder().apply {
            if (query.isNotBlank()) addQueryParameter("query", query.trim())
            subjects.forEach { addQueryParameter("tags[]", it) }
            addQueryParameter("sort", sort)
            addQueryParameter("per-page", "48")
            addQueryParameter("page", page.toString())
        }.build()
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        val books = document.select("li[typeof=schema:Book]").map { book ->
            SManga(
                url = book.attr("about"),
                title = book.selectFirst("[property=schema:name]")!!.text(),
                thumbnailUrl = book.selectFirst("img")?.absUrl("src"),
                author = book.select("p.author [property=schema:name]").joinToString { it.text() }.ifEmpty { null },
            )
        }
        return MangasPage(books, document.selectFirst("a[rel=next]") != null)
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(SortFilter(), SubjectFilter())

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val segments = url.pathSegments
        if (segments.getOrNull(0) != "ebooks" || segments.size < 3) return null
        // Some ebooks have translators or illustrators in the path after the title, so keep everything up to "text".
        val path = "/" + segments.takeWhile { it != "text" && it != "downloads" }.joinToString("/")
        val document = client.get(baseUrl + path, Fetch.DOCUMENT).asJsoup()
        return parseDetails(document, path).apply { initialized = true }
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = SMangaUpdate(
        manga = { if (fetchDetails) parseDetails(client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup(), manga.url) else manga },
        chapters = { if (fetchChapters) fetchChapters(manga) else chapters },
    )

    private fun parseDetails(document: Document, path: String): SManga {
        val book = document.selectFirst("article[typeof=schema:Book]")!!
        val description = book.selectFirst("section#description")?.apply { select("h2, aside").remove() }
        return SManga(
            url = path,
            title = book.selectFirst("h1[property=schema:name]")!!.text(),
            // The page shows a wide hero banner; the portrait cover sits next to it.
            thumbnailUrl = book.selectFirst("header img")?.absUrl("src")?.replace("/hero", "/cover"),
            author = book.select("header [property=schema:author] > [property=schema:name]").joinToString { it.text() }.ifEmpty { null },
            artist = book.select("header [property=schema:illustrator] > [property=schema:name]").joinToString { it.text() }.ifEmpty { null },
            genre = document.select("a[href^=/subjects/]").joinToString { it.text() }.ifEmpty { null },
            status = SManga.Status.COMPLETED,
            updateStrategy = UpdateStrategy.ONLY_FETCH_ONCE,
            description = MarkdownDescription.Builder()
                .info(book.selectFirst("#reading-ease p")?.text())
                .separator()
                .description(description)
                .build(),
        )
    }

    private suspend fun fetchChapters(manga: SManga): List<SChapter> {
        val toc = client.get("${getMangaUrl(manga)}/text", Fetch.DOCUMENT).asJsoup()
        return toc.select("nav#toc a[href]")
            .filterNot { it.attr("href").substringAfterLast('/') in BOILERPLATE }
            .mapIndexed { index, link ->
                SChapter(
                    url = link.absUrl("href").toHttpUrl().encodedPath,
                    name = link.tocName(),
                    chapterNumber = index + 1f,
                )
            }
            .reversed()
    }

    // Nested entries (chapters inside parts or volumes) carry their parents' names too, since the chapter's alone
    // ("I", "II", ...) repeats across parts.
    private fun Element.tocName(): String = parents().filter { it.tagName() == "li" }
        .mapNotNull { it.selectFirst("> a")?.text() }
        .reversed()
        .joinToString(" — ")

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, getChapterUrl(chapter)))

    override suspend fun fetchPageText(page: Page): String {
        val main = client.get(page.url, Fetch.DOCUMENT).asJsoup().selectFirst("main") ?: throw Exception("Chapter not found")
        main.select("img[src]").forEach { it.attr("src", it.absUrl("src")) }
        return main.html()
    }

    companion object {
        private val BOILERPLATE = setOf("titlepage", "imprint", "colophon", "uncopyright")
    }
}
