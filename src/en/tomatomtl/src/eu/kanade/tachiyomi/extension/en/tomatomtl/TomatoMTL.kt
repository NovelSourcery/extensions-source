package eu.kanade.tachiyomi.novelextension.en.tomatomtl

import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import androidx.preference.ListPreference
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
import keiyoushi.network.post
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferences
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonElement
import keiyoushi.utils.toJsonRequestBody
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

@Serializable
class GardenSiteDto(
    val id: String,
    val name: String,
    val search: Boolean = false,
    val tabs: List<String> = emptyList(),
    val genres: List<String> = emptyList(),
)

@Serializable
class FanqieTagDto(
    val id: String,
    val name: String,
)

@Serializable
class FilterDataDto(
    val sites: List<GardenSiteDto> = emptyList(),
    val theme: List<FanqieTagDto> = emptyList(),
    val roles: List<FanqieTagDto> = emptyList(),
    val plot: List<FanqieTagDto> = emptyList(),
)

@Serializable
class SourceItem(
    val id: String,
    val name: String,
    val baseUrl: String = "",
    val regexp: String = "",
)

@Serializable
class SearchProxyRequestDto(
    val query: String,
    val offset: Int,
    @SerialName("update_status") val updateStatus: String? = null,
    @SerialName("word_count") val wordCount: String? = null,
    @SerialName("sort_order") val sortOrder: String? = null,
)

@Serializable
class ChatMessageDto(val role: String, val content: String)

@Serializable
class ChatCompletionRequestDto(
    val model: String,
    val temperature: Double,
    val messages: List<ChatMessageDto>,
)

@Serializable
class BingTranslateTextDto(@SerialName("Text") val text: String)

// manga.url stores the bare identifier: a book id (single segment, e.g. "12345") or a garden
// "<source>/<hexId>" pair (two segments) - distinguished by segment count, since the two id
// shapes can't share one fixed SlugPath prefix. A stored value starting with "/" is a
// pre-existing full-path entry from before this migration and is resolved unchanged.
private fun resolveMangaPath(stored: String): String = when {
    stored.startsWith("/") -> stored
    '/' in stored -> "/garden/$stored"
    else -> "/book/$stored"
}

private fun SManga.resolvedUrl(): String = resolveMangaPath(url)

