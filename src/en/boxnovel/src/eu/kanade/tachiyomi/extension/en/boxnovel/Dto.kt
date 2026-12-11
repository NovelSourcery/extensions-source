package eu.kanade.tachiyomi.novelextension.en.boxnovel

import keiyoushi.source.model.SChapter
import keiyoushi.utils.tryParse
import kotlinx.serialization.Serializable
import kotlin.time.Instant

@Serializable
class ChaptersResponse(
    val total: Int,
    val chapters: List<ChapterDto>,
)

@Serializable
class ChapterDto(
    private val chapterNumber: Float? = null,
    private val title: String? = null,
    private val titleExtend: String? = null,
    private val slug: String,
    private val publishedAt: String? = null,
) {
    fun toSChapter(novelSlug: String) = SChapter.create().apply {
        // The old Madara source stored the site path, keeping it matches chapters already in libraries.
        url = "/read/$novelSlug/$slug/"
        name = chapterName()
        chapterNumber = this@ChapterDto.chapterNumber ?: -1f
        dateUpload = Instant.tryParse(publishedAt)
    }

    // titleExtend is either a full title ("Chapter 12: Name") or the number followed by the name ("12 Name").
    private fun chapterName(): String {
        val base = title?.trim().orEmpty().ifEmpty { "Chapter ${chapterNumber?.toString()?.removeSuffix(".0").orEmpty()}".trim() }
        val extended = titleExtend?.trim().orEmpty()
        if (extended.isEmpty()) return base
        if (extended.startsWith("Chapter", ignoreCase = true)) return extended
        val rest = extended.replaceFirst(LEADING_NUMBER, "").trim()
        return if (rest.isEmpty()) base else "$base: $rest"
    }

    companion object {
        private val LEADING_NUMBER = Regex("""^\d+(\.\d+)?\s*[:.\-–]?\s*""")
    }
}
