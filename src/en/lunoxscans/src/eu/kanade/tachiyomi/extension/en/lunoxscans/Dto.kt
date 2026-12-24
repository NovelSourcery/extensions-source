package eu.kanade.tachiyomi.novelextension.en.lunoxscans

import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.formattedText
import keiyoushi.utils.setAltTitles
import keiyoushi.utils.setNameWithoutNumber
import keiyoushi.utils.tryParse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.jsoup.Jsoup
import kotlin.time.Instant

@Serializable
class SeriesListDto(
    val meta: MetaDto,
    val data: List<SeriesDto>,
)

@Serializable
class MetaDto(
    @SerialName("current_page") private val currentPage: Int,
    @SerialName("last_page") private val lastPage: Int,
) {
    val hasNextPage get() = currentPage < lastPage
}

@Serializable
class SeriesDto(
    private val title: String,
    @SerialName("series_slug") private val slug: String,
    private val thumbnail: String?,
    private val description: String?,
    private val status: String?,
    private val author: String?,
    private val rating: Double?,
    @SerialName("release_year") private val releaseYear: String?,
    @SerialName("alternative_names") private val alternativeNames: String?,
    private val tags: List<TagDto> = emptyList(),
) {
    fun toSManga() = SManga.create().apply {
        url = slug
        title = this@SeriesDto.title
        thumbnailUrl = thumbnail
    }

    fun toSMangaDetails() = toSManga().apply {
        initialized = true
        author = this@SeriesDto.author?.ifBlank { null }
        genre = tags.joinToString { it.name }.ifEmpty { null }
        status = when (this@SeriesDto.status) {
            "Ongoing" -> SManga.Status.ONGOING
            "Completed" -> SManga.Status.COMPLETED
            "Hiatus" -> SManga.Status.ON_HIATUS
            "Dropped" -> SManga.Status.CANCELLED
            else -> SManga.Status.UNKNOWN
        }

        val altTitles = alternativeNames.orEmpty().split('|', ';', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals(title, ignoreCase = true) }
        if (altTitles.isNotEmpty()) setAltTitles(altTitles)

        description = MarkdownDescription.Builder()
            .rating(rating?.takeIf { it > 0 })
            .field("Release", releaseYear)
            .description(synopsis())
            .altTitles(altTitles)
            .build()
    }

    private fun synopsis(): String {
        val text = Jsoup.parse(description.orEmpty().replace("\n", "<br>")).body().formattedText()
        return if (text.startsWith("Read novel")) text.substringAfter("\n", "").trim() else text
    }
}

@Serializable
class TagDto(
    val id: Int,
    val name: String,
    val type: String,
)

@Serializable
class ChapterDto(
    @SerialName("chapter_name") private val name: String,
    @SerialName("chapter_title") private val title: String?,
    @SerialName("chapter_slug") private val slug: String,
    @SerialName("created_at") private val createdAt: String?,
    private val index: String?,
    private val price: Int = 0,
) {
    val isLocked get() = price > 0

    fun toSChapter(seriesSlug: String) = SChapter.create().apply {
        url = "/series/$seriesSlug/$slug/"
        chapterNumber = index?.toFloatOrNull() ?: -1f
        setNameWithoutNumber(if (title.isNullOrBlank()) this@ChapterDto.name else "${this@ChapterDto.name}: $title")
        if (isLocked) name = "🔒 ${name.ifEmpty { this@ChapterDto.name }}"
        dateUpload = Instant.tryParse(createdAt)
    }
}

@Serializable
class ChapterResponseDto(
    val paywall: Boolean = false,
    val chapter: ChapterContentDto,
)

@Serializable
class ChapterContentDto(
    @SerialName("chapter_content") val content: String?,
)
