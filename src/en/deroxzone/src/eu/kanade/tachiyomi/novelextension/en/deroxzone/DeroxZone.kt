package eu.kanade.tachiyomi.novelextension.en.deroxzone

import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.NovelSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.put
import keiyoushi.source.KeiSource
import keiyoushi.source.KeiSourceTracker
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.extractNextJs
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.intOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonElement
import keiyoushi.utils.toJsonRequestBody
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup

@Source
abstract class DeroxZone :
    KeiSource(),
    NovelSource,
    ConfigurableSource,
    KeiSourceTracker {

    private val preferences by getPreferencesLazy()

    // The site has no listing API; its catalog page carries every series, so lists are sorted and paged here.
    private suspend fun catalog(): List<CatalogSeriesDto> = client.get("$baseUrl/all-series", Fetch.DOCUMENT)
        .extractNextJs<CatalogDto>(CatalogDto::nextJsFilter)
        ?.data
        ?.filter { it.origin.equals("Novel", ignoreCase = true) }
        ?: throw Exception("Could not read the catalog")

    private fun page(series: List<CatalogSeriesDto>, page: Int): MangasPage {
        val chunk = series.drop((page - 1) * PAGE_SIZE).take(PAGE_SIZE)
        return MangasPage(chunk.map { it.toSManga() }, page * PAGE_SIZE < series.size)
    }

    override suspend fun getPopularMangaList(page: Int): MangasPage = page(catalog().sortedByDescending { it.visitas }, page)

    override suspend fun getLatestMangaList(page: Int): MangasPage = page(catalog().sortedByDescending { it.updatedAt }, page)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val stateId = filters.firstInstanceOrNull<StatusFilter>()?.stateId
        val genres = filters.firstInstanceOrNull<GenreFilter>()?.state.orEmpty()
        val included = genres.filter { it.state == Filter.TriState.STATE_INCLUDE }.map { it.name }
        val excluded = genres.filter { it.state == Filter.TriState.STATE_EXCLUDE }.map { it.name }
        val matching = catalog().filter { series ->
            (query.isBlank() || series.matches(query.trim())) &&
                (stateId == null || series.stateId == stateId) &&
                series.genders.containsAll(included) &&
                series.genders.none { it in excluded }
        }
        val sorted = filters.firstInstanceOrNull<SortFilter>()?.sort(matching) ?: matching.sortedByDescending { it.visitas }
        return page(sorted, page)
    }

    override val supportsFilterFetching: Boolean get() = true

    override suspend fun fetchFilterData(): JsonElement = catalog().flatMap { it.genders }.distinct().sorted().toJsonElement()

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        listOfNotNull(
            SortFilter(),
            StatusFilter(),
            data?.takeUnless { it is JsonNull }?.parseAs<List<String>>()?.let(::GenreFilter),
        ),
    )

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/serie/${manga.url}"

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host || url.pathSegments.getOrNull(0) != "serie") return null
        val slug = url.pathSegments.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return null
        return fetchSeries(slug).toSManga().apply { initialized = true }
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        if (!fetchDetails && !fetchChapters) return SMangaUpdate(manga, chapters)
        val series = fetchSeries(manga.url)
        val hideLocked = preferences.getBoolean(HIDE_LOCKED_PREF, true)
        return SMangaUpdate(
            if (fetchDetails) series.toSManga() else manga,
            if (fetchChapters) series.lastChapters.filterNot { hideLocked && it.isLocked }.map { it.toSChapter(manga.url) } else chapters,
        )
    }

    private suspend fun fetchSeries(slug: String): SeriesDto = client.get("$baseUrl/serie/$slug", Fetch.DOCUMENT)
        .extractNextJs<SeriesDto>(SeriesDto::nextJsFilter)
        ?: throw Exception("Novel not found")

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, getChapterUrl(chapter)))

    override suspend fun fetchPageText(page: Page): String {
        // A locked chapter's page carries no chapter data at all.
        val text = client.get(page.url, Fetch.DOCUMENT)
            .extractNextJs<ChapterPageDto>(ChapterPageDto::nextJsFilter)
            ?.pages?.urlImg?.takeIf { it.isNotBlank() }
            ?: throw Exception("This chapter is locked or not uploaded yet. Unlock it on the site, logged in through WebView.")
        return text.split(PARAGRAPH_BREAK)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("") { "<p>$it</p>" }
            .let { Jsoup.parseBodyFragment(it).body().apply { select("script, style, iframe").remove() }.html() }
    }

    override val supportsChapterTracking: Boolean
        get() = preferences.getBoolean(SYNC_READ_PREF, false)

    override suspend fun onChaptersRead(manga: SManga, changedChapters: List<SChapter>, allChapters: List<SChapter>, categories: List<String>) {
        if (!supportsChapterTracking) return
        val projectId = manga.memo["id"]?.intOrNull ?: return
        // Logged out, the session has no user and there is nothing to sync.
        val userId = client.get("$baseUrl/api/auth/session", Fetch.XHR).parseAs<SessionDto>().user?.id ?: return
        changedChapters.mapNotNull { it.memo["id"]?.intOrNull }.forEach { chapterId ->
            client.put("$baseUrl/api/followProject", body = ReadChapterDto(userId, projectId, chapterId).toJsonRequestBody(), ensureSuccess = false).close()
        }
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = HIDE_LOCKED_PREF
            title = "Hide locked chapters"
            summary = "Hide chapters that need coins or a subscription"
            setDefaultValue(true)
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = SYNC_READ_PREF
            title = "Sync read chapters to $name"
            summary = "Mark chapters as read on $name when you read them in the app. Requires being logged in via WebView."
            setDefaultValue(false)
        }.also(screen::addPreference)
    }

    companion object {
        private const val PAGE_SIZE = 24
        private const val HIDE_LOCKED_PREF = "pref_hide_locked_chapters"
        private const val SYNC_READ_PREF = "pref_sync_read_chapters"
        private val PARAGRAPH_BREAK = Regex("""(?:\s*<br\s*/?>\s*){2,}""")
    }
}
