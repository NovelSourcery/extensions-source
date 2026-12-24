package eu.kanade.tachiyomi.novelextension.en.fucknovelpia

import eu.kanade.tachiyomi.source.model.Filter
import okhttp3.HttpUrl

interface UrlFilter {
    fun addTo(url: HttpUrl.Builder)
}

open class OptionFilter(name: String, private val parameter: String, private val options: List<Pair<String, String>>) :
    Filter.Select<String>(name, options.map { it.first }.toTypedArray()),
    UrlFilter {
    override fun addTo(url: HttpUrl.Builder) {
        if (state != 0) url.addQueryParameter(parameter, options[state].second)
    }
}

class SortFilter :
    OptionFilter(
        "Sort",
        "sort",
        listOf(
            "Default" to "",
            "Recently updated" to "updated",
            "Newest added" to "newest",
            "Oldest added" to "oldest",
            "Trending (7 days)" to "popular7",
            "Popular (30 days)" to "popular",
            "Popular (90 days)" to "popular90",
            "Popular (1 year)" to "popular365",
            "Popular (all time)" to "popular_all",
            "Highest rated" to "rating",
            "Title" to "title",
            "Most chapters" to "chapters_desc",
            "Fewest chapters" to "chapters_asc",
            "Year (newest)" to "year_desc",
            "Year (oldest)" to "year_asc",
        ),
    )

class StatusFilter :
    OptionFilter(
        "Status",
        "status",
        listOf(
            "Any" to "",
            "Ongoing" to "ongoing",
            "Completed" to "completed",
            "Hiatus" to "hiatus",
            "Dropped" to "dropped",
        ),
    )

class GenreModeFilter :
    OptionFilter(
        "Included genres",
        "genre_mode",
        listOf(
            "Match all" to "and",
            "Match any" to "or",
        ),
    )

class GenreOption(name: String, val id: Int) : Filter.TriState(name)

class GenreFilter :
    Filter.Group<GenreOption>(
        "Genres",
        listOf(
            GenreOption("Academy", 1),
            GenreOption("Action", 2),
            GenreOption("Adult", 11),
            GenreOption("Adventure", 3),
            GenreOption("Fantasy", 4),
            GenreOption("Harem", 12),
            GenreOption("Historical", 13),
            GenreOption("Horror", 5),
            GenreOption("Martial Arts", 9),
            GenreOption("Mystery", 6),
            GenreOption("Romance", 7),
            GenreOption("School", 8),
            GenreOption("Sci-Fi", 14),
            GenreOption("Slice of Life", 15),
            GenreOption("Smut", 10),
            GenreOption("Sports", 16),
        ),
    ),
    UrlFilter {
    override fun addTo(url: HttpUrl.Builder) {
        state.forEach { genre ->
            when {
                genre.isIncluded() -> url.addQueryParameter("genres_include[]", genre.id.toString())
                genre.isExcluded() -> url.addQueryParameter("genres_exclude[]", genre.id.toString())
            }
        }
    }
}

class TagFilter :
    Filter.Text("Tags"),
    UrlFilter {
    override fun addTo(url: HttpUrl.Builder) {
        val (excluded, included) = state.lowercase().split(",").map { it.trim() }.partition { it.startsWith("-") }
        included.filter { it.isNotEmpty() }.forEach { url.addQueryParameter("tags_include[]", it) }
        excluded.map { it.drop(1).trim() }.filter { it.isNotEmpty() }.forEach { url.addQueryParameter("tags_exclude[]", it) }
    }
}

class CheckBoxOption(name: String, val value: String) : Filter.CheckBox(name)

open class CheckBoxGroup(name: String, private val parameter: String, options: List<Pair<String, String>>) :
    Filter.Group<CheckBoxOption>(name, options.map { CheckBoxOption(it.first, it.second) }),
    UrlFilter {
    override fun addTo(url: HttpUrl.Builder) {
        state.filter { it.state }.forEach { url.addQueryParameter(parameter, it.value) }
    }
}

class CountryFilter :
    CheckBoxGroup(
        "Country",
        "country[]",
        listOf(
            "Korea" to "korea",
            "China" to "china",
            "Japan" to "japan",
        ),
    )

class SearchInFilter :
    CheckBoxGroup(
        "Search in",
        "in[]",
        listOf(
            "Title" to "title",
            "Alternative titles" to "alt",
            "Description" to "desc",
            "Tags and genres" to "tags",
            "Author" to "author",
            "Group and uploader" to "group",
        ),
    )

class TextFilter(name: String, private val parameter: String) :
    Filter.Text(name),
    UrlFilter {
    override fun addTo(url: HttpUrl.Builder) {
        if (state.isNotBlank()) url.addQueryParameter(parameter, state.trim())
    }
}

class LetterFilter : OptionFilter("First letter", "letter", listOf("Any" to "") + ('A'..'Z').map { "$it" to "$it" })

open class ToggleFilter(name: String, private val parameter: String, private val value: String) :
    Filter.CheckBox(name),
    UrlFilter {
    override fun addTo(url: HttpUrl.Builder) {
        if (state) url.addQueryParameter(parameter, value)
    }
}

class LowQualityFilter : ToggleFilter("Only low quality translations", "quality", "low")

class ImagesFilter : ToggleFilter("Only novels with images", "has_images", "1")
