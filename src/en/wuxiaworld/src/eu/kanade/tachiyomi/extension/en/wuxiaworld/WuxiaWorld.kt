package eu.kanade.tachiyomi.novelextension.en.wuxiaworld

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
import keiyoushi.network.post
import keiyoushi.source.KeiSource
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import java.nio.ByteBuffer

// Listings come from the JSON API. Details, chapter lists and chapter text only from the gRPC-web API.
@Source
abstract class WuxiaWorld :
    KeiSource(),
    NovelSource {

    override val supportsLatest = false

    override suspend fun getPopularManga(page: Int): MangasPage {
        val url = "$baseUrl/api/novels".toHttpUrl().newBuilder().addQueryParameter("page", page.toString()).build()
        val result = client.get(url, headers, Fetch.XHR).parseAs<NovelListDto>()
        return MangasPage(result.items.map { it.toSManga() }, page * PAGE_SIZE < result.total)
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage = getPopularManga(page)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isBlank()) return getPopularManga(page)
        val url = "$baseUrl/api/novels/search".toHttpUrl().newBuilder().addQueryParameter("query", query.trim()).build()
        val result = client.get(url, headers, Fetch.XHR).parseAs<NovelListDto>()
        return MangasPage(result.items.map { it.toSManga() }, false)
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/novel/${manga.url}"

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.pathSegments.firstOrNull() != "novel") return null
        val slug = url.pathSegments.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return null
        return fetchNovel(slug)?.toSManga()?.apply { this.url = slug }
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val novel = fetchNovel(manga.url) ?: throw Exception("Novel not found")
        val chapterList = if (fetchChapters) fetchChapterList(manga.url, novel) else chapters
        return SMangaUpdate(novel.toSManga(), chapterList)
    }

    private suspend fun fetchNovel(slug: String): NovelInfo? {
        val reader = grpc("Novels/GetNovel", ProtoWriter().string(2, slug).toByteArray()) ?: return null
        while (reader.hasMore()) {
            val (field, wire) = reader.tag()
            if (field == 1 && wire == 2) return parseNovel(reader.message())
            reader.skip(wire)
        }
        return null
    }

    private fun parseNovel(reader: ProtoReader): NovelInfo {
        val novel = NovelInfo()
        while (reader.hasMore()) {
            val (field, wire) = reader.tag()
            when {
                field == 1 && wire == 0 -> novel.id = reader.varint()
                field == 2 && wire == 2 -> novel.name = reader.string()
                field == 3 && wire == 2 -> novel.slug = reader.string()
                field == 4 && wire == 0 -> novel.status = reader.varint().toInt()
                field == 8 && wire == 2 -> novel.description = reader.wrappedString()
                field == 9 && wire == 2 -> novel.synopsis = reader.wrappedString()
                field == 10 && wire == 2 -> novel.coverUrl = reader.wrappedString()
                field == 13 && wire == 2 -> novel.author = reader.wrappedString()
                field == 14 && wire == 2 -> novel.maxFreeChapter = parseMaxFree(reader.message())
                field == 16 && wire == 2 -> novel.genres += reader.string()
                else -> reader.skip(wire)
            }
        }
        return novel
    }

    private fun parseMaxFree(reader: ProtoReader): Double? {
        var value: Double? = null
        while (reader.hasMore()) {
            val (field, wire) = reader.tag()
            if (field == 3 && wire == 2) value = reader.decimal() else reader.skip(wire)
        }
        return value
    }

    private suspend fun fetchChapterList(slug: String, novel: NovelInfo): List<SChapter> {
        val novelId = novel.id ?: return emptyList()
        val reader = grpc("Chapters/GetChapterList", ProtoWriter().int(1, novelId).toByteArray()) ?: return emptyList()
        val maxFree = novel.maxFreeChapter?.takeIf { it > 0 } ?: DEFAULT_FREE_CHAPTERS
        val chapters = mutableListOf<SChapter>()
        while (reader.hasMore()) {
            val (field, wire) = reader.tag()
            if (field != 1 || wire != 2) {
                reader.skip(wire)
                continue
            }
            val group = reader.message()
            while (group.hasMore()) {
                val (groupField, groupWire) = group.tag()
                if (groupField != 6 || groupWire != 2) {
                    group.skip(groupWire)
                    continue
                }
                val chapter = parseChapter(group.message()) ?: continue
                val locked = chapter.unlocked == false || (chapter.unlocked == null && (chapter.number ?: 0.0) > maxFree)
                chapters += SChapter.create().apply {
                    url = "$slug/${chapter.slug}"
                    name = if (locked) "🔒 ${chapter.name}" else chapter.name
                    chapter_number = chapter.number?.toFloat() ?: chapter.offset.toFloat()
                    date_upload = chapter.publishedAt * 1000
                }
            }
        }
        return chapters.reversed()
    }

    private fun parseChapter(reader: ProtoReader): ChapterInfo? {
        val chapter = ChapterInfo()
        while (reader.hasMore()) {
            val (field, wire) = reader.tag()
            when {
                field == 2 && wire == 2 -> chapter.name = reader.string()
                field == 3 && wire == 2 -> chapter.slug = reader.string()
                field == 4 && wire == 2 -> chapter.number = reader.decimal()
                field == 5 && wire == 2 -> chapter.content = reader.wrappedString()
                field == 16 && wire == 2 -> chapter.unlocked = parseUnlocked(reader.message())
                field == 17 && wire == 0 -> chapter.offset = reader.varint().toInt()
                field == 18 && wire == 2 -> chapter.publishedAt = parseSeconds(reader.message())
                else -> reader.skip(wire)
            }
        }
        return chapter.takeIf { it.slug.isNotEmpty() }
    }

    private fun parseUnlocked(reader: ProtoReader): Boolean? {
        var unlocked: Boolean? = null
        while (reader.hasMore()) {
            val (field, wire) = reader.tag()
            when {
                field == 1 && wire == 0 -> unlocked = reader.varint() != 0L
                field == 1 && wire == 2 -> {
                    val inner = reader.message()
                    while (inner.hasMore()) {
                        val (innerField, innerWire) = inner.tag()
                        if (innerField == 1 && innerWire == 0) unlocked = inner.varint() != 0L else inner.skip(innerWire)
                    }
                }
                else -> reader.skip(wire)
            }
        }
        return unlocked
    }

    private fun parseSeconds(reader: ProtoReader): Long {
        var seconds = 0L
        while (reader.hasMore()) {
            val (field, wire) = reader.tag()
            if (field == 1 && wire == 0) seconds = reader.varint() else reader.skip(wire)
        }
        return seconds
    }

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/novel/${chapter.url}"

    override suspend fun getPageList(chapter: SChapter): List<Page> = listOf(Page(0, chapter.url))

    override suspend fun fetchPageText(page: Page): String {
        val novelSlug = page.url.substringBefore('/')
        val chapterSlug = page.url.substringAfter('/')
        val property = ProtoWriter().string(1, novelSlug).string(2, chapterSlug).toByteArray()
        val request = ProtoWriter().bytes(1, ProtoWriter().bytes(2, property).toByteArray()).toByteArray()
        val reader = grpc("Chapters/GetChapter", request) ?: throw Exception("Chapter not found")
        while (reader.hasMore()) {
            val (field, wire) = reader.tag()
            if (field == 1 && wire == 2) {
                val content = parseChapter(reader.message())?.content
                if (!content.isNullOrEmpty()) return content
                break
            }
            reader.skip(wire)
        }
        throw Exception("Chapter is locked or unavailable")
    }

    private suspend fun grpc(method: String, message: ByteArray): ProtoReader? {
        val frame = ByteBuffer.allocate(5 + message.size).put(0).putInt(message.size).put(message).array()
        val response = client.post("$API_URL$method", headers, Fetch.XHR, frame.toRequestBody(GRPC_MEDIA_TYPE), ensureSuccess = false)
        if (!response.isSuccessful) {
            response.close()
            return null
        }
        val bytes = response.body.bytes()
        if (bytes.size < 5 || bytes[0].toInt() != 0) return null
        val length = ByteBuffer.wrap(bytes, 1, 4).int
        if (length + 5 > bytes.size) return null
        return ProtoReader(bytes, 5, 5 + length)
    }

    private fun NovelInfo.toSManga(): SManga {
        val novel = this
        return SManga.create().apply {
            url = novel.slug
            title = novel.name
            thumbnail_url = novel.coverUrl.ifEmpty { null }
            author = novel.author.ifEmpty { null }
            genre = novel.genres.joinToString()
            description = listOf(novel.description, novel.synopsis)
                .map { Jsoup.parse(it).text().trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n\n")
                .ifEmpty { null }
            status = when (novel.status) {
                STATUS_ACTIVE -> SManga.ONGOING
                STATUS_HIATUS -> SManga.ON_HIATUS
                STATUS_FINISHED -> SManga.COMPLETED
                else -> SManga.UNKNOWN
            }
        }
    }

    private class NovelInfo {
        var id: Long? = null
        var name = ""
        var slug = ""

        // proto3 omits the zero value, which is "finished"
        var status = STATUS_FINISHED
        var description = ""
        var synopsis = ""
        var coverUrl = ""
        var author = ""
        var maxFreeChapter: Double? = null
        val genres = mutableListOf<String>()
    }

    private class ChapterInfo {
        var name = ""
        var slug = ""
        var number: Double? = null
        var content: String? = null
        var unlocked: Boolean? = null
        var offset = 0
        var publishedAt = 0L
    }

    @Serializable
    class NovelListDto(
        val total: Int = 0,
        val items: List<NovelItemDto> = emptyList(),
    )

    @Serializable
    class NovelItemDto(
        val name: String = "",
        val slug: String = "",
        val coverUrl: String? = null,
    ) {
        fun toSManga(): SManga = SManga.create().apply {
            url = slug
            title = name
            thumbnail_url = coverUrl
        }
    }

    companion object {
        private const val API_URL = "https://api2.wuxiaworld.com/wuxiaworld.api.v2."
        private const val PAGE_SIZE = 50
        private const val DEFAULT_FREE_CHAPTERS = 50.0
        private const val STATUS_FINISHED = 0
        private const val STATUS_ACTIVE = 1
        private const val STATUS_HIATUS = 2
        private val GRPC_MEDIA_TYPE = "application/grpc-web+proto".toMediaType()
    }
}
