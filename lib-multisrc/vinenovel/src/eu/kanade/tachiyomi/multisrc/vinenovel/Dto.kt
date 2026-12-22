package eu.kanade.tachiyomi.multisrc.vinenovel

import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.getStringOrNull
import keiyoushi.utils.setAltTitles
import keiyoushi.utils.setNameWithoutNumber
import keiyoushi.utils.setNumber
import keiyoushi.utils.tryParse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import kotlin.time.Instant

@Serializable
class ApiSeriesResponse(
    val data: List<SeriesDto> = emptyList(),
    val meta: ApiPagination?,
)

@Serializable
class ApiPagination(
    val hasMore: Boolean = false,
)

@Serializable
class GenreTagListDto(
    private val genres: List<GenreDto> = emptyList(),
    private val tags: List<GenreDto> = emptyList(),
) {
    fun toFilterData() = FilterData(
        genres.filter { it.count != 0 }.associate { it.displayName to it.genreSlug },
        tags.filter { it.count != 0 }.associate { it.displayName to it.genreSlug },
    )

    companion object {
        fun nextJsFilter(element: JsonElement): Boolean = element is JsonObject && "tagTotal" in element
    }
}

@Serializable
class FilterData(
    val genres: Map<String, String> = emptyMap(),
    val tags: Map<String, String> = emptyMap(),
)

@Serializable
class DetailDto(
    val series: SeriesDto,
    val chapters: List<ChapterDto> = emptyList(),
    val totalPages: Int = 1,
) {
    companion object {
        // A novel page can also carry the payload of its linked comic.
        fun nextJsFilter(element: JsonElement): Boolean = element is JsonObject &&
            "series" in element &&
            "chapters" in element &&
            (element["series"] as? JsonObject)?.getStringOrNull("type")?.contains("NOVEL") == true
    }
}

@Serializable
class ChapterDetailDto(
    val chapter: ChapterContentDto,
) {
    companion object {
        fun nextJsFilter(element: JsonElement): Boolean = element is JsonObject &&
            (element["chapter"] as? JsonObject)?.containsKey("content") == true
    }
}

@Serializable
class ChapterContentDto(
    val content: String?,
    val isLocked: Boolean = false,
    val pages: List<PageDto> = emptyList(),
)

@Serializable
class PageDto(
    val imageUrl: String?,
)

@Serializable
class SeriesDto(
    private val id: String,
    private val title: String,
    private val coverImage: String?,
    private val slug: String = "",
    private val urlSlug: String?,
    private val status: String = "",
    private val type: String = "",
    private val origin: String = "",
    private val rating: Double = 0.0,
    private val ratingCount: Int?,
    private val isMature: Boolean = false,
    private val altTitle: String?,
    private val originalTitle: String?,
    private val aliases: List<String> = emptyList(),
    private val description: String?,
    private val genres: List<GenreDto> = emptyList(),
    private val tags: List<GenreDto> = emptyList(),
    val team: TeamDto?,
) {
    val canonicalSlug: String
        get() = urlSlug?.ifBlank { null } ?: slug

    fun toSManga(baseUrl: String, author: String? = null) = SManga(
        url = id,
        title = title,
        thumbnailUrl = coverImage?.toAbsoluteUrl(baseUrl),
        author = author,
        status = status.toSMangaStatus(),
        memo = buildJsonObject {
            put("id", id)
            put("slug", canonicalSlug)
        },
    ).apply {
        genre = buildList {
            type.takeIf { it.isNotBlank() }?.let { add(it.toLabel()) }
            origin.takeIf { it.isNotBlank() }?.let { add(it.toLabel()) }
            if (isMature) add("Mature")
            addAll(this@SeriesDto.genres.map { it.displayName })
            addAll(tags.map { it.displayName })
        }.distinct().joinToString().ifEmpty { null }
        description = MarkdownDescription.Builder()
            // Scored out of 10, shown by the site as five stars
            .rating(rating.takeIf { it > 0 }?.div(2), max = 5, votes = ratingCount)
            .field("Type", type.toLabel())
            .field("Origin", origin.toLabel())
            .field("Team", team?.name)
            .separator()
            .description(this@SeriesDto.description?.let { Jsoup.parseBodyFragment(it).body() })
            .build()
        setAltTitles(
            (listOfNotNull(altTitle, originalTitle) + aliases)
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.equals(title, ignoreCase = true) }
                .distinct(),
        )
    }
}

@Serializable
class GenreDto(
    private val name: String = "",
    private val slug: String = "",
    private val genre: GenreSlugDto?,
    val count: Int?,
) {
    val displayName: String
        get() = name.ifBlank { genre?.slug.orEmpty() }.replace(EMOJI_REGEX, "").trim()

    val genreSlug: String
        get() = slug.ifBlank { genre?.slug.orEmpty() }
}

@Serializable
class GenreSlugDto(
    val slug: String = "",
)

@Serializable
class TeamDto(
    val name: String?,
)

@Serializable
class ChapterDto(
    private val id: String,
    private val number: Double,
    private val title: String?,
    private val publishedAt: String?,
    val isLocked: Boolean = false,
    private val coinPrice: Int = 0,
) {
    fun toSChapter(slug: String, team: String?): SChapter {
        val numberString = number.toString().removeSuffix(".0")
        return SChapter(
            url = id,
            name = "",
            chapterNumber = number.toFloat(),
            scanlator = team,
            dateUpload = Instant.tryParse(publishedAt),
            memo = buildJsonObject {
                put("id", id)
                put("slug", slug)
                put("number", numberString)
                put("isLocked", isLocked)
            },
        ).apply {
            setNameWithoutNumber(title?.takeUnless { it == numberString }.orEmpty())
            if (isLocked) {
                name = "\uD83D\uDD12 $name".trimEnd()
            } else if (coinPrice != 0) {
                name = "\uD83D\uDD13 $name".trimEnd()
            }
            setNumber(numberString)
        }
    }
}

@Serializable
class JsonLdScriptDto(
    @SerialName("__html")
    val html: String,
) {
    companion object {
        fun nextJsFilter(element: JsonElement): Boolean = element is JsonObject && element.getStringOrNull("__html")?.contains(""""@type":"Book"""") == true
    }
}

@Serializable
class JsonLdBookDto(
    val author: JsonLdPersonDto?,
)

@Serializable
class JsonLdPersonDto(
    val name: String?,
)

@Serializable
class ReadingPositionDto(
    private val seriesId: String,
    private val chapters: List<ChapterProgressDto>,
)

@Serializable
class ChapterProgressDto(
    private val chapterId: String,
    private val progress: Int,
)

private fun String.toLabel(): String = lowercase().split('_').joinToString(" ") { it.replaceFirstChar(Char::uppercase) }

private fun String.toSMangaStatus(): SManga.Status = when (this) {
    "ONGOING", "UPCOMING" -> SManga.Status.ONGOING
    "COMPLETED", "MASS_RELEASED" -> SManga.Status.COMPLETED
    "HIATUS" -> SManga.Status.ON_HIATUS
    "DROPPED", "CANCELLED", "DISCONTINUED" -> SManga.Status.CANCELLED
    else -> SManga.Status.UNKNOWN
}

private val EMOJI_REGEX = Regex("""[^\p{ASCII}\p{L}0-9\- ]+""")

internal fun String.toAbsoluteUrl(baseUrl: String): String? = baseUrl.toHttpUrl().resolve(this)?.toString()
