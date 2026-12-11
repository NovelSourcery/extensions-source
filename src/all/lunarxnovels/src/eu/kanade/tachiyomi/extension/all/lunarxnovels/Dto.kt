package eu.kanade.tachiyomi.novelextension.all.lunarxnovels

import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.utils.parseAs
import keiyoushi.utils.setAltTitles
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

// Community catalog (novels uploaded to Lunar itself)

@Serializable
class SearchResponse(
    val novels: List<NovelDto> = emptyList(),
    val page: Int = 0,
    @SerialName("total_pages") val totalPages: Int = 0,
)

@Serializable
class TitleResponse(
    val novel: NovelDto,
)

@Serializable
class NovelDto(
    private val slug: String,
    private val title: String,
    private val description: String? = null,
    @SerialName("cover_url") private val coverUrl: String? = null,
    private val genres: String? = null,
    private val themes: String? = null,
    private val demographic: String? = null,
    @SerialName("publication_status") private val publicationStatus: String? = null,
    @SerialName("publication_year") private val publicationYear: Int? = null,
    private val publisher: String? = null,
    private val author: String? = null,
    private val artist: String? = null,
    @SerialName("alternative_titles") private val alternativeTitles: String? = null,
    @SerialName("original_language") private val originalLanguage: String? = null,
    private val rating: String? = null,
) {
    fun toSManga(): SManga = SManga.create().apply {
        url = slug
        title = this@NovelDto.title
        thumbnailUrl = coverUrl
        author = this@NovelDto.author?.trim()?.ifEmpty { null }
        artist = this@NovelDto.artist?.trim()?.ifEmpty { null }
        status = parseStatus(publicationStatus)
        genre = buildList {
            demographic?.takeUnless { it.isBlank() || it == "none" || it == "other" }
                ?.let { add(it.replaceFirstChar(Char::titlecase)) }
            addAll(genres.toStringList())
            addAll(themes.toStringList())
        }.filter { it.isNotBlank() }.distinct().joinToString().ifEmpty { null }

        setAltTitles(alternativeTitles.toStringList().filter { it != this@NovelDto.title })
        description = buildString {
            this@NovelDto.description?.trim()?.let(::append)
            val stats = listOfNotNull(
                rating?.ifBlank { null }?.let { "Content rating: $it" },
                publisher?.ifBlank { null }?.let { "Publisher: $it" },
                publicationYear?.let { "Year: $it" },
                originalLanguage?.ifBlank { null }?.let { "Original language: ${it.uppercase()}" },
            )
            if (stats.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(stats.joinToString("\n"))
            }
        }
    }
}

@Serializable
class ChapterListResponse(
    val chapters: List<ChapterDto> = emptyList(),
)

@Serializable
class ChapterDto(
    val chapter: Float,
    @SerialName("chapter_title") private val chapterTitle: String? = null,
    val language: String = "en",
    @SerialName("uploaded_at") private val uploadedAt: Long? = null,
    @SerialName("is_coming_soon") val isComingSoon: Boolean = false,
) {
    val number get() = chapter.toString().removeSuffix(".0")

    fun toSChapter(slug: String, locked: Boolean, label: String?): SChapter = SChapter.create().apply {
        url = "/novel/$slug/$number?lang=$language"
        val base = "Chapter $number"
        val title = chapterTitle?.trim().orEmpty()
        name = (if (locked) "🔒 " else "") + when {
            title.isEmpty() -> base
            title.startsWith(base, ignoreCase = true) -> title
            else -> "$base: $title"
        }
        chapterNumber = chapter
        dateUpload = uploadedAt ?: 0L
        scanlator = label
    }
}

@Serializable
class PointsLockResponse(
    val locks: List<PointsLock> = emptyList(),
    val owned: List<String> = emptyList(),
)

@Serializable
class PointsLock(val unit: String)

@Serializable
class GateResponse(
    val gates: List<Gate> = emptyList(),
)

@Serializable
class Gate(
    val chapter: String? = null,
    @SerialName("require_account") val requireAccount: Boolean = false,
    @SerialName("require_guild") val requireGuild: Boolean = false,
    @SerialName("require_level") val requireLevel: Int = 0,
)

@Serializable
class PasswordInfoResponse(
    @SerialName("chapter_passwords") val chapterPasswords: List<ChapterPassword> = emptyList(),
    @SerialName("has_series_password") val hasSeriesPassword: Boolean = false,
)

@Serializable
class ChapterPassword(
    @SerialName("chapter_number") val chapterNumber: String? = null,
    val language: String? = null,
)

// Legacy catalog (scraped by Lunar from NovelPhoenix, served from its own endpoints)

@Serializable
class LegacySearchResponse(
    val results: LegacyResults,
)

@Serializable
class LegacyResults(
    val novels: List<LegacyNovelItem> = emptyList(),
    @SerialName("has_next_page") val hasNextPage: Boolean = false,
)

@Serializable
class LegacyNovelItem(
    private val slug: String,
    private val title: String,
    @SerialName("cover_path") private val coverPath: String? = null,
) {
    fun toSManga() = SManga.create().apply {
        url = slug
        title = this@LegacyNovelItem.title
        thumbnailUrl = coverPath
    }
}

