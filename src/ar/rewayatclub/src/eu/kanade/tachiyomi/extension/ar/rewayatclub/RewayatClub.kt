package eu.kanade.tachiyomi.novelextension.ar.rewayatclub

import eu.kanade.tachiyomi.source.NovelSource
import eu.kanade.tachiyomi.source.model.Filter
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
import keiyoushi.utils.tryParseDateTime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response
import java.time.format.DateTimeFormatter
import java.util.Locale

@Source
abstract class RewayatClub :
    KeiSource(),
    NovelSource {

    override val supportsLatest = true

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }
    private val apiUrl = "https://api.rewayat.club"

    private var cachedTranslators: List<String> = emptyList()
    private var currentFilterList: FilterList = FilterList()

    /** [SManga.url] stored as a bare slug via [mangaPathTemplate]. */
    private val mangaPathTemplate = SlugPath("/novel/")

    private fun buildPopularMangaRequest(page: Int): Request = Request.Builder().url("$apiUrl/api/novels?page=$page").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val request = buildPopularMangaRequest(page)
        return parseNovelsResponse(client.get(request.url, request.headers, Fetch.XHR))
    }

    private fun buildLatestUpdatesRequest(page: Int): Request = Request.Builder().url("$apiUrl/api/novels?page=$page").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()

    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val request = buildLatestUpdatesRequest(page)
        return parseNovelsResponse(client.get(request.url, request.headers, Fetch.XHR))
    }

    private fun parseNovelsResponse(response: Response): MangasPage {
        val body = json.decodeFromString<NovelsResponse>(response.body.string())
        val novels = body.results.map { it.toSManga() }
        return MangasPage(novels, body.next != null)
    }

    private fun buildSearchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        return Request.Builder().url("$apiUrl/api/novels?page=$page&search=$q").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val request = buildSearchMangaRequest(page, query, filters)
        return parseNovelsResponse(client.get(request.url, request.headers, Fetch.XHR))
    }

    private fun buildMangaDetailsRequest(manga: SManga): Request {
        val slug = mangaPathTemplate.resolve(manga.url).substringAfterLast("/")
        return Request.Builder().url("$apiUrl/api/novels/$slug").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    }

    override fun getMangaUrl(manga: SManga): String = mangaPathTemplate.absolute(baseUrl, manga.url)

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val manga = SManga.create().apply { this.url = mangaPathTemplate.slug(url.encodedPath) }
        val request = buildMangaDetailsRequest(manga)
        val response = client.get(request.url, request.headers, Fetch.XHR)
        if (!response.isSuccessful) return null
        return json.decodeFromString<NovelItem>(response.body.string()).toSManga()
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val slug = mangaPathTemplate.resolve(manga.url).substringAfterLast("/")

        val updatedManga = if (fetchDetails) {
            val request = buildMangaDetailsRequest(manga)
            val response = client.get(request.url, request.headers, Fetch.XHR)
            val item = json.decodeFromString<NovelItem>(response.body.string())
            cachedTranslators = item.contributors.map { it.username }.filter { it.isNotBlank() }.distinct().sorted()
            SManga.create().apply {
                url = mangaPathTemplate.slug("/novel/${item.slug}")
                title = item.arabic
                thumbnailUrl = "$apiUrl${item.poster_url}"
                description = item.about
                genre = item.genre.joinToString { it.arabic }
                status = when (item.get_novel_status) {
                    "مكتملة" -> SManga.Status.COMPLETED
                    "مستمرة" -> SManga.Status.ONGOING
                    else -> SManga.Status.UNKNOWN
                }
            }
        } else {
            manga
        }

        val updatedChapters = if (fetchChapters) fetchChapterList(slug) else chapters

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    override fun getFilterList(data: JsonElement?): FilterList {
        if (cachedTranslators.isEmpty()) {
            currentFilterList = FilterList(
                Filter.Header("جاري تحميل المساهمين..."),
            )
            return currentFilterList
        }

        val checkboxes = cachedTranslators.map { TranslatorCheckBox(it) }

        currentFilterList = FilterList(
            Filter.Header("المساهمون - اختر من تريد إخفاء فصوله"),
            Filter.Separator(),
            TranslatorBlockGroup(checkboxes),
        )
        return currentFilterList
    }

    private suspend fun fetchChapterList(novelSlug: String): List<SChapter> {
        val blocked = currentFilterList.filterIsInstance<TranslatorBlockGroup>()
            .firstOrNull()?.state
            ?.filterIsInstance<TranslatorCheckBox>()
            ?.filter { it.state }
            ?.map { it.name }
            ?.toSet()
            ?: emptySet()

        val allChapters = mutableListOf<ChapterItem>()

        var nextUrl: String? = "$apiUrl/api/chapters/$novelSlug/?ordering=-number&page=1&page_size=500"
        while (nextUrl != null) {
            val pageResp = client.get(nextUrl, headers, Fetch.XHR)
            val body = json.decodeFromString<ChaptersResponse>(pageResp.body.string())
            pageResp.close()
            allChapters.addAll(body.results)
            nextUrl = body.next
        }

        val filtered = if (blocked.isNotEmpty()) {
            allChapters.filter { ch -> ch.uploader?.username !in blocked }
        } else {
            allChapters
        }

        return filtered.map { ch ->
            SChapter.create().apply {
                url = "/novel/$novelSlug/${ch.number}"
                name = ch.title
                scanlator = ch.uploader?.username
                chapterNumber = ch.number.toFloat()
                dateUpload = DATE_FORMAT.tryParseDateTime(ch.date)
            }
        }.sortedByDescending { it.chapterNumber }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapter.url))

    override suspend fun fetchPageText(page: Page): String {
        val parts = page.url.trim('/').split("/")
        val slug = parts.getOrNull(parts.size - 2).orEmpty()
        val number = parts.lastOrNull().orEmpty()
        if (slug.isNotEmpty() && number.isNotEmpty()) {
            val apiText = runCatching {
                val resp = client.get("$apiUrl/api/chapters/$slug/$number/", headers, Fetch.XHR)
                val item = json.decodeFromString<ChapterDetail>(resp.body.string())
                parseChapterContent(item.content)
            }.getOrNull()
            if (!apiText.isNullOrEmpty()) return apiText
        }
        return parseChapterWebPage(page)
    }

    private fun parseChapterContent(content: List<List<String>>): String {
        if (content.isEmpty()) return ""
        val html = content.flatten().joinToString("\n")
        val doc = org.jsoup.Jsoup.parseBodyFragment(html)
        val paragraphs = doc.select("p").mapNotNull { it.text().ifEmpty { null } }
        return if (paragraphs.isNotEmpty()) paragraphs.joinToString("\n\n") else doc.text()
    }

    private suspend fun parseChapterWebPage(page: Page): String {
        val doc = client.get("$baseUrl${page.url}", headers, Fetch.DOCUMENT).asJsoup()

        val nuxtScript = doc.select("script").firstOrNull { it.html().contains("window.__NUXT__") }
        if (nuxtScript != null) {
            val nuxtContent = extractNuxtContent(nuxtScript.html())
            if (nuxtContent.isNotEmpty()) return nuxtContent
        }

        val contentEl = doc.selectFirst(
            ".v-card__text.unselectable, .pre-formatted, .chapter-content, .entry-content, .reading-content",
        )
        if (contentEl != null) {
            contentEl.select(
                "script, style, nav, footer, header, .ads, .navigation, .chapter-nav, .prev-next, .share, .comments, .breadcrumb, .v-data-table, table",
            ).remove()
            val paragraphs = contentEl.select("p").mapNotNull { it.text().ifEmpty { null } }
            if (paragraphs.isNotEmpty()) {
                return paragraphs.joinToString("\n\n")
            }
            return contentEl.text()
        }

        return ""
    }

    private fun extractNuxtContent(scriptHtml: String): String {
        val match = Regex("""[A-Za-z_$][A-Za-z0-9_$]*\.content=""").find(scriptHtml) ?: return ""
        val valueStart = match.range.first + match.value.length
        val len = scriptHtml.length

        val raw = buildString {
            var i = valueStart

            while (i < len) {
                val c = scriptHtml[i]
                when {
                    c == '\\' && i + 1 < len -> {
                        when (scriptHtml[i + 1]) {
                            'u' -> {
                                if (i + 5 < len) {
                                    val hex = scriptHtml.substring(i + 2, i + 6)
                                    val cp = hex.toIntOrNull(16)
                                    if (cp != null) {
                                        appendCodePoint(cp)
                                        i += 6
                                        continue
                                    }
                                }
                                append('\\')
                                i++
                            }
                            'n' -> {
                                append('\n')
                                i += 2
                            }
                            'r' -> {
                                append('\r')
                                i += 2
                            }
                            't' -> {
                                append('\t')
                                i += 2
                            }
                            '\\' -> {
                                append('\\')
                                i += 2
                            }
                            '"' -> {
                                append('"')
                                i += 2
                            }
                            '\'' -> {
                                append('\'')
                                i += 2
                            }
                            '/' -> {
                                append('/')
                                i += 2
                            }
                            '0' -> {
                                append('\u0000')
                                i += 2
                            }
                            else -> {
                                append(c)
                                i++
                            }
                        }
                    }
                    c == '"' -> {
                        val next = if (i + 1 < len) scriptHtml[i + 1] else ';'
                        if (next == ';' || next == ')' || next == '\n' || next == '\r' || next == '}') {
                            break
                        }
                        append(c)
                        i++
                    }
                    else -> {
                        append(c)
                        i++
                    }
                }
            }
        }.trim()
        if (raw.isEmpty()) return ""

        if (raw.startsWith("<")) {
            val doc = org.jsoup.Jsoup.parseBodyFragment(raw)
            val paragraphs = doc.select("p")
            if (paragraphs.isNotEmpty()) {
                return paragraphs.joinToString("\n\n") { it.html().trim() }
            }
            return doc.body().html().trim()
        }

        return raw
    }

    private fun NovelItem.toSManga() = SManga.create().apply {
        url = mangaPathTemplate.slug("/novel/$slug")
        title = arabic
        thumbnailUrl = "$apiUrl${poster_url}"
        genre = this@toSManga.genre.joinToString { it.arabic }
        status = when (get_novel_status) {
            "مكتملة" -> SManga.Status.COMPLETED
            "مستمرة" -> SManga.Status.ONGOING
            else -> SManga.Status.UNKNOWN
        }
    }

    private class TranslatorCheckBox(name: String) : Filter.CheckBox(name)

    private class TranslatorBlockGroup(checkboxes: List<TranslatorCheckBox>) : Filter.Group<TranslatorCheckBox>("المساهمون", checkboxes)

    @Serializable
    class NovelsResponse(
        private val count: Int = 0,
        val next: String? = null,
        val results: List<NovelItem> = emptyList(),
    )

    @Serializable
    class NovelItem(
        val arabic: String = "",
        private val english: String = "",
        val about: String = "",
        val slug: String = "",
        @SerialName("poster_url") val poster_url: String = "",
        val genre: List<GenreItem> = emptyList(),
        @SerialName("get_novel_status") val get_novel_status: String = "",
        val contributors: List<ContributorItem> = emptyList(),
    )

    @Serializable
    class ContributorItem(
        val username: String = "",
        private val id: Int = 0,
    )

    @Serializable
    class GenreItem(val arabic: String = "")

    @Serializable
    class ChaptersResponse(
        private val count: Int = 0,
        val next: String? = null,
        val results: List<ChapterItem> = emptyList(),
    )

    @Serializable
    class ChapterItem(
        val number: Int = 0,
        val title: String = "",
        val date: String = "",
        @SerialName("novel_slug") private val novel_slug: String = "",
        val uploader: UploaderItem? = null,
    )

    @Serializable
    class ChapterDetail(
        private val id: Int = 0,
        private val number: Int = 0,
        private val title: String = "",
        val content: List<List<String>> = emptyList(),
    )

    @Serializable
    class UploaderItem(
        val username: String = "",
        private val id: Int = 0,
    )

    companion object {
        private val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
    }
}
