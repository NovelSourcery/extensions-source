package eu.kanade.tachiyomi.novelextension.en.novelfire

import android.app.Application
import android.content.SharedPreferences
import android.util.Log
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.NovelSource
import eu.kanade.tachiyomi.source.RateLimited
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.lib.chapterutils.checkCloudflare
import keiyoushi.lib.chapterutils.paginatedChapterList
import keiyoushi.lib.chapterutils.shouldReturnExisting
import keiyoushi.network.DEFAULT_CACHE_CONTROL
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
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
import keiyoushi.utils.setNameWithoutNumber
import keiyoushi.utils.toJsonString
import keiyoushi.utils.tryParseDateTime
import kotlinx.coroutines.delay
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.time.format.DateTimeFormatter
import kotlin.time.Duration.Companion.seconds

/**
 * NovelFire novel source - ported from LN Reader plugin
 * @see https://github.com/LNReader/lnreader-plugins novelfire.ts
 * Features: Advanced filters, JSON chapter API, rate limiting detection,
 *           tag caching with include/exclude advanced search
 *
 * NovelFire rebranded to Novel Phoenix (novelphoenix.com) on the same backend - same DOM,
 * same endpoints, only the domain and the novel path segment changed (/book/ -> /novel/).
 * The source `id` is pinned (in build.gradle.kts) to the pre-rebrand value so existing
 * libraries migrate without a source change; absoluteUrl() rewrites any /book/ paths still
 * stored from before the move.
 */
