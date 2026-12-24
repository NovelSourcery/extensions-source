package eu.kanade.tachiyomi.novelextension.en.yorunook

import eu.kanade.tachiyomi.source.NovelSource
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
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonElement
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

@Source
abstract class YoruNook :
    KeiSource(),
    NovelSource {

    override val supportsFilterFetching = true

    override suspend fun getPopularMangaList(page: Int): MangasPage = fetchCatalog().sortedByDescending { it.chapterCount }.toMangasPage()

    override suspend fun getLatestMangaList(page: Int): MangasPage = fetchCatalog().sortedByDescending { it.updatedAt }.toMangasPage()

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val sort = filters.firstInstanceOrNull<SortFilter>()?.selected ?: SortOrder.CHAPTERS
        val status = filters.firstInstanceOrNull<StatusFilter>()?.selected
        val genres = filters.firstInstanceOrNull<GenreFilter>()?.state.orEmpty()
        val included = genres.filter { it.isIncluded() }.map { it.name }
        val excluded = genres.filter { it.isExcluded() }.map { it.name }
        val words = query.lowercase().split(" ").filter { it.isNotBlank() }

        val novels = fetchCatalog().filter { novel ->
            novel.matches(words) &&
                (status == null || novel.status == status) &&
                novel.genres.containsAll(included) &&
                novel.genres.none { it in excluded }
        }
        return when (sort) {
            SortOrder.CHAPTERS -> novels.sortedByDescending { it.chapterCount }
            SortOrder.UPDATED -> novels.sortedByDescending { it.updatedAt }
            SortOrder.TITLE -> novels.sortedBy { it.title.lowercase() }
        }.toMangasPage()
    }

    private suspend fun fetchCatalog(): List<CatalogNovelDto> = client.get("$baseUrl/api/catalog", headers, Fetch.XHR).parseAs<CatalogDto>().series

    private fun List<CatalogNovelDto>.toMangasPage() = MangasPage(map { it.toSManga(baseUrl) }, false)

    override suspend fun fetchFilterData(): JsonElement = fetchCatalog().flatMap { it.genres }.distinct().sorted().toJsonElement()

    override fun getFilterList(data: JsonElement?): FilterList {
        val genres = data?.parseAs<List<String>>().orEmpty()
        return FilterList(listOfNotNull(SortFilter(), StatusFilter(), GenreFilter(genres).takeIf { genres.isNotEmpty() }))
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host || url.pathSegments.firstOrNull() != "novel") return null
        val slug = url.pathSegments.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return null
        return fetchNovel(slug).toSManga(baseUrl)
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/novel/${manga.url}"

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/novel/${chapter.url}"

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val novel = fetchNovel(manga.url)
        return SMangaUpdate(novel.toSManga(baseUrl), novel.toChapterList())
    }

    private suspend fun fetchNovel(slug: String): NovelDto = client.get("$baseUrl/api/catalog/$slug", headers, Fetch.XHR).parseAs()

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, getChapterUrl(chapter)))

    override suspend fun fetchPageText(page: Page): String {
        val content = client.get(page.url, headers, Fetch.DOCUMENT).asJsoup().selectFirst("article.chapter-prose")
            ?: throw Exception("Chapter content not found")
        content.select("script, style, noscript, iframe, form, button").remove()
        return content.html()
    }
}
