package eu.kanade.tachiyomi.novelextension.all.gutenberg

import eu.kanade.tachiyomi.source.NovelSource
import eu.kanade.tachiyomi.source.model.Filter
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
import keiyoushi.utils.setAltTitles
import keiyoushi.utils.stringOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document

@Source
abstract class Gutenberg :
    KeiSource(),
    NovelSource {

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(2)

    override suspend fun getPopularMangaList(page: Int): MangasPage = search(page, "", "downloads")

    override suspend fun getLatestMangaList(page: Int): MangasPage = search(page, "", "release_date")

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage = search(page, query, filters.firstInstanceOrNull<SortFilter>()?.value ?: "downloads")

    private suspend fun search(page: Int, query: String, sort: String): MangasPage {
        // Field prefixes are part of the site's own query syntax; "l.xx" keeps one language.
        val fullQuery = listOfNotNull(query.trim().ifEmpty { null }, "l.$lang".takeUnless { lang == "all" }).joinToString(" ")
        val url = "$baseUrl/ebooks/search/".toHttpUrl().newBuilder().apply {
            if (fullQuery.isNotEmpty()) addQueryParameter("query", fullQuery)
            addQueryParameter("sort_order", sort)
            addQueryParameter("start_index", ((page - 1) * PAGE_SIZE + 1).toString())
        }.build()
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        val books = document.select("li.booklink > a.link[href^=/ebooks/]").map { link ->
            SManga(
                url = link.attr("href").removePrefix("/ebooks/"),
                title = link.selectFirst(".title")!!.text(),
                author = link.selectFirst(".subtitle")?.text(),
                thumbnailUrl = link.selectFirst("img.cover-thumb")?.absUrl("src"),
            )
        }
        return MangasPage(books, document.selectFirst("a[accesskey=+]") != null)
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(SortFilter())

    class SortFilter : Filter.Select<String>("Sort", arrayOf("Popularity", "Release date", "Title", "Random")) {
        val value: String get() = listOf("downloads", "release_date", "title", "random")[state]
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/ebooks/${manga.url}"

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val segments = url.pathSegments
        // Both /ebooks/1342 and the reading copies under /cache/epub/1342/ name the book.
        val id = when {
            segments.getOrNull(0) == "ebooks" -> segments.getOrNull(1)?.substringBefore('.')
            segments.getOrNull(0) == "cache" && segments.getOrNull(1) == "epub" -> segments.getOrNull(2)
            else -> null
        }?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) } ?: return null
        val manga = SManga(url = id, title = "")
        return parseDetails(client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup(), id).apply { initialized = true }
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

    private fun parseDetails(document: Document, id: String): SManga {
        val rows = document.select("table.bibrec tr").mapNotNull { row ->
            val label = row.selectFirst("th")?.text() ?: return@mapNotNull null
            label to (row.selectFirst("td")?.text() ?: return@mapNotNull null)
        }
        fun values(label: String) = rows.filter { it.first == label }.map { it.second }
        return SManga(
            url = id,
            title = values("Title").firstOrNull() ?: document.selectFirst("h1")!!.text(),
            thumbnailUrl = document.selectFirst("img.cover-art")?.absUrl("src"),
            author = values("Author").joinToString { it.personName() }.ifEmpty { null },
            artist = values("Illustrator").joinToString { it.personName() }.ifEmpty { null },
            genre = (values("Subject") + values("Category")).flatMap { it.split(" -- ") }.distinct().joinToString().ifEmpty { null },
            status = SManga.Status.COMPLETED,
            updateStrategy = UpdateStrategy.ONLY_FETCH_ONCE,
            description = MarkdownDescription.Builder()
                .info(values("Release Date").firstOrNull(), values("Language").joinToString())
                .field("Translator", values("Translator").joinToString { it.personName() })
                .field("Reading level", values("Reading Level").firstOrNull())
                .separator()
                // The summary's "read more" toggle hides the rest in a span that is still in the page.
                .description(document.selectFirst(".summary-text-container")?.clone()?.apply { select("input, label").remove() }?.text())
                .build(),
        ).apply {
            setAltTitles((values("Alternate Title") + values("Uniform Title")).distinct())
        }
    }

    private suspend fun fetchChapters(book: Document): List<SChapter> {
        // Audiobooks and some old releases have no HTML copy to read.
        val html = book.selectFirst("a.read-online-button[href]")?.absUrl("href") ?: return emptyList()
        val path = html.toHttpUrl().encodedPath
        val memo = buildJsonObject { put("html", path) }
        val toc = client.get(html, Fetch.DOCUMENT).asJsoup().tableOfContents()
        if (toc.isEmpty()) return listOf(SChapter(url = FULL_TEXT, name = "Full text", chapterNumber = 1f, memo = memo))
        // Sequential numbers: books restart their own numbering in every part, and often write it in roman numerals.
        return toc.mapIndexed { index, entry ->
            SChapter(url = entry.id, name = entry.name, chapterNumber = index + 1f, memo = memo)
        }.reversed()
    }

    override fun getChapterUrl(chapter: SChapter): String {
        val html = baseUrl + chapter.memo["html"]!!.stringOrNull
        return if (chapter.url == FULL_TEXT) html else "$html#${chapter.url}"
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, getChapterUrl(chapter)))

    override suspend fun fetchPageText(page: Page): String {
        val url = page.url.toHttpUrl()
        val document = client.get(url.newBuilder().fragment(null).build(), Fetch.DOCUMENT).asJsoup()
        val footer = document.getElementById("pg-footer")
        val html = when (val id = url.fragment) {
            null -> {
                document.select("#pg-header, #pg-footer, #pg-end-separator").remove()
                document.body().html()
            }
            else -> {
                val toc = document.tableOfContents()
                val index = toc.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: throw Exception("Chapter not found")
                sliceBetween(toc[index].start, toc.getOrNull(index + 1)?.start ?: footer)
            }
        }
        val body = document.createElement("div").html(html)
        // Printed page numbers ("{12}") are noise in a reader.
        body.select("span.pagenum, script, style").remove()
        body.select("img[src]").forEach { it.attr("src", it.absUrl("src")) }
        return body.html()
    }

    // "Austen, Jane, 1775-1817" -> "Jane Austen"
    private fun String.personName(): String {
        val parts = split(", ").filterNot { part -> part.any(Char::isDigit) || part.startsWith("BCE") }
        return if (parts.size >= 2) "${parts.drop(1).joinToString(" ")} ${parts[0]}" else parts.firstOrNull() ?: this
    }

    companion object {
        private const val PAGE_SIZE = 25
        private const val FULL_TEXT = "full-text"
    }
}
