package eu.kanade.tachiyomi.novelextension.en.skythewood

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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

// Blogger site: the finished and dropped projects are all linked from one page.
@Source
abstract class Skythewood :
    KeiSource(),
    NovelSource {

    override val supportsLatest = false

    override suspend fun getPopularManga(page: Int): MangasPage = MangasPage(fetchProjects(), false)

    override suspend fun getLatestUpdates(page: Int): MangasPage = getPopularManga(page)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val needle = query.trim()
        return MangasPage(fetchProjects().filter { it.title.contains(needle, ignoreCase = true) }, false)
    }

    private suspend fun fetchProjects(): List<SManga> {
        val body = client.get("$baseUrl/p/done.html", headers, Fetch.DOCUMENT).asJsoup().selectFirst(".post-body")
            ?: return emptyList()
        val projects = linkedMapOf<String, SManga>()
        var cover: String? = null
        body.select("img, a[href]").forEach { element ->
            if (element.tagName() == "img") {
                cover = element.attr("abs:src")
                return@forEach
            }
            val slug = element.attr("abs:href").projectSlug() ?: return@forEach
            val text = element.text().trim()
            val project = projects.getOrPut(slug) {
                SManga.create().apply {
                    url = slug
                    title = ""
                }
            }
            element.selectFirst("img")?.let { project.thumbnail_url = it.attr("abs:src") }
            if (project.title.isEmpty() && text.isNotEmpty()) {
                project.title = text.trimEnd(':', ' ', ' ')
                if (project.thumbnail_url == null) project.thumbnail_url = cover
            }
        }
        return projects.values.filter { it.title.isNotEmpty() }
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/p/${manga.url}.html"

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val slug = url.toString().projectSlug() ?: return null
        val document = client.get("$baseUrl/p/$slug.html", headers, Fetch.DOCUMENT).asJsoup()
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
        title = document.selectFirst(".post-title")?.text()?.trim().orEmpty()
        thumbnail_url = document.selectFirst(".post-body img")?.attr("abs:src")
        author = document.select(".post-body b").firstOrNull { it.text().startsWith("Author") }
            ?.text()?.substringAfter(':')?.trim()?.ifEmpty { null }
        status = SManga.UNKNOWN
    }

    private fun parseChapters(document: Document): List<SChapter> {
        val body = document.selectFirst(".post-body") ?: return emptyList()
        val seen = mutableSetOf<String>()
        var volume: String? = null
        val chapters = mutableListOf<SChapter>()
        body.select("*").forEach { element ->
            val text = element.ownText().trim()
            if (element.tagName() != "a" && text.startsWith("Volume")) volume = text
            if (element.tagName() != "a") return@forEach
            val path = element.attr("abs:href").postPath() ?: return@forEach
            if (!seen.add(path)) return@forEach
            val name = element.text().replace(' ', ' ').trim()
            chapters += SChapter.create().apply {
                url = path
                this.name = listOfNotNull(volume, name).joinToString(" - ")
                chapter_number = CHAPTER_NUMBER.find(name)?.groupValues?.get(1)?.toFloatOrNull()
                    ?: if (name.startsWith("Prologue", ignoreCase = true)) 0f else -1f
            }
        }
        return chapters.reversed()
    }

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/${chapter.url}.html"

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, getChapterUrl(chapter)))

    override suspend fun fetchPageText(page: Page): String {
        val content = client.get(page.url, headers, Fetch.DOCUMENT).asJsoup().selectFirst(".post-body")
            ?: throw Exception("Chapter content not found")
        content.select("script, style").remove()
        return content.html()
    }

    private fun String.projectSlug(): String? {
        val url = toHttpUrlOrNull()?.takeIf { it.host.startsWith("skythewood.blogspot.") } ?: return null
        val segments = url.pathSegments
        if (segments.size != 2 || segments[0] != "p") return null
        return segments[1].removeSuffix(".html").takeIf { it.isNotEmpty() && it !in NAV_PAGES }
    }

    private fun String.postPath(): String? {
        val url = toHttpUrlOrNull()?.takeIf { it.host.startsWith("skythewood.blogspot.") } ?: return null
        val segments = url.pathSegments
        if (segments.size != 3 || segments[0].length != 4 || !segments[2].endsWith(".html")) return null
        return segments.joinToString("/").removeSuffix(".html")
    }

    companion object {
        private val NAV_PAGES = setOf("projects", "done", "reccomendation", "links", "blog-page")
        private val CHAPTER_NUMBER = Regex("""Chapter\s+(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
    }
}
