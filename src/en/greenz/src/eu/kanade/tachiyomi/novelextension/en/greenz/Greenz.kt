package eu.kanade.tachiyomi.novelextension.en.greenz

import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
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
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.setAltTitles
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Response
import org.jsoup.Jsoup
import kotlin.time.Instant

@Source
abstract class Greenz :
    KeiSource(),
    NovelSource,
    ConfigurableSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override suspend fun getPopularMangaList(page: Int): MangasPage = parseNovelList(client.get("$API_URL/novels/trending?page=$page&limit=$PAGE_SIZE", headers, Fetch.XHR))

    override suspend fun getLatestMangaList(page: Int): MangasPage = parseNovelList(client.get("$API_URL/novels?page=$page&limit=$PAGE_SIZE", headers, Fetch.XHR))

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = "$API_URL/novels".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("limit", PAGE_SIZE.toString())
        if (query.isNotBlank()) url.addQueryParameter("q", query)
        filters.filterIsInstance<StatusFilter>().firstOrNull()?.toUriPart()?.takeIf { it.isNotEmpty() }
            ?.let { url.addQueryParameter("status", it) }

        return parseNovelList(client.get(url.build(), headers, Fetch.XHR))
    }

    private fun parseNovelList(response: Response): MangasPage {
        val page = response.parseAs<PageResponse<NovelDto>>().data
        return MangasPage(page.items.map { it.toSManga() }, page.meta.hasNextPage)
    }

    override fun getMangaUrl(manga: SManga): String = baseUrl + manga.url.substringBefore("#")

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val slug = manga.url.substringBefore("#").trimEnd('/').substringAfterLast("/")
        // Imported entries can arrive without the "#id" suffix; recover the id from the slug.
        val bySlug = if ('#' !in manga.url) fetchNovelBySlug(slug) else null
        val id = bySlug?.id?.toString() ?: manga.url.substringAfter("#")

        val updatedManga = if (fetchDetails) {
            (bySlug ?: client.get("$API_URL/novels/$id", headers, Fetch.XHR).parseAs<SingleResponse<NovelDto>>().data).toSManga()
        } else {
            manga
        }

        val updatedChapters = if (fetchChapters) {
            val showLocked = preferences.getBoolean(PREF_SHOW_LOCKED, false)
            val allChapters = mutableListOf<ChapterDto>()
            var page = 1
            while (true) {
                val data = client.get("$API_URL/chapters?novelId=$id&limit=$CHAPTER_PAGE_SIZE&page=$page", headers, Fetch.XHR)
                    .parseAs<PageResponse<ChapterDto>>().data
                allChapters += data.items
                if (!data.meta.hasNextPage || data.items.isEmpty()) break
                page++
            }
            allChapters.mapNotNull { it.toSChapter(slug, showLocked) }
        } else {
            chapters
        }

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val slug = url.pathSegments.lastOrNull { it.isNotEmpty() } ?: return null
        val response = client.get("$API_URL/novels/slug/$slug", headers, Fetch.XHR, ensureSuccess = false)
        if (!response.isSuccessful) return null
        return response.parseAs<SingleResponse<NovelDto>>().data.toSManga()
    }

    private suspend fun fetchNovelBySlug(slug: String): NovelDto = client.get("$API_URL/novels/slug/$slug", headers, Fetch.XHR).parseAs<SingleResponse<NovelDto>>().data

    override fun getChapterUrl(chapter: SChapter): String = baseUrl + chapter.url.substringBefore("#")

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapter.url))

    override suspend fun fetchPageText(page: Page): String {
        val chapterId = page.url.substringAfter("#")
        val html = client.get("$API_URL/chapters/$chapterId", headers, Fetch.XHR)
            .parseAs<SingleResponse<ChapterContentDto>>().data.content
            ?: throw Exception("This chapter is locked. Unlock it on the website, or disable \"Show locked chapters\".")

        return Jsoup.parseBodyFragment(html).select("p").joinToString("") { p ->
            val text = p.text()
            if (text.isEmpty()) "<br>" else "<p>${escapeHtml(text)}</p>"
        }
    }

    private fun escapeHtml(text: String): String = buildString(text.length + 16) {
        text.forEach { ch ->
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                else -> append(ch)
            }
        }
    }

    override fun getFilterList(data: JsonElement?) = FilterList(StatusFilter())

    private class StatusFilter : Filter.Select<String>("Status", arrayOf("All", "Ongoing", "Completed")) {
        fun toUriPart() = when (state) {
            1 -> "ONGOING"
            2 -> "COMPLETED"
            else -> ""
        }
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_SHOW_LOCKED
            title = "Show locked chapters"
            summary = "Include premium/locked chapters in the chapter list."
            setDefaultValue(false)
        }.also(screen::addPreference)
    }

    @Serializable
    private class PageResponse<T>(val data: PageData<T>)

    @Serializable
    private class PageData<T>(val items: List<T>, val meta: PageMeta)

    @Serializable
    private class PageMeta(val hasNextPage: Boolean)

    @Serializable
    private class SingleResponse<T>(val data: T)

    @Serializable
    private class NameDto(val name: String)

    @Serializable
    private class CoverDto(val url: String)

    @Serializable
    private class NovelDto(
        val id: Int,
        private val name: String,
        private val slug: String,
        private val status: String,
        private val author: String? = null,
        private val description: String? = null,
        private val alternativeNames: String? = null,
        private val genres: List<NameDto> = emptyList(),
        private val tags: List<NameDto> = emptyList(),
        private val cover: CoverDto? = null,
    ) {
        fun toSManga(): SManga = SManga.create().apply {
            val novelName = this@NovelDto.name
            val novelAuthor = this@NovelDto.author
            val novelDescription = this@NovelDto.description
            val novelStatus = this@NovelDto.status

            url = "/novels/$slug#$id"
            title = novelName
            thumbnailUrl = cover?.let { API_HOST + it.url }
            author = novelAuthor
            description = novelDescription
            genre = (genres.map { it.name } + tags.map { it.name }).distinct().filter { it.isNotEmpty() }.joinToString()
            status = when (novelStatus) {
                "ONGOING" -> SManga.Status.ONGOING
                "COMPLETED" -> SManga.Status.COMPLETED
                "HIATUS" -> SManga.Status.ON_HIATUS
                "DROPPED", "CANCELLED" -> SManga.Status.CANCELLED
                else -> SManga.Status.UNKNOWN
            }

            if (!alternativeNames.isNullOrBlank()) {
                setAltTitles(listOf(alternativeNames))
                description = buildString {
                    append(description.orEmpty())
                    append("\n\nAlternative Titles:\n")
                    append("• $alternativeNames")
                }.trim()
            }
        }
    }

    @Serializable
    private class ChapterDto(
        private val id: Int,
        private val name: String,
        private val slug: String,
        private val isPremium: Boolean,
        private val chapterNumber: String,
        private val publishedAt: String,
    ) {
        fun toSChapter(novelSlug: String, showLocked: Boolean): SChapter? {
            if (isPremium && !showLocked) return null
            val chapterTitle = name

            return SChapter.create().apply {
                url = "/novels/$novelSlug/$slug#$id"
                this.name = if (isPremium) "🔒 $chapterTitle" else chapterTitle
                chapterNumber = this@ChapterDto.chapterNumber.toFloatOrNull() ?: -1f
                dateUpload = Instant.parseOrNull(publishedAt)?.toEpochMilliseconds() ?: 0L
            }
        }
    }

    @Serializable
    private class ChapterContentDto(val content: String? = null)

    companion object {
        private const val API_HOST = "https://admin.greenz.com"
        private const val API_URL = "$API_HOST/api"
        private const val PAGE_SIZE = 20
        private const val CHAPTER_PAGE_SIZE = 100
        private const val PREF_SHOW_LOCKED = "pref_show_locked_chapters"
    }
}
