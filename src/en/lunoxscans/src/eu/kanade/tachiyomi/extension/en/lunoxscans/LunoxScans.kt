package eu.kanade.tachiyomi.novelextension.en.lunoxscans

import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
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
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonElement
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import kotlin.time.Duration.Companion.seconds

@Source
abstract class LunoxScans :
    KeiSource(),
    NovelSource,
    ConfigurableSource {

    private val apiUrl = "https://api.lunoxscans.com"

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient() = rateLimit(permits = 3, period = 1.seconds)

    override val supportsFilterFetching = true

    override suspend fun getPopularMangaList(page: Int): MangasPage = fetchSeries(page, orderBy = "total_views")

    override suspend fun getLatestMangaList(page: Int): MangasPage = fetchSeries(page, orderBy = "latest")

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val sort = filters.firstInstanceOrNull<SortFilter>()
        return fetchSeries(
            page = page,
            orderBy = sort?.selected ?: "total_views",
            order = if (sort?.state?.ascending == true) "asc" else "desc",
            query = query.trim(),
            status = filters.firstInstanceOrNull<StatusFilter>()?.selected.orEmpty(),
            tagIds = filters.filterIsInstance<TagGroup>().flatMap { group -> group.state.filter { it.state }.map { it.id } },
        )
    }

    private suspend fun fetchSeries(
        page: Int,
        orderBy: String,
        order: String = "desc",
        query: String = "",
        status: String = "",
        tagIds: List<Int> = emptyList(),
    ): MangasPage {
        val url = "$apiUrl/query".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("perPage", "24")
            .addQueryParameter("series_type", "Novel")
            .addQueryParameter("query_string", query)
            .addQueryParameter("orderBy", orderBy)
            .addQueryParameter("order", order)
            .addQueryParameter("adult", "true")
            .addQueryParameter("status", status)
            .addQueryParameter("tags_ids", tagIds.joinToString(",", "[", "]"))
            .build()
        val result = client.get(url, headers, Fetch.XHR).parseAs<SeriesListDto>()
        return MangasPage(result.data.map { it.toSManga() }, result.meta.hasNextPage)
    }

    override suspend fun fetchFilterData(): JsonElement = client.get("$apiUrl/tags", headers, Fetch.XHR).parseAs<List<TagDto>>().toJsonElement()

    override fun getFilterList(data: JsonElement?): FilterList {
        val tags = data?.parseAs<List<TagDto>>().orEmpty().groupBy { it.type }
        return FilterList(
            buildList<Filter<*>> {
                add(SortFilter())
                add(StatusFilter())
                tags["Genre"]?.let { add(TagGroup("Genres", it)) }
                tags["Tag"]?.let { add(TagGroup("Tags", it)) }
            },
        )
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val segments = url.pathSegments.filter { it.isNotEmpty() && it != "novels" }
        if (segments.firstOrNull() != "series") return null
        val slug = segments.getOrNull(1) ?: return null
        return fetchDetails(slug)
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/series/novels/${manga.slug()}"

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/series/novels/${chapter.path()}"

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = coroutineScope {
        val slug = manga.slug()
        val details = async { if (fetchDetails) fetchDetails(slug) else manga }
        val chapterList = async { if (fetchChapters) fetchChapters(slug) else chapters }
        SMangaUpdate(details.await(), chapterList.await())
    }

    private suspend fun fetchDetails(slug: String): SManga = client.get("$apiUrl/series/$slug", headers, Fetch.XHR).parseAs<SeriesDto>().toSMangaDetails()

    private suspend fun fetchChapters(slug: String): List<SChapter> {
        val showLocked = preferences.getBoolean(PREF_SHOW_LOCKED, false)
        return client.get("$apiUrl/chapter/all/$slug", headers, Fetch.XHR).parseAs<List<ChapterDto>>()
            .filter { showLocked || !it.isLocked }
            .map { it.toSChapter(slug) }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, "$apiUrl/chapter/${chapter.path()}"))

    override suspend fun fetchPageText(page: Page): String {
        val result = client.get(page.url, headers, Fetch.XHR).parseAs<ChapterResponseDto>()
        if (result.paywall) throw Exception("This chapter is locked. Unlock it on the site to read it.")
        return result.chapter.content ?: throw Exception("Chapter content not found")
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_SHOW_LOCKED
            title = "Show locked chapters"
            summary = "Include coin-locked chapters in the chapter list (their content can't be read without unlocking them on the site)."
            setDefaultValue(false)
        }.also(screen::addPreference)
    }

    private fun SManga.slug(): String = url.trim('/').substringAfterLast('/')

    private fun SChapter.path(): String = url.trim('/').removePrefix("series/")

    companion object {
        private const val PREF_SHOW_LOCKED = "show_locked_chapters"
    }
}