@Source
abstract class TomatoMTL :
    KeiSource(),
    NovelSource,
    ConfigurableSource {

    override val supportsLatest = true

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        // so a null optional request field (e.g. search filters) is omitted entirely
        // instead of encoded as an explicit "field": null.
        explicitNulls = false
    }
    private val preferences: SharedPreferences by lazy {
        getPreferences()
    }

    // Anubis only challenges browser-like user agents.
    override fun Headers.Builder.configureHeaders(): Headers.Builder = set("User-Agent", USER_AGENT)

    @Volatile private var gardenTokenValue: String? = null

    @Volatile private var gardenTokenExpiry = 0L

    // The garden API takes a short-lived token that the site hands out for the logged-in PHP session.
    private fun gardenToken(refresh: Boolean): String = synchronized(this) {
        val cached = gardenTokenValue
        if (!refresh && cached != null && System.currentTimeMillis() < gardenTokenExpiry) return cached
        val body = client.newCall(Request.Builder().url("$baseUrl/api/garden-token.php").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()).execute().use { it.body.string() }
        val result = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
        val token = result?.get("token")?.jsonPrimitive?.contentOrNull
            ?.takeIf { result["success"]?.jsonPrimitive?.booleanOrNull == true }
            ?: throw IOException("Log in to TomatoMTL in WebView to use the Garden sources")
        val lifetime = result["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 900L
        gardenTokenValue = token
        gardenTokenExpiry = System.currentTimeMillis() + (lifetime - 60).coerceAtLeast(60) * 1000
        token
    }

    // API bases
    private val apiBase = "https://tomato-api.tomatomtl.com"
    private val gardenApiBase = "https://tomato-garden-api.tomatomtl.com/api"

    // Decryption key from the website's JavaScript
    private val unlockCode = "65237366656177646a7671646b65313736383537393230302356523111774562"

    // Tracks the previous garden API page to detect sources that repeat results forever
    private var lastGardenPageKey: String? = null
    private var lastGardenPageLinks: Set<String> = emptySet()

    // Append machine translation cookies without bypassing the default WebView CookieJar
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor { chain ->
        val request = chain.request()
        if (request.url.host != GARDEN_HOST) return@addInterceptor chain.proceed(request)
        val response = chain.proceed(request.newBuilder().header("X-Garden-Token", gardenToken(refresh = false)).build())
        if (response.code != 401) return@addInterceptor response
        response.close()
        chain.proceed(request.newBuilder().header("X-Garden-Token", gardenToken(refresh = true)).build())
    }.addNetworkInterceptor { chain ->
        val request = chain.request()
        val originalCookies = request.header("Cookie") ?: ""
        val translationMode = getTranslationMode()

        // Build the injected string - ensures we don't break existing user cookies like PHPSESSID from Webview
        val newCookieHeader = buildString {
            append(originalCookies)
            if (isNotEmpty() && !endsWith("; ")) append("; ")
            append("machine_translation=$translationMode; translator_button=en")
        }

        chain.proceed(
            request.newBuilder()
                .header("Cookie", newCookieHeader)
                .build(),
        )
    }

    // ======================== Popular ========================

    private fun buildPopularMangaUrl(page: Int): String = // Garden popular novels API - using garden-stats.php
        "$baseUrl/api/garden-stats.php?action=popular&period=all&page=$page&page_size=20"

    override suspend fun getPopularMangaList(page: Int): MangasPage = parseStatsResponse(client.get(buildPopularMangaUrl(page), headers, Fetch.XHR).body.string())

    private suspend fun parseStatsResponse(body: String): MangasPage {
        val jsonResult = json.parseToJsonElement(body).jsonObject

        val success = jsonResult["success"]?.jsonPrimitive?.contentOrNull
        if (success != "true" && success?.toBoolean() != true) {
            return MangasPage(emptyList(), false)
        }

        val items = jsonResult["items"]?.jsonArray ?: return MangasPage(emptyList(), false)
        val hasMore = jsonResult["has_more"]?.jsonPrimitive?.contentOrNull?.toBoolean() ?: false

        val titlesToTranslate = mutableListOf<String>()

        val mangaData = items.mapNotNull { element ->
            try {
                val item = element.jsonObject
                val bookId = item["book_id"]?.jsonPrimitive?.contentOrNull
                    ?: return@mapNotNull null

                val rawTitle = cleanHtml(
                    item["name_raw"]?.jsonPrimitive?.contentOrNull
                        ?: item["book_name"]?.jsonPrimitive?.contentOrNull
                        ?: "Unknown",
                )

                titlesToTranslate.add(rawTitle)

                val url = if (bookId.startsWith("garden:")) {
                    val parts = bookId.removePrefix("garden:").split(":", limit = 2)
                    val source = parts[0]
                    val hexId = parts[1]
                    "$source/$hexId"
                } else {
                    bookId
                }

                Triple(
                    url,
                    item["cover_raw"]?.jsonPrimitive?.contentOrNull
                        ?: item["thumb_url"]?.jsonPrimitive?.contentOrNull,
                    item["author_raw"]?.jsonPrimitive?.contentOrNull
                        ?: item["author"]?.jsonPrimitive?.contentOrNull,
                )
            } catch (e: Exception) {
                Log.e("TomatoMTL", "Error parsing manga: ${e.message}")
                null
            }
        }

        // Batch translate titles
        val translatedTitles = translateTitles(titlesToTranslate)

        val mangas = mangaData.mapIndexed { index, (url, cover, author) ->
            SManga.create().apply {
                this.url = url
                title = cleanTitle(translatedTitles.getOrNull(index) ?: titlesToTranslate.getOrNull(index) ?: "Unknown")
                thumbnailUrl = cover
                this.author = author
            }
        }

        return MangasPage(mangas, hasMore)
    }

    /**
     * Batch translate titles using Google Translate API
     */
    private suspend fun translateTitles(titles: List<String>): List<String> {
        if (titles.isEmpty()) return emptyList()

        val chineseRegex = Regex("[\\u4e00-\\u9fff]")
        val needsTranslation = titles.any { chineseRegex.containsMatchIn(it) }
        if (!needsTranslation) return titles

        return try {
            val bodyArray = buildJsonArray {
                add(
                    buildJsonArray {
                        add(
                            buildJsonArray {
                                titles.forEach { add(it) }
                            },
                        )
                        add("zh-CN")
                        add("en")
                    },
                )
                add("te")
            }

            val requestBody = json.encodeToString(JsonArray.serializer(), bodyArray)
                .toRequestBody("application/json+protobuf".toMediaType())

            val translateHeaders = Headers.Builder()
                .add("Content-Type", "application/json+protobuf")
                .add("x-goog-api-key", "AIzaSyATBXajvzQLTDHEQbcpq0Ihe0vWDHmO520")
                .build()

            val response = client.post(
                "https://translate-pa.googleapis.com/v1/translateHtml",
                translateHeaders,
                Fetch.XHR,
                requestBody,
                ensureSuccess = false,
            )
            val responseBody = response.body.string()

            if (!response.isSuccessful) {
                Log.e("TomatoMTL", "Translate API Error: ${response.code}")
                return titles
            }

            val responseJson = json.parseToJsonElement(responseBody).jsonArray
            if (responseJson.isNotEmpty() && responseJson[0] is JsonArray) {
                responseJson[0].jsonArray.mapNotNull {
                    it.jsonPrimitive.contentOrNull?.let { translatedTxt ->
                        Parser.unescapeEntities(translatedTxt, false)
                    }
                }
            } else {
                titles
            }
        } catch (e: Exception) {
            Log.e("TomatoMTL", "Failed to translate titles: ${e.message}")
            titles
        }
    }

    // ======================== Latest ========================

    private fun buildLatestUpdatesUrl(page: Int): String = "$baseUrl/api/garden-stats.php?action=recent&period=all&page=$page&page_size=20"

    override suspend fun getLatestMangaList(page: Int): MangasPage = parseStatsResponse(client.get(buildLatestUpdatesUrl(page), headers, Fetch.XHR).body.string())

    // ======================== Search ========================

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isNotBlank()) return searchTargets(page, query.trim(), filters)
        val browse = filters.firstInstanceOrNull<BrowseFilter>()?.selected() ?: BROWSE_LIBRARY
        return when (browse) {
            BROWSE_LIBRARY -> parseSearchMangaResponse(libraryBrowseRequest(page, filters))
            BROWSE_FANQIE -> parseCategoriesV1bResponse(client.get(fanqieExplorerUrl(page, filters), headers, Fetch.XHR).body.string())
            else -> {
                val path = filters.filterIsInstance<GardenListFilter>().firstOrNull { it.siteId == browse }?.selected() ?: "home/0"
                parseSearchMangaResponse(client.get("$gardenApiBase/source/$browse/$path?page=$page", headers, Fetch.XHR, ensureSuccess = false))
            }
        }
    }

    // Runs the query on every ticked source at once and merges what comes back.
    private suspend fun searchTargets(page: Int, query: String, filters: FilterList): MangasPage {
        val targets = filters.firstInstanceOrNull<SearchTargetsFilter>()?.selected()?.ifEmpty { null } ?: listOf(SEARCH_LIBRARY)
        val pages = coroutineScope {
            targets.map { target ->
                async {
                    runCatching {
                        if (target == SEARCH_LIBRARY) {
                            parseSearchMangaResponse(librarySearchRequest(page, query, filters))
                        } else {
                            val url = "$gardenApiBase/source/$target/search?keyword=${URLEncoder.encode(query, "UTF-8")}&page=$page"
                            parseSearchMangaResponse(client.get(url, headers, Fetch.XHR, ensureSuccess = false))
                        }
                    }.onFailure { Log.e("TomatoMTL", "Search on $target failed: ${it.message}") }.getOrNull()
                }
            }.awaitAll().filterNotNull()
        }
        if (pages.isEmpty()) throw Exception("Search failed on every selected source")
        return MangasPage(pages.flatMap { it.mangas }.distinctBy { it.url }, pages.any { it.hasNextPage })
    }

    private fun fanqieExplorerUrl(page: Int, filters: FilterList): String {
        val category = listOf(
            filters.firstInstanceOrNull<FanqieThemeFilter>(),
            filters.firstInstanceOrNull<FanqieRolesFilter>(),
            filters.firstInstanceOrNull<FanqiePlotFilter>(),
        ).firstNotNullOfOrNull { it?.toUriPart()?.takeIf { id -> id != "-1" } } ?: "-1"
        return "$baseUrl/fanqie-explorer?ajax=1&page_index=${page - 1}&page_count=18" +
            "&gender=${filters.firstInstanceOrNull<FanqieGenderFilter>()?.toUriPart() ?: "-1"}" +
            "&creation_status=${filters.firstInstanceOrNull<FanqieStatusFilter>()?.toUriPart() ?: "-1"}" +
            "&word_count=${filters.firstInstanceOrNull<FanqieWordCountFilter>()?.toUriPart() ?: "-1"}" +
            "&sort=${filters.firstInstanceOrNull<FanqieSortFilter>()?.toUriPart() ?: "0"}" +
            "&category_id=$category"
    }

    private suspend fun libraryBrowseRequest(page: Int, filters: FilterList): Response {
        val categoryFilter = filters.find { it is CategoryFilter } as? CategoryFilter

        if (categoryFilter != null && categoryFilter.state > 0) {
            val genderFilter = filters.find { it is GenderFilter } as? GenderFilter
            val creationStatusFilter =
                filters.find { it is CreationStatusFilter } as? CreationStatusFilter
            val wordCountFilterCat =
                filters.find { it is WordCountFilterCategory } as? WordCountFilterCategory
            val sortFilterCat = filters.find { it is SortFilterCategory } as? SortFilterCategory

            val categoryId = categoryFilter.toUriPart()
            val gender = genderFilter?.toUriPart() ?: "1"
            val creationStatus = creationStatusFilter?.toUriPart() ?: "creation_status_default"
            val wordCount = wordCountFilterCat?.toUriPart() ?: "word_num_default"
            val sort = sortFilterCat?.toUriPart() ?: "sort_default"

            // Direct API endpoint categories_v1b.php uses limit=18, so offset must be based on 18
            val catOffset = (page - 1) * 18

            val url = "$baseUrl/api/categories_v1b.php?" +
                "category_id=$categoryId&" +
                "gender=$gender&" +
                "creation_status=$creationStatus&" +
                "word_count=$wordCount&" +
                "sort=$sort&" +
                "sub_category_id=&" +
                "offset=$catOffset&" +
                "limit=18&" +
                "genre_type=0"

            return client.get(url, headers, Fetch.DOCUMENT)
        }

        return client.get("$baseUrl/api/garden-stats.php?action=recent&period=all&page=$page&page_size=20", headers, Fetch.XHR)
    }

    private suspend fun librarySearchRequest(page: Int, query: String, filters: FilterList): Response {
        val bodyJson = SearchProxyRequestDto(
            query = query,
            offset = (page - 1) * 20,
            updateStatus = (filters.filterIsInstance<SearchStatusFilter>().firstOrNull()?.takeIf { it.state > 0 })?.toUriPart(),
            wordCount = (filters.filterIsInstance<SearchWordCountFilter>().firstOrNull()?.takeIf { it.state > 0 })?.toUriPart(),
            sortOrder = (filters.filterIsInstance<SearchSortFilter>().firstOrNull()?.takeIf { it.state > 0 })?.toUriPart(),
        )

        return client.post("$baseUrl/api/search-proxy.php", headers, Fetch.XHR, bodyJson.toJsonRequestBody(json))
    }

    private suspend fun parseSearchMangaResponse(response: Response): MangasPage {
        val responseBody = response.body.string()
        val requestUrl = response.request.url.toString()

        val isGardenApi = requestUrl.contains("tomato-garden-api")
        val isCategoriesV1b = requestUrl.contains("categories_v1b.php")
        val isCategoriesV1 = requestUrl.contains("categories_v1")

        if (requestUrl.contains("garden-stats.php")) {
            return parseStatsResponse(responseBody)
        }

        if (isCategoriesV1b) {
            // Direct API call with unencrypted JSON response (new endpoint)
            return parseCategoriesV1bResponse(responseBody)
        }

        if (isCategoriesV1) {
            return parseCategoriesV2Html(responseBody)
        }

        return try {
            val jsonResult = json.parseToJsonElement(responseBody).jsonObject

            val iv = jsonResult["iv"]?.jsonPrimitive?.contentOrNull
            val enc = jsonResult["enc"]?.jsonPrimitive?.contentOrNull

            if (iv != null && enc != null) {
                if (isGardenApi) {
                    parseGardenApiResponse(iv, enc, requestUrl)
                } else {
                    // Decrypt and parse categories response
                    parseCategoriesResponse(iv, enc)
                }
            } else {
                // Regular search response
                parseSearchResponse(jsonResult)
            }
        } catch (e: Exception) {
            Log.e("TomatoMTL", "Error parsing search response: ${e.message}")
            MangasPage(emptyList(), false)
        }
    }

    /**
     * Parse garden API search/browse response.
     * Garden API returns books with: url, title, author, cover
     */
    private suspend fun parseGardenApiResponse(iv: String, enc: String, requestUrl: String): MangasPage {
        val decrypted = decryptContent(iv, enc)
        Log.d("TomatoMTL", "Garden API decrypted: ${decrypted.take(500)}...")

        val page = try {
            requestUrl.substringAfter("page=").substringBefore("&").toIntOrNull() ?: 1
        } catch (e: Exception) {
            1
        }

        // The garden source id comes from the request URL path (/api/source/{source}/...),
        // NOT from the book's "host" field which is the upstream site's domain.
        val requestSource = requestUrl.substringAfter("/source/", "").substringBefore("/")

        return try {
            val jsonResult = json.parseToJsonElement(decrypted).jsonObject
            val success = jsonResult["success"]?.jsonPrimitive?.booleanOrNull ?: false

            if (!success) {
                Log.e("TomatoMTL", "Garden API returned success=false")
                return MangasPage(emptyList(), false)
            }

            val books = jsonResult["data"]?.jsonArray ?: return MangasPage(emptyList(), false)

            // Some sources ignore the page param and return identical results for every page
            // (with a "next" pointer that never ends), so stop when a page repeats the previous one
            val pageKey = requestUrl.replace(Regex("([?&])page=\\d+"), "")
            val pageLinks = books.mapNotNull { it.jsonObject["link"]?.jsonPrimitive?.contentOrNull }.toSet()
            if (page > 1 && pageKey == lastGardenPageKey && pageLinks == lastGardenPageLinks) {
                return MangasPage(emptyList(), false)
            }
            lastGardenPageKey = pageKey
            lastGardenPageLinks = pageLinks

            // Garden API gives no max-page indication ("next" can be present even past the
            // end), so keep paginating until a page comes back empty or repeats
            val hasMore = books.isNotEmpty()

            val titlesToTranslate = mutableListOf<String>()
            val mangaData = books.mapNotNull { element ->
                try {
                    val book = element.jsonObject

                    // CORRECTED FIELD MAPPINGS
                    val bookUrl = book["link"]?.jsonPrimitive?.contentOrNull
                        ?: return@mapNotNull null

                    val rawTitle = book["name"]?.jsonPrimitive?.contentOrNull ?: "Unknown"
                    val cleanedTitle = cleanHtml(rawTitle)
                    titlesToTranslate.add(cleanedTitle)

                    val hexUrl = stringToHex(bookUrl)
                    val source = requestSource.ifEmpty {
                        book["host"]?.jsonPrimitive?.contentOrNull
                            ?.replace(Regex("https?://"), "")
                            ?.replace(Regex("\\..*"), "")
                            ?: "unknown"
                    }

                    val gardenUrl = "$source/$hexUrl"

                    Triple(
                        gardenUrl,
                        book["cover"]?.jsonPrimitive?.contentOrNull?.let { linkCover(it) },
                        book["description"]?.jsonPrimitive?.contentOrNull, // This is actually author
                    )
                } catch (e: Exception) {
                    Log.e("TomatoMTL", "Error parsing garden book: ${e.message}")
                    null
                }
            }

            // Translate titles if needed
            val translatedTitles = translateTitles(titlesToTranslate)

            val mangas = mangaData.mapIndexed { index, (url, cover, author) ->
                SManga.create().apply {
                    this.url = url
                    title = cleanTitle(translatedTitles.getOrNull(index) ?: titlesToTranslate.getOrNull(index) ?: "Unknown")
                    thumbnailUrl = cover
                    this.author = author
                }
            }

            Log.d("TomatoMTL", "Garden API parsed ${mangas.size} novels, hasMore=$hasMore, page=$page")
            MangasPage(mangas, hasMore)
        } catch (e: Exception) {
            Log.e("TomatoMTL", "Error parsing garden API response: ${e.message}", e)
            MangasPage(emptyList(), false)
        }
    }

    private suspend fun parseSearchResponse(jsonResult: JsonObject): MangasPage {
        val searchTabs = jsonResult["search_tabs"]?.jsonArray
        if (searchTabs.isNullOrEmpty()) {
            return MangasPage(emptyList(), false)
        }

        val firstTab = searchTabs[0].jsonObject
        val data = firstTab["data"]?.jsonArray ?: return MangasPage(emptyList(), false)
        val hasMore = firstTab["has_more"]?.jsonPrimitive?.contentOrNull?.toBoolean() ?: false

        val titlesToTranslate = mutableListOf<String>()
        val mangaData = data.mapNotNull { element ->
            try {
                val item = element.jsonObject
                val bookDataArray = item["book_data"]?.jsonArray
                val bookData = bookDataArray?.firstOrNull()?.jsonObject ?: return@mapNotNull null

                val bookId = bookData["book_id"]?.jsonPrimitive?.contentOrNull
                    ?: return@mapNotNull null

                val url = if (bookId.startsWith("garden:")) {
                    val parts = bookId.removePrefix("garden:").split(":", limit = 2)
                    val source = parts[0]
                    val hexId = parts[1]
                    "$source/$hexId"
                } else {
                    bookId
                }

                val rawTitle = cleanHtml(bookData["book_name"]?.jsonPrimitive?.contentOrNull ?: "Unknown")
                titlesToTranslate.add(rawTitle)

                Triple(
                    url,
                    bookData["thumb_url"]?.jsonPrimitive?.contentOrNull?.let { linkCover(it) },
                    bookData["author"]?.jsonPrimitive?.contentOrNull,
                )
            } catch (e: Exception) {
                Log.e("TomatoMTL", "Error parsing search result: ${e.message}")
                null
            }
        }

        // Batch translate titles
        val translatedTitles = translateTitles(titlesToTranslate)

        val mangas = mangaData.mapIndexed { index, (url, cover, author) ->
            SManga.create().apply {
                this.url = url
                title = cleanTitle(translatedTitles.getOrNull(index) ?: titlesToTranslate.getOrNull(index) ?: "Unknown")
                thumbnailUrl = cover
                this.author = author
            }
        }

        return MangasPage(mangas, hasMore)
    }

    private suspend fun parseCategoriesResponse(iv: String, enc: String): MangasPage {
        val decrypted = decryptContent(iv, enc)

        return try {
            val jsonResult = json.parseToJsonElement(decrypted).jsonObject
            val success = jsonResult["success"]?.jsonPrimitive?.contentOrNull?.toBoolean() ?: false

            if (!success) return MangasPage(emptyList(), false)

            val books = jsonResult["books"]?.jsonArray ?: return MangasPage(emptyList(), false)
            val hasMore = jsonResult["has_more"]?.jsonPrimitive?.contentOrNull?.toBoolean() ?: false

            val titlesToTranslate = mutableListOf<String>()
            val mangaData = books.mapNotNull { element ->
                try {
                    val book = element.jsonObject
                    val bookId = book["book_id"]?.jsonPrimitive?.contentOrNull
                        ?: return@mapNotNull null
                    val rawTitle = (book["book_name"]?.jsonPrimitive?.contentOrNull ?: "Unknown")
                    val cleanedTitle = cleanHtml(rawTitle)
                    titlesToTranslate.add(cleanedTitle)

                    Triple(
                        bookId,
                        book["thumb_url"]?.jsonPrimitive?.contentOrNull?.let { linkCover(it) },
                        book["author"]?.jsonPrimitive?.contentOrNull,
                    )
                } catch (e: Exception) {
                    null
                }
            }

            // Batch translate titles
            val translatedTitles = translateTitles(titlesToTranslate)

            val mangas = mangaData.mapIndexed { index, (url, cover, author) ->
                SManga.create().apply {
                    this.url = url
                    title = cleanTitle(translatedTitles.getOrNull(index) ?: titlesToTranslate.getOrNull(index) ?: "Unknown")
                    thumbnailUrl = cover
                    this.author = author
                }
            }

            MangasPage(mangas, hasMore)
        } catch (e: Exception) {
            Log.e("TomatoMTL", "Error parsing categories response: ${e.message}")
            MangasPage(emptyList(), false)
        }
    }

    /**
     * Parse the direct API response from categories_v1b.php
     * Response is unencrypted JSON with structure:
     * {
     *   "success": true,
     *   "books": [{"book_id", "book_name", "thumb_url", "author", "score"}, ...],
     *   "has_more": true,
     *   "total_count": 18,
     *   "offset": 0,
     *   "next_offset": 18
     * }
     */
    private suspend fun parseCategoriesV1bResponse(responseBody: String): MangasPage {
        return try {
            val jsonResult = json.parseToJsonElement(responseBody).jsonObject
            val success = jsonResult["success"]?.jsonPrimitive?.booleanOrNull ?: false

            if (!success) {
                Log.e("TomatoMTL", "categories_v1b.php returned success=false")
                return MangasPage(emptyList(), false)
            }

            val books = jsonResult["books"]?.jsonArray ?: return MangasPage(emptyList(), false)
            val hasMore = jsonResult["has_more"]?.jsonPrimitive?.booleanOrNull ?: false

            val titlesToTranslate = mutableListOf<String>()
            val mangaData = books.mapNotNull { element ->
                try {
                    val book = element.jsonObject
                    val bookId = book["book_id"]?.jsonPrimitive?.contentOrNull
                        ?: return@mapNotNull null
                    val rawTitle = cleanHtml(book["book_name"]?.jsonPrimitive?.contentOrNull ?: "Unknown")
                    titlesToTranslate.add(rawTitle)

                    Triple(
                        bookId,
                        book["thumb_url"]?.jsonPrimitive?.contentOrNull?.let { linkCover(it) },
                        book["author"]?.jsonPrimitive?.contentOrNull,
                    )
                } catch (e: Exception) {
                    null
                }
            }

            // Batch translate titles using Google Translate API
            val translatedTitles = translateTitles(titlesToTranslate)

            val mangas = mangaData.mapIndexed { index, (url, cover, author) ->
                SManga.create().apply {
                    this.url = url
                    title = cleanTitle(translatedTitles.getOrNull(index) ?: titlesToTranslate.getOrNull(index) ?: "Unknown")
                    thumbnailUrl = cover
                    this.author = author
                }
            }

            MangasPage(mangas, hasMore)
        } catch (e: Exception) {
            Log.e("TomatoMTL", "Error parsing categories_v1b response: ${e.message}")
            MangasPage(emptyList(), false)
        }
    }

    /**
     * Parse categories_v2 HTML response.
     * The page contains embedded JSON in a <script> tag: const books = [{book_id, book_name, thumb_url, author, score}, ...]
     */
    private suspend fun parseCategoriesV2Html(html: String): MangasPage {
        return try {
            val doc = Jsoup.parse(html)
            val scripts = doc.select("script")

            var booksJsonStr: String? = null
            for (script in scripts) {
                val scriptContent = script.data()
                val booksMatch = Regex("""const\s+books\s*=\s*(\[.*?]);""", RegexOption.DOT_MATCHES_ALL).find(scriptContent)
                if (booksMatch != null) {
                    booksJsonStr = booksMatch.groupValues[1]
                    break
                }
            }

            if (booksJsonStr == null) {
                return MangasPage(emptyList(), false)
            }

            val booksArray = json.parseToJsonElement(booksJsonStr).jsonArray

            val titlesToTranslate = mutableListOf<String>()
            val mangaData = booksArray.mapNotNull { element ->
                try {
                    val book = element.jsonObject
                    val bookId = book["book_id"]?.jsonPrimitive?.contentOrNull
                        ?: return@mapNotNull null
                    val rawTitle = (book["book_name"]?.jsonPrimitive?.contentOrNull ?: "Unknown")
                    val cleanedTitle = cleanHtml(rawTitle)
                    titlesToTranslate.add(cleanedTitle)

                    Triple(
                        bookId,
                        book["thumb_url"]?.jsonPrimitive?.contentOrNull?.let { linkCover(it) },
                        book["author"]?.jsonPrimitive?.contentOrNull,
                    )
                } catch (e: Exception) {
                    null
                }
            }

            val translatedTitles = translateTitles(titlesToTranslate)

            val mangas = mangaData.mapIndexed { index, (url, cover, author) ->
                SManga.create().apply {
                    this.url = url
                    title = cleanTitle(translatedTitles.getOrNull(index) ?: titlesToTranslate.getOrNull(index) ?: "Unknown")
                    thumbnailUrl = cover
                    this.author = author
                }
            }

            // Determine hasMore from the actual pagination element.
            // <ul class="pagination"> contains <li class="page-item active"> (current) and
            //   <li class="page-item"><a class="page-link" href="...&page=N">N</a></li>.
            // A page link with a number greater than the active page means there IS a next page.
            // If pagination is missing entirely, assume there IS a next page (safer default).
            val hasMore = run {
                val pagination = doc.selectFirst("ul.pagination")
                if (pagination == null) {
                    // No pagination element – assume more pages exist unless we got 0 books
                    mangas.isNotEmpty()
                } else {
                    val activePage = pagination.selectFirst("li.page-item.active")
                        ?.text()?.toIntOrNull() ?: 1
                    val pageLinks = pagination.select("li.page-item a.page-link")
                    pageLinks.any { link ->
                        val pageNum = link.text().toIntOrNull()
                        pageNum != null && pageNum > activePage
                    }
                }
            }
            MangasPage(mangas, hasMore)
        } catch (e: Exception) {
            Log.e("TomatoMTL", "Error parsing categories_v2 HTML: ${e.message}")
            MangasPage(emptyList(), false)
        }
    }

    /**
     * Optimize cover image URL using wsrv.nl proxy (matching JS link_cover function)
     * Handles different URL formats:
     * 1. Already optimized wsrv.nl URLs - return as-is
     * 2. Fanqie URLs (fqnovelpic.com/novel-pic) - transform via wsrv.nl
     * 3. Garden cover URLs (tomato-proxy.cachefly.net) - already proxied, return as-is
     * 4. Other URLs - try to transform
     */
    private fun linkCover(url: String): String {
        if (url.isBlank() || url == "/assets/images/noimg_1.jpg") {
            return "$baseUrl/assets/images/noimg_1.jpg"
        }

        // Clean up escaped slashes from raw JS/JSON strings
        val cleanedUrl = url.replace("\\/", "/")

        if (cleanedUrl.contains("wsrv.nl") || cleanedUrl.contains("cover-img.raudo.eu.org")) {
            // Fix malformed URLs generated by raw JSON extraction, like "https://wsrv.nl//?url="
            if (cleanedUrl.contains("wsrv.nl//?url=")) {
                return cleanedUrl.replace("wsrv.nl//?url=", "wsrv.nl/?url=")
            }
            // Fix relative paths missing host
            if (cleanedUrl.contains("wsrv.nl//novel-pic/")) {
                return cleanedUrl.replace("wsrv.nl//", "wsrv.nl/?url=https://p6-novel.byteimg.com/origin/")
            }
            return cleanedUrl
        }

        if (cleanedUrl.contains("tomato-proxy.cachefly.net")) {
            return cleanedUrl
        }

        if (cleanedUrl.contains("fqnovelpic.com") || cleanedUrl.contains("byteimg.com")) {
            val novelPicIndex = cleanedUrl.indexOf("/novel-pic/")
            if (novelPicIndex != -1) {
                val path = cleanedUrl.substring(novelPicIndex)
                    .split("~")[0] // Remove tilde parts
                    .split("?")[0] // Remove query params
                return "https://wsrv.nl/?url=https://p6-novel.byteimg.com/origin$path&w=225&h=300&fit=cover&output=webp"
            }
        }

        // Default: return the URL as-is (might be external or already valid)
        return cleanedUrl
    }

    // ======================== Details ========================

    override fun getMangaUrl(manga: SManga): String = "$baseUrl${manga.resolvedUrl()}"

    private fun buildMangaDetailsUrl(manga: SManga): String = "$baseUrl${manga.resolvedUrl()}"

    // Garden novel pages require login and can't be scraped directly, so /garden/ links are
    // resolved through the same garden-API path used for existing library entries instead.
    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val path = url.encodedPath
        return when {
            path.startsWith("/book/") -> {
                val response = client.get(url.toString(), headers, Fetch.DOCUMENT, ensureSuccess = false)
                if (!response.isSuccessful) return null
                val bookId = path.removePrefix("/book/").trim('/')
                parseMangaDetailsHtml(response).apply { this.url = bookId }
            }
            path.startsWith("/garden/") -> {
                val stored = path.removePrefix("/garden/").trim('/')
                if (stored.split("/").size < 2) return null
                val manga = SManga.create().apply { this.url = stored }
                runCatching { ensureGardenTitle(fetchGardenMangaDetailsInternal(manga)) }.getOrNull()
            }
            else -> null
        }
    }

    /**
     * Garden novels: details come from the garden-stats API instead of HTML (garden novel pages
     * require login). Regular novels: details+chapters live on the same page - fetch it once.
     */
    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = coroutineScope {
        val isGarden = manga.resolvedUrl().contains("/garden/")

        if (isGarden) {
            val detailsDeferred = if (fetchDetails) async { ensureGardenTitle(fetchGardenMangaDetailsInternal(manga)) } else null
            val chaptersDeferred = if (fetchChapters) async { fetchGardenChapterListInternal(manga) } else null
            return@coroutineScope SMangaUpdate(
                manga = detailsDeferred?.await() ?: manga,
                chapters = chaptersDeferred?.await() ?: chapters,
            )
        }

        // Regular novels: details page and catalog API are separate fetches - run concurrently.
        val detailsDeferred = if (fetchDetails) {
            async { parseMangaDetailsHtml(client.get(buildMangaDetailsUrl(manga), headers, Fetch.DOCUMENT)) }
        } else {
            null
        }
        val chaptersDeferred = if (fetchChapters) async { fetchRegularChapterListInternal(manga) } else null

        SMangaUpdate(
            manga = detailsDeferred?.await() ?: manga,
            chapters = chaptersDeferred?.await() ?: chapters,
        )
    }

    private fun ensureGardenTitle(manga: SManga): SManga {
        val hasTitle = runCatching { manga.title }.getOrNull()?.isNotBlank() == true
        if (!hasTitle) {
            val novelUrl = runCatching {
                val pathParts = manga.resolvedUrl().removePrefix("/garden/").split("/")
                hexToString(pathParts[1])
            }.getOrNull()
            manga.title = novelUrl?.trim('/')?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                ?: "Garden Novel"
        }
        return manga
    }

    private suspend fun fetchGardenMangaDetailsInternal(manga: SManga): SManga {
        try {
            val pathParts = manga.resolvedUrl().removePrefix("/garden/").split("/")
            if (pathParts.size < 2) return manga

            val hexId = pathParts[1]
            val novelUrl = hexToString(hexId)
            val source = resolveGardenSource(pathParts[0], novelUrl)

            Log.d("TomatoMTL", "Fetching garden details for: source=$source, url=$novelUrl")

            val detailUrl = "$gardenApiBase/source/$source/detail?url=${URLEncoder.encode(novelUrl, "UTF-8")}"

            val response = client.get(detailUrl, headers, Fetch.XHR)
            val responseBody = response.body.string()

            try {
                val jsonResult = json.parseToJsonElement(responseBody).jsonObject
                val iv = jsonResult["iv"]?.jsonPrimitive?.contentOrNull
                val enc = jsonResult["enc"]?.jsonPrimitive?.contentOrNull

                if (iv != null && enc != null) {
                    val decrypted = decryptContent(iv, enc)
                    Log.d("TomatoMTL", "Decrypted garden detail: ${decrypted.take(500)}...")

                    val decryptedJson = json.parseToJsonElement(decrypted).jsonObject

                    if (decryptedJson["success"]?.jsonPrimitive?.booleanOrNull == true) {
                        val data = decryptedJson["data"]?.jsonObject
                        if (data != null) {
                            val rawName = data["name"]?.jsonPrimitive?.contentOrNull
                            val rawAuthor = data["author"]?.jsonPrimitive?.contentOrNull
                            val rawCover = data["cover"]?.jsonPrimitive?.contentOrNull
                            val rawDescription = data["description"]?.jsonPrimitive?.contentOrNull
                                ?: data["intro"]?.jsonPrimitive?.contentOrNull
                            val rawStatus = data["status"]?.jsonPrimitive?.contentOrNull

                            manga.apply {
                                title = rawName?.let {
                                    val cleaned = cleanHtml(it)
                                    cleanTitle(translateSingleTitle(cleaned))
                                } ?: manga.title

                                author = rawAuthor ?: manga.author

                                rawCover?.let { cover ->
                                    thumbnailUrl = if (cover.contains("wsrv.nl") || cover.contains("cover-img.raudo.eu.org")) {
                                        cover
                                    } else {
                                        val hexCover = stringToHex(cover)
                                        "https://wsrv.nl/?url=https://tomato-proxy.cachefly.net/$hexCover&w=225&h=300&fit=cover&output=webp"
                                    }
                                }

                                description = buildString {
                                    rawDescription?.let { desc ->
                                        val cleanedDesc = cleanHtml(desc)
                                        val translatedDesc = if (needsTranslation(cleanedDesc)) {
                                            try {
                                                translateSingleTitle(cleanedDesc)
                                            } catch (e: Exception) {
                                                cleanedDesc
                                            }
                                        } else {
                                            cleanedDesc
                                        }
                                        append(translatedDesc)
                                        append("\n\n")
                                    }
                                    append("━━━━━━━━━━━━━━━━━━\n")
                                    append("📚 Source: $source\n")
                                    append("🔗 Original URL: $novelUrl\n")
                                    append("━━━━━━━━━━━━━━━━━━\n\n")
                                    append("⚠️ Garden novels are aggregated from third-party sources by TomatoMTL.")
                                }

                                status = when (rawStatus?.lowercase()) {
                                    "completed", "finished", "完结" -> SManga.Status.COMPLETED
                                    "ongoing", "连载", "连载中" -> SManga.Status.ONGOING
                                    else -> SManga.Status.UNKNOWN
                                }
                            }

                            return manga
                        }
                    } else {
                        val error = decryptedJson["error"]?.jsonPrimitive?.contentOrNull
                        Log.e("TomatoMTL", "Garden detail API error: $error")
                    }
                }
            } catch (e: Exception) {
                Log.e("TomatoMTL", "Error parsing garden details: ${e.message}", e)
            }

            manga.apply {
                if (description.isNullOrBlank()) {
                    description = buildString {
                        append("━━━━━━━━━━━━━━━━━━\n")
                        append("📚 Source: $source\n")
                        append("🔗 Original URL: $novelUrl\n")
                        append("━━━━━━━━━━━━━━━━━━\n\n")
                        append("⚠️ Garden novels are aggregated from third-party sources.\n")
                        append("Failed to load full details from the garden API.")
                    }
                }
            }
            return manga
        } catch (e: Exception) {
            Log.e("TomatoMTL", "Error fetching garden manga details: ${e.message}", e)
            return manga
        }
    }

    /**
     * Convert a string to hex representation
     */
    private fun stringToHex(str: String): String = str.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }

    /**
     * Clean HTML tags and entities from text using Jsoup
     * Decodes HTML entities and removes all HTML tags
     */
    private fun cleanHtml(text: String?): String {
        if (text.isNullOrBlank()) return ""
        // First decode HTML entities
        val decoded = Parser.unescapeEntities(text, false)
        // Then parse with Jsoup to remove tags and normalize whitespace
        val cleaned = Jsoup.parse(decoded).text()
        // Remove excessive whitespace
        return cleaned.replace(Regex("\\s+"), " ")
    }

    /**
     * Translate a single title using Google Translate API
     */
    private suspend fun translateSingleTitle(title: String): String {
        if (title.isBlank()) return title

        val chineseRegex = Regex("[\\u4e00-\\u9fff]")
        if (!chineseRegex.containsMatchIn(title)) return title

        return try {
            val translated = translateTitles(listOf(title))
            translated.firstOrNull() ?: title
        } catch (e: Exception) {
            title
        }
    }

    private suspend fun parseMangaDetailsHtml(response: Response): SManga {
        val html = response.body.string()
        val document = Jsoup.parse(html, response.request.url.toString())

        return SManga.create().apply {
            val bookName = extractJsVariable(html, "book_name")
            val bookCover = extractJsVariable(html, "book_cover")
            val descriptionJs = extractJsVariable(html, "description")
            val authorsZh = extractJsVariable(html, "authors_zh")

            // Title - prefer JS variable, decode unicode escapes and HTML entities
            title = cleanTitle(
                if (!bookName.isNullOrBlank()) {
                    val withUnicodeDecoded = decodeUnicodeEscapes(bookName)
                    val cleaned = cleanHtml(withUnicodeDecoded)
                    translateSingleTitle(cleaned)
                } else {
                    cleanHtml(document.selectFirst("h1.book-title, #book_name")?.text())
                },
            )

            // Cover
            thumbnailUrl = bookCover?.let { decodeUnicodeEscapes(it) }?.let { linkCover(it) }
                ?: document.selectFirst("#book_cover")?.attr("data-src")?.let { linkCover(it) }
                ?: document.selectFirst("#book_cover")?.attr("src")?.let { linkCover(it) }
                ?: document.selectFirst("#book_cover_link")?.attr("href")?.let { linkCover(it) }
                ?: document.selectFirst(".book-cover img")?.attr("data-src")?.let { linkCover(it) }
                ?: document.selectFirst(".book-cover img")?.attr("src")?.let { linkCover(it) }

            // Author from JS or metadata
            author = if (!authorsZh.isNullOrBlank()) {
                decodeUnicodeEscapes(authorsZh)
            } else {
                val metadataItems = document.select(".book-meta-item, .book-metadata .book-meta-item")
                metadataItems.find { it.text().contains("Author") }
                    ?.selectFirst("span.ms-2, a")?.text()
            }

            // Status
            val metadataItems = document.select(".book-meta-item, .book-metadata .book-meta-item")
            val statusBadge = metadataItems.find { it.text().contains("Status") }
                ?.selectFirst(".badge")?.text()?.lowercase()
            status = when {
                statusBadge?.contains("completed") == true -> SManga.Status.COMPLETED
                statusBadge?.contains("ongoing") == true -> SManga.Status.ONGOING
                else -> SManga.Status.UNKNOWN
            }

            // Description - prefer JS variable, decode unicode escapes, HTML entities, and translate
            description = if (!descriptionJs.isNullOrBlank()) {
                val withUnicodeDecoded = decodeUnicodeEscapes(descriptionJs)
                val cleaned = cleanHtml(withUnicodeDecoded)
                if (needsTranslation(cleaned)) {
                    val rawTranslated = translateContent(cleaned, getTranslationMode())
                    Parser.unescapeEntities(rawTranslated, false)
                        .replace(Regex("</p>\\s*<p>"), "\n\n")
                        .replace("<p>", "")
                        .replace("</p>", "")
                        .trim()
                } else {
                    cleaned
                }
            } else {
                val rawHtml = document.selectFirst("#description, .book-description")?.html()
                val cleanedDesc = cleanHtml(rawHtml)
                if (needsTranslation(cleanedDesc)) {
                    val rawTranslated = translateContent(cleanedDesc, getTranslationMode())
                    Parser.unescapeEntities(rawTranslated, false)
                        .replace(Regex("</p>\\s*<p>"), "\n\n")
                        .replace("<p>", "")
                        .replace("</p>", "")
                        .trim()
                } else {
                    cleanedDesc
                }
            }

            // Alternative titles (Original name)
            val originalName = metadataItems.find { it.text().contains("Original name") }
                ?.selectFirst("span")?.text()
            if (!originalName.isNullOrBlank() && originalName != title) {
                description = "Original Title: $originalName\n\n$description"
            }

            // Word Count and Chapters
            val wordsItem = metadataItems.find { it.text().contains("Words:") }
            if (wordsItem != null) {
                val wordsAndChapters = wordsItem.text()
                description = "$wordsAndChapters\n\n$description"
            }

            // Genre/Categories
            val categories = document.select(".book-meta-item a[href*=categories]").map { it.text() }
            genre = categories.joinToString()
        }
    }

    /**
     * Extract JavaScript variable value from HTML script tags
     */
    private fun extractJsVariable(html: String, varName: String): String? {
        // Match patterns like: const varName = "value"; or let varName = "value";
        val patterns = listOf(
            Regex("""(?:const|let|var)\s+$varName\s*=\s*"([^"]*)"(?:\s*;)?"""),
            Regex("""(?:const|let|var)\s+$varName\s*=\s*'([^']*)'(?:\s*;)?"""),
            Regex("""["']$varName["']\s*:\s*["']([^"']*)["']"""),
        )

        for (pattern in patterns) {
            val match = pattern.find(html)
            if (match != null) {
                return match.groupValues[1]
            }
        }
        return null
    }

    /**
     * Decode Unicode escape sequences like \u4e00 to actual characters
     */
    private fun decodeUnicodeEscapes(input: String): String = try {
        val pattern = Regex("""\\u([0-9a-fA-F]{4})""")
        val decoded = pattern.replace(input) { matchResult ->
            val codePoint = matchResult.groupValues[1].toInt(16)
            codePoint.toChar().toString()
        }
        decoded.replace("\\/", "/")
    } catch (e: Exception) {
        input.replace("\\/", "/")
    }

    // ======================== Chapters ========================

    private suspend fun fetchGardenChapterListInternal(manga: SManga): List<SChapter> {
        return run fromCallable@{
            try {
                val pathParts = manga.resolvedUrl().removePrefix("/garden/").split("/")
                if (pathParts.size < 2) return@fromCallable emptyList<SChapter>()

                val hexId = pathParts[1]
                val novelUrl = hexToString(hexId)
                val source = resolveGardenSource(pathParts[0], novelUrl)

                val chaptersUrl = "$gardenApiBase/source/$source/chapters?url=${URLEncoder.encode(novelUrl, "UTF-8")}"
                Log.d("TomatoMTL", "Fetching garden chapters from: $chaptersUrl")

                val response = client.get(chaptersUrl, headers, Fetch.XHR)
                val responseBody = response.body.string()

                val chapters = mutableListOf<SChapter>()
                val chapterNames = mutableListOf<String>()

                try {
                    val jsonResult = json.parseToJsonElement(responseBody).jsonObject
                    val iv = jsonResult["iv"]?.jsonPrimitive?.contentOrNull
                    val enc = jsonResult["enc"]?.jsonPrimitive?.contentOrNull

                    if (iv != null && enc != null) {
                        val decrypted = decryptContent(iv, enc)
                        Log.d("TomatoMTL", "Decrypted chapters: ${decrypted.take(500)}...")

                        val decryptedJson = json.parseToJsonElement(decrypted).jsonObject

                        if (decryptedJson["success"]?.jsonPrimitive?.booleanOrNull != true) {
                            val error = decryptedJson["error"]?.jsonPrimitive?.contentOrNull ?: "Unknown error"
                            Log.e("TomatoMTL", "Garden API returned error: $error")
                            return@fromCallable listOf(
                                SChapter.create().apply {
                                    url = manga.resolvedUrl() + "/error"
                                    name = "⚠️ $error"
                                    chapterNumber = 0f
                                },
                            )
                        }

                        val chapterList = decryptedJson["data"]?.jsonArray
                            ?: decryptedJson["chapters"]?.jsonArray

                        chapterList?.forEachIndexed { index, element ->
                            try {
                                val chapterObj = element.jsonObject
                                val chapterName = chapterObj["name"]?.jsonPrimitive?.contentOrNull
                                    ?: chapterObj["title"]?.jsonPrimitive?.contentOrNull
                                    ?: "Chapter ${index + 1}"
                                val cleanedChapterName = cleanHtml(chapterName)
                                val chapterUrl = chapterObj["url"]?.jsonPrimitive?.contentOrNull

                                if (chapterUrl.isNullOrBlank()) {
                                    Log.w("TomatoMTL", "Chapter ${index + 1} has no URL")
                                    return@forEachIndexed
                                }

                                chapters.add(
                                    SChapter.create().apply {
                                        url = "/garden/$source/$hexId/${URLEncoder.encode(chapterUrl, "UTF-8")}-$index"
                                        name = cleanedChapterName
                                        chapterNumber = (index + 1).toFloat()
                                    },
                                )
                                chapterNames.add(cleanedChapterName)
                            } catch (e: Exception) {
                                Log.e("TomatoMTL", "Error parsing garden chapter $index: ${e.message}")
                            }
                        }

                        // Translate chapter names in batch if needed
                        if (chapters.isNotEmpty() && chapterNames.any { needsTranslation(it) }) {
                            try {
                                val translatedNames = translateTitles(chapterNames)
                                chapters.forEachIndexed { index, chapter ->
                                    if (index < translatedNames.size) {
                                        chapter.name = translatedNames[index]
                                    }
                                }
                            } catch (e: Exception) {
                                Log.e("TomatoMTL", "Error translating chapter names: ${e.message}")
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e("TomatoMTL", "Garden API error: ${e.message}", e)

                    chapters.add(
                        SChapter.create().apply {
                            url = manga.resolvedUrl() + "/0"
                            name = "⚠️ Login Required"
                            chapterNumber = 0f
                        },
                    )
                }

                chapters.ifEmpty {
                    listOf(
                        SChapter.create().apply {
                            url = manga.resolvedUrl() + "/info"
                            name = "⚠️ Garden novels require login on TomatoMTL website"
                            chapterNumber = 0f
                        },
                    )
                }.sortedByDescending { it.chapterNumber }
            } catch (e: Exception) {
                Log.e("TomatoMTL", "Error fetching garden chapter list: ${e.message}")
                listOf(
                    SChapter.create().apply {
                        url = manga.resolvedUrl() + "/error"
                        name = "Error loading chapters: ${e.message}"
                        chapterNumber = 0f
                    },
                )
            }
        }
    }

    private suspend fun parseChapterListHtml(response: Response): List<SChapter> {
        val document = response.asJsoup()
        val chapters = mutableListOf<SChapter>()
        val chapterNames = mutableListOf<String>()

        val chapterLinks =
            document.select(".chapter-link, a[href*='/book/'][href*='/'], a[href*='/garden/']")

        chapterLinks.forEach { link ->
            try {
                val href = link.attr("href")
                if (href.isBlank() || href == "#" || !isChapterUrl(href)) return@forEach

                // Extract and clean chapter name
                val rawChapterName = link.text().ifBlank {
                    link.attr("title").ifBlank { "Chapter" }
                }
                val chapterName = cleanHtml(rawChapterName)

                val chapter = SChapter.create().apply {
                    url = if (href.startsWith("http")) {
                        href.removePrefix(baseUrl)
                    } else {
                        href
                    }
                    name = chapterName

                    val chapterNumMatch = Regex("""#?(\d+)""").find(
                        link.selectFirst(".chapter-number")?.text() ?: chapterName,
                    )
                    chapterNumber = chapterNumMatch?.groupValues?.get(1)?.toFloatOrNull() ?: -1f
                }

                // Avoid duplicates
                if (chapters.none { it.url == chapter.url }) {
                    chapters.add(chapter)
                    chapterNames.add(chapterName)
                }
            } catch (e: Exception) {
                Log.e("TomatoMTL", "Error parsing chapter: ${e.message}")
            }
        }

        // Translate chapter names in batch if needed
        if (chapters.isNotEmpty() && chapterNames.any { needsTranslation(it) }) {
            try {
                val translatedNames = translateTitles(chapterNames)
                chapters.forEachIndexed { index, chapter ->
                    if (index < translatedNames.size) {
                        chapter.name = translatedNames[index]
                    }
                }
            } catch (e: Exception) {
                Log.e("TomatoMTL", "Error translating chapter names: ${e.message}")
            }
        }

        // Sort by chapter number in descending order (newest first)
        return chapters.sortedByDescending { it.chapterNumber }
    }

    /**
     * Fetch chapter list for non-garden novels using the catalog API
     */
    private suspend fun fetchRegularChapterListInternal(manga: SManga): List<SChapter> {
        return run fromCallable@{
            val bookId = manga.resolvedUrl().removePrefix("/book/").split("/").firstOrNull()
            if (bookId.isNullOrBlank()) {
                return@fromCallable parseChapterListHtml(
                    client.get("$baseUrl${manga.resolvedUrl()}", headers, Fetch.DOCUMENT),
                )
            }

            val catalogUrl = "$baseUrl/catalog/$bookId"
            Log.d("TomatoMTL", "Fetching catalog: $catalogUrl")

            val response = client.get(catalogUrl, headers, Fetch.XHR)
            val responseBody = response.body.string()

            val chapters = mutableListOf<SChapter>()
            val chapterNames = mutableListOf<String>()

            try {
                // The catalog endpoint now returns a plain JSON array of chapters.
                val chapterArray = resolveCatalogArray(responseBody)

                chapterArray?.forEachIndexed { index, element ->
                    try {
                        val chapterObj = element.jsonObject
                        val rawTitle = chapterObj["title"]?.jsonPrimitive?.contentOrNull
                            ?: chapterObj["name"]?.jsonPrimitive?.contentOrNull
                            ?: "Chapter ${index + 1}"
                        val chapterId = chapterObj["id"]?.jsonPrimitive?.contentOrNull
                            ?: chapterObj["item_id"]?.jsonPrimitive?.contentOrNull
                            ?: chapterObj["chapter_id"]?.jsonPrimitive?.contentOrNull
                            ?: return@forEachIndexed

                        // Decode unicode escapes and HTML entities in title
                        val withUnicodeDecoded = decodeUnicodeEscapes(rawTitle)
                        val chapterTitle = cleanHtml(withUnicodeDecoded)

                        chapters.add(
                            SChapter.create().apply {
                                url = "/book/$bookId/$chapterId"
                                name = chapterTitle
                                chapterNumber = (index + 1).toFloat()
                            },
                        )
                        chapterNames.add(chapterTitle)
                    } catch (e: Exception) {
                        Log.e("TomatoMTL", "Error parsing catalog chapter $index: ${e.message}")
                    }
                }

                // Translate chapter names in batch if needed
                if (chapters.isNotEmpty() && chapterNames.any { needsTranslation(it) }) {
                    try {
                        val translatedNames = translateTitles(chapterNames)
                        chapters.forEachIndexed { index, chapter ->
                            if (index < translatedNames.size) {
                                chapter.name = translatedNames[index]
                            }
                        }
                    } catch (e: Exception) {
                        Log.e("TomatoMTL", "Error translating chapter names: ${e.message}")
                    }
                }
            } catch (e: Exception) {
                Log.e("TomatoMTL", "Error parsing catalog: ${e.message}")
            }

            if (chapters.isEmpty()) {
                return@fromCallable parseChapterListHtml(
                    client.get("$baseUrl${manga.resolvedUrl()}", headers, Fetch.DOCUMENT),
                )
            }

            // Sort chapters by chapter_number descending (newest first)
            chapters.sortedByDescending { it.chapterNumber }
        }
    }

    // Resolve the chapter array from a /catalog response. Handles the current plain-array
    // payload and the legacy encrypted {iv, enc} object (whose decrypted body is an array,
    // or an object nesting the array under "data"/"chapters").
    private fun resolveCatalogArray(responseBody: String): JsonArray? {
        Log.d("TomatoMTL", "Catalog raw: ${responseBody.take(400)}")
        val root = json.parseToJsonElement(responseBody)
        if (root is JsonArray) return root
        if (root !is JsonObject) return null

        val iv = root["iv"]?.jsonPrimitive?.contentOrNull
        val enc = root["enc"]?.jsonPrimitive?.contentOrNull
        if (iv != null && enc != null) {
            val decrypted = decryptContent(iv, enc)
            Log.d("TomatoMTL", "Decrypted catalog: ${decrypted.take(500)}...")
            return when (val el = json.parseToJsonElement(decrypted)) {
                is JsonArray -> el
                is JsonObject -> el["data"]?.jsonArray ?: el["chapters"]?.jsonArray
                else -> null
            }
        }
        return root["data"]?.jsonArray ?: root["chapters"]?.jsonArray
    }

    private fun isChapterUrl(href: String): Boolean {
        // Garden chapter: /garden/{source}/{hex}/{chapter_id}
        // Regular chapter: /book/{book_id}/{chapter_id}
        val gardenPattern = Regex("""/garden/[^/]+/[^/]+/[^/]+""")
        val bookPattern = Regex("""/book/\d+/\d+""")
        return gardenPattern.containsMatchIn(href) || bookPattern.containsMatchIn(href)
    }

    // ======================== Pages ========================

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val url = if (chapter.url.startsWith("http")) chapter.url else "$baseUrl${chapter.url}"
        return listOf(Page(0, url))
    }

    // ======================== Page Text (Novel) ========================

    override suspend fun fetchPageText(page: Page): String {
        val chapterUrl = if (page.url.startsWith("http")) page.url else baseUrl + page.url
        Log.d("TomatoMTL", "Fetching chapter content: $chapterUrl")

        val isGarden = chapterUrl.contains("/garden/")

        return if (isGarden) {
            fetchGardenChapter(chapterUrl)
        } else {
            fetchRegularChapter(chapterUrl)
        }
    }

    private suspend fun fetchGardenChapter(chapterUrl: String): String {
        val pathString = if (chapterUrl.startsWith("http")) {
            chapterUrl.substringAfter("/garden/", "")
        } else {
            chapterUrl.removePrefix("/garden/")
        }

        val pathParts = pathString.split("/")
        if (pathParts.size < 3 || pathString.isEmpty()) return "Invalid chapter URL format"

        // pathParts[1] is the hex novel URL - used to resolve the provider id
        // pathParts[2] contains {encoded_chapter_url}-{index}
        val source = resolveGardenSource(pathParts[0], hexToString(pathParts[1]))
        val chapterPart = pathParts[2]

        val lastDashIdx = chapterPart.lastIndexOf("-")
        val encodedChapterUrl = if (lastDashIdx > 0) {
            chapterPart.substring(0, lastDashIdx)
        } else {
            chapterPart
        }

        // Decode the chapter URL
        val chapterApiUrl = try {
            URLDecoder.decode(encodedChapterUrl, "UTF-8")
        } catch (e: Exception) {
            encodedChapterUrl
        }

        Log.d("TomatoMTL", "Garden chapter fetch - source: $source, chapterUrl: $chapterApiUrl")

        if (source.isEmpty()) return "Invalid source in garden URL"

        // API endpoint: GET /api/source/{source}/chapter?url={encoded_chapter_url}
        val apiUrl = "$gardenApiBase/source/$source/chapter?url=${URLEncoder.encode(chapterApiUrl, "UTF-8")}"

        val apiResponse = client.get(apiUrl, headers, Fetch.XHR, ensureSuccess = false)
        val responseBody = apiResponse.body.string()

        return try {
            if (apiResponse.code == 404) {
                return "Chapter not found (404)"
            }

            val jsonResult = json.parseToJsonElement(responseBody).jsonObject
            val iv = jsonResult["iv"]?.jsonPrimitive?.contentOrNull
            val enc = jsonResult["enc"]?.jsonPrimitive?.contentOrNull

            if (iv != null && enc != null) {
                val decrypted = decryptContent(iv, enc)
                Log.d("TomatoMTL", "Decrypted garden chapter: ${decrypted.take(200)}...")

                val decryptedJson = json.parseToJsonElement(decrypted).jsonObject

                if (decryptedJson["success"]?.jsonPrimitive?.booleanOrNull != true) {
                    val error = decryptedJson["error"]?.jsonPrimitive?.contentOrNull ?: "Unknown error"
                    return "Failed to load chapter: $error"
                }

                val data = decryptedJson["data"]?.jsonObject
                val content = data?.get("content")?.jsonPrimitive?.contentOrNull
                    ?: data?.get("text")?.jsonPrimitive?.contentOrNull

                if (content.isNullOrBlank()) {
                    return "Chapter content is empty. This source may require authentication on the TomatoMTL website."
                }

                // Sanitize and process content
                val sanitizedContent = sanitizeChapterContent(content)
                processAndTranslate(sanitizedContent)
            } else {
                val error = jsonResult["error"]?.jsonPrimitive?.contentOrNull
                if (error != null) return error

                "Failed to load chapter content - missing encryption data"
            }
        } catch (e: Exception) {
            Log.e("TomatoMTL", "Error fetching garden chapter: ${e.message}", e)
            if (responseBody.contains("404")) return "Chapter not found"
            "Error loading chapter: ${e.message}"
        }
    }
    private fun sanitizeChapterContent(raw: String): String {
        if (raw.isBlank()) return ""

        var content = raw
            .replace(Regex("</img\\s*>", RegexOption.IGNORE_CASE), "")
            .replace("\r\n", "\n")
            .replace("\u00a0", " ")
            .replace(Regex("""\{!-- PGC_VOICE:[\s\S]*? --\}\n本节目由番茄畅听出品[，。]*.*?\n""", RegexOption.IGNORE_CASE), "")

        if (Regex("<[a-z][\\s\\S]*>", RegexOption.IGNORE_CASE).containsMatchIn(content)) {
            val doc = Jsoup.parse(content)
            content = doc.body().text()
        }

        // Always decode HTML entities (&#39; → ', &amp; → &, etc.)
        content = Parser.unescapeEntities(content, false)

        return content.split("\n")
            .map { it.replace(Regex("\\s+"), " ").trim() }
            .filter { it.isNotBlank() }
            .joinToString("\n")
    }

    private suspend fun fetchRegularChapter(chapterUrl: String): String {
        val fullUrl = if (chapterUrl.startsWith("http")) chapterUrl else "$baseUrl$chapterUrl"

        val pathParts = fullUrl.removePrefix("$baseUrl/book/").split("/")
        if (pathParts.size < 2) return "Invalid chapter URL"

        val bookId = pathParts[0]

        val catalogUrl = "$baseUrl/catalog/$bookId"
        return try {
            val catalogResponse = client.get(catalogUrl, headers, Fetch.XHR)
            val catalogBody = catalogResponse.body.string()

            // Catalog is encrypted
            val catalogJson = json.parseToJsonElement(catalogBody).jsonObject
            val iv = catalogJson["iv"]?.jsonPrimitive?.contentOrNull
            val enc = catalogJson["enc"]?.jsonPrimitive?.contentOrNull

            if (iv != null && enc != null) {
                // For now, fetch from HTML page as fallback
                fetchChapterFromHtml(fullUrl)
            } else {
                fetchChapterFromHtml(fullUrl)
            }
        } catch (e: Exception) {
            Log.e("TomatoMTL", "Error fetching regular chapter: ${e.message}")
            fetchChapterFromHtml(fullUrl)
        }
    }

    private suspend fun fetchChapterFromHtml(chapterUrl: String): String {
        val fullUrl = if (chapterUrl.startsWith("http")) chapterUrl else "$baseUrl$chapterUrl"
        val pageResponse = client.get(fullUrl, headers, Fetch.DOCUMENT)
        val pageHtml = pageResponse.body.string()

        // First, try to extract encryptedData from script tags in raw HTML
        val ivMatch = Regex("""["']iv["']\s*:\s*["']([^"']+)["']""").find(pageHtml)
        val encMatch = Regex("""["']enc["']\s*:\s*["']([^"']+)["']""").find(pageHtml)

        if (ivMatch != null && encMatch != null) {
            val iv = ivMatch.groupValues[1]
            val enc = encMatch.groupValues[1]
            Log.d("TomatoMTL", "Found encryptedData in HTML script: iv=${iv.take(20)}...")

            val decrypted = decryptContent(iv, enc)
            if (decrypted.isNotBlank()) {
                val sanitizedContent = sanitizeChapterContent(decrypted)
                return processAndTranslate(sanitizedContent)
            }
        }

        val document = Jsoup.parse(pageHtml)
        // Fallback: try to find chapter content in DOM
        val contentElement =
            document.selectFirst("#chapter-content, .chapter-content, #content, .content")
        if (contentElement != null) {
            return processAndTranslate(contentElement.html())
        }

        return "Could not find chapter content"
    }

    private suspend fun processAndTranslate(content: String): String {
        val translationMode = getTranslationMode()

        if (translationMode != "none" && needsTranslation(content)) {
            return translateContent(content, translationMode)
        }

        return formatContent(content)
    }

    /**
     * Decrypt content using AES-CBC with the unlock code
     * The unlock code is base64 encoded, we decode it and take first 16 bytes for AES-128
     */
    private fun decryptContent(ivBase64: String, encryptedBase64: String): String = try {
        // Decode the key from base64 and take first 16 bytes for AES-128
        val keyBytes = Base64.decode(unlockCode, Base64.DEFAULT).copyOf(16)

        val iv = Base64.decode(ivBase64, Base64.DEFAULT)
        val encrypted = Base64.decode(encryptedBase64, Base64.DEFAULT)

        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        val keySpec = SecretKeySpec(keyBytes, "AES")
        val ivSpec = IvParameterSpec(iv)

        cipher.init(Cipher.DECRYPT_MODE, keySpec, ivSpec)
        val decrypted = cipher.doFinal(encrypted)

        String(decrypted, Charsets.UTF_8)
    } catch (e: Exception) {
        Log.e("TomatoMTL", "Decryption error: ${e.message}")
        ""
    }

    private fun hexToString(hex: String): String = try {
        hex.chunked(2)
            .map { it.toInt(16).toChar() }
            .joinToString("")
    } catch (e: Exception) {
        ""
    }

    private fun needsTranslation(content: String): Boolean {
        val chineseRegex = Regex("[\\u4e00-\\u9fff]")
        val matches = chineseRegex.findAll(content).count()
        return matches > content.length * 0.1
    }

    private fun formatContent(content: String): String = try {
        val jsonArray = json.parseToJsonElement(content).jsonArray
        jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull }
            .joinToString("\n\n") { "<p>$it</p>" }
    } catch (e: Exception) {
        content.split("\n")
            .filter { it.isNotBlank() }
            .joinToString("\n") { "<p>$it</p>" }
    }

    private suspend fun translateContent(content: String, mode: String): String = when (mode) {
        "google" -> translateWithGoogle(content)
        "google2" -> translateWithGoogle2(content)
        "gemini" -> translateWithGemini(content)
        "bing" -> translateWithBing(content)
        "longcat" -> translateWithLongcat(content)
        "yandex" -> translateWithYandex(content)
        else -> formatContent(content)
    }

    private suspend fun translateWithGoogle(content: String): String {
        try {
            val paragraphs = try {
                json.parseToJsonElement(content).jsonArray
                    .mapNotNull { it.jsonPrimitive.contentOrNull }
            } catch (e: Exception) {
                content.split("\n").filter { it.isNotBlank() }
            }

            if (paragraphs.isEmpty()) return formatContent(content)

            val bodyArray = buildJsonArray {
                add(
                    buildJsonArray {
                        add(
                            buildJsonArray {
                                paragraphs.forEach { add(it) }
                            },
                        )
                        add("zh-CN")
                        add("en")
                    },
                )
                add("te")
            }

            val requestBody = json.encodeToString(JsonArray.serializer(), bodyArray)
                .toRequestBody("application/json+protobuf".toMediaType())

            val translateHeaders = Headers.Builder()
                .add("Content-Type", "application/json+protobuf")
                .add("x-goog-api-key", "AIzaSyATBXajvzQLTDHEQbcpq0Ihe0vWDHmO520")
                .build()

            val response = client.post(
                "https://translate-pa.googleapis.com/v1/translateHtml",
                translateHeaders,
                Fetch.XHR,
                requestBody,
                ensureSuccess = false,
            )
            val responseBody = response.body.string()

            if (!response.isSuccessful) {
                Log.e("TomatoMTL", "Translate API Error: ${response.code}")
                return formatContent(content)
            }

            val responseJson = json.parseToJsonElement(responseBody).jsonArray
            if (responseJson.isNotEmpty() && responseJson[0] is JsonArray) {
                val translations = responseJson[0].jsonArray
                return translations.mapNotNull { it.jsonPrimitive.contentOrNull }
                    .map { cleanHtml(it) }
                    .joinToString("\n") { "<p>$it</p>" }
            }

            return formatContent(content)
        } catch (e: Exception) {
            Log.e("TomatoMTL", "Google translate error: ${e.message}")
            return formatContent(content)
        }
    }

    private suspend fun translateWithGoogle2(content: String): String {
        try {
            val text = try {
                json.parseToJsonElement(content).jsonArray
                    .mapNotNull { it.jsonPrimitive.contentOrNull }
                    .joinToString("\n")
            } catch (e: Exception) {
                content
            }

            val encodedText = URLEncoder.encode(text, "UTF-8")
            val url = "https://translate-pa.googleapis.com/v1/translate?" +
                "params.client=gtx&query.source_language=zh-CN&query.target_language=en" +
                "&query.display_language=en-US&data_types=TRANSLATION&data_types=1" +
                "&key=AIzaSyDLEeFI5OtFBwYBIoK_jj5m32rZK5CkCXA&query.text=$encodedText"

            val response = client.get(url, Headers.Builder().build(), Fetch.XHR)
            val responseBody = response.body.string()

            val responseJson = json.parseToJsonElement(responseBody).jsonObject
            val translation = responseJson["translation"]?.jsonPrimitive?.contentOrNull

            return translation?.split("\n")
                ?.map { cleanHtml(it) }
                ?.filter { it.isNotBlank() }
                ?.joinToString("\n") { "<p>$it</p>" }
                ?: formatContent(content)
        } catch (e: Exception) {
            Log.e("TomatoMTL", "Google2 translate error: ${e.message}")
            return formatContent(content)
        }
    }

    private suspend fun translateWithGemini(content: String): String {
        // Gemini AI translation (currently under maintenance per website)
        return translateWithGoogle(content)
    }

    private suspend fun translateWithLongcat(content: String): String {
        try {
            val paragraphs = try {
                json.parseToJsonElement(content).jsonArray
                    .mapNotNull { it.jsonPrimitive.contentOrNull }
            } catch (e: Exception) {
                content.split("\n").filter { it.isNotBlank() }
            }

            if (paragraphs.isEmpty()) return formatContent(content)

            // Number the paragraphs to help the AI keep input/output 1:1 if needed,
            // or just join them by newline. Let's join by newline.
            val textToTranslate = paragraphs.joinToString("\n")

            val prompt = "You are a translator. Translate the following text into English. Requirements: accurate translation, natural flow, preserve the original style. Translate names and proper nouns. Do not omit any sentence or add extra commentary. Keep line breaks, and the number of output lines must equal the number of input lines.\n\nSource:\n$textToTranslate"

            val requestBody = ChatCompletionRequestDto(
                model = "LongCat-Flash-Chat",
                temperature = 0.2,
                messages = listOf(ChatMessageDto(role = "user", content = prompt)),
            ).toJsonRequestBody()

            val longcatHeaders = Headers.Builder()
                .add("Authorization", "Bearer ${getLongcatApiKey()}")
                .build()

            val response = client.post(
                "https://api.longcat.chat/openai/v1/chat/completions",
                longcatHeaders,
                Fetch.XHR,
                requestBody,
                ensureSuccess = false,
            )
            val responseBody = response.body.string()

            if (!response.isSuccessful) {
                Log.e("TomatoMTL", "LongCat translate failed (${response.code}): $responseBody")
                return translateWithGoogle(content) // fallback
            }

            val jsonElement = json.parseToJsonElement(responseBody).jsonObject
            val translation = jsonElement["choices"]?.jsonArray?.get(0)?.jsonObject
                ?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull

            if (translation.isNullOrBlank()) return formatContent(content)

            return translation.split("\n")
                .map { cleanHtml(it).trim() }
                .filter { it.isNotBlank() }
                .joinToString("\n") { "<p>$it</p>" }
        } catch (e: Exception) {
            Log.e("TomatoMTL", "LongCat translate error: ${e.message}")
            return translateWithGoogle(content) // fallback
        }
    }

    private suspend fun translateWithBing(content: String): String {
        try {
            val text = try {
                json.parseToJsonElement(content).jsonArray
                    .mapNotNull { it.jsonPrimitive.contentOrNull }
                    .joinToString("\n")
            } catch (e: Exception) {
                content
            }

            if (text.isBlank()) return formatContent(content)

            val requestBody = listOf(BingTranslateTextDto(text)).toJsonRequestBody()

            val bingUrl = "https://api.cognitive.microsofttranslator.com/translate?" +
                "from=&to=en&api-version=3.0&textType=html&includeSentenceLength=true"
            val bingHeaders = Headers.Builder()
                .add("Content-Type", "application/json; charset=utf-8")
                .build()

            val response = client.post(bingUrl, bingHeaders, Fetch.XHR, requestBody, ensureSuccess = false)
            val responseBody = response.body.string()

            if (!response.isSuccessful) {
                Log.e("TomatoMTL", "Bing translate failed (${response.code}): $responseBody")
                return translateWithGoogle(content)
            }

            val jsonElement = json.parseToJsonElement(responseBody)

            if (jsonElement !is JsonArray) {
                Log.e("TomatoMTL", "Bing translate API returned non-array response: $responseBody")
                return translateWithGoogle(content)
            }

            val translation = jsonElement[0].jsonObject["translations"]?.jsonArray
                ?.get(0)?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull

            return translation?.split("\n")
                ?.map { cleanHtml(it) }
                ?.filter { it.isNotBlank() }
                ?.joinToString("\n") { "<p>$it</p>" }
                ?: formatContent(content)
        } catch (e: Exception) {
            Log.e("TomatoMTL", "Bing translate error: ${e.message}")
            return translateWithGoogle(content) // Fallback
        }
    }

    private suspend fun translateWithYandex(content: String): String {
        try {
            val text = try {
                json.parseToJsonElement(content).jsonArray
                    .mapNotNull { it.jsonPrimitive.contentOrNull }
                    .joinToString("\n")
            } catch (e: Exception) {
                content
            }

            if (text.isBlank()) return formatContent(content)

            val encodedText = URLEncoder.encode(text, "UTF-8")
            val yandexUrl = "https://translate.yandex.net/api/v1/tr.json/translate?" +
                "lang=zh-en&text=$encodedText&format=html"

            val response = client.get(yandexUrl, Headers.Builder().build(), Fetch.XHR, ensureSuccess = false)
            val responseBody = response.body.string()

            if (!response.isSuccessful) {
                Log.e("TomatoMTL", "Yandex translate failed (${response.code}): $responseBody")
                return translateWithGoogle(content)
            }

            val responseJson = json.parseToJsonElement(responseBody).jsonObject
            val textArray = responseJson["text"]?.jsonArray

            return textArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
                ?.flatMap { it.split("\n") }
                ?.map { cleanHtml(it) }
                ?.filter { it.isNotBlank() }
                ?.joinToString("\n") { "<p>$it</p>" }
                ?: formatContent(content)
        } catch (e: Exception) {
            Log.e("TomatoMTL", "Yandex translate error: ${e.message}")
            return translateWithGoogle(content) // Fallback to Google
        }
    }

    // ======================== Preferences ========================

    private val titleIdRegex = Regex("""\s*\(\s*\d+\s*-\s*\d+\s*\)\s*$""")

    private fun cleanTitle(title: String): String = if (preferences.getBoolean(STRIP_TITLE_ID_KEY, true)) {
        title.replace(titleIdRegex, "").trim()
    } else {
        title
    }

    private fun getTranslationMode(): String = preferences.getString(TRANSLATION_MODE_KEY, "bing") ?: "bing"
    private fun getLongcatApiKey(): String = preferences.getString(LONGCAT_API_KEY, "ak_23m7QG2Hh2lb1jD4053bV6Qf4NF7c") ?: "ak_23m7QG2Hh2lb1jD4053bV6Qf4NF7c"

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = TRANSLATION_MODE_KEY
            title = "Translation Service"
            entries = arrayOf(
                "Bing Translate (fast)",
                "Google Translate (fast)",
                "Google Translate 2 (fast)",
                "LongCat LLM (API Key required)",
                "Gemini AI (under maintenance)",
                "Yandex Translate (fast)",
                "None (Raw Chinese)",
            )
            entryValues = arrayOf("bing", "google", "google2", "longcat", "gemini", "yandex", "none")
            setDefaultValue("bing")
            summary = "%s"
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = STRIP_TITLE_ID_KEY
            title = "Remove ID from title"
            summary = "Strip a trailing ID like \" (1-228)\" from novel titles."
            setDefaultValue(true)
        }.also(screen::addPreference)

        androidx.preference.EditTextPreference(screen.context).apply {
            key = LONGCAT_API_KEY
            title = "LongCat API Key"
            summary = "API key for LongCat Flash Chat translation."
            setDefaultValue("ak_23m7QG2Hh2lb1jD4053bV6Qf4NF7c")
        }.also(screen::addPreference)
    }

    // ======================== Filters ========================

    override val supportsFilterFetching = true

    override suspend fun fetchFilterData(): JsonElement {
        val sites = runCatching { fetchGardenSites() }
            .onFailure { Log.e("TomatoMTL", "Garden sites unavailable: ${it.message}") }
            .getOrDefault(emptyList())
        val tags = runCatching { fetchFanqieTags() }.getOrDefault(emptyMap())
        return FilterDataDto(
            sites = sites,
            theme = tags["Theme"].orEmpty(),
            roles = tags["Roles"].orEmpty(),
            plot = tags["Plot"].orEmpty(),
        ).toJsonElement()
    }

    private suspend fun gardenData(path: String): JsonElement? {
        val body = client.get("$gardenApiBase$path", headers, Fetch.XHR, ensureSuccess = false).body.string()
        val envelope = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val iv = envelope["iv"]?.jsonPrimitive?.contentOrNull ?: return null
        val enc = envelope["enc"]?.jsonPrimitive?.contentOrNull ?: return null
        val result = runCatching { json.parseToJsonElement(decryptContent(iv, enc)).jsonObject }.getOrNull() ?: return null
        if (result["success"]?.jsonPrimitive?.booleanOrNull != true) return null
        return result["data"]
    }

    private suspend fun fetchGardenSites(): List<GardenSiteDto> {
        val items = (gardenData("/sources") as? JsonArray)?.map { it.jsonObject } ?: return emptyList()
        val cache = items.mapNotNull { item ->
            val id = item["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            SourceItem(
                id,
                item["name"]?.jsonPrimitive?.contentOrNull ?: id,
                item["base_url"]?.jsonPrimitive?.contentOrNull ?: "",
                item["regexp"]?.jsonPrimitive?.contentOrNull ?: "",
            )
        }
        preferences.edit().putString(SOURCES_CACHE_KEY, json.encodeToString(cache)).apply()
        return coroutineScope {
            items.mapNotNull { item ->
                val id = item["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                async {
                    GardenSiteDto(
                        id = id,
                        name = item["name"]?.jsonPrimitive?.contentOrNull ?: id,
                        search = item["supports_search"]?.jsonPrimitive?.booleanOrNull == true,
                        tabs = gardenTitles("/source/$id/home"),
                        genres = gardenTitles("/source/$id/genres"),
                    )
                }
            }.awaitAll()
        }
    }

    private suspend fun gardenTitles(path: String): List<String> = runCatching { gardenData(path) as? JsonArray }.getOrNull().orEmpty()
        .mapNotNull { it.jsonObject["title"]?.jsonPrimitive?.contentOrNull }

    // The Fanqie explorer's category ids live in a static script as a JSON object literal.
    private suspend fun fetchFanqieTags(): Map<String, List<FanqieTagDto>> {
        val script = client.get("$baseUrl/assets/js/novel_tags_3.js", headers, Fetch.SCRIPT).body.string()
        val all = json.parseToJsonElement(script.substring(script.indexOf('{'), script.lastIndexOf('}') + 1))
            .jsonObject["All"]?.jsonObject ?: return emptyMap()
        return all.mapValues { (_, group) ->
            group.jsonObject.map { (id, tag) ->
                val obj = tag.jsonObject
                val en = obj["en"]?.jsonPrimitive?.contentOrNull
                val zh = obj["name"]?.jsonPrimitive?.contentOrNull
                FanqieTagDto(id, listOfNotNull(en, zh?.let { "($it)" }).joinToString(" ").ifEmpty { id })
            }.sortedBy { it.name }
        }
    }

    override fun getFilterList(data: JsonElement?): FilterList {
        val filterData = data?.let { runCatching { it.parseAs<FilterDataDto>() }.getOrNull() } ?: FilterDataDto()
        val sites = filterData.sites
        val filters = mutableListOf<Filter<*>>()

        filters.add(Filter.Header("Search: the text query runs on every ticked source"))
        filters.add(
            SearchTargetsFilter(
                listOf(TargetCheckBox("TomatoMTL library", SEARCH_LIBRARY, true)) +
                    sites.filter { it.search }.map { TargetCheckBox(it.name, it.id, false) },
            ),
        )
        filters.add(SearchStatusFilter())
        filters.add(SearchWordCountFilter())
        filters.add(SearchSortFilter())

        filters.add(Filter.Separator())
        filters.add(Filter.Header("Browse: used when the search box is empty"))
        filters.add(
            BrowseFilter(
                listOf(
                    Pair("TomatoMTL library", BROWSE_LIBRARY),
                    Pair("Fanqie explorer", BROWSE_FANQIE),
                ) + sites.map { Pair("Garden: ${it.name}", it.id) },
            ),
        )
        if (sites.isEmpty()) {
            filters.add(Filter.Header("Log in to TomatoMTL in WebView, then reset to load the Garden sites"))
        }

        filters.add(Filter.Separator())
        filters.add(Filter.Header("TomatoMTL library"))
        filters.add(CategoryFilter(getCategories()))
        filters.add(GenderFilter())
        filters.add(CreationStatusFilter())
        filters.add(WordCountFilterCategory())
        filters.add(SortFilterCategory())

        filters.add(Filter.Separator())
        filters.add(Filter.Header("Fanqie explorer (the first category set wins)"))
        filters.add(FanqieGenderFilter())
        filters.add(FanqieStatusFilter())
        filters.add(FanqieWordCountFilter())
        filters.add(FanqieSortFilter())
        filters.add(FanqieThemeFilter(filterData.theme))
        filters.add(FanqieRolesFilter(filterData.roles))
        filters.add(FanqiePlotFilter(filterData.plot))

        sites.filter { it.tabs.isNotEmpty() || it.genres.isNotEmpty() }.forEach { site ->
            filters.add(Filter.Separator())
            filters.add(Filter.Header("Garden: ${site.name}"))
            filters.add(GardenListFilter(site))
        }

        return FilterList(filters)
    }

    /**
     * Read the full cached source list, refreshing from the API if missing.
     * Must only be called from a background thread (performs network on refresh).
     */
    private fun getSourceItems(): List<SourceItem> {
        val cached = preferences.getString(SOURCES_CACHE_KEY, null)
        if (cached != null) {
            try {
                val items = json.decodeFromString<List<SourceItem>>(cached)
                // Old cache format lacked baseUrl/regexp - refresh to get the URL patterns
                if (items.any { it.regexp.isNotBlank() || it.baseUrl.isNotBlank() }) {
                    return items
                }
            } catch (e: Exception) {
                Log.e("TomatoMTL", "Error reading cached sources: ${e.message}")
            }
        }
        refreshSources()
        return preferences.getString(SOURCES_CACHE_KEY, null)?.let {
            try {
                json.decodeFromString<List<SourceItem>>(it)
            } catch (e: Exception) {
                null
            }
        } ?: emptyList()
    }

    /**
     * Resolve the garden provider id for a novel URL. Older versions stored a source id
     * derived from the upstream host (e.g. "api"), which the garden API rejects with
     * "provider not found". When the stored id is not a known provider, match the novel
     * URL against each provider's URL pattern / base_url to recover the real id.
     */
    private fun resolveGardenSource(source: String, novelUrl: String): String {
        val sources = getSourceItems()
        if (sources.isEmpty() || sources.any { it.id == source }) return source

        val match = sources.firstOrNull { item ->
            item.regexp.isNotBlank() &&
                try {
                    Regex(item.regexp).containsMatchIn(novelUrl)
                } catch (e: Exception) {
                    false
                }
        } ?: sources.firstOrNull { item ->
            item.baseUrl.isNotBlank() && novelUrl.startsWith(item.baseUrl)
        }

        if (match != null) {
            Log.d("TomatoMTL", "Resolved garden source '$source' -> '${match.id}' for $novelUrl")
        }
        return match?.id ?: source
    }

    // Intentionally kept blocking: getFilterList() (a synchronous override) fires this off via a
    // bare Thread{} when the source cache is empty, so it cannot call a suspend function here.
    private fun refreshSources() {
        try {
            val response = client.newCall(Request.Builder().url("$gardenApiBase/sources").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()).execute()
            val responseBody = response.body.string()
            val jsonResult = json.parseToJsonElement(responseBody).jsonObject

            val iv = jsonResult["iv"]?.jsonPrimitive?.contentOrNull
            val enc = jsonResult["enc"]?.jsonPrimitive?.contentOrNull

            if (iv != null && enc != null) {
                val decrypted = decryptContent(iv, enc)
                val result = json.parseToJsonElement(decrypted).jsonObject

                if (result["success"]?.jsonPrimitive?.contentOrNull?.toBoolean() == true) {
                    val sourcesArray = result["data"]?.jsonArray
                    if (sourcesArray != null) {
                        val sources = sourcesArray.mapNotNull { element ->
                            val obj = element.jsonObject
                            val srcId = obj["id"]?.jsonPrimitive?.contentOrNull
                                ?: return@mapNotNull null
                            val srcName = obj["name"]?.jsonPrimitive?.contentOrNull ?: srcId
                            val srcBaseUrl = obj["base_url"]?.jsonPrimitive?.contentOrNull ?: ""
                            val srcRegexp = obj["regexp"]?.jsonPrimitive?.contentOrNull ?: ""
                            SourceItem(srcId, srcName, srcBaseUrl, srcRegexp)
                        }
                        preferences.edit()
                            .putString(SOURCES_CACHE_KEY, json.encodeToString(sources))
                            .apply()
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("TomatoMTL", "Error refreshing sources: ${e.message}")
        }
    }

    private fun getCategories(): List<Pair<String, String>> = listOf(
        Pair("", "Any"),
        Pair("1", "Urban"),
        Pair("7", "Fantasy"),
        Pair("23", "Farming"),
        Pair("12", "History"),
        Pair("538", "Doujin"),
        Pair("8", "Post-apocalyptic Sci-Fi"),
        Pair("259", "Fantasy Xianxia"),
        Pair("746", "Gaming And Sports"),
        Pair("100", "Supernatural"),
        Pair("27", "Warlord As A Live-In Son-in-Law"),
        Pair("26", "Divine Doctor"),
        Pair("10", "Suspense"),
        Pair("751", "Suspense And Supernatural"),
        Pair("37", "Transmigration"),
        Pair("36", "Rebirth"),
        Pair("262", "Urban Brainstorming"),
        Pair("124", "Urban Cultivation"),
        Pair("19", "System"),
        Pair("25", "Live-in Son-in-law"),
        Pair("20", "Divine Tycoon"),
        Pair("261", "Urban Daily Life"),
        Pair("522", "Face-Slapping Moments"),
        Pair("2", "Urban Life"),
        Pair("273", "Ancient History"),
        Pair("373", "Journey To The West Derivative"),
        Pair("90", "Genius"),
        Pair("71", "Myriad Worlds And Realms"),
        Pair("17", "Antique Appraisal"),
        Pair("263", "Urban Farming"),
        Pair("61", "Mystery And Deduction"),
        Pair("452", "Alternate History"),
        Pair("511", "Eastern Fantasy"),
        Pair("16", "Martial Arts"),
        Pair("375", "Special Forces"),
        Pair("81", "Tomb Raiding"),
        Pair("80", "Way Of The Sword"),
        Pair("44", "Space/Dimension"),
        Pair("384", "Invincible"),
        Pair("67", "Three Kingdoms"),
        Pair("75", "Food Delivery"),
        Pair("42", "Stay-at-Home Dad"),
        Pair("11", "Countryside"),
        Pair("68", "Apocalypse"),
        Pair("516", "Urban Superpowers"),
        Pair("40", "Islands"),
        Pair("39", "Anime/2D Culture"),
        Pair("66", "Prehistoric/Mythical Era"),
        Pair("379", "Survival"),
        Pair("15", "Sports"),
        Pair("91", "Multiple Heroines"),
        Pair("92", "Cunning And Manipulative"),
        Pair("389", "Single Female Heroine"),
        Pair("369", "Villain"),
        Pair("381", "Chat Groups"),
        Pair("382", "Transmigration Into A Book"),
        Pair("374", "Marvel"),
        Pair("368", "Naruto"),
        Pair("376", "Dragon Ball"),
        Pair("371", "Pokémon"),
        Pair("370", "Pirates"),
        Pair("367", "Ultraman Doujin"),
        Pair("465", "Comprehensive Anime"),
        Pair("718", "Anime Derivatives"),
    )

    companion object {
        private const val TRANSLATION_MODE_KEY = "translationMode"
        private const val STRIP_TITLE_ID_KEY = "stripTitleId"
        private const val SOURCES_CACHE_KEY = "sourcesCache"
        private const val LONGCAT_API_KEY = "longcatApiKey"
        private const val USER_AGENT = "Tsundoku"
        private const val GARDEN_HOST = "tomato-garden-api.tomatomtl.com"
        private const val SEARCH_LIBRARY = "library"
        private const val BROWSE_LIBRARY = "library"
        private const val BROWSE_FANQIE = "fanqie"
    }
}

private class SearchStatusFilter :
    SelectFilter(
        "Update Status",
        arrayOf(
            Pair("Any", ""),
            Pair("Completed", "completed"),
            Pair("Completed within 6 months", "completed_6m"),
            Pair("Ongoing", "ongoing"),
            Pair("Updated within 3 days", "3day"),
            Pair("Updated within 7 days", "7day"),
            Pair("Updated within 1 month", "1month"),
        ),
    )

private class SearchWordCountFilter :
    SelectFilter(
        "Word Count",
        arrayOf(
            Pair("Any", ""),
            Pair("≤ 100K words", "lte10"),
            Pair("≤ 300K words", "lte30"),
            Pair("≤ 500K words", "lte50"),
            Pair("≥ 300K words", "gte30"),
            Pair("≥ 500K words", "gte50"),
            Pair("≥ 1M words", "gte100"),
            Pair("≥ 2M words", "gte200"),
            Pair("≥ 3M words", "gte300"),
            Pair("≥ 5M words", "gte500"),
        ),
    )

private class SearchSortFilter :
    SelectFilter(
        "Sort Order",
        arrayOf(
            Pair("Default", ""),
            Pair("Newly Created", "new_book"),
            Pair("High Rating", "score"),
            Pair("Word Count", "word_number"),
            Pair("New Update", "new_update"),
        ),
    )

// Category Browse Filters
private class CategoryFilter(categories: List<Pair<String, String>>) :
    SelectFilter(
        "Category",
        categories.map { Pair(it.second, it.first) }.toTypedArray(),
    )

private class GenderFilter :
    SelectFilter(
        "Gender",
        arrayOf(
            Pair("Male", "1"),
            Pair("Female", "0"),
        ),
    )

private class CreationStatusFilter :
    SelectFilter(
        "Creation Status",
        arrayOf(
            Pair("All", "creation_status_default"),
            Pair("Completed", "creation_status_end"),
            Pair("Ongoing", "creation_status_loading"),
        ),
    )

private class WordCountFilterCategory :
    SelectFilter(
        "Word Count",
        arrayOf(
            Pair("All", "word_num_default"),
            Pair("< 10k", "word_num_lte10"),
            Pair("10k - 50k", "word_num_10_50"),
            Pair("50k - 100k", "word_num_50_100"),
            Pair("100k - 200k", "word_num_100_200"),
            Pair("200k - 300k", "word_num_200_300"),
            Pair("≥ 300k", "word_num_gte300"),
        ),
    )

private class SortFilterCategory :
    SelectFilter(
        "Sort By",
        arrayOf(
            Pair("Default", "sort_default"),
            Pair("New Books", "sort_new_book"),
            Pair("High Rating", "sort_score"),
            Pair("Word Count", "sort_word_number"),
        ),
    )

private class TargetCheckBox(name: String, val id: String, state: Boolean) : Filter.CheckBox(name, state)

private class SearchTargetsFilter(targets: List<TargetCheckBox>) : Filter.Group<TargetCheckBox>("Search in", targets) {
    fun selected(): List<String> = state.filter { it.state }.map { it.id }
}

private class BrowseFilter(private val targets: List<Pair<String, String>>) : Filter.Select<String>("Browse", targets.map { it.first }.toTypedArray()) {
    fun selected(): String = targets[state].second
}

private class GardenListFilter(site: GardenSiteDto) :
    Filter.Select<String>(
        site.name,
        (site.tabs.map { "List: $it" } + site.genres.map { "Genre: $it" }).toTypedArray(),
    ) {
    val siteId = site.id
    private val paths = site.tabs.indices.map { "home/$it" } + site.genres.indices.map { "genre/$it" }
    fun selected(): String = paths.getOrElse(state) { "home/0" }
}

private class FanqieGenderFilter : SelectFilter("Gender", arrayOf(Pair("All", "-1"), Pair("Male", "1"), Pair("Female", "0")))

private class FanqieStatusFilter : SelectFilter("Status", arrayOf(Pair("All", "-1"), Pair("Completed", "0"), Pair("Ongoing", "1")))

private class FanqieWordCountFilter :
    SelectFilter(
        "Word Count",
        arrayOf(
            Pair("All", "-1"),
            Pair("Below 300k", "0"),
            Pair("300k-500k", "1"),
            Pair("500k-1M", "2"),
            Pair("1M-2M", "3"),
            Pair("Above 2M", "4"),
        ),
    )

private class FanqieSortFilter : SelectFilter("Sort", arrayOf(Pair("Most Popular", "0"), Pair("Latest", "1"), Pair("Word Count", "2")))

private class FanqieThemeFilter(tags: List<FanqieTagDto>) : SelectFilter("Theme", fanqieOptions(tags))

private class FanqieRolesFilter(tags: List<FanqieTagDto>) : SelectFilter("Roles", fanqieOptions(tags))

private class FanqiePlotFilter(tags: List<FanqieTagDto>) : SelectFilter("Plot", fanqieOptions(tags))

private fun fanqieOptions(tags: List<FanqieTagDto>): Array<Pair<String, String>> = (listOf(Pair("Any", "-1")) + tags.map { Pair(it.name, it.id) }).toTypedArray()

private open class SelectFilter(
    displayName: String,
    val options: Array<Pair<String, String>>,
    defaultIndex: Int = 0,
) : Filter.Select<String>(displayName, options.map { it.first }.toTypedArray(), defaultIndex) {
    fun toUriPart(): String = options[state].second
}
