package eu.kanade.tachiyomi.novelextension.en.crimsonscrolls

import android.content.SharedPreferences
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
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
import keiyoushi.utils.jsonInstance
import keiyoushi.utils.stripChapterNumberPrefix
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import uy.kohesive.injekt.api.get
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Source
abstract class CrimsonScrolls :
    KeiSource(),
    NovelSource,
    ConfigurableSource {

    override val supportsLatest = false

    private val preferences: SharedPreferences by lazy {
        getPreferences()
    }

    private val dateFormat = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US)

    /** [SManga.url] stored as bare slug under "/novel/"; a stored value starting with "/" is a
     * pre-existing full-path entry and is resolved unchanged. */
    private val mangaPath = SlugPath("/novel/")

    /** Stores [SManga.url] as a bare slug via [mangaPath]. */
    private fun SManga.setSlugUrl(href: String) = setSlugUrl(mangaPath, href)

    // Highest tier to include; the API returns each tier separately, so we request every tier
    // from free up to (and including) the selected one and merge the results.
    private val maxTierIndex: Int
        get() = TIERS.indexOf(preferences.getString(PREF_MAX_TIER, "free")).coerceAtLeast(0)

    // Browse

    private fun parseBrowse(response: Response): MangasPage {
        val doc = response.asJsoup()
        val mangas = doc.select("article.cs-browse-card").mapNotNull { card ->
            val link = card.selectFirst(".cs-browse-card__body h2 a, a.cs-browse-card__cover")
                ?: return@mapNotNull null
            val href = link.attr("abs:href").ifBlank { return@mapNotNull null }
            SManga.create().apply {
                setSlugUrl(href)
                title = card.selectFirst(".cs-browse-card__body h2 a")?.let { it.attr("title").ifBlank { it.text() } }
                    ?.trim().orEmpty()
                thumbnailUrl = card.selectFirst(".cs-browse-card__cover img")?.let {
                    it.attr("abs:data-src").ifBlank { it.attr("abs:src") }
                }
            }
        }
        return MangasPage(mangas, hasNextPage = doc.selectFirst("a.page-numbers.next") != null)
    }

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val path = if (page > 1) "novels/recently-updated/page/$page/" else "novels/recently-updated/"
        return parseBrowse(client.get("$baseUrl/$path", headers, Fetch.DOCUMENT))
    }

    override suspend fun getLatestMangaList(page: Int): MangasPage = getPopularMangaList(page)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = "$baseUrl/novels/".toHttpUrl().newBuilder()
            .addQueryParameter("s", query)
            .apply { if (page > 1) addQueryParameter("cs_page", page.toString()) }
            .build()
        return parseBrowse(client.get(url, headers, Fetch.DOCUMENT))
    }

    // Details + Chapters

    private fun buildMangaDetailsRequest(manga: SManga): Request = Request.Builder().url(mangaPath.absolute(baseUrl, manga.url)).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        // Details and the chapter list both live on the same novel page - fetch and parse it
        // once, since the response can only be consumed once.
        val detailsRequest = buildMangaDetailsRequest(manga)
        val doc = client.get(detailsRequest.url, detailsRequest.headers, Fetch.DOCUMENT).asJsoup()

        val updatedManga = if (fetchDetails) parseMangaDetails(doc) else manga
        val updatedChapters = if (fetchChapters) parseChapterList(doc) else chapters

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private fun parseMangaDetails(response: Response): SManga = parseMangaDetails(response.asJsoup())

    private fun parseMangaDetails(doc: Document): SManga = SManga.create().apply {
        title = doc.selectFirst("h1")?.text().orEmpty()
        thumbnailUrl = doc.selectFirst(".cs-cover img")?.let {
            it.attr("abs:data-src").ifBlank { it.attr("abs:src") }
        }
        description = doc.selectFirst(".cs-about-synopsis .cs-prose, .cs-about-synopsis")?.formattedText()
        author = doc.select(".cs-novel-details dl div, dl div")
            .firstOrNull { it.selectFirst("dt")?.text()?.equals("Author", true) == true }
            ?.selectFirst("dd")?.text()
        genre = doc.select(".cs-detail-genres a").joinToString { it.text() }
        status = when (doc.selectFirst(".cs-cover-status")?.text()?.lowercase()) {
            "ongoing" -> SManga.Status.ONGOING
            "hiatus" -> SManga.Status.ON_HIATUS
            "dropped", "cancelled" -> SManga.Status.CANCELLED
            "completed" -> SManga.Status.COMPLETED
            else -> SManga.Status.UNKNOWN
        }
    }

    @Serializable
    private class ChapterPage(
        val items: List<ChapterItem> = emptyList(),
        val pages: Int = 1,
        val page: Int = 1,
    )

    @Serializable
    private class ChapterItem(
        val number: String = "",
        val title: String = "",
        val url: String = "",
        val date: String = "",
    )

    private suspend fun parseChapterList(doc: Document): List<SChapter> {
        val novelId = doc.selectFirst("[data-novel-chapters]")?.attr("data-novel-chapters")
            ?.takeIf { it.isNotBlank() } ?: return emptyList()

        val items = linkedMapOf<String, ChapterItem>()
        for (tierIndex in 0..maxTierIndex) {
            val tier = TIERS[tierIndex]
            var page = 1
            while (true) {
                val apiUrl = "$baseUrl/wp-json/crimsonscrolls/v2/novel-chapters".toHttpUrl().newBuilder()
                    .addQueryParameter("novel_id", novelId)
                    .addQueryParameter("tier", tier)
                    .addQueryParameter("page", page.toString())
                    .addQueryParameter("per_page", "100")
                    .addQueryParameter("search", "")
                    .addQueryParameter("order", "DESC")
                    .build()
                val data = runCatching {
                    jsonInstance.decodeFromString<ChapterPage>(
                        client.get(apiUrl, headers, Fetch.XHR).body.string(),
                    )
                }.getOrNull() ?: break

                data.items.forEach { item -> items[item.url] = item }
                if (data.items.isEmpty() || data.page >= data.pages) break
                page++
            }
        }

        return items.values.mapNotNull { item ->
            val href = item.url.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            SChapter.create().apply {
                setUrlWithoutDomain(href)
                name = item.title.stripChapterNumberPrefix().ifBlank { "Chapter ${item.number}" }
                chapterNumber = item.number.toFloatOrNull() ?: -1f
                dateUpload = parseDate(item.date)
            }
        }.sortedByDescending { it.chapterNumber }
    }

    override fun getMangaUrl(manga: SManga): String = mangaPath.absolute(baseUrl, manga.url)

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val path = url.encodedPath
        val response = client.get(baseUrl + path, headers, Fetch.DOCUMENT, ensureSuccess = false)
        if (!response.isSuccessful) return null
        return parseMangaDetails(response).apply { setSlugUrl(mangaPath, path) }
    }

    // Pages / Content

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapter.url))

    override suspend fun fetchPageText(page: Page): String {
        val url = if (page.url.startsWith("http")) page.url else baseUrl + page.url
        val doc = client.get(url, headers, Fetch.DOCUMENT).asJsoup()
        val article = doc.selectFirst("article.cs-reader") ?: doc.selectFirst("#chapter-display") ?: return ""
        // Strip reader chrome, ads, tier gate, comments and inline copy-protection watermarks,
        // leaving only the story paragraphs.
        article.select(
            "header, nav, form, section, aside, figure, script, style, svg, ins, " +
                ".cs-chapter-ad, .cs-home-ad, .cs-kofi-widget, .cs-copy-watermark, " +
                ".cs-reader-bar, .cs-reader-tools, .cs-reader-nav-button, .cs-reader-toc",
        ).remove()
        return article.formattedText()
    }

    private fun parseDate(date: String): Long {
        if (date.isBlank()) return 0L
        return runCatching {
            LocalDate.parse(date, dateFormat).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrDefault(0L)
    }

    // Settings

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_MAX_TIER
            title = "Include chapters up to tier"
            entries = arrayOf("Free only", "Tier 1", "Tier 2", "Tier 3", "Tier 4")
            entryValues = TIERS.toTypedArray()
            setDefaultValue("free")
            summary = "Requests chapters from Free up to the selected tier. Higher tiers require an " +
                "unlocked account; locked chapters won't return content."
        }.also(screen::addPreference)
    }

    companion object {
        private const val PREF_MAX_TIER = "pref_max_tier"
        private val TIERS = listOf("free", "tier_1", "tier_2", "tier_3", "tier_4")
    }
}
