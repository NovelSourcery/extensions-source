package eu.kanade.tachiyomi.novelextension.en.kdtnovels

import android.util.Base64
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
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.utils.SlugPath
import keiyoushi.utils.extractNextJs
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonElement
import keiyoushi.utils.toJsonRequestBody
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.security.MessageDigest
import kotlin.time.Duration.Companion.seconds

@Source
abstract class KdtNovels :
    KeiSource(),
    NovelSource,
    ConfigurableSource {

    override val supportsLatest = false

    override val supportsFilterFetching = true

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 2, period = 1.seconds)

    // Cloudflare blocks requests that send fetch metadata without a browser Accept-Language.
    override fun Headers.Builder.configureHeaders(): Headers.Builder = set("Accept-Language", "en-US,en;q=0.9")

    private val preferences by getPreferencesLazy()

    private val readerMutex = Mutex()

    private val mangaPath = SlugPath("/series/", "/")
    private val chapterPath = SlugPath("/", "/")

    override suspend fun getPopularManga(page: Int): MangasPage {
        val document = client.get("$baseUrl/?page=$page", headers, Fetch.DOCUMENT).asJsoup()
        return document.parseSeriesPage(page)
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage = getPopularManga(page)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = "$baseUrl/search/".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .apply {
                if (query.isNotBlank()) addQueryParameter("q", query)
                filters.firstInstanceOrNull<GenreFilter>()?.toValue()?.let { addQueryParameter("genre", it) }
                filters.firstInstanceOrNull<StatusFilter>()?.toValue()?.let { addQueryParameter("status", it) }
                filters.firstInstanceOrNull<TypeFilter>()?.toValue()?.let { addQueryParameter("novel_type", it) }
            }.build()

        val document = client.get(url, headers, Fetch.DOCUMENT).asJsoup()
        return document.parseSeriesPage(page)
    }

    private fun Document.parseSeriesPage(page: Int): MangasPage {
        val mangas = select("a[href^=\"/series/\"]:has(h3)").map { card ->
            SManga.create().apply {
                title = card.selectFirst("h3")!!.text()
                url = mangaPath.slug(card.attr("href"))
                thumbnail_url = decodeImgSrc(card.selectFirst("img")?.attr("src"))
            }
        }
        val hasNextPage = selectFirst("a[href*=\"page=${page + 1}\"]") != null
        return MangasPage(mangas, hasNextPage)
    }

    override fun getMangaUrl(manga: SManga): String = mangaPath.absolute(baseUrl, manga.url)

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (!url.encodedPath.startsWith("/series/")) return null
        val slug = mangaPath.slug(url.encodedPath)
        val response = client.get(mangaPath.absolute(baseUrl, slug), headers, Fetch.DOCUMENT, ensureSuccess = false)
        if (!response.isSuccessful) return null
        return parseMangaDetails(response.asJsoup()).apply { this.url = slug }
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(mangaPath.absolute(baseUrl, manga.url), headers, Fetch.DOCUMENT).asJsoup()
        val updatedManga = parseMangaDetails(document)
        val updatedChapters = document.extractNextJs<ChapterVolumesDto>()?.let { parseChapterList(it) }.orEmpty()
        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private fun parseMangaDetails(document: Document): SManga = SManga.create().apply {
        document.select("noscript").remove()
        title = document.selectFirst("h1")!!.text()
        thumbnail_url = decodeImgSrc(document.selectFirst(COVER_SELECTOR)?.attr("src"))

        val infoParagraph = document.select("p")
            .firstOrNull { it.selectFirst("svg") == null && it.selectFirst("span") != null }
        val infoSpans = infoParagraph?.select("span").orEmpty()
        author = infoSpans.getOrNull(0)?.text()?.takeIf { it.isNotEmpty() }
        artist = infoSpans.getOrNull(1)?.text()?.takeIf { it.isNotEmpty() }

        genre = document.select("a[href*=\"/search/?genre=\"]").eachText().joinToString().takeIf { it.isNotEmpty() }

        val badge = document.selectFirst("h1")?.parent()?.selectFirst("span")?.ownText()
        status = when (badge?.lowercase()) {
            "completed" -> SManga.COMPLETED
            "hiatus" -> SManga.ON_HIATUS
            "dropped" -> SManga.CANCELLED
            else -> SManga.ONGOING
        }

        // The RSC synopsis is sometimes an outlined text chunk split across scripts, so read the rendered DOM.
        description = document.selectFirst("div.reader-content")?.formattedText()
    }

    private fun parseChapterList(data: ChapterVolumesDto): List<SChapter> {
        val showLocked = preferences.getBoolean(PREF_SHOW_LOCKED, false)
        // Chapter numbers restart every volume, so number by overall position to keep volumes ordered.
        return data.groups
            .flatMap { group -> group.chapters.map { group.label to it } }
            .mapIndexedNotNull { index, (volume, chapter) -> chapter.toSChapter(volume, index + 1f, showLocked) }
            .reversed()
    }

    override fun getChapterUrl(chapter: SChapter): String = chapterPath.absolute(baseUrl, chapter.url)

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapterPath.absolute(baseUrl, chapter.url)))

    override suspend fun fetchPageText(page: Page): String {
        val slug = chapterPath.slug(page.url.toHttpUrl().encodedPath)
        // The kdt_reader cookie lives in the shared cookie jar, so one session at a time.
        val chapter = readerMutex.withLock { readChapter(page.url, slug) }
        if (chapter.readLimit) throw Exception(chapter.readLimitMessage ?: "Read limit reached on KDT Novels")
        val html = chapter.contentHtml
            ?: throw Exception(chapter.message ?: "Chapter content is locked or unavailable on KDT Novels")

        val document = Jsoup.parseBodyFragment(html, baseUrl)
        // The CDN rejects requests without a site Referer; the site's /img/ proxy doesn't.
        document.select("img[src]").forEach { img ->
            val src = img.absUrl("src")
            if (src.isNotEmpty() && !src.startsWith(baseUrl)) {
                img.attr("src", "$baseUrl/img/" + Base64.encodeToString(src.toByteArray(), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP))
            }
        }
        return (document.selectFirst("div.text-content") ?: document.body()).html()
    }

    // The reader API wants a kdt_reader cookie, issued for a ticket from the chapter page plus its proof of work.
    private suspend fun readChapter(chapterUrl: String, slug: String): ReaderChapterDto {
        val reader = client.get(chapterUrl, headers, Fetch.DOCUMENT, CacheControl.FORCE_NETWORK).asJsoup().extractNextJs<ReaderTicketDto>()
            ?: throw Exception("Reader ticket not found on KDT Novels")
        val sessionHeaders = headersBuilder()
            .set("Origin", baseUrl)
            .set("Referer", chapterUrl)
            .set("Sec-Fetch-Site", "same-origin")
            .set("Sec-Fetch-Mode", "cors")
            .set("Sec-Fetch-Dest", "empty")
            .set("x-kdt-reader-bootstrap", "1")
            .build()
        val sessionBody = ReaderSessionDto(reader.slug, reader.ticket, solveProof(reader.challenge, reader.proofBits))
            .toJsonRequestBody()
        client.post("$baseUrl/api/reader/session/", sessionHeaders, Fetch.XHR, sessionBody).close()

        val apiHeaders = headersBuilder().set("Referer", chapterUrl).set("Accept", "application/json").build()
        return client.get("$baseUrl/api/reader/chapter/$slug/", apiHeaders, Fetch.XHR, CacheControl.FORCE_NETWORK, ensureSuccess = false)
            .parseAs<ReaderChapterDto>()
    }

    private fun solveProof(challenge: String, bits: Int): Long {
        if (bits <= 0) return 0
        if (bits > MAX_PROOF_BITS) throw Exception("KDT Novels' reader check is too hard to solve on this device")
        val digest = MessageDigest.getInstance("SHA-256")
        // 16 times the expected number of tries, missing a solution by then is practically impossible.
        for (nonce in 0L until (1L shl (bits + 4))) {
            if (digest.digest("kdt-reader/1:$challenge:$nonce".toByteArray()).hasLeadingZeroBits(bits)) return nonce
        }
        throw Exception("Couldn't solve the KDT Novels reader check")
    }

    private fun ByteArray.hasLeadingZeroBits(bits: Int): Boolean {
        val fullBytes = bits shr 3
        for (i in 0 until fullBytes) if (this[i].toInt() != 0) return false
        val rest = bits and 7
        return rest == 0 || (this[fullBytes].toInt() and 0xFF) shr (8 - rest) == 0
    }

    override suspend fun fetchFilterData(): JsonElement {
        val document = client.get("$baseUrl/search/", headers, Fetch.DOCUMENT).asJsoup()
        return FilterDataDto(
            genres = document.select("select[aria-label*=genre] option[value]:not([value=\"\"])").map {
                FilterOptionDto(it.attr("value"), it.text().replace(COUNT_SUFFIX_REGEX, ""))
            },
            statuses = document.linkOptions("status"),
            types = document.linkOptions("novel_type"),
        ).toJsonElement()
    }

    private fun Document.linkOptions(param: String): List<FilterOptionDto> = select("a[href^=\"/search/?$param=\"]")
        .map { FilterOptionDto(it.attr("href").substringAfter("$param="), it.text()) }
        .distinctBy { it.value }

    override fun getFilterList(data: JsonElement?): FilterList {
        val filterData = data?.parseAs<FilterDataDto>() ?: return FilterList()
        return FilterList(
            GenreFilter(filterData.genres),
            StatusFilter(filterData.statuses),
            TypeFilter(filterData.types),
        )
    }

    private open class SelectFilter(name: String, private val options: List<FilterOptionDto>) : Filter.Select<String>(name, arrayOf("All") + options.map { it.name }) {
        fun toValue(): String? = options.getOrNull(state - 1)?.value
    }

    private class GenreFilter(options: List<FilterOptionDto>) : SelectFilter("Genre", options)
    private class StatusFilter(options: List<FilterOptionDto>) : SelectFilter("Status", options)
    private class TypeFilter(options: List<FilterOptionDto>) : SelectFilter("Type", options)

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_SHOW_LOCKED
            title = "Show locked chapters"
            summary = "Include paywalled chapters in the chapter list (their content can't be read without unlocking them on the site)."
            setDefaultValue(false)
        }.also(screen::addPreference)
    }

    companion object {
        private const val PREF_SHOW_LOCKED = "show_locked_chapters"
        private const val MAX_PROOF_BITS = 28
        private const val COVER_SELECTOR = "button[aria-label*=\"view full size\"] img[src]"
        private val COUNT_SUFFIX_REGEX = Regex("""\s*\(\d+\)$""")
    }
}

