package eu.kanade.tachiyomi.novelextension.all.lunarxnovels

import android.util.Base64
import android.webkit.CookieManager
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.NovelSource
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
import keiyoushi.utils.TURNSTILE_AREA
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.runWebView
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import java.net.URLDecoder
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@Source
abstract class LunarXNovels :
    KeiSource(),
    NovelSource,
    ConfigurableSource {

    private val preferences by getPreferencesLazy()

    private val apiHost by lazy { API_URL.toHttpUrl().host }

    private val readerMutex = Mutex()

    // Logging in through WebView stores the site's bearer token in an "Authorization" cookie;
    // forwarding it lets the API serve chapters the account has unlocked.
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor { chain ->
        val request = chain.request()
        val token = if (request.url.host == apiHost) authToken() else null
        chain.proceed(if (token == null) request else request.newBuilder().header("Authorization", token).build())
    }.rateLimit(2) { it.host == apiHost }

    private fun authToken(): String? = CookieManager.getInstance().getCookie(baseUrl)
        ?.let { AUTH_COOKIE.find(it)?.groupValues?.get(1) }
        ?.let { URLDecoder.decode(it, "UTF-8") }
        ?.ifBlank { null }

    override suspend fun getPopularManga(page: Int): MangasPage = getSearchMangaList(page, "", FilterList())

    // recently-updated ignores page entirely, while recent-uploads (the site's "Latest" grid) paginates.
    override suspend fun getLatestUpdates(page: Int): MangasPage {
        val url = "$API_URL/api/novels/recent-uploads".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            addQueryParameter("limit", PAGE_SIZE.toString())
            if (lang != "all") addQueryParameter("language", lang)
        }.build()
        val result = client.get(url, Fetch.XHR).parseAs<SearchResponse>()
        return MangasPage(result.novels.map { it.toSManga() }, result.page < result.totalPages)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (filters.firstInstanceOrNull<CatalogFilter>()?.selected == "legacy") {
            if (query.isBlank()) return MangasPage(emptyList(), false)
            val url = "$API_URL/api/novels/search".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("page", "1")
                .build()
            // Later pages of this endpoint come back as a bare empty array.
            return MangasPage(client.get(url, Fetch.XHR).parseAs<LegacySearchResponse>().results.novels.map { it.toSManga() }, false)
        }

        val url = "$API_URL/api/novels/db/search".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            addQueryParameter("limit", PAGE_SIZE.toString())
            if (query.isNotBlank()) addQueryParameter("query", query)
            if (lang != "all") addQueryParameter("language", lang)
            filters.firstInstanceOrNull<StatusFilter>()?.selected?.let { addQueryParameter("status", it) }
            filters.firstInstanceOrNull<OriginFilter>()?.selected?.let { addQueryParameter("country", it) }
            filters.firstInstanceOrNull<GenreFilter>()?.selected?.takeIf { it.isNotEmpty() }
                ?.let { addQueryParameter("genres", it.joinToString(",")) }
            val sort = filters.firstInstanceOrNull<SortFilter>()?.selected ?: if (query.isBlank()) "popular" else "relevance"
            addQueryParameter("sort", sort)
        }.build()
        val result = client.get(url, Fetch.XHR).parseAs<SearchResponse>()
        return MangasPage(result.novels.map { it.toSManga() }, result.page < result.totalPages)
    }

    override fun getFilterList(data: JsonElement?) = FilterList(
        CatalogFilter(),
        SortFilter(),
        StatusFilter(),
        OriginFilter(),
        GenreFilter(),
    )

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/novel/${manga.url}"

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host && url.host != "lunarx.to") return null
        val segments = url.pathSegments.filter { it.isNotEmpty() }
        if (segments.size < 2 || segments[0] != "novel") return null
        return fetchDetails(segments[1]).apply { this.url = segments[1] }
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = coroutineScope {
        val details = if (fetchDetails) async { fetchDetails(manga.url) } else null
        val chapterList = if (fetchChapters) async { fetchChapters(manga.url) } else null
        SMangaUpdate(details?.await() ?: manga, chapterList?.await() ?: chapters)
    }

    // Lunar's own novels live under /title; anything else is a legacy (NovelPhoenix-scraped) entry.
    private suspend fun fetchDetails(slug: String): SManga {
        val response = client.get("$API_URL/api/novels/title/$slug", Fetch.XHR, ensureSuccess = false)
        if (response.isSuccessful) return response.parseAs<TitleResponse>().novel.toSManga()
        val code = response.code
        response.close()

        val legacy = fetchLegacyNovel(slug) ?: throw Exception(if (code == 404) "Novel not found" else "HTTP error $code")
        return legacy.toSManga()
    }

    private suspend fun fetchLegacyNovel(slug: String): LegacyNovelDto? {
        val url = "$API_URL/api/novels".toHttpUrl().newBuilder().addQueryParameter("slug", slug).build()
        return client.get(url, Fetch.XHR).parseAs<LegacyNovelResponse>().novel
            ?.takeUnless { it.title == "Error fetching novel" }
    }

    private suspend fun fetchChapters(slug: String): List<SChapter> {
        val all = client.get("$API_URL/api/novels/chapters/$slug", Fetch.XHR).parseAs<ChapterListResponse>().chapters
        val volumeInfo = client.get("$API_URL/api/novels/$slug/volumes", Fetch.XHR).parseAs<VolumesResponse>()
        // Same rule as the site: the legacy list is only used when Lunar has nothing of its own.
        if (all.isEmpty() && volumeInfo.volumes.isEmpty()) return fetchChapterlessNovel(slug)

        val chapters = all.filter { !it.isComingSoon && (lang == "all" || it.language == lang) }
        val volumes = volumeInfo.volumes.filter { !it.isComingSoon && (lang == "all" || it.language == lang) }
        val showLocked = preferences.getBoolean(PREF_SHOW_LOCKED, false)
        val multiLanguage = (chapters.map { it.language } + volumes.map { it.language }).distinct().size > 1
        // Novels with both kinds tag them, so either can be filtered out by scanlator.
        val mixed = chapters.isNotEmpty() && volumes.isNotEmpty()
        fun label(language: String, kind: String) = listOfNotNull(
            language.uppercase().takeIf { multiLanguage },
            kind.takeIf { mixed },
        ).joinToString(" ").ifEmpty { null }

        val chapterList = if (chapters.isEmpty()) {
            emptyList()
        } else {
            val isLocked = fetchLockRule(slug, chapters)
            chapters.sortedByDescending { it.chapter }.mapNotNull { chapter ->
                val locked = isLocked(chapter)
                if (locked && !showLocked) null else chapter.toSChapter(slug, locked, label(chapter.language, WEB_LABEL))
            }
        }
        val volumeList = volumes.sortedByDescending { it.volume }.flatMap { volume ->
            val locked = volume.isLocked(volumeInfo.planFused)
            val label = label(volume.language, EPUB_LABEL)
            when {
                locked && !showLocked -> emptyList()
                locked -> listOf(volume.toSChapter(slug, locked = true, numbered = chapters.isEmpty(), label = label))
                else -> volumeToc(slug, volume)?.let { volume.toSChapters(slug, it, label) }
                    ?: listOf(volume.toSChapter(slug, locked = false, numbered = chapters.isEmpty(), label = label))
            }
        }
        return chapterList + volumeList
    }

    // Reading a whole volume at once runs into the site's per-item budget, after which it serves watermark lines,
    // so each volume is split by its table of contents. That takes opening the viewer once, cached per upload.
    private suspend fun volumeToc(slug: String, volume: VolumeDto): List<TocEntry>? {
        val key = volume.uploadedAt?.let { "toc_${slug}_${volume.language}_${volume.number}_$it" }
        key?.let { preferences.getString(it, null) }?.let { return it.parseAs<List<TocEntry>>() }
        val toc = try {
            readerMutex.withLock { readToc("$baseUrl/novel/$slug/${volume.number}?lang=${volume.language}&volume=true") }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        val items = toc.toc.sortedBy { it.index }.distinctBy { it.index }.filter { it.index < toc.sections }
        if (items.isEmpty()) return null
        val entries = items.mapIndexed { i, item -> TocEntry(item.label, item.index, items.getOrNull(i + 1)?.index ?: toc.sections) }
        key?.let { preferences.edit().putString(it, entries.toJsonString()).apply() }
        return entries
    }

    private suspend fun readToc(volumeUrl: String): VolumeToc {
        var captchaPolls = 0
        return runWebView(VOLUME_TIMEOUT) {
            loadUrl(volumeUrl)
            poll(READER_POLL) {
                evaluateJs(TOC_SCRIPT) { result ->
                    val state = result.parseAs<String?>().orEmpty()
                    when {
                        state.startsWith(READER_DONE) -> resolve(state.removePrefix(READER_DONE).parseAs<VolumeToc>())
                        state == READER_CAPTCHA && ++captchaPolls == CAPTCHA_GRACE_POLLS -> showToUser(TURNSTILE_AREA)
                    }
                }
            }
        }
    }

    private suspend fun fetchChapterlessNovel(slug: String): List<SChapter> {
        if (lang == "all" || lang == "en") fetchLegacyChapters(slug)?.let { return it }

        val title = client.get("$API_URL/api/novels/title/$slug", Fetch.XHR, ensureSuccess = false)
        val code = title.code
        title.close()
        if (code == 404) {
            if (lang == "all" || lang == "en") throw Exception("LunarX couldn't load this novel's chapters, try again later")
            return emptyList()
        }
        if (code !in 200..299) throw Exception("HTTP error $code")
        return emptyList()
    }

    private suspend fun fetchLockRule(slug: String, chapters: List<ChapterDto>): (ChapterDto) -> Boolean = coroutineScope {
        val points = async { client.get("$API_URL/api/points-lock/novel/$slug", Fetch.XHR).parseAs<PointsLockResponse>() }
        val gates = async { client.get("$API_URL/api/novel-gate/$slug", Fetch.XHR).parseAs<GateResponse>().gates }
        val passwords = async { client.get("$API_URL/api/novels/password/info/$slug", Fetch.XHR).parseAs<PasswordInfoResponse>() }

        val pointsInfo = points.await()
        val gateList = gates.await()
        val passwordInfo = passwords.await()
        val loggedIn = authToken() != null
        val newestFirst = chapters.map { it.chapter }.distinct().sortedDescending()
        val ownsSeries = "series" in pointsInfo.owned

        fun pointsLocked(chapter: ChapterDto) = !ownsSeries && "ch:${chapter.number}" !in pointsInfo.owned &&
            pointsInfo.locks.any { lock ->
                when {
                    lock.unit == "all" -> true
                    lock.unit.startsWith("latest:") ->
                        chapter.chapter in newestFirst.take(lock.unit.substringAfter(':').toIntOrNull() ?: 0)
                    lock.unit.startsWith("ch:") -> lock.unit.removePrefix("ch:") == chapter.number
                    // vol:* units apply to EPUB volumes, whose own points_price is checked instead.
                    else -> false
                }
            }

        fun gated(chapter: ChapterDto) = gateList.any { gate ->
            (gate.chapter == "__ALL__" || gate.chapter == chapter.number) &&
                ((gate.requireAccount && !loggedIn) || gate.requireGuild || gate.requireLevel > 0)
        }

        fun passwordLocked(chapter: ChapterDto) = passwordInfo.hasSeriesPassword ||
            passwordInfo.chapterPasswords.any {
                it.chapterNumber == chapter.number && (it.language == null || it.language == chapter.language)
            }

        val rule: (ChapterDto) -> Boolean = { pointsLocked(it) || gated(it) || passwordLocked(it) }

        rule
    }

    // Legacy chapters are numbered 1..N, with titles[N - 1] as the title of chapter N.
    private suspend fun fetchLegacyChapters(slug: String): List<SChapter>? {
        val response = client.get("$API_URL/api/novels/chapter-titles?slug=$slug", Fetch.XHR, ensureSuccess = false)
        val titles = if (response.isSuccessful) {
            response.parseAs<LegacyTitlesResponse>().titles
        } else {
            response.close()
            emptyList()
        }
        // The legacy list is scraped from NovelFire on demand; when that scrape fails the API
        // answers with a 502 here and an "Error fetching novel" placeholder below.
        val count = titles.size.takeIf { it > 0 }
            ?: fetchLegacyNovel(slug)?.chapters?.toIntOrNull()
            ?: return null

        return (count downTo 1).map { number ->
            SChapter.create().apply {
                // No ?lang= marks a legacy chapter for fetchPageText.
                url = "/novel/$slug/$number"
                name = titles.getOrNull(number - 1)?.ifBlank { null } ?: "Chapter $number"
                chapter_number = number.toFloat()
            }
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapter.url))

    override suspend fun fetchPageText(page: Page): String {
        val chapterUrl = (baseUrl + page.url).toHttpUrl()
        val (slug, number) = chapterUrl.pathSegments.takeLast(2)
        if (chapterUrl.queryParameter("lang") == null) return fetchLegacyContent(slug, number).toHtml()
        return readerMutex.withLock {
            if (chapterUrl.queryParameter("volume") == "true") readVolume(chapterUrl) else cleanHtml(readChapter(chapterUrl.toString()))
        }
    }

    // Chapter text is sealed with per-page seeds that keep changing, so let the site's own reader render it.
    // The reader pads words with junk in hidden spans, which the script drops.
    private suspend fun readChapter(chapterUrl: String): String {
        var previous: String? = null
        val html = runWebView<String>(READER_TIMEOUT) {
            loadUrl(chapterUrl)
            poll(READER_POLL) {
                evaluateJs(READER_SCRIPT) { result ->
                    val text = result.parseAs<String?>().orEmpty()
                    when {
                        text.startsWith(READER_ERROR) -> reject(Exception(text.removePrefix(READER_ERROR)))
                        text.isNotEmpty() && text == previous -> resolve(text)
                        else -> previous = text
                    }
                }
            }
        }
        return html
    }

    // EPUB volumes are sealed per item and decrypted by the site's book viewer, so read the sections it opens.
    // The viewer is behind Turnstile, shown to the user when it doesn't pass by itself.
    // Their text only reads right in the font the viewer loads, so it is captured to map the text back.
    private suspend fun readVolume(chapterUrl: HttpUrl): String {
        val from = chapterUrl.queryParameter("from")?.toIntOrNull() ?: 0
        val to = chapterUrl.queryParameter("to")?.toIntOrNull() ?: Int.MAX_VALUE
        val volumeUrl = chapterUrl.newBuilder().removeAllQueryParameters("from").removeAllQueryParameters("to").build()
        var captchaPolls = 0
        val result = runWebView<String>(VOLUME_TIMEOUT) {
            injectAtDocumentStart(FONT_HOOK_SCRIPT, setOf(baseUrl))
            loadUrl(volumeUrl.toString())
            poll(READER_POLL) {
                evaluateJs(volumeScript(from, to)) { result ->
                    val state = result.parseAs<String?>().orEmpty()
                    when {
                        state.startsWith(READER_DONE) -> resolve(state.removePrefix(READER_DONE))
                        state.startsWith(READER_ERROR) -> reject(Exception(state.removePrefix(READER_ERROR)))
                        state == READER_CAPTCHA && ++captchaPolls == CAPTCHA_GRACE_POLLS -> showToUser(TURNSTILE_AREA)
                    }
                }
            }
        }
        val font = result.substringBefore('\n').takeIf { it.isNotEmpty() }
            ?: throw Exception("LunarX did not load the volume font, open the volume in WebView")
        return cleanHtml(result.substringAfter('\n'), TextFont(Base64.decode(font, Base64.DEFAULT)))
    }

    private fun cleanHtml(html: String, font: TextFont? = null): String {
        val body = Jsoup.parseBodyFragment(html, baseUrl).body()
        body.select("script, style, iframe, object, embed, noscript").remove()
        body.select("*").forEach { element ->
            val src = element.attr("src").takeIf { element.normalName() == "img" && it.isNotEmpty() }
            val href = element.absUrl("href").takeIf { element.normalName() == "a" && it.startsWith("http") }
            element.clearAttributes()
            src?.let { element.attr("src", it) }
            href?.let { element.attr("href", it) }
        }
        if (font != null) {
            body.allElements.forEach { element -> element.textNodes().forEach { it.text(font.decode(it.wholeText)) } }
            body.select("p").filter { WATERMARK.matches(it.text()) }.forEach { it.remove() }
        }
        return body.html()
    }

    private suspend fun fetchLegacyContent(slug: String, number: String): String {
        val url = "$API_URL/api/novels".toHttpUrl().newBuilder()
            .addQueryParameter("slug", slug)
            .addQueryParameter("chapter", number)
            .build()
        val chapter = client.get(url, Fetch.XHR).parseAs<LegacyChapterResponse>().chapter
        val content = chapter?.content
        if (content.isNullOrBlank() || chapter.chapterTitle == "Error fetching chapter" || chapter.wordCount == 0) {
            throw Exception("Chapter not available")
        }
        return content
    }

    // Chapters are light markdown: blank-line paragraphs, **bold** and inline <center> blocks.
    private fun String.toHtml(): String = split(PARAGRAPH_BREAK)
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .joinToString("") { paragraph ->
            val html = paragraph.replace(BOLD, "<strong>$1</strong>").replace("\n", "<br>")
            if (html.startsWith("<center>")) html else "<p>$html</p>"
        }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_SHOW_LOCKED
            title = "Show locked chapters"
            summary = "List chapters behind ad points, passwords or account gates (marked with 🔒). " +
                "Chapters unlocked on the website become readable after logging in through WebView."
            setDefaultValue(false)
        }.also(screen::addPreference)
    }

    companion object {
        private const val API_URL = "https://api.lunarx.cz"
        private const val PAGE_SIZE = 30
        private const val PREF_SHOW_LOCKED = "pref_show_locked"
        private val AUTH_COOKIE = Regex("""(?:^|;\s*)Authorization=([^;]+)""")
        private val PARAGRAPH_BREAK = Regex("""\n\s*\n""")
        private val BOLD = Regex("""\*\*(.+?)\*\*""")
        private val READER_TIMEOUT = 45.seconds
        private val VOLUME_TIMEOUT = 3.minutes
        private const val CAPTCHA_GRACE_POLLS = 6
        private const val READER_DONE = "done:"
        private const val READER_CAPTCHA = "captcha"
        private const val EPUB_LABEL = "EPUB volume"
        private const val WEB_LABEL = "Chapter"
        private val WATERMARK = Regex("""\s*Read at Lunar\w*\. If you are reading this somewhere else, it was stolen\.\s*""", RegexOption.IGNORE_CASE)
        private val FONT_HOOK_SCRIPT = """
            (function() {
                var NativeFontFace = window.FontFace;
                if (!NativeFontFace || NativeFontFace.tdHooked) return;
                function HookedFontFace(family, source, descriptors) {
                    if (family === 'Geist Text' && source && typeof source !== 'string') {
                        try {
                            window.__tdTextFont = source.buffer ? source.buffer.slice(source.byteOffset, source.byteOffset + source.byteLength) : source.slice(0);
                        } catch (e) {}
                    }
                    return new NativeFontFace(family, source, descriptors);
                }
                HookedFontFace.prototype = NativeFontFace.prototype;
                HookedFontFace.tdHooked = true;
                window.FontFace = HookedFontFace;
            })()
        """.trimIndent()
        private val TOC_SCRIPT = """
            (function() {
                var view = document.querySelector('foliate-view');
                var book = view && view.book;
                if (!book || !book.sections || !book.sections.length) {
                    return document.querySelector('iframe[src*="challenges.cloudflare.com"]') ? '$READER_CAPTCHA' : '';
                }
                var toc = [];
                (function walk(items) {
                    (items || []).forEach(function(item) {
                        var target = null;
                        try { target = book.resolveHref(item.href); } catch (e) {}
                        if (target && typeof target.index === 'number') toc.push({ label: (item.label || '').trim(), index: target.index });
                        walk(item.subitems);
                    });
                })(book.toc);
                return '$READER_DONE' + JSON.stringify({ sections: book.sections.length, toc: toc });
            })()
        """.trimIndent()

        private fun volumeScript(from: Int, to: Int) = """
            (function() {
                var job = window.__tdVolume;
                if (job) return job.error ? '$READER_ERROR' + job.error : job.done ? '$READER_DONE' + job.html : '';
                var view = document.querySelector('foliate-view');
                var sections = view && view.book && view.book.sections;
                if (!sections || !sections.length) {
                    return document.querySelector('iframe[src*="challenges.cloudflare.com"]') ? '$READER_CAPTCHA' : '';
                }
                job = window.__tdVolume = {};
                var hidden = /display\s*:\s*none|visibility\s*:\s*hidden|opacity\s*:\s*0(\.0*)?\s*(;|$)|font-size\s*:\s*0(px|em|rem|%)?\s*(;|$)/i;
                function dataUrl(url) {
                    return fetch(url).then(function(r) { return r.blob(); }).then(function(blob) {
                        return new Promise(function(resolve) {
                            var reader = new FileReader();
                            reader.onload = function() { resolve(reader.result); };
                            reader.readAsDataURL(blob);
                        });
                    });
                }
                function parse(text) {
                    var doc = new DOMParser().parseFromString(text, 'application/xhtml+xml');
                    return doc.querySelector('parsererror') ? new DOMParser().parseFromString(text, 'text/html') : doc;
                }
                (async function() {
                    var parts = [];
                    for (var i = $from; i < Math.min($to, sections.length); i++) {
                        var section = sections[i];
                        if (section.linear === 'no') continue;
                        var doc = parse(await (await fetch(await section.load())).text());
                        var body = doc.body || doc.querySelector('body');
                        if (!body) continue;
                        body.querySelectorAll('script, style, link, [aria-hidden="true"]').forEach(function(e) { e.remove(); });
                        body.querySelectorAll('[style]').forEach(function(e) { if (hidden.test(e.getAttribute('style'))) e.remove(); });
                        var images = Array.prototype.slice.call(body.querySelectorAll('img, image'));
                        for (var j = 0; j < images.length; j++) {
                            var image = images[j];
                            var src = image.getAttribute('src') || image.getAttribute('href') || image.getAttributeNS('http://www.w3.org/1999/xlink', 'href');
                            var target = image.closest('svg') || image;
                            if (!src) { target.remove(); continue; }
                            var img = doc.createElement('img');
                            img.setAttribute('src', await dataUrl(src));
                            target.replaceWith(img);
                        }
                        parts.push(body.innerHTML);
                    }
                    for (var wait = 0; !window.__tdTextFont && wait < 20; wait++) await new Promise(function(r) { setTimeout(r, 500); });
                    var font = '';
                    if (window.__tdTextFont) {
                        var bytes = new Uint8Array(window.__tdTextFont);
                        for (var k = 0; k < bytes.length; k += 8192) font += String.fromCharCode.apply(null, bytes.subarray(k, k + 8192));
                        font = btoa(font);
                    }
                    job.html = font + '\n' + parts.join('');
                    job.done = true;
                })().catch(function(e) { job.error = String((e && e.message) || e); });
                return '';
            })()
        """.trimIndent()
        private val READER_POLL = 750.milliseconds
        private const val READER_ERROR = "error:"
        private val READER_SCRIPT = """
            (function() {
                var root = document.querySelector('div.leading-relaxed.select-none, div.max-w-4xl.mx-auto.select-none');
                var paragraphs = root ? root.querySelectorAll('p') : [];
                if (paragraphs.length) {
                    Array.prototype.forEach.call(root.querySelectorAll('p *'), function(e) {
                        var style = getComputedStyle(e);
                        if (e.getAttribute('aria-hidden') === 'true' || parseFloat(style.fontSize) < 1 || style.display === 'none' ||
                            style.visibility === 'hidden' || parseFloat(style.opacity) === 0) e.setAttribute('data-td-hidden', '');
                    });
                    return Array.prototype.map.call(paragraphs, function(p) {
                        var copy = p.cloneNode(true);
                        Array.prototype.forEach.call(copy.querySelectorAll('[data-td-hidden]'), function(e) { e.remove(); });
                        return copy.outerHTML;
                    }).join('');
                }
                var text = document.body ? document.body.innerText : '';
                if (/Chapter content not available|Sign in to read this chapter/.test(text)) return '$READER_ERROR' + 'Chapter not available, open it in WebView';
                return '';
            })()
        """.trimIndent()
    }
}
