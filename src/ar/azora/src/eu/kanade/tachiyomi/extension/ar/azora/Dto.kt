package eu.kanade.tachiyomi.novelextension.ar.azora

import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

@Serializable
class PostsResponse(
    val novelPosts: List<PostDto> = emptyList(),
    @SerialName("novelTotalCount") val novelTotalCount: Int = 0,
)

@Serializable
class PostDto(
    val id: Int = 0,
    val slug: String = "",
    @SerialName("postTitle") val postTitle: String = "",
    @SerialName("alternativeTitles") val alternativeTitles: String = "",
    @SerialName("featuredImage") val featuredImage: String = "",
    @SerialName("seriesStatus") val seriesStatus: String = "",
    @SerialName("postContent") val postContent: String = "",
    val genres: List<GenreDto> = emptyList(),
) {
    fun toSManga() = SManga.create().apply {
        url = slug
        title = postTitle
        thumbnailUrl = featuredImage
        author = alternativeTitles.trim()
        genre = genres.joinToString { it.name }
        status = when (seriesStatus.lowercase()) {
            "ongoing" -> SManga.Status.ONGOING
            "completed" -> SManga.Status.COMPLETED
            else -> SManga.Status.UNKNOWN
        }
    }
}

@Serializable
class GenreDto(val name: String = "")

@Serializable
class ChaptersResponse(
    val post: ChaptersPostDto = ChaptersPostDto(),
)

@Serializable
class ChaptersPostDto(
    val chapters: List<ChapterDto> = emptyList(),
)

@Serializable
class ChapterDto(
    val slug: String = "",
    val number: Int = 0,
    val title: String = "",
    @SerialName("createdAt") val createdAt: String = "",
    @SerialName("isAccessible") val isAccessible: Boolean = true,
    @SerialName("isLocked") val isLocked: Boolean = false,
    @SerialName("isPermanentlyLocked") val isPermanentlyLocked: Boolean = false,
    val price: Int = 0,
) {
    fun toSChapter(seriesSlug: String) = SChapter.create().apply {
        url = "/series/$seriesSlug/$slug"
        name = title.ifEmpty { "الفصل ${this@ChapterDto.number}" }
        chapterNumber = this@ChapterDto.number.toFloat()
        dateUpload = Instant.parseOrNull(createdAt)?.toEpochMilliseconds() ?: 0L
    }
}
