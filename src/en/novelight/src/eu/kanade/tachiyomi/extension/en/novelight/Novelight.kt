package eu.kanade.tachiyomi.novelextension.en.novelight

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.NovelSource
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.DEFAULT_CACHE_CONTROL
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.SlugPath
import keiyoushi.utils.asJsoup
import keiyoushi.utils.formattedText
import keiyoushi.utils.getPreferences
import keiyoushi.utils.parseAs
import keiyoushi.utils.setNumber
import keiyoushi.utils.setVolume
import keiyoushi.utils.stripChapterNumberPrefix
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import uy.kohesive.injekt.api.get
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Source
abstract class Novelight :
    KeiSource(),
    NovelSource,
    ConfigurableSource {

    override val isNovelSource = true

    private val mangaPath = SlugPath("/book/")

    // Chapter urls are "/book/chapter/<id>", independent of the novel's own slug.
    private val chapterPath = SlugPath("/book/chapter/")

    private val preferences: SharedPreferences by lazy {
        getPreferences()
    }
    private val hideLocked get() = preferences.getBoolean(PREF_HIDE_LOCKED, true)

    override suspend fun getPopularMangaList(page: Int): MangasPage = parseCatalog(client.get("$baseUrl/catalog/?ordering=popularity&page=$page", headers, Fetch.DOCUMENT))

    override suspend fun getLatestMangaList(page: Int): MangasPage = parseCatalog(client.get("$baseUrl/catalog/?ordering=-time_updated&page=$page", headers, Fetch.DOCUMENT))

    private fun parseCatalog(response: Response): MangasPage {
        val doc = response.asJsoup()
        val novels = doc.select("a.item").mapNotNull { el ->
            val href = el.attr("href").ifBlank { return@mapNotNull null }
            SManga.create().apply {
                title = el.selectFirst("div.title")?.text().orEmpty()
                url = mangaPath.slug("/" + href.trimStart('/'))
                thumbnailUrl = el.selectFirst("img")?.attr("abs:src")
            }
        }
        val currentPage = response.request.url.queryParameter("page")?.toIntOrNull() ?: 1
        val hasNext = doc.select(".page-pagination a[href*=page=]").any {
            it.attr("href").substringAfter("page=").takeWhile(Char::isDigit).toIntOrNull()?.let { n -> n > currentPage } == true
        }
        return MangasPage(novels, hasNext)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = "$baseUrl/catalog/".toHttpUrl().newBuilder()
            .addQueryParameter("search", query)
            .addQueryParameter("page", page.toString())
            .build()
        return parseCatalog(client.get(url, headers, Fetch.DOCUMENT))
    }

    private fun parseMangaDetails(doc: Document): SManga = SManga.create().apply {
        title = doc.selectFirst("h1")?.text().orEmpty()
        thumbnailUrl = doc.selectFirst(".poster > img")?.attr("abs:src")
        description = doc.selectFirst("section.text-info.section > p, section.text-info.section")?.formattedText()

        var statusText = ""
        var translation = ""
        doc.select("div.mini-info > .item").forEach { item ->
            val type = item.selectFirst(".sub-header")?.text()
            val value = item.selectFirst("div.info")?.text().orEmpty()
            when (type) {
                "Status" -> statusText = value.lowercase()
                "Translation" -> translation = value.lowercase()
                "Author" -> author = value
                "Genres" -> genre = item.select("div.info > a").joinToString { it.text() }
            }
        }
        status = when {
            statusText == "cancelled" -> SManga.Status.CANCELLED
            statusText == "releasing" || translation == "ongoing" -> SManga.Status.ONGOING
            statusText == "completed" && translation == "completed" -> SManga.Status.COMPLETED
            else -> SManga.Status.UNKNOWN
        }
    }

    @Serializable
    private class HtmlPayload(val html: String = "")

    private val chapterNumberPattern: Regex = Regex("""^\s*(?:\d+\s*vol\.?\s*)?\d+\s*chapter\s*[-–—]?\s*""", RegexOption.IGNORE_CASE)

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        if (!fetchChapters) {
            val updatedManga = if (fetchDetails) parseMangaDetails(fetchDetailsDoc(manga)) else manga
            return SMangaUpdate(updatedManga, chapters)
        }

        // fetchChapters is true: one fetch of the details page serves both outputs.
        val rawBody = client.get(mangaPath.absolute(baseUrl, manga.url), headers, Fetch.DOCUMENT).body.string()
        val detailDoc = Jsoup.parse(rawBody, baseUrl)
        val updatedManga = if (fetchDetails) parseMangaDetails(detailDoc) else manga

        // csrfmiddlewaretoken is optional on the pagination endpoint.
        val csrf = Regex("""window\.CSRF_TOKEN = "([^"]+)"""").find(rawBody)?.groupValues?.get(1)
        val bookId = Regex("""const OBJECT_BY_COMMENT = ([0-9]+)""").find(rawBody)?.groupValues?.get(1)
            ?: return SMangaUpdate(updatedManga, chapters)
        val totalPages = detailDoc.select("#select-pagination-chapter option").size.coerceAtLeast(1)

        // "Loaded Chapters" count; skip the full fetch when nothing changed.
        val siteTotal = detailDoc.select("div.mini-info .item, .item")
            .firstOrNull { it.selectFirst(".sub-header")?.text()?.contains("Loaded Chapters", true) == true }
            ?.selectFirst(".info")?.text()?.toIntOrNull() ?: 0
        if (chapters.isNotEmpty() && siteTotal > 0 && chapters.size == siteTotal) {
            return SMangaUpdate(updatedManga, chapters)
        }

        suspend fun ajaxPage(sitePage: Int): List<ChapterDto> {
            val ajaxUrl = "$baseUrl/book/ajax/chapter-pagination".toHttpUrl().newBuilder()
                .apply { if (csrf != null) addQueryParameter("csrfmiddlewaretoken", csrf) }
                .addQueryParameter("book_id", bookId)
                .addQueryParameter("page", sitePage.toString())
                .build()
            val req = Request.Builder().url(ajaxUrl).headers(
                headers.newBuilder()
                    .add("Referer", mangaPath.absolute(baseUrl, manga.url))
                    .add("X-Requested-With", "XMLHttpRequest")
                    .build(),
            ).cacheControl(DEFAULT_CACHE_CONTROL).build()
            val payload = client.get(req.url, req.headers, Fetch.XHR).body.string().parseAs<HtmlPayload>()
            return Jsoup.parse("<html>${payload.html}</html>", baseUrl).select("a").mapNotNull { a ->
                val titleEl = a.selectFirst(".title")
                val fullTitle = titleEl?.text().orEmpty()
                // The chapter number is embedded in the title, e.g. "130 chapter - Bronze Blood".
                val volume = Regex("""(\d+)\s*vol\.""", RegexOption.IGNORE_CASE)
                    .find(fullTitle)?.groupValues?.get(1)?.toIntOrNull()
                val number = Regex("""(\d+)\s*chapter""", RegexOption.IGNORE_CASE)
                    .find(fullTitle)?.groupValues?.get(1)?.toIntOrNull() ?: -1
                val title = titleEl?.selectFirst("span")?.text()
                    ?.takeIf { it.isNotBlank() }
                    ?: fullTitle
                        .replace(chapterNumberPattern, "")
                        .stripChapterNumberPrefix()
                val locked = a.selectFirst(".cost") != null
                if (hideLocked && locked) return@mapNotNull null
                val href = a.attr("href").ifBlank { return@mapNotNull null }
                ChapterDto(
                    name = buildString {
                        if (locked) append("🔒 ")
                        when (volume) {
                            null -> append("Chapter $number")
                            else -> append("Vol. $volume Ch. $number")
                        }

                        title.replace(chapterNumberPattern, "")
                            .takeIf { !isNullOrBlank() }
                            ?.let { append(" - $it") }
                    },
                    url = chapterPath.slug("/" + href.trimStart('/')),
                    chapter = number,
                    volume = volume,
                    date = a.selectFirst(".date")?.text(),
                )
            }
        }

        suspend fun ajaxPageRetry(sitePage: Int): List<ChapterDto> {
            repeat(3) {
                try {
                    return ajaxPage(sitePage)
                } catch (_: Exception) {
                    delay(200)
                }
            }
            return emptyList()
        }

        // Fetch pages sequentially with a small delay; concurrent/too-fast requests trip the
        // site's rate limiting and pages come back empty.
        val collectedDtos = mutableListOf<ChapterDto>()
        for (p in 1..totalPages) {
            collectedDtos += ajaxPageRetry(p)
            delay(100)
        }

        val updatedChapters = collectedDtos.sortedWith(compareBy({ it.chapter }, { it.volume ?: 0 })).map {
            SChapter.create().apply {
                name = it.name
                url = it.url
                chapterNumber = it.chapter.toFloat()
                dateUpload = parseDate(it.date)

                setNumber(it.chapter.toString())
                it.volume?.let { volume -> setVolume(volume.toString()) }
            }
        }.asReversed()

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private suspend fun fetchDetailsDoc(manga: SManga): Document = client.get(mangaPath.absolute(baseUrl, manga.url), headers, Fetch.DOCUMENT).asJsoup()

    private fun parseDate(date: String?): Long {
        if (date.isNullOrBlank()) return 0L
        return runCatching {
            LocalDate.parse(date, DATE_FORMAT).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrDefault(0L)
    }

    override fun getMangaUrl(manga: SManga): String = mangaPath.absolute(baseUrl, manga.url)

    override fun getChapterUrl(chapter: SChapter): String = chapterPath.absolute(baseUrl, chapter.url)

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val path = url.encodedPath
        val response = client.get(url, headers, Fetch.DOCUMENT, ensureSuccess = false)
        if (!response.isSuccessful) return null
        val doc = response.asJsoup()
        return parseMangaDetails(doc).apply { this.url = mangaPath.slug(path) }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapterPath.absolute(baseUrl, chapter.url)))

    @Serializable
    private class ReadChapter(val content: String = "")

    override suspend fun fetchPageText(page: Page): String {
        // page.url is an absolute /book/chapter/<id> URL; content comes from the read-chapter JSON endpoint.
        val chapterId = page.url.trimEnd('/').substringAfterLast('/')
        val chapterUrl = if (page.url.startsWith("http")) page.url else baseUrl + "/" + page.url.trimStart('/')
        val req = Request.Builder().url("$baseUrl/book/ajax/read-chapter/$chapterId").headers(
            headers.newBuilder()
                .add("Referer", chapterUrl)
                .add("X-Requested-With", "XMLHttpRequest")
                .build(),
        ).cacheControl(DEFAULT_CACHE_CONTROL).build()
        val data = client.get(req.url, req.headers, Fetch.XHR).body.string().parseAs<ReadChapter>()
        if (data.content.isBlank()) return ""
        val doc = Jsoup.parse(data.content, baseUrl)
        doc.select("script, ins, .advertisment, .adsbygoogle").remove()
        val content = doc.selectFirst("div.chapter-text, div[class^=chapter-text]") ?: doc.body()
        return content.html()
            .replace(Regex("""\[\s*N\s*O\s*V\s*E\s*L\s*I\s*G\s*H\s*T\s*]"""), "")
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addPreference(
            SwitchPreferenceCompat(screen.context).apply {
                key = PREF_HIDE_LOCKED
                title = "Hide locked chapters"
                summary = "Hide chapters that require payment (on by default)"
                setDefaultValue(true)
            },
        )
    }

    companion object {
        private const val PREF_HIDE_LOCKED = "pref_hide_locked"
        private val DATE_FORMAT = DateTimeFormatter.ofPattern("dd.MM.yyyy", Locale.US)
    }

    class ChapterDto(
        val name: String,
        val url: String,
        val chapter: Int,
        val volume: Int?,
        val date: String?,
    )
}
