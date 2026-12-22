package eu.kanade.tachiyomi.novelextension.en.openchapter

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
import keiyoushi.source.model.UpdateStrategy
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.stringOrNull
import keiyoushi.utils.toJsonElement
import keiyoushi.utils.toJsonString
import keiyoushi.zip.ZipDirectory
import keiyoushi.zip.readZipEntry
import keiyoushi.zip.zipDirectory
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.buffer
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser

@Source
abstract class OpenChapter :
    KeiSource(),
    NovelSource {

    override val supportsLatest: Boolean get() = false

    override suspend fun getPopularMangaList(page: Int): MangasPage = list("$baseUrl/top-books".toHttpUrl().newBuilder(), page)

    override suspend fun getLatestMangaList(page: Int): MangasPage = throw UnsupportedOperationException()

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val category = filters.firstInstanceOrNull<CategoryFilter>()?.selected
        val url = when {
            query.isNotBlank() -> "$baseUrl/search".toHttpUrl().newBuilder().addQueryParameter("q", query.trim())
            category != null -> "$baseUrl/category/$category".toHttpUrl().newBuilder()
                .addQueryParameter("sort", filters.firstInstanceOrNull<SortFilter>()?.value ?: "popular")
            else -> "$baseUrl/top-books".toHttpUrl().newBuilder()
        }
        return list(url, page)
    }

    private suspend fun list(url: HttpUrl.Builder, page: Int): MangasPage {
        val document = client.get(url.addQueryParameter("page", page.toString()).build(), Fetch.DOCUMENT).asJsoup()
        // A search with no match lists "similar books" instead, which aren't results.
        if (document.selectFirst(".count")?.text()?.startsWith("Showing 0 ") == true) return MangasPage(emptyList(), false)
        val books = document.select(".listings a.book[href]").map { book ->
            SManga(
                url = book.attr("href"),
                title = book.selectFirst("h3")!!.text(),
                thumbnailUrl = book.selectFirst("img")?.absUrl("src"),
                author = book.selectFirst(".info p:not(.summary)")?.text()?.removePrefix("By ")?.trim(),
            )
        }
        val hasNext = document.select("button[onclick^=updatePage]").any { it.text().contains("Next") }
        return MangasPage(books, hasNext)
    }

    override val supportsFilterFetching: Boolean get() = true

    override suspend fun fetchFilterData(): JsonElement = client.get("$baseUrl/all-categories", Fetch.DOCUMENT).asJsoup()
        .select("a.title[href^=/category/]")
        .associate { it.text() to it.attr("href").removePrefix("/category/") }
        .toJsonElement()

    override fun getFilterList(data: JsonElement?): FilterList {
        val categories = data?.takeUnless { it is JsonNull }?.parseAs<Map<String, String>>()
        return FilterList(
            listOfNotNull(
                Filter.Header("Search ignores the category"),
                categories?.let(::CategoryFilter),
                SortFilter(),
            ),
        )
    }

    class CategoryFilter(private val categories: Map<String, String>) : Filter.Select<String>("Category", (listOf("Any") + categories.keys).toTypedArray()) {
        val selected: String? get() = if (state == 0) null else categories.values.elementAt(state - 1)
    }

    class SortFilter : Filter.Select<String>("Category sort", arrayOf("Popular", "Date", "Impressions")) {
        val value: String get() = listOf("popular", "date", "impressions")[state]
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val segments = url.pathSegments.filter { it.isNotEmpty() }
        val path = when {
            segments.size == 2 && segments[0] == "reader" -> return null
            segments.size == 2 && segments[0].length == BOOK_ID_LENGTH -> "/${segments[0]}/${segments[1]}"
            else -> return null
        }
        return parseDetails(client.get(baseUrl + path, Fetch.DOCUMENT).asJsoup(), path).apply { initialized = true }
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()
        return SMangaUpdate(
            manga = { if (fetchDetails) parseDetails(document, manga.url) else manga },
            chapters = { if (fetchChapters) fetchChapters(document) else chapters },
        )
    }

    private fun parseDetails(document: Document, path: String): SManga {
        val details = document.selectFirst(".book-details")!!
        return SManga(
            url = path,
            title = details.selectFirst("h1.title")!!.text(),
            thumbnailUrl = document.selectFirst(".book-cover img")?.absUrl("src"),
            author = details.select("h2.author a").joinToString { it.text() }.ifEmpty { null },
            genre = details.select("a.genre").joinToString { it.text().removePrefix("Category: ") }.ifEmpty { null },
            status = SManga.Status.COMPLETED,
            updateStrategy = UpdateStrategy.ONLY_FETCH_ONCE,
            description = MarkdownDescription.Builder()
                .info(details.selectFirst("p.description")?.text())
                .separator()
                .description(document.selectFirst(".extended-info .section:has(h2:contains(Summary)) .section-content"))
                .build(),
        )
    }

    private suspend fun fetchChapters(book: Document): List<SChapter> {
        val bookId = book.selectFirst("section.page-article")!!.attr("data-article-id")
        // Images inside an EPUB can't be loaded by the reader, so the text-only copy is preferred.
        val options = book.select(".format-dropdown .option[data-url]").associate { it.attr("data-value") to it.attr("data-url") }
        val epub = options["epub"] ?: options["epub (images)"] ?: return emptyList()
        if (!epub.toHttpUrl().host.endsWith(".${baseUrl.toHttpUrl().host}")) throw Exception("Unexpected EPUB host in $epub")

        val zip = client.zipDirectory(epub)
        val opfPath = zip.readXml(epub, "META-INF/container.xml").selectFirst("rootfile")!!.attr("full-path")
        val base = opfPath.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
        val opf = zip.readXml(epub, opfPath)
        val manifest = opf.select("manifest > item").associate { it.attr("id") to base + it.attr("href") }
        // Gutenberg's license is a spine item of its own.
        val spine = opf.select("spine > itemref:not([idref=pg-footer])").mapNotNull { manifest[it.attr("idref")] }
        val ncx = opf.selectFirst("manifest > item[media-type=application/x-dtbncx+xml]")?.let { base + it.attr("href") }
            ?: throw Exception("This book has no table of contents")

        val chapters = zip.readXml(epub, ncx).epubChapters(spine, base)
        val firstFile = chapters.firstOrNull()?.span?.files?.first() ?: return emptyList()
        return chapters.joinTitleLines(zip.readXml(epub, firstFile, Parser.htmlParser())).mapIndexed { index, chapter ->
            SChapter(
                url = chapter.src,
                name = chapter.name,
                chapterNumber = index + 1f,
                memo = buildJsonObject {
                    put("book", bookId)
                    put("epub", epub)
                    put("span", chapter.span.toJsonString())
                },
            )
        }.reversed()
    }

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/reader/${chapter.memo["book"]?.stringOrNull}"

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val epub = chapter.memo["epub"]!!.stringOrNull!!
        val span = chapter.memo["span"]!!.stringOrNull!!
        return listOf(Page(0, epub.toHttpUrl().newBuilder().fragment(span).build().toString()))
    }

    override suspend fun fetchPageText(page: Page): String {
        val url = page.url.toHttpUrl()
        val epub = url.newBuilder().fragment(null).build().toString()
        val span = url.fragment!!.parseAs<ChapterSpan>()
        val zip = client.zipDirectory(epub)
        val html = span.files.mapIndexed { index, file ->
            zip.readXml(epub, file, Parser.htmlParser()).slice(
                start = span.start.takeIf { index == 0 },
                end = span.end.takeIf { index == span.files.lastIndex },
            )
        }.joinToString("")
        val body = Jsoup.parseBodyFragment(html).body()
        // EPUB-internal links and the printed page numbers mean nothing in the reader.
        body.select("span.pagenum, script, style, img").remove()
        body.select("a[href]").forEach { it.unwrap() }
        return body.html()
    }

    private suspend fun ZipDirectory.readXml(epub: String, path: String, parser: Parser = Parser.xmlParser()): Document {
        val entry = entries.firstOrNull { it.name == path } ?: throw Exception("Missing $path in the EPUB")
        val text = client.readZipEntry(epub, entry).buffer().use { it.readUtf8() }
        return Jsoup.parse(text, "", parser)
    }

    companion object {
        private const val BOOK_ID_LENGTH = 7
    }
}
