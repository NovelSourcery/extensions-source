package eu.kanade.tachiyomi.novelextension.en.yorunook

import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.setAltTitles
import keiyoushi.utils.tryParseDate
import kotlinx.serialization.Serializable
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

@Serializable
class CatalogDto(
    val series: List<CatalogNovelDto>,
)

@Serializable
class CatalogNovelDto(
    private val slug: String,
    val title: String,
    private val coverImage: String?,
    val status: String?,
    val genres: List<String> = emptyList(),
    private val aliases: List<String> = emptyList(),
    val chapterCount: Int = 0,
    val updatedAt: Long = 0,
) {
    fun matches(words: List<String>): Boolean {
        val names = (aliases + title).joinToString(" ").lowercase()
        return words.all { it in names }
    }

    fun toSManga(baseUrl: String) = SManga.create().apply {
        url = slug
        title = this@CatalogNovelDto.title
        thumbnailUrl = coverImage?.let { baseUrl + it }
    }
}

@Serializable
class NovelDto(
    private val slug: String,
    private val title: String,
    private val shortTitle: String?,
    private val japaneseTitle: String?,
    private val author: String?,
    private val status: String?,
    private val genres: List<String> = emptyList(),
    private val coverImage: String?,
    private val synopsis: List<String> = emptyList(),
    private val chapters: List<ChapterDto>,
) {
    fun toSManga(baseUrl: String) = SManga.create().apply {
        val altTitles = listOfNotNull(japaneseTitle, shortTitle).filter { it != this@NovelDto.title }
        url = slug
        initialized = true
        title = this@NovelDto.title
        thumbnailUrl = coverImage?.let { baseUrl + it }
        author = this@NovelDto.author
        genre = genres.joinToString().ifEmpty { null }
        status = when (this@NovelDto.status) {
            "Ongoing" -> SManga.Status.ONGOING
            "Completed" -> SManga.Status.COMPLETED
            "Hiatus" -> SManga.Status.ON_HIATUS
            else -> SManga.Status.UNKNOWN
        }
        if (altTitles.isNotEmpty()) setAltTitles(altTitles)
        description = MarkdownDescription.Builder()
            .description(synopsis.joinToString("\n\n"))
            .altTitles(altTitles)
            .build()
    }

    fun toChapterList(): List<SChapter> = chapters.map { it.toSChapter(slug) }.asReversed()
}

@Serializable
class ChapterDto(
    private val slug: String,
    private val chapter: Float,
    private val title: String,
    private val publishedAt: String?,
) {
    fun toSChapter(novelSlug: String) = SChapter.create().apply {
        url = "$novelSlug/$slug"
        name = title
        chapterNumber = chapter
        dateUpload = DateTimeFormatter.ISO_LOCAL_DATE.tryParseDate(publishedAt, ZoneOffset.UTC)
    }
}
