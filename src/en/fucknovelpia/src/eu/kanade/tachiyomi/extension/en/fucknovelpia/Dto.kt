package eu.kanade.tachiyomi.novelextension.en.fucknovelpia

import keiyoushi.source.model.SChapter
import keiyoushi.utils.setNameWithoutNumber
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class ChapterListDto(
    val chapters: List<ChapterDto>,
)

@Serializable
class ChapterDto(
    @SerialName("n") private val number: Float,
    private val key: String,
    private val label: String,
) {
    fun toSChapter(hash: String) = SChapter.create().apply {
        url = "$hash/$key"
        chapterNumber = number
        setNameWithoutNumber(label)
    }
}
