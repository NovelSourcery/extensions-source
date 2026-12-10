package eu.kanade.tachiyomi.novelextension.en.novellunar

import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.utils.tryParse
import kotlinx.serialization.Serializable
import kotlin.time.Instant

@Serializable
class SearchResponse(val data: List<SearchNovelDto>)

@Serializable
class SearchNovelDto(
    private val slug: String,
    private val title: String,
    private val coverImage: String? = null,
) {
    fun toSManga() = SManga.create().apply {
        url = slug
        title = this@SearchNovelDto.title
        thumbnailUrl = coverImage
    }
}

@Serializable
class ChaptersResponse(val data: List<ChapterDto>)

@Serializable
class ChapterDto(
    private val title: String? = null,
    private val chapterNumber: Float,
    private val createdAt: String? = null,
) {
    fun toSChapter(novelSlug: String) = SChapter.create().apply {
        val number = this@ChapterDto.chapterNumber.toString().removeSuffix(".0")
        url = "$novelSlug/$number"
        chapterNumber = this@ChapterDto.chapterNumber
        name = title?.takeIf { it.isNotBlank() }
            ?.let { if (it.startsWith("Chapter", ignoreCase = true)) it else "Chapter $number - $it" }
            ?: "Chapter $number"
        dateUpload = Instant.tryParse(createdAt)
    }
}
