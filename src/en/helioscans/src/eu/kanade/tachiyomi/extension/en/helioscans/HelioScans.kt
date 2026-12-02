package eu.kanade.tachiyomi.novelextension.en.helioscans

import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.NovelSource
import eu.kanade.tachiyomi.source.model.Filter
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
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonElement
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Locale

// The site moved from helioscans.com to helheimscans.net and its new CMS keeps the old slugs at the root path.
// The whole catalogue (novels only) is rendered on /?browse=1.
@Source
abstract class HelioScans :
    KeiSource(),
    NovelSource,
    ConfigurableSource {

    override val supportsLatest = true

    override val supportsFilterFetching = true

    private val preferences by getPreferencesLazy()

    override suspend fun getPopularManga(page: Int): MangasPage = browse("popular", "", null, emptyList())

    override suspend fun getLatestUpdates(page: Int): MangasPage = browse("latest", "", null, emptyList())

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val genres = filters.firstInstanceOrNull<GenreFilter>()?.state.orEmpty().filter { it.state }.map { it.name }
        val status = filters.firstInstanceOrNull<StatusFilter>()?.toValue()
        return browse(null, query.trim(), status, genres)
    }

    private suspend fun browse(sort: String?, query: String, status: String?, genres: List<String>): MangasPage {
        val cards = fetchNovelCards(sort, query).filter { card ->
            (status == null || card.attr("data-status").equals(status, ignoreCase = true)) &&
                card.tags().let { tags -> genres.all { genre -> tags.any { it.equals(genre, ignoreCase = true) } } }
        }
        return MangasPage(cards.map { it.toSManga() }, false)
    }

    private suspend fun fetchNovelCards(sort: String? = null, query: String = ""): List<Element> {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addQueryParameter("browse", "1")
            .apply {
                sort?.let { addQueryParameter("sort", it) }
                if (query.isNotEmpty()) addQueryParameter("q", query)
            }
            .build()
        return client.get(url, headers, Fetch.DOCUMENT).asJsoup()
            .select("a[data-type][data-status]")
            .filter { it.attr("data-type").equals("novel", ignoreCase = true) }
    }

    private fun Element.tags(): List<String> = select("span.rounded-full").map { it.text().trim() }

    private fun Element.toSManga(): SManga = SManga.create().apply {
        url = attr("href").trim('/')
        title = selectFirst("h2")!!.text()
        thumbnail_url = selectFirst("img")?.let { it.absUrl("data-src").ifEmpty { it.absUrl("src") } }
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/${manga.url}"

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        // Entries saved before the move were /series/<slug>.
        val slug = url.pathSegments.filter { it.isNotEmpty() }.let { if (it.firstOrNull() == "series") it.drop(1) else it }
            .singleOrNull() ?: return null
        val document = client.get("$baseUrl/$slug", headers, Fetch.DOCUMENT).asJsoup()
        if (document.selectFirst("#chapters-list") == null) return null
        return parseMangaDetails(document).apply { this.url = slug }
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga), headers, Fetch.DOCUMENT).asJsoup()
        val details = if (fetchDetails) parseMangaDetails(document) else manga
        val chapterList = if (fetchChapters) fetchChapterList(document) else chapters
        return SMangaUpdate(details, chapterList)
    }

    private fun parseMangaDetails(document: Document): SManga = SManga.create().apply {
        title = document.selectFirst("h1.l2-title")!!.text()
        thumbnail_url = document.selectFirst(".l2-poster img")?.let { it.absUrl("data-src").ifEmpty { it.absUrl("src") } }
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")
        author = document.selectFirst(".l2-by")?.text()?.removePrefix("By")
            ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() && it != "N/A" }?.distinct()
            ?.joinToString()?.ifEmpty { null }

        // "Novel · Fantasy · Ongoing"
        val meta = document.selectFirst(".l2-meta")?.text()?.split('·', '•')?.map { it.trim() }.orEmpty()
        val statusText = meta.lastOrNull()
        status = when (statusText?.lowercase()) {
            "ongoing", "upcoming" -> SManga.ONGOING
            "completed" -> SManga.COMPLETED
            "dropped", "cancelled" -> SManga.CANCELLED
            "paused", "hiatus", "on hold" -> SManga.ON_HIATUS
            else -> SManga.UNKNOWN
        }
        genre = document.select(".l2-tagline a").map { it.text().trim() }.filter { it.isNotEmpty() }.distinct().joinToString()

        val synopsis = document.selectFirst("#series-desc")?.wholeText()?.trim()
            ?: document.selectFirst("meta[name=description]")?.attr("content")
        description = buildString {
            synopsis?.takeIf { it.isNotEmpty() }?.let { append(it).append("\n\n") }
            meta.firstOrNull()?.takeIf { it.isNotEmpty() }?.let { append("Type: ").append(it).append("\n") }
            statusText?.takeIf { it.isNotEmpty() }?.let { append("Status: ").append(it.replaceFirstChar { c -> c.titlecase(Locale.ENGLISH) }) }
        }.trim().ifEmpty { null }
    }

    private suspend fun fetchChapterList(document: Document): List<SChapter> {
        val list = document.selectFirst("#chapters-list") ?: throw Exception("Chapter list not found")
        val listUrl = baseUrl.toHttpUrl().newBuilder()
            .addQueryParameter("_chapters_html", "1")
            .addQueryParameter("series_uid", list.attr("data-series-uid"))
            .addQueryParameter("series_slug", list.attr("data-series-slug"))
            .build()
        val rows = client.get(listUrl, headers, Fetch.XHR).parseAs<ChaptersDto>()
            .takeIf { it.success }?.rowsHtml
            ?: throw Exception("Could not load the chapter list")

        val showLocked = preferences.getBoolean(PREF_SHOW_LOCKED, false)
        return Jsoup.parseBodyFragment(rows, baseUrl).select("a.chapter-row[data-ch-url]").mapNotNull { row ->
            val locked = row.attr("data-ch-locked") == "1"
            if (locked && !showLocked) return@mapNotNull null
            SChapter.create().apply {
                url = row.attr("data-ch-url").trim('/')
                val label = row.attr("data-ch-label").ifEmpty { row.selectFirst(".ch-title")?.text().orEmpty() }
                name = if (locked) "🔒 $label" else label
                chapter_number = CHAPTER_NUMBER_REGEX.find(label)?.groupValues?.get(1)?.toFloatOrNull() ?: -1f
                date_upload = row.attr("data-ch-date").toLongOrNull()?.times(1000) ?: 0L
            }
        }
    }

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/${chapter.url}"

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, getChapterUrl(chapter)))

    override suspend fun fetchPageText(page: Page): String {
        // Chapters saved before the move were /chapter/<slug>/ on the old domain.
        val slug = page.url.toHttpUrl().pathSegments.filter { it.isNotEmpty() && it != "chapter" }.last()
        val document = client.get("$baseUrl/$slug", headers, Fetch.DOCUMENT).asJsoup()
        val pages = document.select("#strip-reader .prose-note")
        if (pages.isEmpty()) throw Exception("Chapter is locked or unavailable on Helheim Scans")
        pages.select("script, style, ins").remove()
        return pages.joinToString("\n") { it.html() }
    }

    override suspend fun fetchFilterData(): JsonElement {
        val cards = fetchNovelCards()
        return FilterDataDto(
            genres = cards.flatMap { it.tags() }.filter { it.isNotEmpty() }
                .distinctBy { it.lowercase() }.sortedBy { it.lowercase() },
            statuses = cards.map { it.attr("data-status").lowercase() }.filter { it.isNotEmpty() }.distinct().sorted(),
        ).toJsonElement()
    }

    override fun getFilterList(data: JsonElement?): FilterList {
        val filterData = data?.parseAs<FilterDataDto>() ?: return FilterList(Filter.Header("Press 'Reset' to load filters"))
        return FilterList(
            StatusFilter(filterData.statuses),
            GenreFilter(filterData.genres),
        )
    }

    private class StatusFilter(private val options: List<String>) : Filter.Select<String>("Status", arrayOf("All") + options.map { it.replaceFirstChar { c -> c.titlecase(Locale.ENGLISH) } }) {
        fun toValue(): String? = options.getOrNull(state - 1)
    }

    private class GenreCheckBox(name: String) : Filter.CheckBox(name)

    private class GenreFilter(genres: List<String>) : Filter.Group<GenreCheckBox>("Genres", genres.map(::GenreCheckBox))

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_SHOW_LOCKED
            title = "Show locked chapters"
            summary = "Include coin-locked chapters in the chapter list (their content can't be read without unlocking them on the site)."
            setDefaultValue(false)
        }.also(screen::addPreference)
    }

    companion object {
        private val CHAPTER_NUMBER_REGEX = Regex("""(?i)\bch(?:apter)?\.?\s*(\d+(?:\.\d+)?)""")
        private const val PREF_SHOW_LOCKED = "show_locked_chapters"
    }
}

@Serializable
private class ChaptersDto(
    val success: Boolean = false,
    @SerialName("rows_html") val rowsHtml: String? = null,
)

@Serializable
private class FilterDataDto(
    val genres: List<String>,
    val statuses: List<String>,
)
