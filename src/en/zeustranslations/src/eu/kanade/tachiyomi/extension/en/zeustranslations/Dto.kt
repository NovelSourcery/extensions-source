package eu.kanade.tachiyomi.novelextension.en.zeustranslations

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class FeedDto(
    val feed: FeedContentDto,
)

@Serializable
class FeedContentDto(
    val entry: List<FeedEntryDto>?,
    @SerialName("openSearch\$totalResults") val totalResults: TextDto?,
)

@Serializable
class FeedEntryDto(
    val title: TextDto?,
    val published: TextDto?,
    private val link: List<FeedLinkDto> = emptyList(),
    private val category: List<FeedCategoryDto> = emptyList(),
    @SerialName("media\$thumbnail") val thumbnail: FeedThumbnailDto?,
) {
    val labels get() = category.map { it.term }
    val path get() = link.firstOrNull { it.rel == "alternate" }?.href
}

@Serializable
class TextDto(
    @SerialName("\$t") val text: String = "",
)

@Serializable
class FeedLinkDto(
    val rel: String?,
    val href: String?,
)

@Serializable
class FeedCategoryDto(
    val term: String = "",
)

@Serializable
class FeedThumbnailDto(
    val url: String,
)
