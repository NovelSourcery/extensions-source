package eu.kanade.tachiyomi.multisrc.vinenovel

import eu.kanade.tachiyomi.source.model.Filter
import okhttp3.HttpUrl

interface UriQueryFilter {
    fun addToQuery(builder: HttpUrl.Builder)
}

open class TriStateFilter(name: String, val id: String) : Filter.TriState(name)

open class TriStateGroupFilter(name: String, private val id: String, values: Map<String, String>) :
    Filter.Group<TriStateFilter>(name, values.map { TriStateFilter(it.key, it.value) }),
    UriQueryFilter {
    override fun addToQuery(builder: HttpUrl.Builder) {
        state.filter { it.state == TriState.STATE_INCLUDE }.takeIf { it.isNotEmpty() }
            ?.let { builder.addQueryParameter(id, it.joinToString(",") { f -> f.id }) }
        state.filter { it.state == TriState.STATE_EXCLUDE }.takeIf { it.isNotEmpty() }
            ?.let { builder.addQueryParameter("ex$id", it.joinToString(",") { f -> f.id }) }
    }
}

open class CheckBoxFilter(name: String, val id: String) :
    Filter.CheckBox(name),
    UriQueryFilter {
    override fun addToQuery(builder: HttpUrl.Builder) {
        if (state) builder.addQueryParameter(id, "true")
    }
}

open class MultiSelectFilter(name: String, private val id: String, values: Map<String, String>) :
    Filter.Group<CheckBoxFilter>(name, values.map { CheckBoxFilter(it.key, it.value) }),
    UriQueryFilter {
    override fun addToQuery(builder: HttpUrl.Builder) {
        state.filter { it.state }.takeIf { it.isNotEmpty() }
            ?.let { builder.addQueryParameter(id, it.joinToString(",") { f -> f.id }) }
    }
}

open class RangeFilter(name: String, private val id: String) :
    Filter.Text("$name Range (low-high, low+, high-)"),
    UriQueryFilter {
    override fun addToQuery(builder: HttpUrl.Builder) {
        val min = MIN_REGEX.find(state)?.groupValues?.get(1)
        val max = MAX_REGEX.find(state)?.groupValues?.get(1)
        if (state.isNotEmpty() && min == null && max == null) throw Exception("Invalid range")
        min?.let { builder.addQueryParameter("${id}_min", it) }
        max?.let { builder.addQueryParameter("${id}_max", it) }
    }

    companion object {
        private val MIN_REGEX = Regex("""^(\d+)(?:\+|-\d+|)$""")
        private val MAX_REGEX = Regex("""^(?:\d+-|)(\d+)-?$""")
    }
}

open class SelectFilter(name: String, private val id: String, private val mapping: Map<String, String>) :
    Filter.Select<String>(name, mapping.keys.toTypedArray()),
    UriQueryFilter {
    override fun addToQuery(builder: HttpUrl.Builder) {
        mapping[values[state]]?.takeIf { it.isNotEmpty() }?.let { builder.addQueryParameter(id, it) }
    }
}

internal class GenreFilter(genres: Map<String, String>) : TriStateGroupFilter("Genres", "genre", genres)

internal class TagFilter(tags: Map<String, String>) : TriStateGroupFilter("Tags", "tag", tags)

internal class TypeFilter :
    MultiSelectFilter(
        "Type",
        "type",
        mapOf(
            "Web Novel" to "WEB_NOVEL",
            "Light Novel" to "LIGHT_NOVEL",
            "Novel" to "NOVEL",
        ),
    )

internal class StatusFilter :
    MultiSelectFilter(
        "Status",
        "status",
        mapOf(
            "Ongoing" to "Ongoing",
            "Completed" to "Completed",
            "Hiatus" to "Hiatus",
            "Dropped" to "Dropped",
            "Discontinued" to "Discontinued",
            "Upcoming" to "Upcoming",
        ),
    )

internal class OriginFilter :
    MultiSelectFilter(
        "Origin",
        "origin",
        mapOf(
            "Korean" to "KOREAN",
            "Japanese" to "JAPANESE",
            "Chinese" to "CHINESE",
            "Other" to "OTHER",
        ),
    )

internal class SaleFilter : CheckBoxFilter("On Sale", "sale")

internal class ChapterFilter : RangeFilter("Chapter", "ch")

internal class SortFilter :
    SelectFilter(
        "Sort",
        "sort",
        mapOf(
            "Most Bookmarked" to "popular",
            "Recently Updated" to "updated",
            "Most Viewed" to "views",
            "Longest" to "longest",
            "Trending" to "trending",
            "Top Rated" to "rating",
            "Newest" to "newest",
        ),
    )