@Serializable
class LegacyNovelResponse(
    val novel: LegacyNovelDto? = null,
)

@Serializable
class LegacyNovelDto(
    private val slug: String,
    val title: String,
    @SerialName("alternative_title") private val alternativeTitle: String? = null,
    private val author: String? = null,
    val chapters: String? = null,
    private val status: String? = null,
    private val genres: JsonElement? = null,
    @SerialName("cover_url") private val coverUrl: String? = null,
    private val description: String? = null,
) {
    fun toSManga() = SManga.create().apply {
        url = slug
        title = this@LegacyNovelDto.title
        thumbnailUrl = coverUrl?.ifBlank { null }
        author = this@LegacyNovelDto.author?.ifBlank { null }
        status = parseStatus(this@LegacyNovelDto.status)
        // genres arrive as a JSON array or, on older cache entries, a Python list repr: "['Action', 'Fantasy']"
        genre = when (genres) {
            is JsonArray -> genres.mapNotNull { it.jsonPrimitive.contentOrNull }
            is JsonPrimitive -> genres.contentOrNull?.let { PYTHON_STRING.findAll(it).map { m -> m.groupValues[1] }.toList() }.orEmpty()
            else -> emptyList()
        }.joinToString().ifEmpty { null }
        setAltTitles(listOfNotNull(alternativeTitle?.trim()?.takeIf { it.isNotEmpty() && it != this@LegacyNovelDto.title }))
        description = buildString {
            this@LegacyNovelDto.description?.trim()?.let(::append)
            chapters?.toIntOrNull()?.takeIf { it > 0 }?.let {
                if (isNotEmpty()) append("\n\n")
                append("Chapters: $it")
            }
        }
    }
}

@Serializable
class LegacyTitlesResponse(
    val titles: List<String> = emptyList(),
)

@Serializable
class LegacyChapterResponse(
    val chapter: LegacyChapterDto? = null,
    val error: String? = null,
)

@Serializable
class LegacyChapterDto(
    @SerialName("chapter_title") val chapterTitle: String? = null,
    val content: String? = null,
    @SerialName("word_count") val wordCount: Int = 0,
)

private val PYTHON_STRING = Regex("""'([^']*)'""")

private fun parseStatus(status: String?) = when (status?.lowercase()) {
    "ongoing", "upcoming" -> SManga.Status.ONGOING
    "completed" -> SManga.Status.COMPLETED
    "hiatus" -> SManga.Status.ON_HIATUS
    "cancelled" -> SManga.Status.CANCELLED
    else -> SManga.Status.UNKNOWN
}

// Several list fields are JSON-encoded strings; a few rows hold a bare comma list instead.
private fun String?.toStringList(): List<String> {
    if (isNullOrBlank()) return emptyList()
    return try {
        parseAs<List<String>>()
    } catch (_: Exception) {
        split(",").map { it.trim() }
    }.filter { it.isNotBlank() }
}

@Serializable
class VolumesResponse(
    @SerialName("plan_fused") val planFused: Boolean = false,
    val volumes: List<VolumeDto> = emptyList(),
)

@Serializable
class VolumeDto(
    val volume: Float,
    @SerialName("volume_display") private val volumeDisplay: String? = null,
    val language: String = "en",
    @SerialName("is_coming_soon") val isComingSoon: Boolean = false,
    @SerialName("kofi_locked") private val kofiLocked: Boolean = false,
    @SerialName("points_price") private val pointsPrice: Double? = null,
    @SerialName("is_donor_only") private val isDonorOnly: Boolean = false,
    @SerialName("file_url") private val fileUrl: String? = null,
    @SerialName("uploaded_at") val uploadedAt: Long? = null,
) {
    val number get() = volume.toString().removeSuffix(".0")
    private val displayName get() = "Volume " + (volumeDisplay?.ifBlank { null } ?: number)

    fun isLocked(planFused: Boolean) = !planFused && (kofiLocked || (pointsPrice ?: 0.0) > 0 || (isDonorOnly && fileUrl == null))

    fun toSChapter(slug: String, locked: Boolean, numbered: Boolean, label: String?): SChapter = SChapter.create().apply {
        url = "/novel/$slug/$number?lang=$language&volume=true"
        name = (if (locked) "🔒 " else "") + displayName
        chapterNumber = if (numbered) volume else -1f
        dateUpload = uploadedAt ?: 0L
        scanlator = label
    }

    // One entry per table of contents item, reading only that item's sections.
    fun toSChapters(slug: String, toc: List<TocEntry>, label: String?): List<SChapter> = toc.map { entry ->
        SChapter.create().apply {
            url = "/novel/$slug/$number?lang=$language&volume=true&from=${entry.from}&to=${entry.to}"
            name = "$displayName: ${entry.label}"
            chapterNumber = CHAPTER_NUMBER.find(entry.label)?.groupValues?.get(1)?.toFloatOrNull() ?: -1f
            dateUpload = uploadedAt ?: 0L
            scanlator = label
        }
    }.reversed()
}

@Serializable
class VolumeToc(val sections: Int, val toc: List<TocItem>)

@Serializable
class TocItem(val label: String, val index: Int)

@Serializable
class TocEntry(val label: String, val from: Int, val to: Int)

private val CHAPTER_NUMBER = Regex("""^chapter\s+(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
