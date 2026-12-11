package eu.kanade.tachiyomi.novelextension.en.readnovelmtl

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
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
import keiyoushi.utils.getPreferences
import keiyoushi.utils.jsonInstance
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.Request
import org.jsoup.nodes.Document
import uy.kohesive.injekt.api.get
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Source
abstract class ReadNovelMtl :
    KeiSource(),
    NovelSource,
    ConfigurableSource {

    override val supportsLatest = true

    private val preferences: SharedPreferences by lazy {
        getPreferences()
    }

    private var categoryCache: List<Pair<String, String>>? = null
    private var categoriesLastFetched: Long = 0
    private val categoryCacheDuration = 24 * 60 * 60 * 1000L // 24 hours

    /** [SManga.url] is stored as the bare slug under "/novel/"; a stored value starting with
     * "/" is a pre-existing full-path entry and is resolved unchanged. */
    private val mangaPath = SlugPath("/novel/")

    // ======================== Popular ========================

    protected open fun buildPopularMangaRequest(page: Int): Request = Request.Builder().url("$baseUrl/ranking/all-time${if (page > 1) "?page=$page" else ""}").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val request = buildPopularMangaRequest(page)
        val document = client.get(request.url, request.headers, Fetch.DOCUMENT).asJsoup()
        return parseNovelList(document)
    }
    // ======================== Latest ========================

    protected open fun buildLatestUpdatesRequest(page: Int): Request = Request.Builder().url("$baseUrl/novel${if (page > 1) "?page=$page" else ""}").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()

    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val request = buildLatestUpdatesRequest(page)
        val document = client.get(request.url, request.headers, Fetch.DOCUMENT).asJsoup()
        return parseNovelList(document)
    }
    // ======================== Search ========================

    protected open fun buildSearchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        var categorySlug: String? = null
        var rankingType: String? = null
        var categoryType: String? = null

        filters.forEach { filter ->
            when (filter) {
                is CategoryFilter -> {
                    if (filter.state > 0) {
                        categorySlug = getCategoriesList().getOrNull(filter.state)?.second
                    }
                }

                is RankingFilter -> {
                    if (filter.state > 0) {
                        rankingType = rankingOptions[filter.state].second
                    }
                }

                is CategoryTypeFilter -> {
                    if (filter.state > 0) {
                        categoryType = categoryTypeOptions[filter.state].second
                    }
                }

                else -> {}
            }
        }

        if (!categorySlug.isNullOrEmpty()) {
            val url = "$baseUrl/category/$categorySlug${if (page > 1) "?page=$page" else ""}"
            return Request.Builder().url(url).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
        }

        if (!rankingType.isNullOrEmpty()) {
            var url = "$baseUrl/ranking/$rankingType"
            val params = mutableListOf<String>()
            if (page > 1) params.add("page=$page")
            if (!categoryType.isNullOrEmpty()) params.add("category=$categoryType")
            if (params.isNotEmpty()) {
                url += "?" + params.joinToString("&")
            }
            return Request.Builder().url(url).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
        }

        // Otherwise use search by author or just browse latest
        if (query.isNotBlank()) {
            val url = "$baseUrl/novel?author=${java.net.URLEncoder.encode(query, "UTF-8")}${if (page > 1) "&page=$page" else ""}"
            return Request.Builder().url(url).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
        }

        // Default to latest
        return buildLatestUpdatesRequest(page)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val request = buildSearchMangaRequest(page, query, filters)
        val document = client.get(request.url, request.headers, Fetch.DOCUMENT).asJsoup()
        return parseNovelList(document)
    }
    // ======================== Details + Chapters ========================

    protected open fun buildMangaDetailsRequest(manga: SManga): Request = Request.Builder().url(mangaPath.absolute(baseUrl, manga.url)).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val mangaDetailsRequest = buildMangaDetailsRequest(manga)
        val response = client.get(mangaDetailsRequest.url, mangaDetailsRequest.headers, Fetch.DOCUMENT)
        val document = response.asJsoup()

        val updatedManga = if (fetchDetails) parseMangaDetails(document, response.request.url.encodedPath) else manga
        val updatedChapters = if (fetchChapters) parseChapterList(document) else chapters

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private fun parseMangaDetails(document: Document, requestPath: String): SManga {
        val jsonLd = document.selectFirst("script[type=application/ld+json]:contains(Book)")?.data()
        if (jsonLd != null) {
            try {
                val schema = jsonInstance.decodeFromString<SchemaBook>(jsonLd)
                return SManga.create().apply {
                    url = mangaPath.slug(requestPath)
                    title = schema.name
                    thumbnailUrl = schema.image?.firstOrNull()
                    author = schema.author
                    description = schema.description
                    genre = schema.genre?.joinToString()
                    status = SManga.Status.UNKNOWN
                }
            } catch (_: Exception) {}
        }

        return SManga.create().apply {
            url = mangaPath.slug(requestPath)

            title = document.selectFirst("h1.h3.fw-bold")?.text()
                ?: document.selectFirst("meta[property=og:title]")?.attr("content")
                ?: ""

            thumbnailUrl = document.selectFirst(".position-relative img")?.absUrl("src")

            author = document.selectFirst("a[href*=author=]")?.text()

            description = document.selectFirst(".mb-4[style*=font-size]")?.text()

            genre = document.select(".d-flex.flex-wrap.gap-2 a.badge").map { it.text() }.joinToString()

            val statusText = document.select(".d-flex.align-items-center.gap-2").find { it.selectFirst("i.fa-info-circle") != null }?.selectFirst("span")?.text()?.lowercase() ?: ""

            status = when {
                statusText.contains("ongoing") -> SManga.Status.ONGOING
                statusText.contains("completed") -> SManga.Status.COMPLETED
                statusText.contains("hiatus") -> SManga.Status.ON_HIATUS
                else -> SManga.Status.UNKNOWN
            }
        }
    }

    private fun parseChapterList(document: Document): List<SChapter> {
        val chapters = mutableListOf<SChapter>()

        document.select("#chapter-chunk .accordion-item").forEach { accordionItem ->
            accordionItem.select("tbody tr").forEach { row ->
                val link = row.selectFirst("a[href*=/chapter/]") ?: return@forEach
                val href = link.attr("href")
                if (href.isBlank()) return@forEach

                chapters.add(
                    SChapter.create().apply {
                        url = extractUrlPath(href)
                        name = link.text()

                        val dateText = row.selectFirst("span.text-muted")?.text() ?: ""
                        dateUpload = parseDateString(dateText)
                    },
                )
            }
        }

        return chapters.reversed()
    }

    override fun getMangaUrl(manga: SManga): String = mangaPath.absolute(baseUrl, manga.url)

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val response = client.get(url, headers, Fetch.DOCUMENT, ensureSuccess = false)
        if (!response.isSuccessful) return null
        val document = response.asJsoup()
        return parseMangaDetails(document, url.encodedPath)
    }

    // ======================== Pages ========================

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapter.url))
    // ======================== Page Text (Novel) ========================

    override suspend fun fetchPageText(page: Page): String {
        val url = if (page.url.startsWith("http")) page.url else baseUrl + page.url
        val response = client.get(url, headers, Fetch.DOCUMENT)
        val document = response.asJsoup()

        val contentSection = document.selectFirst("#content")

        return buildString {
            contentSection?.let { section ->
                section.children().forEach { element ->
                    when (element.tagName()) {
                        "p" -> {
                            val text = element.text()
                            if (!text.isNullOrEmpty()) {
                                append("<p>$text</p>\n")
                            }
                        }

                        "h1", "h2", "h3" -> {
                            append("<h3>${element.text()}</h3>\n")
                        }

                        "img" -> {
                            val src = element.absUrl("src")
                            if (src.isNotEmpty()) {
                                append("<img src=\"$src\">\n")
                            }
                        }
                    }
                }

                if (isEmpty()) {
                    val directText = section.text()
                    if (directText.isNotEmpty()) {
                        directText.split("\n").filter { it.isNotBlank() }.forEach { line ->
                            append("<p>${line.trim()}</p>\n")
                        }
                    }
                }
            }
        }
    }
    // ======================== Filters ========================

    override fun getFilterList(data: JsonElement?): FilterList {
        val categoryList = getCategoriesList()
        return FilterList(
            Filter.Header("Note: Search uses author name"),
            Filter.Separator(),
            RankingFilter("Ranking", rankingOptions.map { it.first }.toTypedArray()),
            CategoryTypeFilter("Ranking Category", categoryTypeOptions.map { it.first }.toTypedArray()),
            Filter.Separator(),
            Filter.Header("Or select a category (ignores search)"),
            CategoryFilter("Category", categoryList.map { it.first }.toTypedArray()),
        )
    }

    class RankingFilter(name: String, values: Array<String>) : Filter.Select<String>(name, values)
    class CategoryTypeFilter(name: String, values: Array<String>) : Filter.Select<String>(name, values)
    class CategoryFilter(name: String, values: Array<String>) : Filter.Select<String>(name, values)

    private val rankingOptions = listOf(
        Pair("None", ""),
        Pair("Daily", "daily"),
        Pair("Weekly", "weekly"),
        Pair("Monthly", "monthly"),
        Pair("All Time", "all-time"),
    )

    private val categoryTypeOptions = listOf(
        Pair("All", ""),
        Pair("For Male", "for-male"),
        Pair("For Female", "for-female"),
        Pair("Yaoi", "yaoi"),
    )
    // ======================== Helpers ========================

    private fun parseNovelList(document: Document): MangasPage {
        val novels = document.select(".novel-list, .py-3.py-md-4").mapNotNull { item ->
            val titleElement = item.selectFirst("h2.h5 a, .h5 a") ?: return@mapNotNull null

            SManga.create().apply {
                // Safely extract URL path - handle both absolute and relative URLs
                val href = titleElement.attr("href")
                url = mangaPath.slug(extractUrlPath(href))
                title = titleElement.text()
                thumbnailUrl = item.selectFirst("img[src*=cover]")?.absUrl("src")

                author = item.selectFirst("a[href*=author=]")?.text()

                val statusText = item.selectFirst(".fa-info-circle")?.parent()?.text()?.lowercase() ?: ""
                status = when {
                    statusText.contains("ongoing") -> SManga.Status.ONGOING
                    statusText.contains("completed") -> SManga.Status.COMPLETED
                    statusText.contains("hiatus") -> SManga.Status.ON_HIATUS
                    else -> SManga.Status.UNKNOWN
                }

                genre = item.select("a.badge").map { it.text() }.joinToString()
            }
        }.distinctBy { it.url }

        // The Next link is always rendered, on the last page it is only marked disabled.
        val hasNextPage = document.selectFirst(".pagination a.page-link:not(.disabled):contains(Next)") != null

        return MangasPage(novels, hasNextPage)
    }

    private fun getCategoriesList(): List<Pair<String, String>> {
        // Categories will be populated by first actual request
        if (categoryCache != null) {
            return categoryCache!!
        }

        return defaultCategories
    }

    // Call this from a background-safe context (like searchMangaParse)
    private fun fetchCategoriesIfNeeded() {
        val alwaysFetch = preferences.getBoolean(PREF_ALWAYS_FETCH_CATEGORIES, false)
        val now = System.currentTimeMillis()

        if (!alwaysFetch && categoryCache != null && (now - categoriesLastFetched) < categoryCacheDuration) {
            return
        }

        try {
            val response = client.newCall(Request.Builder().url("$baseUrl/category").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()).execute()
            val document = response.asJsoup()

            val categories = mutableListOf<Pair<String, String>>()
            categories.add(Pair("All Categories", ""))

            document.select(".card-body a[href*=/category/]").forEach { element ->
                val href = element.attr("href")
                val slug = href.substringAfter("/category/")
                val name = element.text().substringBefore("(").trim()
                if (slug.isNotBlank() && name.isNotBlank()) {
                    categories.add(Pair(name, slug))
                }
            }

            categoryCache = categories
            categoriesLastFetched = now
        } catch (_: Exception) {
            // Keep existing cache or use defaults
            if (categoryCache == null) {
                categoryCache = defaultCategories
            }
        }
    }

    private val defaultCategories = listOf(
        Pair("All Categories", ""),
        Pair("Action", "action"),
        Pair("Adventure", "adventure"),
        Pair("Comedy", "comedy"),
        Pair("Drama", "drama"),
        Pair("Fantasy", "fantasy"),
        Pair("Harem", "harem"),
        Pair("Martial Arts", "martial-arts"),
        Pair("Romance", "romance"),
        Pair("Xianxia", "xianxia"),
        Pair("Xuanhuan", "xuanhuan"),
    )

    private fun parseDateString(dateStr: String): Long = runCatching {
        val cleanDate = dateStr.trim().replace(Regex("[\\(\\)]"), "")
        val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)
        LocalDate.parse(cleanDate, formatter).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }.getOrDefault(0L)

    /**
     * Safely extract URL path from href, handling:
     * - Absolute URLs with protocol (http://, https://)
     * - Protocol-relative URLs (//domain.com/path)
     * - Relative URLs (/path or path)
     */
    private fun extractUrlPath(href: String): String = when {
        href.isEmpty() -> ""

        // Absolute URL with protocol
        href.startsWith("http://") || href.startsWith("https://") -> {
            val withoutProtocol = href.substringAfter("://")
            val path = withoutProtocol.substringAfter("/", "")
            if (path.isEmpty()) "/" else "/$path"
        }

        // Protocol-relative URL
        href.startsWith("//") -> {
            val withoutSlashes = href.substring(2)
            val path = withoutSlashes.substringAfter("/", "")
            if (path.isEmpty()) "/" else "/$path"
        }

        // Relative URL starting with /
        href.startsWith("/") -> href

        // Relative URL without leading /
        else -> "/$href"
    }
    // ======================== Preferences ========================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_ALWAYS_FETCH_CATEGORIES
            title = "Always fetch categories"
            summary = "Fetch category list every time instead of caching"
            setDefaultValue(false)
        }.also { screen.addPreference(it) }
    }

    // ======================== Data Classes ========================

    @Serializable
    class SchemaBook(
        val name: String,
        val description: String? = null,
        val author: String? = null,
        val image: List<String>? = null,
        val genre: List<String>? = null,
    )

    companion object {
        private const val PREF_ALWAYS_FETCH_CATEGORIES = "always_fetch_categories"
    }
}
