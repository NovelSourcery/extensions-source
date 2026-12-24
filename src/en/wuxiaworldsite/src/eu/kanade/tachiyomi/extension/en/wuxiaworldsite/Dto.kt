package eu.kanade.tachiyomi.novelextension.en.wuxiaworldsite

import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.utils.setNameWithoutNumber
import keiyoushi.utils.tryParse
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.time.Instant

@Serializable
class NovelListDto(
    val novels: List<NovelDto>,
    val totalPages: Int,
)

@Serializable
class UpdateListDto(
    val updates: List<UpdateDto>,
    val totalPages: Int,
)

@Serializable
class UpdateDto(
    val novel: NovelDto,
)

@Serializable
class NovelDto(
    private val slug: String,
    private val title: String,
    private val coverImage: String?,
) {
    fun toSManga(baseUrl: String) = SManga.create().apply {
        url = "$slug/"
        title = this@NovelDto.title
        thumbnailUrl = coverImage?.let { coverUrl(baseUrl, it) }
    }
}

@Serializable
class SynopsisDto(
    val description: String,
    val genres: List<JsonElement>,
    val tags: List<JsonElement>,
)

@Serializable
class ChapterListDto(
    val chapters: List<ChapterDto>,
    val totalPages: Int,
)

@Serializable
class ChapterDto(
    private val slug: String,
    private val title: String,
    private val displayChapterNumber: String?,
    private val createdAt: String?,
) {
    fun toSChapter(novelSlug: String) = SChapter.create().apply {
        url = "/novel/$novelSlug/$slug/"
        chapterNumber = displayChapterNumber?.toFloatOrNull() ?: -1f
        setNameWithoutNumber(title.trimStart(':', ' '))
        dateUpload = Instant.tryParse(createdAt)
    }
}

fun coverUrl(baseUrl: String, image: String): String = "$baseUrl/_next/image".toHttpUrl().newBuilder()
    .addQueryParameter("url", image)
    .addQueryParameter("w", "384")
    .addQueryParameter("q", "75")
    .toString()
