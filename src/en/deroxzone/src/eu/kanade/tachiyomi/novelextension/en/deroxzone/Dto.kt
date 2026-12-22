package eu.kanade.tachiyomi.novelextension.en.deroxzone

import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.setAltTitles
import keiyoushi.utils.setNumber
import keiyoushi.utils.tryParse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Instant

@Serializable
class CatalogDto(
    val data: List<CatalogSeriesDto>,
) {
    companion object {
        fun nextJsFilter(element: JsonElement): Boolean = element is JsonObject &&
            ((element["data"] as? JsonArray)?.firstOrNull() as? JsonObject)?.containsKey("actualizacionCap") == true
    }
}

@Serializable
class CatalogSeriesDto(
    private val id: Int,
    private val name: String,
    val slug: String,
    private val urlImg: String?,
    @SerialName("state_id") val stateId: Int?,
    @SerialName("actualizacionCap") val updatedAt: String?,
    @SerialName("created_at") val createdAt: String?,
    val origin: String?,
    val genders: List<String> = emptyList(),
    val visitas: Int = 0,
    val averageRating: Double?,
) {
    fun matches(query: String) = name.contains(query, ignoreCase = true)

    fun toSManga() = SManga(url = slug, title = name, thumbnailUrl = urlImg, memo = idMemo(id))
}

@Serializable
class SeriesDto(
    private val id: Int,
    private val name: String,
    private val slug: String,
    private val sinopsis: String?,
    private val urlImg: String?,
    private val alternativeName: String?,
    private val emision: String?,
    private val state: StateDto?,
    private val groups: GroupDto?,
    private val genders: List<GenderLinkDto> = emptyList(),
    private val averageRating: Double?,
    private val ratingCount: Int?,
    val lastChapters: List<ChapterDto> = emptyList(),
) {
    fun toSManga() = SManga(
        url = slug,
        title = name,
        thumbnailUrl = urlImg,
        memo = idMemo(id),
        status = when (state?.estado?.lowercase()) {
            "ongoing" -> SManga.Status.ONGOING
            "completed" -> SManga.Status.COMPLETED
            "on hold" -> SManga.Status.ON_HIATUS
            "dropped", "cancelled" -> SManga.Status.CANCELLED
            else -> SManga.Status.UNKNOWN
        },
        genre = genders.mapNotNull { it.gender?.name }.joinToString().ifEmpty { null },
        description = MarkdownDescription.Builder()
            .rating(averageRating?.takeIf { it > 0 }, max = 5, votes = ratingCount)
            .field("Release", emision?.take(4))
            .field("Team", groups?.name)
            .separator()
            .description(sinopsis)
            .build(),
    ).apply {
        alternativeName?.split(',', ';')?.map { it.trim() }?.filter { it.isNotEmpty() && it != name }
            ?.let { setAltTitles(it) }
    }

    companion object {
        fun nextJsFilter(element: JsonElement): Boolean = element is JsonObject && "lastChapters" in element && "sinopsis" in element
    }
}

@Serializable
class StateDto(
    val estado: String?,
)

@Serializable
class GroupDto(
    val name: String?,
)

@Serializable
class GenderLinkDto(
    val gender: GenderDto?,
)

@Serializable
class GenderDto(
    val name: String?,
)

@Serializable
class ChapterDto(
    private val id: Int,
    private val num: String,
    private val name: String?,
    private val slug: String,
    @SerialName("price_coins") private val priceCoins: Int = 0,
    private val patreon: Int = 0,
    @SerialName("created_at") private val createdAt: String?,
) {
    val isLocked: Boolean
        get() = priceCoins > 0 || patreon != 0

    fun toSChapter(seriesSlug: String) = SChapter(
        url = "/serie/$seriesSlug/$slug",
        name = listOfNotNull(if (isLocked) "\uD83D\uDD12" else null, name?.takeIf { it.isNotBlank() }).joinToString(" "),
        chapterNumber = num.toFloatOrNull() ?: -1f,
        dateUpload = Instant.tryParse(createdAt),
        memo = idMemo(id),
    ).apply { setNumber(num) }
}

@Serializable
class ChapterPageDto(
    val pages: PageDto?,
) {
    companion object {
        fun nextJsFilter(element: JsonElement): Boolean = element is JsonObject && "isLocked" in element && "pages" in element
    }
}

@Serializable
class PageDto(
    val urlImg: String?,
)

@Serializable
class SessionDto(
    val user: SessionUserDto?,
)

@Serializable
class SessionUserDto(
    val id: JsonElement?,
)

@Serializable
class ReadChapterDto(
    @SerialName("user_id") private val userId: JsonElement,
    @SerialName("project_id") private val projectId: Int,
    @SerialName("chapter_id") private val chapterId: Int,
)

private fun idMemo(id: Int) = buildJsonObject { put("id", id) }
