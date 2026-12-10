package eu.kanade.tachiyomi.novelextension.en.ranobes

import android.content.SharedPreferences
import android.util.Log
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.NovelSource
import eu.kanade.tachiyomi.source.RateLimited
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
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
import keiyoushi.utils.getPreferencesLazy
import kotlinx.serialization.json.JsonElement
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.URLEncoder

@Source
abstract class Ranobes :
    KeiSource(),
    NovelSource,
    ConfigurableSource,
    RateLimited {

    // The chapter-list pagination loop below hits /chapters/<id>/page/N/ back-to-back for every
    // page of a long novel, and the site starts serving empty pages back once it decides that's
    // too fast - keep this floor even if the host app's own limiter is missing or disabled.
    override val minimumDelayMillis = 700L
    override val recommendedDelayMillis = 1000L
    override val recommendedPermits = 1

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(minimumDelayMillis, recommendedPermits)
        .addInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if ((response.code == 403 || response.code == 503) && response.header("Server") == "ddos-guard") {
                response.close()
                throw IOException("Blocked by site protection, open in WebView")
            }
            response
        }

    private val preferences: SharedPreferences by getPreferencesLazy()

    /**
     * Whether to reverse the chapter list (show oldest first).
     * Default is false (newest first).
     */
    private val reverseChapterList: Boolean
        get() = preferences.getBoolean(PREF_REVERSE_CHAPTERS, false)

    override val supportsLatest = true

    private var dleHash: String? = null

    /**
     * The site's novel detail URL shape, as `/novels/<id>-<slug>.html`. [SManga.url] is stored
     * as the bare slug (see [SlugPath]); a stored value starting with "/" is a pre-existing
     * full-path entry from before this source adopted slug storage, and is resolved unchanged
     * regardless of this template.
     */
    protected open val mangaPathTemplate: SlugPath = SlugPath("/novels/", ".html")

    // ======================== Popular ========================

    protected open fun buildPopularMangaRequest(page: Int): Request = if (page == 1) {
        Request.Builder().url("$baseUrl/ranking/").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    } else {
        val formBody = FormBody.Builder()
            .add("cstart", page.toString())
            .add("ajax", "true")
            .build()
        Request.Builder().url("$baseUrl/ranking/").headers(headers).post(formBody).build()
    }

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val response = client.newCall(buildPopularMangaRequest(page)).execute()
        val document = response.asJsoup()

        val novels = document.select("article.rank-story").mapNotNull { article ->
            val link = article.selectFirst("h2.title a") ?: return@mapNotNull null
            SManga.create().apply {
                url = mangaPathTemplate.slug(link.attr("href").removePrefix(baseUrl))
                title = link.text()

                thumbnailUrl = article.selectFirst("figure img")?.attr("src")?.let {
                    if (it.startsWith("http")) it else baseUrl + it
                }

                description = article.selectFirst("div.moreless__short")?.text()

                genre = article.select("div.rank-story-genre a").joinToString {
                    it.text()
                }
            }
        }

        val hasNextPage = document.select("div.pages a").isNotEmpty()

        return MangasPage(novels, hasNextPage)
    }
    // ======================== Latest ========================

    protected open fun buildLatestUpdatesRequest(page: Int): Request = Request.Builder().url("$baseUrl/updates/page/$page/").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()

    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val latestRequest = buildLatestUpdatesRequest(page)
        val response = client.get(latestRequest.url, latestRequest.headers, Fetch.DOCUMENT)
        val document = response.asJsoup()

        val novels = document.select("div.block.story_line.story_line-img").mapNotNull { block ->
            val link = block.selectFirst("a") ?: return@mapNotNull null

            SManga.create().apply {
                val href = link.attr("href")
                // e.g., /cultivation-being-immortal-1206585/3089467.html -> /novels/1206585-cultivation-being-immortal.html
                val match = Regex("""(/[^/]+-(\d+)/\d+\.html)""").find(href)
                val resolvedHref = if (match != null) {
                    val novelSlug = href.split("/")[1].substringBeforeLast("-")
                    val novelId = match.groupValues[2]
                    "/novels/$novelId-$novelSlug.html"
                } else {
                    href
                }
                url = mangaPathTemplate.slug(resolvedHref)
                title = block.selectFirst("h3.title")?.text() ?: ""

                thumbnailUrl = block.selectFirst("i.image.cover")?.attr("style")?.let {
                    extractBackgroundUrl(it)
                }
            }
        }.distinctBy { it.url }

        val hasNextPage = document.selectFirst("div.pages a:contains(${response.request.url.toString().substringAfter("page/").substringBefore("/").toIntOrNull()?.plus(1) ?: 2})") != null

        return MangasPage(novels, hasNextPage)
    }
    // ======================== Search ========================

    protected open fun buildSearchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        var genreId: String? = null
        var statusId: String? = null
        var sortBy: String? = null

        filters.forEach { filter ->
            when (filter) {
                is GenreFilter -> genreId = filter.getSelectedValue()
                is StatusFilter -> statusId = filter.getSelectedValue()
                is SortFilter -> sortBy = filter.getSelectedValue()
                else -> {}
            }
        }

        // Genre filter - uses /tags/genre/ format
        if (!genreId.isNullOrEmpty()) {
            val sortPath = when (sortBy) {
                "views" -> ""
                "rating" -> "rating/"
                "dateDesc" -> "d/"
                "dateAsc" -> "o/"
                else -> ""
            }
            return Request.Builder().url("$baseUrl/tags/genre/$genreId/${if (page > 1) "page/$page/" else ""}").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
        }

        // Status filter (Browse page)
        if (!statusId.isNullOrEmpty()) {
            return Request.Builder().url("$baseUrl/novels/$statusId${if (page > 1) "page/$page/" else ""}").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
        }

        if (query.isNotBlank()) {
            val url = if (page == 1) {
                "$baseUrl/search/${URLEncoder.encode(query, "UTF-8")}/"
            } else {
                "$baseUrl/search/${URLEncoder.encode(query, "UTF-8")}/page/$page/"
            }
            return Request.Builder().url(url).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
        }

        // Default to popular
        return buildPopularMangaRequest(page)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val request = buildSearchMangaRequest(page, query, filters)
        val requestUrl = request.url.toString()
        val response = client.newCall(request).execute()

        // Genre browse pages have similar structure to search
        if (requestUrl.contains("/genres/")) {
            return parseGenrePage(response)
        }

        val document = response.asJsoup()

        val novels = document.select("article.block.story.shortstory").mapNotNull { article ->
            val link = article.selectFirst("h2.title a") ?: return@mapNotNull null
            SManga.create().apply {
                url = mangaPathTemplate.slug(link.attr("href").removePrefix(baseUrl))
                title = link.text()

                thumbnailUrl = article.selectFirst("figure.cover")?.attr("style")?.let {
                    extractBackgroundUrl(it)
                }

                description = article.selectFirst("div.cont-in > div")?.text()

                genre = article.selectFirst("div.r-rate div.grey")?.text()

                // Status from link
                val statusLink = article.selectFirst("a[title*=translated]")?.text()?.lowercase() ?: ""
                status = when {
                    statusLink.contains("completed") -> SManga.Status.COMPLETED
                    statusLink.contains("ongoing") -> SManga.Status.ONGOING
                    else -> SManga.Status.UNKNOWN
                }
            }
        }

        val hasNextPage = document.select("div.pages a").any {
            it.text().toIntOrNull()?.let { num ->
                num > (requestUrl.substringAfter("page/").substringBefore("/").toIntOrNull() ?: 1)
            } ?: false
        }

        return MangasPage(novels, hasNextPage)
    }

    private fun parseGenrePage(response: Response): MangasPage {
        val document = response.asJsoup()

        val novels = document.select("article.block.story.shortstory, article.rank-story").mapNotNull { article ->
            val link = article.selectFirst("h2.title a") ?: return@mapNotNull null

            SManga.create().apply {
                url = mangaPathTemplate.slug(link.attr("href").removePrefix(baseUrl))
                title = link.text()

                thumbnailUrl = article.selectFirst("figure img, figure.cover")?.let {
                    it.attr("src").ifEmpty { extractBackgroundUrl(it.attr("style") ?: "") }
                }?.let { if (it.startsWith("http")) it else baseUrl + it }

                description = article.selectFirst("div.moreless__short")?.text()

                genre = article.select("div.rank-story-genre a, .genre a").joinToString {
                    it.text()
                }
            }
        }

        val hasNextPage = document.select("div.pages a").isNotEmpty()
        return MangasPage(novels, hasNextPage)
    }
    // ======================== Details ========================

    protected open fun buildMangaDetailsRequest(manga: SManga): Request = Request.Builder().url(mangaPathTemplate.absolute(baseUrl, manga.url)).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val updatedManga = if (fetchDetails) {
            val mangaDetailsRequest = buildMangaDetailsRequest(manga)
            val response = client.get(mangaDetailsRequest.url, mangaDetailsRequest.headers, Fetch.DOCUMENT)
            parseMangaDetails(response)
        } else {
            manga
        }

        val updatedChapters = if (fetchChapters) fetchAllChapters(manga, chapters) else chapters

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private fun parseMangaDetails(response: Response): SManga {
        val document = response.asJsoup()

        return SManga.create().apply {
            // Title
            title = document.selectFirst("h1.title")?.ownText() ?: ""

            // Cover
            thumbnailUrl = document.selectFirst("div.poster img")?.attr("src")?.let {
                if (it.startsWith("http")) it else baseUrl + it
            }

            // Author
            author = document.selectFirst("li:contains(Authors) span.tag_list a")?.text()

            // Status
            val statusCoo = document.selectFirst("li:contains(Status in COO) a")?.text()?.lowercase() ?: ""
            val statusTrans = document.selectFirst("li:contains(Translation) a")?.text()?.lowercase() ?: ""
            status = when {
                statusTrans.contains("completed") -> SManga.Status.COMPLETED
                statusCoo.contains("completed") && statusTrans.contains("ongoing") -> SManga.Status.ONGOING
                statusTrans.contains("ongoing") -> SManga.Status.ONGOING
                else -> SManga.Status.UNKNOWN
            }

            // Genres - combine genres, events, and tags
            val genres = mutableListOf<String>()
            document.select("#mc-fs-genre .links a").forEach { genres.add(it.text()) }
            document.select("#mc-fs-keyw .links a").take(10).forEach { genres.add(it.text()) }
            genre = genres.distinct().joinToString()

            // Description
            description = buildString {
                document.selectFirst("div.moreless__full")?.text()?.let {
                    append(it.replace("Collapse", "").trim())
                } ?: document.selectFirst("div.moreless__short")?.text()?.let {
                    append(it.replace("Read more", "").trim())
                }

                document.selectFirst("h1.title span.subtitle")?.text()?.let {
                    if (it.isNotBlank()) {
                        append("\n\nAlternative: $it")
                    }
                }

                document.selectFirst("li:contains(Year) span")?.text()?.let {
                    append("\n\nYear: $it")
                }
                document.selectFirst("li:contains(Language) span a")?.text()?.let {
                    append("\nOriginal Language: $it")
                }
                document.selectFirst("li:contains(In original) a")?.text()?.let {
                    append("\nOriginal Chapters: $it")
                }
                document.selectFirst("li:contains(Translated) span.grey")?.text()?.let {
                    append("\nTranslated: $it")
                }
            }
        }
    }
    // ======================== Chapters ========================

    private fun buildChapterListRequest(manga: SManga): Request {
        val novelId = mangaPathTemplate.resolve(manga.url).substringAfter("/novels/").substringBefore("-")
        return Request.Builder().url("$baseUrl/chapters/$novelId/").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    }

    private suspend fun fetchAllChapters(manga: SManga, existingChapters: List<SChapter>): List<SChapter> {
        val allChapters = mutableListOf<SChapter>()
        var currentPage = 1
        val chapterListRequest = buildChapterListRequest(manga)
        var document = client.get(chapterListRequest.url, chapterListRequest.headers, Fetch.DOCUMENT).asJsoup()

        val baseChapterUrl = buildChapterListRequest(manga).url.toString()
            .substringBefore("/page/")
            .trimEnd('/')

        // pages_count only appears in window.__DATA__ on page 1 - derive the bound once and never
        // let a later page shrink it.
        val firstPageData = extractWindowData(document)
        val maxPage = firstPageData?.get("pages_count")?.toString()?.toIntOrNull()
            ?: document.select("select option").mapNotNull { it.attr("value").toIntOrNull() }.maxOrNull()
            ?: 1

        while (true) {
            val chapters = parseChaptersFromDocument(document)
            if (chapters.isEmpty()) {
                Log.w(TAG, "fetchAllChapters: page $currentPage/$maxPage returned no chapters (likely rate-limited/blocked) - keeping previous chapter list")
                return existingChapters.ifEmpty { allChapters.reorder() }
            }
            allChapters.addAll(chapters)

            if (currentPage >= maxPage) break

            currentPage++
            val nextUrl = "$baseChapterUrl/page/$currentPage/"
            val nextResponse = client.get(nextUrl, headers, Fetch.DOCUMENT)
            document = nextResponse.asJsoup()
        }

        return allChapters.reorder()
    }

    // Each /chapters/<id>/page/N/ lists its chapters newest-first, and pages are fetched in
    // ascending page order, so the collected list is already newest-first overall - only flip it
    // when the user prefers oldest-first.
    private fun List<SChapter>.reorder(): List<SChapter> = if (reverseChapterList) this.reversed() else this

    /**
     * Extract window.__DATA__ JSON from the page
     */
    private fun extractWindowData(document: org.jsoup.nodes.Document): Map<String, Any>? {
        val dataScript = document.selectFirst("script#chapters-data")?.data()?.takeIf { it.isNotBlank() }
        val script = document.select("script").find { it.data().contains("window.__DATA__") }
        if (dataScript == null && script == null) return null

        val jsonStr = dataScript ?: run {
            val scriptContent = script!!.data()

            // Pattern 1: window.__DATA__ = {...};
            val match1 = Regex("""window\.__DATA__\s*=\s*(\{.+\});""", RegexOption.DOT_MATCHES_ALL)
                .find(scriptContent)
            if (match1 != null) return@run match1.groupValues[1]

            // Pattern 2: window.__DATA__ = {...} (no semicolon)
            val match2 = Regex("""window\.__DATA__\s*=\s*(\{.+\})""", RegexOption.DOT_MATCHES_ALL)
                .find(scriptContent)
            if (match2 != null) return@run match2.groupValues[1]

            null
        } ?: return null

        return try {
            org.json.JSONObject(jsonStr).let { json ->
                json.keys().asSequence().associateWith { key -> json.get(key) }
            }
        } catch (e: Exception) {
            android.util.Log.e("Ranobes", "Failed to parse window.__DATA__ JSON", e)
            null
        }
    }

    private fun parseChaptersFromDocument(document: org.jsoup.nodes.Document): List<SChapter> {
        val jsonData = extractWindowData(document)
        if (jsonData != null) {
            val chaptersJson = jsonData["chapters"]
            if (chaptersJson is org.json.JSONArray && chaptersJson.length() > 0) {
                return (0 until chaptersJson.length()).mapNotNull { i ->
                    try {
                        val chapterObj = chaptersJson.getJSONObject(i)
                        SChapter.create().apply {
                            url = (
                                chapterObj.optString("link", "")
                                    .ifEmpty { chapterObj.optString("url", "") }
                                    .ifEmpty { chapterObj.optString("href", "") }
                                )
                                .removePrefix(baseUrl)

                            if (url.isEmpty()) return@mapNotNull null

                            name = chapterObj.optString("title", "")
                                .ifEmpty { chapterObj.optString("name", "") }
                                .ifEmpty { chapterObj.optString("chapter_title", "") }
                                .ifEmpty { "Chapter" }

                            val dateStr = chapterObj.optString("date", "")
                                .ifEmpty { chapterObj.optString("created_at", "") }
                                .ifEmpty { chapterObj.optString("published_at", "") }
                            dateUpload = if (dateStr.isNotEmpty()) {
                                try {
                                    java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ENGLISH)
                                        .parse(dateStr)?.time ?: 0L
                                } catch (e: Exception) {
                                    try {
                                        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ENGLISH)
                                            .parse(dateStr)?.time ?: 0L
                                    } catch (e: Exception) {
                                        0L
                                    }
                                }
                            } else {
                                parseRelativeDate(
                                    chapterObj.optString("showDate", "")
                                        .ifEmpty { chapterObj.optString("date_formatted", "") },
                                )
                            }

                            val numMatch = Regex("""Chapter\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE).find(name)
                            chapterNumber = numMatch?.groupValues?.getOrNull(1)?.toFloatOrNull()
                                ?: chapterObj.optDouble("chapter_number", 0.0).toFloat()
                                    .let { if (it == 0f) chapterObj.optInt("num", 0).toFloat() else it }
                        }
                    } catch (e: Exception) {
                        null
                    }
                }
            }
        }

        return document.select("div.cat_block.cat_line a").map { link ->
            SChapter.create().apply {
                url = link.attr("href").removePrefix(baseUrl)
                name = link.selectFirst("h6.title")?.text() ?: link.attr("title")

                val numMatch = Regex("""Chapter\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE).find(name)
                chapterNumber = numMatch?.groupValues?.getOrNull(1)?.toFloatOrNull() ?: 0f

                val dateText = link.selectFirst("small span.comment-count")?.text() ?: ""
                dateUpload = parseRelativeDate(dateText)
            }
        }
    }

    override fun getMangaUrl(manga: SManga): String = mangaPathTemplate.absolute(baseUrl, manga.url)

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val response = client.get(url, headers, Fetch.DOCUMENT, ensureSuccess = false)
        if (!response.isSuccessful) return null
        return parseMangaDetails(response).apply { this.url = mangaPathTemplate.slug(url.encodedPath) }
    }

    // ======================== Pages ========================

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapter.url))
    // ======================== Page Text (Novel) ========================

    override suspend fun fetchPageText(page: Page): String {
        val pageUrl = if (page.url.startsWith("http")) page.url else baseUrl + page.url
        val response = client.get(pageUrl, headers, Fetch.DOCUMENT)
        val document = response.asJsoup()

        return buildString {
            val chapterTitle = document.selectFirst("h1.h4.title")?.ownText()
            if (!chapterTitle.isNullOrEmpty()) {
                append("<h2>$chapterTitle</h2>\n")
            }

            val textDiv = document.selectFirst("div.text#arrticle")
            textDiv?.children()?.forEach { element ->
                when (element.tagName()) {
                    "p" -> {
                        val text = element.text()
                        if (!text.isNullOrEmpty()) {
                            append("<p>$text</p>\n")
                        }
                    }

                    "br" -> append("<br>\n")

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
        Filter.Header("Note: Text search overrides filters"),
        Filter.Separator(),
        GenreFilter(),
        StatusFilter(),
        SortFilter(),
    )

    class GenreFilter : Filter.Select<String>("Genre", genres.map { it.first }.toTypedArray()) {
        fun getSelectedValue(): String? = if (state > 0) genres[state].second else null
    }

    class StatusFilter : Filter.Select<String>("Status", statusOptions.map { it.first }.toTypedArray()) {
        fun getSelectedValue(): String? = if (state > 0) statusOptions[state].second else null
    }

    class SortFilter : Filter.Select<String>("Sort By", sortOptions.map { it.first }.toTypedArray()) {
        fun getSelectedValue(): String? = if (state > 0) sortOptions[state].second else "views"
    }

    companion object {
        private val genres = listOf(
            Pair("All", ""),
            Pair("Action", "Action"),
            Pair("Adult", "Adult"),
            Pair("Adventure", "Adventure"),
            Pair("Comedy", "Comedy"),
            Pair("Drama", "Drama"),
            Pair("Ecchi", "Ecchi"),
            Pair("Fantasy", "Fantasy"),
            Pair("Gender Bender", "Gender-Bender"),
            Pair("Harem", "Harem"),
            Pair("Historical", "Historical"),
            Pair("Horror", "Horror"),
            Pair("Josei", "Josei"),
            Pair("Martial Arts", "Martial-Arts"),
            Pair("Mature", "Mature"),
            Pair("Mecha", "Mecha"),
            Pair("Mystery", "Mystery"),
            Pair("Psychological", "Psychological"),
            Pair("Romance", "Romance"),
            Pair("School Life", "School-Life"),
            Pair("Sci-fi", "Sci-fi"),
            Pair("Seinen", "Seinen"),
            Pair("Shoujo", "Shoujo"),
            Pair("Shoujo Ai", "Shoujo-Ai"),
            Pair("Shounen", "Shounen"),
            Pair("Shounen Ai", "Shounen-Ai"),
            Pair("Slice of Life", "Slice-of-Life"),
            Pair("Smut", "Smut"),
            Pair("Sports", "Sports"),
            Pair("Supernatural", "Supernatural"),
            Pair("Tragedy", "Tragedy"),
            Pair("Wuxia", "Wuxia"),
            Pair("Xianxia", "Xianxia"),
            Pair("Xuanhuan", "Xuanhuan"),
            Pair("Yaoi", "Yaoi"),
            Pair("Yuri", "Yuri"),
        )

        private val statusOptions = listOf(
            Pair("All", ""),
            Pair("Ongoing", "ongoing/"),
            Pair("Completed", "completed/"),
        )

        private val sortOptions = listOf(
            Pair("Most Viewed", "views"),
            Pair("Rating", "rating"),
            Pair("Newest", "dateDesc"),
            Pair("Oldest", "dateAsc"),
        )

        private const val PREF_REVERSE_CHAPTERS = "pref_reverse_chapters"
        private const val TAG = "Ranobes"
    }
    // ======================== Settings ========================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_REVERSE_CHAPTERS
            title = "Reverse Chapter List"
            summary = "Show chapters in oldest-to-newest order instead of newest-to-oldest."
            setDefaultValue(false)
        }.also(screen::addPreference)
    }
    // ======================== Helpers ========================

    private fun extractBackgroundUrl(style: String): String? {
        val match = Regex("""url\(([^)]+)\)""").find(style)
        val path = match?.groupValues?.getOrNull(1) ?: return null
        return when {
            path.startsWith("http") -> path
            path.startsWith("/") -> baseUrl + path
            else -> "$baseUrl/$path"
        }
    }

    private fun parseRelativeDate(dateString: String): Long {
        val now = System.currentTimeMillis()
        val lower = dateString.lowercase()

        return when {
            lower.contains("minute") -> {
                val minutes = lower.replace(Regex("[^0-9]"), "").toIntOrNull() ?: 1
                now - minutes * 60 * 1000
            }

            lower.contains("hour") -> {
                val hours = lower.replace(Regex("[^0-9]"), "").toIntOrNull() ?: 1
                now - hours * 60 * 60 * 1000
            }

            lower.contains("day") -> {
                val days = lower.replace(Regex("[^0-9]"), "").toIntOrNull() ?: 1
                now - days * 24 * 60 * 60 * 1000
            }

            lower.contains("week") -> {
                val weeks = lower.replace(Regex("[^0-9]"), "").toIntOrNull() ?: 1
                now - weeks * 7 * 24 * 60 * 60 * 1000
            }

            lower.contains("month") -> {
                val months = lower.replace(Regex("[^0-9]"), "").toIntOrNull() ?: 1
                now - months * 30L * 24 * 60 * 60 * 1000
            }

            lower.contains("year") -> {
                val years = lower.replace(Regex("[^0-9]"), "").toIntOrNull() ?: 1
                now - years * 365L * 24 * 60 * 60 * 1000
            }

            else -> 0L
        }
    }
}