private fun Element.formattedText(): String {
    val node = clone()
    node.select("br").forEach { it.after(BREAK_TOKEN) }
    node.select("p, div, li").filter { it !== node }.forEach { it.after(PARAGRAPH_TOKEN) }
    return node.text()
        .replace("​", "")
        .replace(Regex("""\s*$PARAGRAPH_TOKEN\s*"""), "\n\n")
        .replace(Regex("""\s*$BREAK_TOKEN\s*"""), "\n")
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()
}

private const val BREAK_TOKEN = "__KDT_BR__"
private const val PARAGRAPH_TOKEN = "__KDT_P__"

private fun decodeImgSrc(src: String?): String? {
    val encoded = src?.substringAfter("/img/", "")?.takeIf { it.isNotEmpty() } ?: return null
    val padded = encoded + "=".repeat((4 - encoded.length % 4) % 4)
    return try {
        String(Base64.decode(padded, Base64.DEFAULT))
    } catch (_: IllegalArgumentException) {
        null
    }
}

@Serializable
private class FilterDataDto(
    val genres: List<FilterOptionDto>,
    val statuses: List<FilterOptionDto>,
    val types: List<FilterOptionDto>,
)

@Serializable
private class FilterOptionDto(val value: String, val name: String)

@Serializable
private class ReaderTicketDto(val slug: String, val ticket: String, val challenge: String, val proofBits: Int)

@Serializable
private class ReaderSessionDto(val slug: String, val ticket: String, val proof: Long)

@Serializable
private class ReaderChapterDto(
    @SerialName("read_limit") val readLimit: Boolean = false,
    @SerialName("read_limit_message") val readLimitMessage: String? = null,
    @SerialName("content_html") val contentHtml: String? = null,
    val message: String? = null,
)

@Serializable
private class ChapterVolumesDto(val groups: List<VolumeGroupDto>)

@Serializable
private class VolumeGroupDto(val label: String = "", val chapters: List<ChapterDto>)

@Serializable
private class ChapterDto(
    private val slug: String,
    @SerialName("chapter_no") private val chapterNo: String,
    private val subtitle: String? = null,
    private val locked: Boolean = false,
) {
    fun toSChapter(volume: String, number: Float, showLocked: Boolean): SChapter? {
        if (locked && !showLocked) return null
        return SChapter.create().apply {
            url = slug
            chapter_number = number
            name = buildString {
                if (locked) append("🔒 ")
                if (volume.isNotBlank()) append(volume).append(" ")
                append("Ch. ")
                append(chapterNo)
                if (!subtitle.isNullOrBlank()) {
                    append(": ")
                    append(subtitle)
                }
            }
        }
    }
}
