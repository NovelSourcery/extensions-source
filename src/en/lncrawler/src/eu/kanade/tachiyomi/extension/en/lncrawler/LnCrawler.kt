package eu.kanade.tachiyomi.novelextension.en.lncrawler

import android.content.SharedPreferences
import androidx.preference.ListPreference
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
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.utils.SlugPath
import keiyoushi.utils.getPreferences
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import org.jsoup.Jsoup
import uy.kohesive.injekt.api.get
import kotlin.time.Duration.Companion.seconds

@Source
abstract class LnCrawler :
    KeiSource(),
    NovelSource,
    ConfigurableSource {

    private val apiUrl = "https://$API_HOST"
    override val supportsLatest = true

    private val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val preferences: SharedPreferences by lazy {
        getPreferences()
    }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 3, period = 1.seconds) { it.host == API_HOST }.addInterceptor { chain ->
        val request = chain.request()
        val response = chain.proceed(request)

        response.headers("Set-Cookie").forEach { cookie ->
            if (cookie.startsWith("csrftoken=")) {
                val token = cookie.substringAfter("csrftoken=").substringBefore(";")
                preferences.edit().putString(PREF_CSRF_TOKEN, token).apply()
            }
        }

        response
    }

    /** [SManga.url] is stored as the bare "<novelSlug>/<sourceSlug>" under `/novels/`; a stored
     * value starting with "/" is a pre-existing full-path entry and is resolved unchanged. */
    private val mangaPath = SlugPath("/novels/")

    // ======================== Popular ========================

    private fun buildPopularMangaUrl(page: Int): String = "$apiUrl/novels/search/?page=$page&page_size=24&sort_by=popularity&sort_order=desc&language=en"

    override suspend fun getPopularManga(page: Int): MangasPage = parsePopularMangaResponse(client.get(buildPopularMangaUrl(page), headers, Fetch.XHR))

    private fun parsePopularMangaResponse(response: Response): MangasPage {
        val searchResponse = json.decodeFromString<SearchResponse>(response.body.string())

        val novels = searchResponse.results.map { novel ->
            novelToSManga(novel)
        }

        val hasNextPage = searchResponse.currentPage < searchResponse.totalPages
        return MangasPage(novels, hasNextPage)
    }

    // ======================== Latest ========================

    private fun buildLatestUpdatesUrl(page: Int): String = "$apiUrl/novels/search/?page=$page&page_size=24&sort_by=last_updated&sort_order=desc&language=en"

    override suspend fun getLatestUpdates(page: Int): MangasPage = parsePopularMangaResponse(client.get(buildLatestUpdatesUrl(page), headers, Fetch.XHR))

    // ======================== Search ========================

    private fun buildSearchMangaUrl(page: Int, query: String, filters: FilterList): String {
        var sortBy = "popularity"
        var sortOrder = "desc"

        return buildString {
            append("$apiUrl/novels/search/?page=$page&page_size=24")

            if (query.isNotBlank()) {
                append("&query=${java.net.URLEncoder.encode(query, "UTF-8")}")
            }

            filters.forEach { filter ->
                when (filter) {
                    is LanguageFilter -> {
                        if (filter.state > 0) {
                            append("&language=${filter.pairValues[filter.state].second}")
                        }
                    }

                    is SortFilter -> {
                        sortBy = filter.pairValues[filter.state].second
                    }

                    is SortOrderFilter -> {
                        sortOrder = filter.pairValues[filter.state].second
                    }

                    is MinRatingFilter -> {
                        if (filter.state.isNotBlank()) {
                            append("&min_rating=${filter.state}")
                        }
                    }

                    is TagFilter -> {
                        filter.state.split(",")
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .forEach { tag ->
                                append("&tag=${java.net.URLEncoder.encode(tag, "UTF-8")}")
                            }
                    }

                    is ExcludeTagFilter -> {
                        filter.state.split(",")
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .forEach { tag ->
                                append("&exclude_tag=${java.net.URLEncoder.encode(tag, "UTF-8")}")
                            }
                    }

                    is AuthorFilter -> {
                        filter.state.split(",")
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .forEach { author ->
                                append("&author=${java.net.URLEncoder.encode(author, "UTF-8")}")
                            }
                    }

                    else -> {}
                }
            }

            append("&sort_by=$sortBy&sort_order=$sortOrder")
        }
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage = parsePopularMangaResponse(client.get(buildSearchMangaUrl(page, query, filters), headers, Fetch.XHR))

    // ======================== Details ========================

    private fun buildMangaDetailsUrl(manga: SManga): String {
        val slug = mangaPath.resolve(manga.url).removePrefix("/novels/").substringBefore("/")
        return "$apiUrl/novels/$slug/"
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        var updatedManga = if (fetchDetails) {
            parseMangaDetails(client.get(buildMangaDetailsUrl(manga), headers, Fetch.XHR))
        } else {
            manga
        }
        if (!fetchChapters) return SMangaUpdate(updatedManga, chapters)

        val chapterListUrl = buildChapterListUrl(manga)
        val response = client.get(chapterListUrl, headers, Fetch.XHR, ensureSuccess = false)
        val relocated = if (response.code == 404 && chapterListUrl.contains("/chapters/")) {
            response.close()
            relocatedPath(manga) ?: throw Exception("Novel removed from site")
        } else {
            null
        }
        val chapterResponse = when {
            relocated != null -> client.get(buildChapterListUrl(relocated), headers, Fetch.XHR)
            response.isSuccessful -> response
            else -> {
                response.close()
                client.get(chapterListUrl, headers, Fetch.XHR)
            }
        }
        val updatedChapters = parseChapterList(chapterResponse)
        if (relocated == null) return SMangaUpdate(updatedManga, updatedChapters)

        if (!fetchDetails) {
            updatedManga = SManga.create().apply {
                url = mangaPath.slug(relocated)
                title = manga.title
                thumbnail_url = manga.thumbnail_url
                author = manga.author
                artist = manga.artist
                description = manga.description
                genre = manga.genre
                status = manga.status
                initialized = manga.initialized
            }
        }
        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private suspend fun relocatedPath(manga: SManga): String? {
        val parts = mangaPath.resolve(manga.url).removePrefix("/novels/").split("/")
        val oldSource = parts.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return null
        val response = client.get("$apiUrl/novels/${parts[0]}/", headers, Fetch.XHR, ensureSuccess = false)
        if (response.code == 404) {
            response.close()
            return null
        }
        if (!response.isSuccessful) {
            response.close()
            throw Exception("HTTP error ${response.code}")
        }
        val novel = json.decodeFromString<NovelDetail>(response.body.string())
        val sources = novel.sources.orEmpty()
        val key = sourceKey(oldSource)
        val source = sources.firstOrNull { it.sourceSlug == oldSource }
            ?: sources.firstOrNull { sourceKey(it.sourceSlug) == key }
            ?: sources.firstOrNull { it.sourceName?.let(::sourceKey) == key }
            ?: return null
        return "/novels/${novel.slug}/${source.sourceSlug}"
    }

    private fun sourceKey(slug: String): String = slug.lowercase().replace(COPY_SUFFIX, "").filter { it.isLetterOrDigit() }

    private fun parseMangaDetails(response: Response): SManga {
        val novel = json.decodeFromString<NovelDetail>(response.body.string())

        val source = getPreferredSource(novel)

        return SManga.create().apply {
            url = mangaPath.slug("/novels/${novel.slug}/${source?.sourceSlug ?: ""}")
            title = novel.displayTitle ?: source?.title ?: throw Exception("Novel title not found")
            thumbnail_url = resolveCover(source?.coverUrl ?: novel.preferedSource?.coverUrl)
            author = source?.authors?.joinToString() ?: novel.preferedSource?.authors?.joinToString()

            description = buildString {
                val synopsis = source?.synopsis ?: novel.preferedSource?.synopsis ?: ""
                append(Jsoup.parse(synopsis).text())

                append("\n\n")
                append("Views: ${novel.totalViews} (Weekly: ${novel.weeklyViews})")
                novel.avgRating?.let { append("\nRating: $it (${novel.ratingCount} votes)") }
                append("\nSources: ${novel.sources?.size ?: 1}")

                source?.let { s ->
                    s.sourceName?.let { append("\n\nCurrent Source: $it") }
                    append("\nChapters: ${s.chaptersCount}")
                    append("\nVolumes: ${s.volumesCount}")
                }
            }

            genre = source?.tags?.joinToString() ?: novel.preferedSource?.tags?.joinToString() ?: ""

            status = SManga.UNKNOWN
        }
    }

    // ======================== Chapters ========================

    private fun buildChapterListUrl(manga: SManga): String = buildChapterListUrl(mangaPath.resolve(manga.url))

    private fun buildChapterListUrl(path: String): String {
        val parts = path.removePrefix("/novels/").split("/")
        val novelSlug = parts[0]
        val sourceSlug = parts.getOrNull(1)

        return if (sourceSlug.isNullOrEmpty()) {
            "$apiUrl/novels/$novelSlug/"
        } else {
            "$apiUrl/novels/$novelSlug/$sourceSlug/chapters/?page=1&page_size=1000"
        }
    }

    private suspend fun parseChapterList(response: Response): List<SChapter> {
        val body = response.body.string()

        return if (body.contains("\"chapters\":")) {
            val chapterResponse = json.decodeFromString<ChapterListResponse>(body)

            val allChapters = mutableListOf<ChapterInfo>()
            allChapters.addAll(chapterResponse.chapters)

            // If there are more pages, fetch them and accumulate chapters
            if (chapterResponse.totalPages > chapterResponse.currentPage) {
                for (p in (chapterResponse.currentPage + 1)..chapterResponse.totalPages) {
                    try {
                        val moreUrl = "$apiUrl/novels/${chapterResponse.novelSlug}/${chapterResponse.sourceSlug}/chapters/?page=$p&page_size=1000"
                        val moreResp = client.get(moreUrl, headers, Fetch.XHR, ensureSuccess = false)
                        if (moreResp.isSuccessful) {
                            val moreBody = moreResp.body.string()
                            val moreChapterResponse = json.decodeFromString<ChapterListResponse>(moreBody)
                            allChapters.addAll(moreChapterResponse.chapters)
                        } else {
                            break
                        }
                    } catch (_: Exception) {
                        break
                    }
                }
            }

            allChapters.map { chapter ->
                SChapter.create().apply {
                    url = toWebPath("/novels/${chapterResponse.novelSlug}/${chapterResponse.sourceSlug}/chapter/${chapter.chapterId}")
                    name = buildString {
                        if (chapter.volumeTitle != null) {
                            append("[${chapter.volumeTitle}] ")
                        }
                        append(chapter.title)
                    }
                    chapter_number = chapter.chapterId.toFloat()
                }
            }.reversed()
        } else {
            val novel = json.decodeFromString<NovelDetail>(body)
            val source = getPreferredSource(novel)

            if (source != null) {
                val chaptersUrl = "$apiUrl/novels/${novel.slug}/${source.sourceSlug}/chapters/?page=1&page_size=1000"
                val chaptersResponse = client.get(chaptersUrl, headers, Fetch.XHR)
                return parseChapterList(chaptersResponse)
            }

            emptyList()
        }
    }

    // Return web URL for the manga (used by app webview)
    override fun getMangaUrl(manga: SManga): String = mangaPath.absolute(baseUrl, manga.url)

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val manga = SManga.create().apply { this.url = mangaPath.slug(url.encodedPath) }
        val response = client.get(buildMangaDetailsUrl(manga), headers, Fetch.XHR, ensureSuccess = false)
        if (!response.isSuccessful) return null
        // parseMangaDetails already sets .url from the DTO's own slug/sourceSlug fields.
        return parseMangaDetails(response)
    }

    // Return web URL for the chapter (used by app webview)
    override fun getChapterUrl(chapter: SChapter): String = baseUrl + (if (chapter.url.startsWith("/")) chapter.url else "/${chapter.url}")

    // ======================== Pages ========================

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, "$apiUrl${chapter.url}"))

    // ======================== Page Text (Novel) ========================

    override suspend fun fetchPageText(page: Page): String {
        val url = if (page.url.startsWith("http")) page.url else baseUrl + page.url
        val response = client.get(url, headers, Fetch.DOCUMENT)
        val chapter = json.decodeFromString<ChapterContent>(response.body.string())

        val document = Jsoup.parse(chapter.body)

        return buildString {
            document.body().children().forEach { element ->
                when (element.tagName()) {
                    "h1", "h2", "h3" -> {
                        append("<h2>${element.text()}</h2>\n")
                    }

                    "p" -> {
                        val img = element.selectFirst("img")
                        if (img != null) {
                            val imgSrc = img.attr("src")
                            val fullUrl = if (imgSrc.startsWith("images/") && chapter.imagesPath != null) {
                                "${chapter.imagesPath}/${imgSrc.removePrefix("images/")}"
                            } else if (imgSrc.startsWith("http")) {
                                imgSrc
                            } else {
                                "$apiUrl/$imgSrc"
                            }
                            append("<img src=\"$fullUrl\">\n")
                        } else {
                            val text = element.text()
                            if (!text.isNullOrEmpty()) {
                                append("<p>$text</p>\n")
                            }
                        }
                    }

                    "img" -> {
                        val imgSrc = element.attr("src")
                        val fullUrl = if (imgSrc.startsWith("images/") && chapter.imagesPath != null) {
                            "${chapter.imagesPath}/${imgSrc.removePrefix("images/")}"
                        } else if (imgSrc.startsWith("http")) {
                            imgSrc
                        } else {
                            "$apiUrl/$imgSrc"
                        }
                        append("<img src=\"$fullUrl\">\n")
                    }

                    else -> {
                        val text = element.text()
                        if (!text.isNullOrEmpty()) {
                            append("<p>$text</p>\n")
                        }
                    }
                }
            }
        }
    }

    // ======================== Filters ========================

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Language"),
        LanguageFilter("Language", languageOptions, state = 1),
        Filter.Separator(),
        Filter.Header("Sorting"),
        SortFilter("Sort By", sortOptions),
        SortOrderFilter("Order", sortOrderOptions),
        Filter.Separator(),
        Filter.Header("Tags (comma-separated)"),
        TagFilter("Include Tags"),
        ExcludeTagFilter("Exclude Tags"),
        Filter.Separator(),
        MinRatingFilter("Minimum Rating (0-5)"),
        AuthorFilter("Authors (comma-separated)"),
    )

    class LanguageFilter(name: String, internal val pairValues: Array<Pair<String, String>>, state: Int = 0) : Filter.Select<String>(name, pairValues.map { it.first }.toTypedArray(), state)

    class SortFilter(name: String, internal val pairValues: Array<Pair<String, String>>) : Filter.Select<String>(name, pairValues.map { it.first }.toTypedArray())

    class SortOrderFilter(name: String, internal val pairValues: Array<Pair<String, String>>) : Filter.Select<String>(name, pairValues.map { it.first }.toTypedArray())

    class TagFilter(name: String) : Filter.Text(name)
    class ExcludeTagFilter(name: String) : Filter.Text(name)
    class MinRatingFilter(name: String) : Filter.Text(name)
    class AuthorFilter(name: String) : Filter.Text(name)

    private val languageOptions = arrayOf(
        Pair("Any", ""),
        Pair("English", "en"),
        Pair("French", "fr"),
        Pair("Spanish", "es"),
        Pair("German", "de"),
        Pair("Italian", "it"),
        Pair("Japanese", "ja"),
        Pair("Korean", "ko"),
        Pair("Chinese", "zh"),
        Pair("Portuguese", "pt"),
        Pair("Russian", "ru"),
        Pair("Arabic", "ar"),
        Pair("Hindi", "hi"),
        Pair("Thai", "th"),
        Pair("Vietnamese", "vi"),
        Pair("Indonesian", "id"),
        Pair("Turkish", "tr"),
        Pair("Polish", "pl"),
        Pair("Dutch", "nl"),
        Pair("Swedish", "sv"),
    )

    private val sortOptions = arrayOf(
        Pair("Popularity (All-time)", "popularity"),
        Pair("Trending (Weekly)", "trending"),
        Pair("Rating", "rating"),
        Pair("Last Updated", "last_updated"),
        Pair("Date Added", "date_added"),
        Pair("Title", "title"),
    )

    private val sortOrderOptions = arrayOf(
        Pair("Descending", "desc"),
        Pair("Ascending", "asc"),
    )

    // ======================== Preferences ========================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_SOURCE_SELECTION
            title = "Source Selection"
            summary = "%s"
            entries = arrayOf("Preferred (API default)", "Most Chapters")
            entryValues = arrayOf("preferred", "most_chapters")
            setDefaultValue("preferred")
        }.also { screen.addPreference(it) }

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_CACHE_TAGS
            title = "Cache Tags"
            summary = "Cache tags for faster filtering (uses more memory)"
            setDefaultValue(true)
        }.also { screen.addPreference(it) }
    }

    // ======================== Helpers ========================

    private fun novelToSManga(novel: NovelSearchResult): SManga = SManga.create().apply {
        url = mangaPath.slug(toWebPath("/novels/${novel.preferedSource?.novelSlug ?: novel.slug}/${novel.preferedSource?.sourceSlug ?: ""}"))
        title = novel.displayTitle ?: novel.slug
        thumbnail_url = resolveCover(novel.preferedSource?.coverMinUrl ?: novel.preferedSource?.coverUrl)
        author = novel.preferedSource?.authors?.firstOrNull()
        description = novel.preferedSource?.synopsis?.let { Jsoup.parse(it).text() }
        genre = novel.preferedSource?.tags?.take(5)?.joinToString() ?: ""
    }

    private fun toWebPath(input: String?): String {
        if (input.isNullOrBlank()) return ""
        val s = input.trim()

        if (s.startsWith("/")) return s

        if (s.startsWith("http://") || s.startsWith("https://")) {
            return try {
                val u = java.net.URL(s)
                u.path
            } catch (e: Exception) {
                val idx = s.indexOf("/novels/")
                if (idx >= 0) s.substring(idx) else "/${s.trimStart('/') }"
            }
        }

        val idx = s.indexOf("/novels/")
        if (idx >= 0) return s.substring(idx)

        // If it's an api url without scheme, try to locate novels path
        if (s.contains("api.lncrawler.monster")) {
            val idx2 = s.indexOf("/novels/")
            if (idx2 >= 0) return s.substring(idx2)
        }

        return "/${s.trimStart('/') }"
    }
    private fun resolveCover(raw: String?): String? {
        if (raw.isNullOrBlank()) return "$baseUrl/assets/default-cover-Dooaozbf.jpg"

        if (raw.contains("<img", ignoreCase = true)) {
            val doc = Jsoup.parse(raw)
            val img = doc.selectFirst("img")
            val src = img?.attr("src") ?: return "$baseUrl/assets/default-cover-Dooaozbf.jpg"
            return resolveSrcToUrl(src)
        }

        return resolveSrcToUrl(raw)
    }

    private fun resolveSrcToUrl(src: String): String {
        val s = src.trim()
        return when {
            s.startsWith("http") -> s
            s.startsWith("/") -> "$baseUrl$s"
            else -> "$baseUrl/$s"
        }
    }

    private fun getPreferredSource(novel: NovelDetail): SourceInfo? {
        val sources = novel.sources ?: return novel.preferedSource

        return when (preferences.getString(PREF_SOURCE_SELECTION, "preferred")) {
            "most_chapters" -> sources.maxByOrNull { it.chaptersCount }
            else -> novel.preferedSource
        }
    }

    companion object {
        private const val PREF_SOURCE_SELECTION = "source_selection"
        private const val PREF_CACHE_TAGS = "cache_tags"
        private const val PREF_CSRF_TOKEN = "csrf_token"
        private const val API_HOST = "api.lncrawler.monster"
        private val COPY_SUFFIX = Regex("""-\d+$""")
    }

    // ======================== Data Classes ========================

    @Serializable
    class SearchResponse(
        private val count: Int,
        @SerialName("total_pages") val totalPages: Int,
        @SerialName("current_page") val currentPage: Int,
        val results: List<NovelSearchResult>,
    )

    @Serializable
    class NovelSearchResult(
        private val id: String,
        private val title: String? = null,
        val slug: String = "",
        @SerialName("sources_count") private val sourcesCount: Int = 0,
        @SerialName("avg_rating") private val avgRating: Double? = null,
        @SerialName("rating_count") private val ratingCount: Int = 0,
        @SerialName("total_views") private val totalViews: Int = 0,
        @SerialName("weekly_views") private val weeklyViews: Int = 0,
        @SerialName("suggested_source") val preferedSource: SourceInfo? = null,
        private val languages: List<String>? = null,
        @SerialName("is_bookmarked") private val isBookmarked: Boolean? = null,
        @SerialName("comment_count") private val commentCount: Int = 0,
    ) {
        // Novels no longer carry their own title; the suggested source's title stands in for it.
        val displayTitle: String?
            get() = title ?: preferedSource?.title
    }

    @Serializable
    class NovelDetail(
        private val id: String,
        private val title: String? = null,
        val slug: String,
        val sources: List<SourceInfo>? = null,
        @SerialName("created_at") private val createdAt: String? = null,
        @SerialName("updated_at") private val updatedAt: String? = null,
        @SerialName("avg_rating") val avgRating: Double? = null,
        @SerialName("rating_count") val ratingCount: Int = 0,
        @SerialName("total_views") val totalViews: Int = 0,
        @SerialName("weekly_views") val weeklyViews: Int = 0,
        @SerialName("suggested_source") val preferedSource: SourceInfo? = null,
        @SerialName("similar_novels") private val similarNovels: List<NovelSearchResult>? = null,
    ) {
        val displayTitle: String?
            get() = title ?: preferedSource?.title
    }

    @Serializable
    class SourceInfo(
        val title: String? = null,
        @SerialName("source_url") private val sourceUrl: String? = null,
        @SerialName("source_name") val sourceName: String? = null,
        @SerialName("source_slug") val sourceSlug: String,
        val authors: List<String>? = null,
        val tags: List<String>? = null,
        private val language: String? = null,
        val synopsis: String? = null,
        @SerialName("cover_min_url") val coverMinUrl: String? = null,
        @SerialName("cover_url") val coverUrl: String? = null,
        @SerialName("chapters_count") val chaptersCount: Int = 0,
        @SerialName("volumes_count") val volumesCount: Int = 0,
        @SerialName("last_chapter_update") private val lastChapterUpdate: String? = null,
        @SerialName("novel_id") private val novelId: String? = null,
        @SerialName("novel_slug") val novelSlug: String? = null,
        @SerialName("novel_title") private val novelTitle: String? = null,
        @SerialName("latest_available_chapter") private val latestAvailableChapter: ChapterInfo? = null,
        @SerialName("overview_url") private val overviewUrl: String? = null,
    )

    @Serializable
    class ChapterInfo(
        private val id: Int? = null,
        @SerialName("chapter_id") val chapterId: Int,
        val title: String = "",
        private val url: String? = null,
        private val volume: Int? = null,
        @SerialName("volume_title") val volumeTitle: String? = null,
        @SerialName("has_content") private val hasContent: Boolean = true,
    )

    @Serializable
    class ChapterListResponse(
        @SerialName("novel_id") private val novelId: String,
        @SerialName("novel_title") private val novelTitle: String,
        @SerialName("novel_slug") val novelSlug: String,
        @SerialName("source_id") private val sourceId: String,
        @SerialName("source_name") private val sourceName: String,
        @SerialName("source_slug") val sourceSlug: String,
        private val count: Int,
        @SerialName("total_pages") val totalPages: Int,
        @SerialName("current_page") val currentPage: Int,
        val chapters: List<ChapterInfo>,
    )

    @Serializable
    class ChapterContent(
        private val id: Int,
        @SerialName("chapter_id") private val chapterId: Int,
        private val title: String,
        @SerialName("novel_title") private val novelTitle: String? = null,
        @SerialName("novel_id") private val novelId: String? = null,
        @SerialName("novel_slug") private val novelSlug: String? = null,
        @SerialName("source_id") private val sourceId: String? = null,
        @SerialName("source_name") private val sourceName: String? = null,
        @SerialName("source_slug") private val sourceSlug: String? = null,
        val body: String,
        @SerialName("prev_chapter") private val prevChapter: Int? = null,
        @SerialName("next_chapter") private val nextChapter: Int? = null,
        @SerialName("images_path") val imagesPath: String? = null,
        @SerialName("source_overview_image_url") private val sourceOverviewImageUrl: String? = null,
    )
}