@Source
abstract class NovelFire :
    KeiSource(),
    NovelSource,
    ConfigurableSource,
    RateLimited {

    // NovelFire actively detects and blocks rapid requests server-side (see
    // NovelFireThrottlingError below), so this self-throttle is a real floor, not a formality -
    // it keeps working even if the host app's own rate limiting is missing, disabled, or stripped
    // by a hostile fork.
    override val minimumDelayMillis = 1000L
    override val recommendedDelayMillis = 1500L
    override val recommendedPermits = 2

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(minimumDelayMillis, recommendedPermits)

    override val isNovelSource = true
    private val dateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    // SharedPreferences for tag caching and settings
    private val preferences: SharedPreferences by lazy {
        getPreferences()
    }

    // In-memory tag cache (id -> name)
    private var tagCache: List<TagItem> = emptyList()

    init {
        migrateDeleteLegacyChapterCache()
    }

    // Custom error for rate limiting
    private class NovelFireThrottlingError(message: String = "Novel Fire is rate limiting requests") : Exception(message)

    // Custom error for AJAX not found
    private class NovelFireAjaxNotFound(message: String = "Novel Fire says its Ajax interface is not found") : Exception(message)

    @Serializable
    class TagItem(val id: Int, val name: String)

    @Serializable
    class TagResponse(val status: Int = 0, val data: List<TagItem> = emptyList())

    /**
     * Load cached tags from SharedPreferences into memory.
     */
    private fun loadCachedTags(): List<TagItem> {
        if (tagCache.isNotEmpty()) return tagCache
        val cached = preferences.getString(TAGS_CACHE_KEY, null) ?: return emptyList()
        return try {
            cached.parseAs<List<TagItem>>().also { tagCache = it }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Fetch all tags from the NovelFire AJAX endpoint and cache them.
     * Called lazily on first search that uses tags.
     */
    private suspend fun fetchAndCacheTags(): List<TagItem> = try {
        val response = client.get("$baseUrl/ajax/getTags?term=", headers, Fetch.XHR)
        val tagResponse = response.body.string().parseAs<TagResponse>()
        val tags = tagResponse.data
        if (tags.isNotEmpty()) {
            preferences.edit()
                .putString(TAGS_CACHE_KEY, tags.toJsonString())
                .putLong(TAGS_CACHE_TIME_KEY, System.currentTimeMillis())
                .apply()
            tagCache = tags
        }
        tags
    } catch (e: Exception) {
        emptyList()
    }

    /**
     * Get tags, using cache if available, otherwise fetching from network.
     * Refreshes cache if older than 7 days.
     */
    private suspend fun getTags(): List<TagItem> {
        val cached = loadCachedTags()
        if (cached.isNotEmpty()) {
            val cacheTime = preferences.getLong(TAGS_CACHE_TIME_KEY, 0L)
            val sevenDaysMs = 7L * 24 * 60 * 60 * 1000
            if (System.currentTimeMillis() - cacheTime < sevenDaysMs) {
                return cached
            }
        }
        return fetchAndCacheTags().ifEmpty { cached }
    }

    /**
     * Resolve comma-separated tag names to their numeric IDs.
     * Case-insensitive, partial matching supported.
     */
    private fun resolveTagNames(input: String, tags: List<TagItem>): List<Int> {
        if (input.isBlank()) return emptyList()
        val names = input.split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        return names.mapNotNull { name ->
            // Try exact match first, then prefix match
            tags.find { it.name.lowercase() == name }?.id
                ?: tags.find { it.name.lowercase().startsWith(name) }?.id
        }
    }

    private fun migrateDeleteLegacyChapterCache() {
        if (preferences.getBoolean(LEGACY_CACHE_CLEANED_KEY, false)) return
        val legacyDir = File(Injekt.get<Application>().cacheDir, "novelfire_chapters")
        if (legacyDir.exists()) {
            val deleted = legacyDir.deleteRecursively()
            Log.d(TAG, "migration: deleted legacy chapter cache dir (success=$deleted)")
        }
        preferences.edit().putBoolean(LEGACY_CACHE_CLEANED_KEY, true).apply()
    }

    // Normalize an href (absolute, root-relative or bare-relative) to a leading-slash path so
    // baseUrl + url always joins with a single slash, even when delegated via a mirror base URL.
    private fun String.toNovelPath(): String {
        val httpUrl = toHttpUrlOrNull()
        val path = if (httpUrl != null) {
            httpUrl.encodedPath + (httpUrl.encodedQuery?.let { "?$it" } ?: "")
        } else {
            removePrefix(baseUrl)
        }
        return if (path.startsWith("/")) path else "/$path"
    }

    private fun absoluteUrl(path: String): String {
        // Pass through already-absolute urls (a mirror base or a differing host would otherwise
        // glue into baseUrl, producing a broken host like "novelfire.nethttps://...").
        if (path.startsWith("http://") || path.startsWith("https://")) return path
        // Manga/chapter urls stored before the novelfire.net -> novelphoenix.com rebrand still
        // use the old /book/ prefix; the new site serves the same pages under /novel/.
        val migratedPath = path.trimStart('/').let {
            if (it.startsWith("book/")) "novel/" + it.removePrefix("book/") else it
        }
        return baseUrl.trimEnd('/') + "/" + migratedPath
    }

    // New entries store the bare slug; resolve() reconstructs "/novel/<slug>" for those, while
    // legacy full-path entries (old "/book/..." or "/novel/...") pass through unchanged here and
    // get their book->novel rewrite from absoluteUrl() itself.
    private val mangaPath = SlugPath("/novel/")

    // The rebrand means urls stored before the move still point at /book/ - route WebView/share
    // links through absoluteUrl() too, or they'd 404 on the new domain.
    override fun getMangaUrl(manga: SManga): String = absoluteUrl(mangaPath.resolve(manga.url))

    override fun getChapterUrl(chapter: SChapter): String = absoluteUrl(chapterSitePath(chapter.url))

    /**
     * [SChapter.url] is "<novel slug>/<chapter number>" for /novel/<slug>/chapter-<n>. Chapters stored before
     * that keep their full path, see [keepStoredUrls].
     */
    private fun compactChapterPath(path: String): String {
        val trimmed = (path.toHttpUrlOrNull()?.encodedPath ?: path).trim('/')
        val match = fullChapterPathRegex.matchEntire(trimmed) ?: return path
        return "${match.groupValues[1]}/${match.groupValues[2]}"
    }

    private fun chapterSitePath(stored: String): String {
        val match = compactChapterPathRegex.matchEntire(stored) ?: return stored
        return "/novel/${match.groupValues[1]}/chapter-${match.groupValues[2]}"
    }

    // Reusing the stored url makes the app update existing chapters in place, keeping their history.
    private fun keepStoredUrls(chapters: List<SChapter>, existing: List<SChapter>): List<SChapter> {
        if (existing.isEmpty()) return chapters
        val storedByCompact = existing.associateBy { compactChapterPath(it.url) }
        chapters.forEach { chapter -> storedByCompact[chapter.url]?.let { chapter.url = it.url } }
        return chapters
    }

    override suspend fun fetchPageText(page: Page): String {
        val response = client.get(absoluteUrl(page.url), headers, Fetch.DOCUMENT)
        return parseChapterContent(response)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val path = absoluteUrl(chapterSitePath(chapter.url)).toHttpUrl().encodedPath
        return listOf(Page(0, path))
    }

    private suspend fun fetchNovelList(request: Request): MangasPage {
        val response = client.get(request.url, request.headers, Fetch.DOCUMENT)
        val doc = response.asJsoup()
        checkCloudflare(doc)
        return parseNovelList(doc)
    }

    override suspend fun getPopularMangaList(page: Int): MangasPage = fetchNovelList(buildSearchRequest(page, "", getFilterList()))

    override suspend fun getLatestMangaList(page: Int): MangasPage = fetchNovelList(Request.Builder().url("$baseUrl/search-adv?ctgcon=and&totalchapter=0&ratcon=min&rating=0&status=-1&sort=date&tagcon=and&page=$page").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build())

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage = fetchNovelList(buildSearchRequest(page, query, filters))

    private suspend fun buildSearchRequest(page: Int, query: String, filters: FilterList): Request {
        // If there's a search query, use the simple search endpoint
        if (query.isNotEmpty()) {
            return Request.Builder().url("$baseUrl/search?keyword=${java.net.URLEncoder.encode(query, "UTF-8")}&page=$page").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
        }

        // Use advanced search with filters
        val url = "$baseUrl/search-adv".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())

        // Collect tag inputs to resolve later
        var tagOperator = "and"

        // Apply filters if provided
        filters.forEach { filter ->
            when (filter) {
                is SortFilter -> url.addQueryParameter("sort", filter.toUriPart())

                is StatusFilter -> url.addQueryParameter("status", filter.toUriPart())

                is GenreOperatorFilter -> url.addQueryParameter("ctgcon", filter.toUriPart())

                is GenreFilter -> {
                    val selected = filter.state.filter { it.state }.map { it.value }
                    if (selected.isNotEmpty()) {
                        selected.forEach { genre ->
                            url.addQueryParameter("categories[]", genre)
                        }
                    }
                }

                is LanguageFilter -> {
                    val selected = filter.state.filter { it.state }.map { it.value }
                    if (selected.isNotEmpty()) {
                        selected.forEach { lang ->
                            url.addQueryParameter("country_id[]", lang)
                        }
                    }
                }

                is RatingOperatorFilter -> url.addQueryParameter("ratcon", filter.toUriPart())

                is RatingFilter -> url.addQueryParameter("rating", filter.toUriPart())

                is ChaptersFilter -> url.addQueryParameter("totalchapter", filter.toUriPart())

                is TagOperatorFilter -> tagOperator = filter.toUriPart()

                is TagFilter -> {
                    // Tri-state tags: included = STATE_INCLUDE, excluded = STATE_EXCLUDE
                    val included = filter.state.filter { it.isIncluded() }.map { it.id }
                    val excluded = filter.state.filter { it.isExcluded() }.map { it.id }
                    included.forEach { id ->
                        url.addQueryParameter("tags[]", id.toString())
                    }
                    excluded.forEach { id ->
                        url.addQueryParameter("tags_excluded[]", id.toString())
                    }
                    // If tags cache is empty, fetch tags now for next time
                    if (tagCache.isEmpty()) {
                        fetchAndCacheTags()
                    }
                }

                else -> {}
            }
        }

        // Always add tagcon
        url.addQueryParameter("tagcon", tagOperator)

        // Set defaults if no filters
        if (filters.isEmpty()) {
            url.addQueryParameter("ctgcon", "and")
            url.addQueryParameter("totalchapter", "0")
            url.addQueryParameter("ratcon", "min")
            url.addQueryParameter("rating", "0")
            url.addQueryParameter("status", "-1")
            url.addQueryParameter("sort", "rank-top")
        }

        return Request.Builder().url(url.build()).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    }

    private fun parseNovelList(doc: Document): MangasPage {
        val novels = doc.select(".novel-item").mapNotNull { element ->
            try {
                // Multiple fallbacks for title extraction
                val title = element.selectFirst("a")?.attr("title")?.takeIf { it.isNotBlank() }
                    ?: element.selectFirst(".novel-title")?.text()?.takeIf { it.isNotBlank() }
                    ?: element.selectFirst("h4")?.text()?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null

                val novelUrl = element.selectFirst("a")?.absUrl("href")?.takeIf { it.isNotBlank() }
                    ?: element.selectFirst("a")?.attr("href")?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null

                val coverElement = element.selectFirst(".novel-cover > img")
                val coverUrl = coverElement?.attr("data-src") ?: coverElement?.attr("src")

                SManga.create().apply {
                    this.title = title
                    this.url = mangaPath.slug(novelUrl.toNovelPath())
                    // Default cover fallback
                    thumbnailUrl = when {
                        coverUrl.isNullOrEmpty() -> "$baseUrl/images/no-cover.jpg"
                        coverUrl.startsWith("http") -> coverUrl
                        coverUrl.startsWith("/") -> baseUrl + coverUrl
                        else -> coverUrl
                    }
                }
            } catch (e: Exception) {
                null
            }
        }

        // Check for next page - handles multiple pagination formats
        val hasNextPage = doc.selectFirst(".pagination .page-item:not(.disabled) a[rel=\"next\"]") != null ||
            doc.selectFirst(".pagination li.page-item a.page-link[rel=\"next\"]") != null ||
            doc.selectFirst(".pagination .page-item.active + .page-item:not(.disabled) a") != null ||
            doc.selectFirst("a.page-link[aria-label*=\"Next\"]") != null ||
            doc.selectFirst("nav[aria-label*=\"Pagination\"] a[rel=\"next\"]") != null ||
            doc.selectFirst("nav[role=\"navigation\"] a[rel=\"next\"]") != null

        return MangasPage(novels, hasNextPage)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val path = url.encodedPath.toNovelPath()
        val response = client.get(absoluteUrl(path), headers, Fetch.DOCUMENT, ensureSuccess = false)
        if (!response.isSuccessful) return null
        val doc = response.asJsoup()
        checkCloudflare(doc)
        return mangaDetailsParse(doc).apply { this.url = mangaPath.slug(path) }
    }

    private fun mangaDetailsParse(doc: Document): SManga = SManga.create().apply {
        // Multiple fallbacks for title
        title = doc.selectFirst(".novel-title")?.text()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst(".cover > img")?.attr("alt")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: "No Title Found"

        // Get cover image
        val coverElement = doc.selectFirst(".cover > img")
        val coverUrl = coverElement?.attr("src") ?: coverElement?.attr("data-src")
        // Default cover fallback
        thumbnailUrl = when {
            coverUrl.isNullOrEmpty() -> "$baseUrl/images/no-cover.jpg"
            coverUrl.startsWith("http") -> coverUrl
            coverUrl.startsWith("/") -> baseUrl + coverUrl
            else -> coverUrl
        }

        // Get genres
        genre = doc.select(".categories .property-item")
            .joinToString { it.text() }

        // Get summary
        description = doc.selectFirst(".summary .content")?.let { content ->
            content.select(".expand").remove()
            content.formattedText()
        }

        // Get author
        author = doc.selectFirst(".author .property-item > span")?.text() ?: doc.selectFirst(".author .property-item")?.text() ?: "No Author Found"

        // Get status
        val statusText = doc.selectFirst(".header-stats .ongoing, .header-stats .completed")?.text()?.lowercase()
        status = when {
            statusText?.contains("ongoing") == true -> SManga.Status.ONGOING
            statusText?.contains("completed") == true -> SManga.Status.COMPLETED
            else -> SManga.Status.UNKNOWN
        }
    }

    // JSON response data classes
    @Serializable
    class ChapterAjaxResponse(
        val data: List<ChapterData> = emptyList(),
        val recordsTotal: Int = 0,
        val recordsFiltered: Int = 0,
    )

    @Serializable
    class ChapterData(
        @SerialName("n_sort") val nSort: Int = 0,
        val slug: String = "",
        val title: String = "",
        @SerialName("created_at") val createdAt: String = "",
    )

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        // Manga details and the chapter list both live on the same novel page - fetch it once
        // regardless of which flag(s) are set, rather than issuing the request twice.
        val response = client.get(absoluteUrl(mangaPath.resolve(manga.url)), headers, Fetch.DOCUMENT)
        val doc = response.asJsoup()
        checkCloudflare(doc)

        val updatedManga = if (fetchDetails) mangaDetailsParse(doc) else manga
        val updatedChapters = if (fetchChapters) {
            keepStoredUrls(fetchNovelFireChapterList(doc, response, chapters), chapters)
        } else {
            chapters
        }
        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private suspend fun fetchNovelFireChapterList(doc: Document, response: Response, storedChapters: List<SChapter>): List<SChapter> {
        // Lists stored by versionCode 15 have glued names and numbers ("Ch. 908113 Years1 month ago"); refetch them.
        val existingChapters = storedChapters.takeUnless { list -> list.any { GLUED_NAME_REGEX.matches(it.name) } } ?: emptyList()
        val novelPath = response.request.url.encodedPath.trimStart('/')

        val totalChapters = doc.selectFirst("#gotochapno")?.attr("max")?.toIntOrNull()
            ?: Regex("""A total of (\d+) chapters""").find(doc.text())?.groupValues?.get(1)?.toIntOrNull()
            ?: doc.selectFirst(".header-stats .icon-book-open")?.parent()?.text()
                ?.replace(Regex("[^0-9]"), "")?.toIntOrNull()
            ?: 0

        val existingCount = existingChapters.size
        Log.d(TAG, "fetchMangaUpdate: novelPath=$novelPath existing=$existingCount siteTotal=$totalChapters")

        if (shouldReturnExisting(existingCount, totalChapters)) {
            Log.d(TAG, "fetchMangaUpdate: count unchanged — returning existing chapters immediately")
            return existingChapters
        }

        if (preferences.getBoolean(QUICK_CHAPTER_LIST_KEY, false) && totalChapters > 0) {
            return generateChapterList(novelPath, totalChapters, existingChapters)
        }

        val postId = extractPostId(doc)
        val fetchMethod = preferences.getString(CHAPTER_FETCH_METHOD_KEY, "auto") ?: "auto"
        Log.d(TAG, "fetchMangaUpdate: fetch needed (method=$fetchMethod postId=$postId)")

        return when (fetchMethod) {
            "ajax" -> {
                if (postId != null) {
                    getAllChaptersFromAjax(novelPath, postId).reversed()
                } else {
                    throw Exception("Ajax method selected but post_id not found on page")
                }
            }
            "html" -> paginatedChapterList(
                existingChapters = existingChapters,
                siteTotal = totalChapters,
                assumedPageSize = CHAPTERS_PER_PAGE,
                fetchPage = { page -> fetchSingleHtmlPage(novelPath, page) },
                sortChapters = ::sortByNumber,
            ).reversed()
            else -> {
                // The ajax listing route is gone (404), so auto only uses the paged HTML list.
                paginatedChapterList(
                    existingChapters = existingChapters,
                    siteTotal = totalChapters,
                    assumedPageSize = CHAPTERS_PER_PAGE,
                    fetchPage = { page -> fetchSingleHtmlPage(novelPath, page) },
                    sortChapters = ::sortByNumber,
                ).reversed()
            }
        }
    }

    // Names no longer carry the number, so the default name-based sort cannot order them.
    private fun sortByNumber(chapters: List<SChapter>): List<SChapter> = chapters.sortedBy { it.chapterNumber.takeIf { n -> n >= 0f } ?: Float.MAX_VALUE }

    // Chapter urls are /<novel>/chapter-<n> for n in 1..total, so the list can be built without
    // paging through the site; only already-stored chapters keep their real titles.
    private fun generateChapterList(novelPath: String, total: Int, existingChapters: List<SChapter>): List<SChapter> {
        val existingByUrl = existingChapters.associateBy { compactChapterPath(it.url) }
        return (total downTo 1).map { n ->
            val url = compactChapterPath("/$novelPath/chapter-$n")
            existingByUrl[url] ?: SChapter.create().apply {
                this.url = url
                name = ""
                chapterNumber = n.toFloat()
            }
        }
    }

    private fun extractPostId(doc: Document): String? {
        // Try to extract from report button: report-post_id="2196"
        val reportButton = doc.selectFirst("#novel-report[report-post_id]")
        if (reportButton != null) {
            val postId = reportButton.attr("report-post_id")
            if (postId.isNotEmpty()) return postId
        }

        // Try to extract from script: post_id='2196'
        val scripts = doc.select("script").html()
        val postIdMatch = Regex("""post_id\s*[=:]\s*['"]?(\d+)['"]?""").find(scripts)
        if (postIdMatch != null) {
            return postIdMatch.groupValues[1]
        }

        return null
    }

    private suspend fun getAllChaptersFromAjax(novelPath: String, postId: String): List<SChapter> {
        val timestamp = System.currentTimeMillis()
        val ajaxUrl = "$baseUrl/listChapterDataAjax".toHttpUrl().newBuilder()
            .addQueryParameter("post_id", postId)
            .addQueryParameter("draw", "1")
            .addQueryParameter("columns[0][data]", "title")
            .addQueryParameter("columns[0][name]", "")
            .addQueryParameter("columns[0][searchable]", "true")
            .addQueryParameter("columns[0][orderable]", "false")
            .addQueryParameter("columns[0][search][value]", "")
            .addQueryParameter("columns[0][search][regex]", "false")
            .addQueryParameter("columns[1][data]", "created_at")
            .addQueryParameter("columns[1][name]", "")
            .addQueryParameter("columns[1][searchable]", "true")
            .addQueryParameter("columns[1][orderable]", "true")
            .addQueryParameter("columns[1][search][value]", "")
            .addQueryParameter("columns[1][search][regex]", "false")
            .addQueryParameter("columns[2][data]", "n_sort")
            .addQueryParameter("columns[2][name]", "")
            .addQueryParameter("columns[2][searchable]", "false")
            .addQueryParameter("columns[2][orderable]", "true")
            .addQueryParameter("columns[2][search][value]", "")
            .addQueryParameter("columns[2][search][regex]", "false")
            .addQueryParameter("order[0][column]", "2")
            .addQueryParameter("order[0][dir]", "asc")
            .addQueryParameter("start", "0")
            .addQueryParameter("length", "-1")
            .addQueryParameter("search[value]", "")
            .addQueryParameter("search[regex]", "false")
            .addQueryParameter("_", timestamp.toString())
            .build()

        val response = client.get(ajaxUrl.toString(), headers, Fetch.XHR)
        val responseBody = response.body.string()

        // Check for rate limiting
        if (responseBody.contains("You are being rate limited")) {
            throw NovelFireThrottlingError()
        }

        // Check for Ajax not found
        if (responseBody.contains("Ajax Interface is not found")) {
            throw NovelFireAjaxNotFound()
        }

        val ajaxResponse = responseBody.parseAs<ChapterAjaxResponse>()
        Log.d(TAG, "ajax fetch: received ${ajaxResponse.data.size} chapters (recordsTotal=${ajaxResponse.recordsTotal})")

        // Build chapter URLs using the novel path and slug
        // Format: /novel/novel-name/chapter-number
        return ajaxResponse.data.mapIndexed { index, chapter ->
            SChapter.create().apply {
                chapterNumber = chapter.nSort.toFloat()
                setNameWithoutNumber(chapter.title)
                // Use chapter-number format as slug often leads to 404s
                url = compactChapterPath("/$novelPath/chapter-${chapter.nSort}")
                dateUpload = 0L
            }
        }.sortedBy { it.chapterNumber } // Sort chapters by number ascending
    }

    /** Fetches and parses a single chapter-list page. Returns chapters (unsorted) and whether a next page exists. */
    private suspend fun fetchSingleHtmlPage(novelPath: String, page: Int): Pair<List<SChapter>, Boolean> {
        val pageUrl = "$baseUrl/$novelPath/chapters?page=$page"
        Log.d(TAG, "html fetch: GET $pageUrl")
        // Long chapter lists hit the site's 429 limit after about a dozen pages; wait it out.
        var response = client.get(pageUrl, headers, Fetch.DOCUMENT, ensureSuccess = false)
        var attempt = 0
        while (response.code == 429 && attempt < MAX_RATE_LIMIT_RETRIES) {
            val wait = response.header("Retry-After")?.toLongOrNull() ?: RATE_LIMIT_WAIT_SECONDS
            response.close()
            delay(wait.coerceAtMost(30).seconds)
            response = client.get(pageUrl, headers, Fetch.DOCUMENT, ensureSuccess = false)
            attempt++
        }
        if (!response.isSuccessful) {
            response.close()
            throw Exception("HTTP error ${response.code}")
        }
        val body = response.body.string()
        if (body.contains("You are being rate limited")) throw NovelFireThrottlingError()
        val doc = Jsoup.parse(body)
        checkCloudflare(doc)
        val chapters = doc.select(".chapter-list li").mapNotNull { element ->
            val linkElement = element.selectFirst("a") ?: return@mapNotNull null
            val chapterNo = linkElement.selectFirst(".chapter-no")?.text()
            val chapterTitle = linkElement.selectFirst(".chapter-title")?.text()
            // The anchor's children have no whitespace between them, so text() glues the
            // number, title and relative date into one string ("Ch. 908113 Years1 month ago").
            val chapterName = linkElement.attr("title").ifEmpty { chapterTitle?.ifBlank { null } ?: chapterNo ?: linkElement.text() }
            val chapterUrl = linkElement.absUrl("href").ifEmpty { linkElement.attr("href") }
            val chapterDate: Long = dateFormat.tryParseDateTime(
                linkElement.selectFirst(".chapter-update[datetime]")?.attr("datetime"),
            )
            chapterUrl.takeIf { it.isNotEmpty() }?.let {
                SChapter.create().apply {
                    chapterNo?.let { no -> CHAPTER_NO_REGEX.find(no)?.value?.toFloatOrNull() }?.let { n -> chapterNumber = n }
                    setNameWithoutNumber(chapterName)
                    url = compactChapterPath(it.toNovelPath())
                    dateUpload = chapterDate
                }
            }
        }
        // The chapter-range pager has no rel="next"; its "next" arrow is aria-disabled on the last page.
        val hasNextPage = doc.selectFirst("a[rel=\"next\"], .chapter-range-pager a[aria-label^=Next]:not([aria-disabled=true])") != null
        Log.d(TAG, "html fetch: page $page parsed ${chapters.size} chapters (hasNext=$hasNextPage)")
        return Pair(chapters, hasNextPage)
    }

    private fun parseChapterContent(response: Response): String {
        val doc = response.asJsoup()
        checkCloudflare(doc)

        // Remove bloat elements
        doc.select(".box-ads, .box-notification").remove()

        // Remove elements starting with 'nf' (NovelFire specific)
        doc.select("*").forEach { element ->
            val tagName = element.tagName()
            if (tagName.startsWith("nf", ignoreCase = true)) {
                element.remove()
            }
        }

        // Get chapter content
        val content = doc.selectFirst("#content")?.html()

        return content ?: ""
    }

    override fun getFilterList(data: JsonElement?): FilterList {
        val cachedTags = loadCachedTags()
        val tagList = cachedTags.sortedBy { it.name.lowercase() }.map { TagTriState(it.name, it.id) }
        val tagNote = if (cachedTags.isEmpty()) {
            "Tags will be fetched on first search with tags"
        } else {
            "${cachedTags.size} tags cached"
        }
        return FilterList(
            SortFilter(),
            StatusFilter(),
            GenreOperatorFilter(),
            GenreFilter(),
            LanguageFilter(),
            RatingOperatorFilter(),
            RatingFilter(),
            ChaptersFilter(),
            Filter.Separator(),
            Filter.Header("Tags ($tagNote)"),
            TagOperatorFilter(),
            if (tagList.isNotEmpty()) TagFilter(tagList) else TagFilter(emptyList()),
        )
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = CHAPTER_FETCH_METHOD_KEY
            title = "Chapter Fetch Method"
            summary = "%s"
            entries = arrayOf("Auto (HTML → Ajax fallback)", "Ajax only", "HTML only")
            entryValues = arrayOf("auto", "ajax", "html")
            setDefaultValue("auto")
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = QUICK_CHAPTER_LIST_KEY
            title = "Quick chapter list"
            summary = "Generate the chapter list from the chapter count instead of fetching every chapter page. New chapters get generic titles (\"Chapter N\")."
            setDefaultValue(false)
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = CLEAR_TAG_CACHE_KEY
            title = "Clear Tag Cache"
            summary = "Toggle this to clear the cached tag list (${loadCachedTags().size} tags). Tags will be re-fetched on next search."
            setDefaultValue(false)
            setOnPreferenceChangeListener { _, _ ->
                preferences.edit()
                    .remove(TAGS_CACHE_KEY)
                    .remove(TAGS_CACHE_TIME_KEY)
                    .apply()
                tagCache = emptyList()
                true
            }
        }.also(screen::addPreference)
    }

    // Filter Classes
    private class SortFilter :
        Filter.Select<String>(
            "Sort Results By",
            arrayOf(
                "Rank (Top)",
                "Rating Score (Top)",
                "Review Count (Most)",
                "Comment Count (Most)",
                "Bookmark Count (Most)",
                "Today Views (Most)",
                "Monthly Views (Most)",
                "Total Views (Most)",
                "Title (A>Z)",
                "Title (Z>A)",
                "Last Updated (Newest)",
                "Chapter Count (Most)",
            ),
        ) {
        fun toUriPart(): String = when (state) {
            0 -> "rank-top"
            1 -> "rating-score-top"
            2 -> "review"
            3 -> "comment"
            4 -> "bookmark"
            5 -> "today-view"
            6 -> "monthly-view"
            7 -> "total-view"
            8 -> "abc"
            9 -> "cba"
            10 -> "date"
            11 -> "chapter-count-most"
            else -> "rank-top"
        }
    }

    private class StatusFilter :
        Filter.Select<String>(
            "Translation Status",
            arrayOf("All", "Completed", "Ongoing"),
        ) {
        fun toUriPart(): String = when (state) {
            0 -> "-1"
            1 -> "1"
            2 -> "0"
            else -> "-1"
        }
    }

    private class GenreOperatorFilter :
        Filter.Select<String>(
            "Genres (And/Or/Exclude)",
            arrayOf("AND", "OR", "EXCLUDE"),
        ) {
        fun toUriPart(): String = when (state) {
            0 -> "and"
            1 -> "or"
            2 -> "exclude"
            else -> "and"
        }
    }

    private class GenreFilter :
        Filter.Group<GenreCheckBox>(
            "Genres",
            listOf(
                GenreCheckBox("Action", "3"),
                GenreCheckBox("Adult", "28"),
                GenreCheckBox("Adventure", "4"),
                GenreCheckBox("Anime", "46"),
                GenreCheckBox("Arts", "47"),
                GenreCheckBox("Comedy", "5"),
                GenreCheckBox("Drama", "24"),
                GenreCheckBox("Eastern", "44"),
                GenreCheckBox("Ecchi", "26"),
                GenreCheckBox("Fan-fiction", "48"),
                GenreCheckBox("Fantasy", "6"),
                GenreCheckBox("Game", "19"),
                GenreCheckBox("Gender Bender", "25"),
                GenreCheckBox("Harem", "7"),
                GenreCheckBox("Historical", "12"),
                GenreCheckBox("Horror", "37"),
                GenreCheckBox("Isekai", "49"),
                GenreCheckBox("Josei", "2"),
                GenreCheckBox("Lgbt+", "45"),
                GenreCheckBox("Magic", "50"),
                GenreCheckBox("Magical Realism", "51"),
                GenreCheckBox("Manhua", "52"),
                GenreCheckBox("Martial Arts", "15"),
                GenreCheckBox("Mature", "8"),
                GenreCheckBox("Mecha", "34"),
                GenreCheckBox("Military", "53"),
                GenreCheckBox("Modern Life", "54"),
                GenreCheckBox("Movies", "55"),
                GenreCheckBox("Mystery", "16"),
                GenreCheckBox("Other", "64"),
                GenreCheckBox("Psychological", "9"),
                GenreCheckBox("Realistic Fiction", "56"),
                GenreCheckBox("Reincarnation", "43"),
                GenreCheckBox("Romance", "1"),
                GenreCheckBox("School Life", "21"),
                GenreCheckBox("Sci-fi", "20"),
                GenreCheckBox("Seinen", "10"),
                GenreCheckBox("Shoujo", "38"),
                GenreCheckBox("Shoujo Ai", "57"),
                GenreCheckBox("Shounen", "17"),
                GenreCheckBox("Shounen Ai", "39"),
                GenreCheckBox("Slice of Life", "13"),
                GenreCheckBox("Smut", "29"),
                GenreCheckBox("Sports", "42"),
                GenreCheckBox("Supernatural", "18"),
                GenreCheckBox("System", "58"),
                GenreCheckBox("Tragedy", "32"),
                GenreCheckBox("Urban", "63"),
                GenreCheckBox("Urban Life", "59"),
                GenreCheckBox("Video Games", "60"),
                GenreCheckBox("War", "61"),
                GenreCheckBox("Wuxia", "31"),
                GenreCheckBox("Xianxia", "23"),
                GenreCheckBox("Xuanhuan", "22"),
                GenreCheckBox("Yaoi", "14"),
                GenreCheckBox("Yuri", "62"),
            ),
        )
    private class GenreCheckBox(name: String, val value: String) : Filter.CheckBox(name)

    private class LanguageFilter :
        Filter.Group<LanguageCheckBox>(
            "Language",
            listOf(
                LanguageCheckBox("Chinese", "1"),
                LanguageCheckBox("Korean", "2"),
                LanguageCheckBox("Japanese", "3"),
                LanguageCheckBox("English", "4"),
            ),
        )
    private class LanguageCheckBox(name: String, val value: String) : Filter.CheckBox(name)

    private class RatingOperatorFilter :
        Filter.Select<String>(
            "Rating (Min/Max)",
            arrayOf("Min", "Max"),
        ) {
        fun toUriPart(): String = when (state) {
            0 -> "min"
            1 -> "max"
            else -> "min"
        }
    }

    private class RatingFilter :
        Filter.Select<String>(
            "Rating",
            arrayOf("All", "1", "2", "3", "4", "5"),
        ) {
        fun toUriPart(): String = when (state) {
            0 -> "0"
            1 -> "1"
            2 -> "2"
            3 -> "3"
            4 -> "4"
            5 -> "5"
            else -> "0"
        }
    }

    private class ChaptersFilter :
        Filter.Select<String>(
            "Chapters",
            arrayOf(
                "All",
                "<50",
                "50-100",
                "100-200",
                "200-500",
                "500-1000",
                ">1000",
            ),
        ) {
        fun toUriPart(): String = when (state) {
            0 -> "0"
            1 -> "1,49"
            2 -> "50,100"
            3 -> "100,200"
            4 -> "200,500"
            5 -> "500,1000"
            6 -> "1001,1000000"
            else -> "0"
        }
    }

    // Tag filters for include/exclude advanced search (tri-state: include/exclude/ignore)
    private class TagOperatorFilter :
        Filter.Select<String>(
            "Tag Mode (for included tags)",
            arrayOf("AND (match all)", "OR (match any)"),
        ) {
        fun toUriPart(): String = if (state == 1) "or" else "and"
    }

    private class TagTriState(name: String, val id: Int) : Filter.TriState(name)

    private class TagFilter(tags: List<TagTriState>) : Filter.Group<TagTriState>("Tags", tags)

    companion object {
        private val fullChapterPathRegex = Regex("""(?:novel|book)/([^/]+)/chapter-(\d+)""")
        private val compactChapterPathRegex = Regex("""([^/]+)/(\d+)""")
        private const val TAG = "NovelFire"
        private const val CHAPTERS_PER_PAGE = 100
        private const val MAX_RATE_LIMIT_RETRIES = 3
        private const val RATE_LIMIT_WAIT_SECONDS = 5L
        private val CHAPTER_NO_REGEX = Regex("""\d+(?:\.\d+)?""")
        private val GLUED_NAME_REGEX = Regex("""Ch\. \d.* ago""")
        private const val TAGS_CACHE_KEY = "novelfire_tags_cache"
        private const val TAGS_CACHE_TIME_KEY = "novelfire_tags_cache_time"
        private const val CLEAR_TAG_CACHE_KEY = "novelfire_clear_tag_cache"
        private const val CHAPTER_FETCH_METHOD_KEY = "novelfire_chapter_fetch_method"
        private const val QUICK_CHAPTER_LIST_KEY = "novelfire_quick_chapter_list"
        private const val LEGACY_CACHE_CLEANED_KEY = "novelfire_legacy_cache_cleaned"
    }
}
