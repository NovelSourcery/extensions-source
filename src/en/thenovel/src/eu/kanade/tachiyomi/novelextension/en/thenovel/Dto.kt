package eu.kanade.tachiyomi.novelextension.en.thenovel

import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.setAltTitles
import keiyoushi.utils.setNameWithoutNumber
import keiyoushi.utils.tryParseDate
import kotlinx.serialization.Serializable
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

@Serializable
class BrowseDto(
    val initialMovies: List<BrowseNovelDto>,
    val initialTotal: Int,
)

@Serializable
class BrowseNovelDto(
    private val title: String,
    private val href: String,
    private val poster: String?,
) {
    fun toSManga(baseUrl: String) = SManga.create().apply {
        url = href.removePrefix("/novel/")
        title = this@BrowseNovelDto.title.trim()
        thumbnailUrl = coverUrl(baseUrl, poster)
    }
}

@Serializable
class GenreListDto(
    val initialGenres: List<GenreDto>,
)

@Serializable
class GenreDto(
    val name: String,
    val slug: String,
)

@Serializable
class NovelDto(
    val id: String,
    val slug: String,
    private val title: String,
    private val alternateNames: List<String> = emptyList(),
    private val cover: String?,
    private val author: String?,
    private val status: String?,
    private val genres: List<String> = emptyList(),
    private val synopsis: String?,
    private val chapterCount: Int,
) {
    fun toSManga(baseUrl: String) = SManga.create().apply {
        url = slug
        initialized = true
        title = this@NovelDto.title.trim()
        thumbnailUrl = coverUrl(baseUrl, cover)
        author = this@NovelDto.author?.ifBlank { null }
        genre = genres.joinToString().ifEmpty { null }
        status = when (this@NovelDto.status) {
            "ongoing" -> SManga.Status.ONGOING
            "completed" -> SManga.Status.COMPLETED
            "hiatus" -> SManga.Status.ON_HIATUS
            else -> SManga.Status.UNKNOWN
        }
        if (alternateNames.isNotEmpty()) setAltTitles(alternateNames)
        description = MarkdownDescription.Builder()
            .description(synopsis)
            .altTitles(alternateNames)
            .build()
    }
}

@Serializable
class ChapterListDto(
    val chapters: List<ChapterDto>,
    val totalPages: Int,
)

@Serializable
class ChapterDto(
    val chapterNumber: Float,
    private val canonicalTitle: String?,
    private val latestReleaseAt: String?,
) {
    fun toSChapter(novelSlug: String) = SChapter.create().apply {
        url = "$novelSlug/chapter/${this@ChapterDto.chapterNumber.toString().removeSuffix(".0")}"
        chapterNumber = this@ChapterDto.chapterNumber
        setNameWithoutNumber(canonicalTitle.orEmpty().replace("\u200C", ""))
        dateUpload = parseDate(latestReleaseAt)
    }
}

@Serializable
class ChapterPageDto(
    val initialChapterData: ChapterContentDto,
)

@Serializable
class ChapterContentDto(
    val content: String?,
)

private fun coverUrl(baseUrl: String, path: String?): String? = when {
    path == null || path.trimStart('/').startsWith("none") || path.trimStart('/').startsWith("null") -> null
    path.startsWith("http") -> path
    else -> "$baseUrl/${path.removePrefix("/")}"
}

private val dateFormat = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.ENGLISH)
private val relativeDate = Regex("""^(\d+)([mhd]) ago$""")

private fun parseDate(date: String?): Long {
    val (amount, unit) = date?.let { relativeDate.find(it) }?.destructured ?: return dateFormat.tryParseDate(date, ZoneOffset.UTC)
    val age = when (unit) {
        "m" -> amount.toInt().minutes
        "h" -> amount.toInt().hours
        else -> amount.toInt().days
    }
    return (Clock.System.now() - age).toEpochMilliseconds()
}
