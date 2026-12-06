package eu.kanade.tachiyomi.novelextension.en.boxnovel

import eu.kanade.tachiyomi.source.model.Filter

open class SelectFilter(name: String, private val options: Array<Pair<String, String>>) : Filter.Select<String>(name, options.map { it.first }.toTypedArray()) {
    fun toValue(): String = options[state].second
}

class SortFilter :
    SelectFilter(
        "Sort",
        arrayOf(
            "Most Viewed" to "views",
            "Latest Update" to "latest",
            "Top Rated" to "rating",
            "Newest Added" to "newest",
            "Title A-Z" to "az",
        ),
    )

class StatusFilter :
    SelectFilter(
        "Status",
        arrayOf(
            "All" to "",
            "Ongoing" to "ongoing",
            "Completed" to "completed",
            "On Hold" to "hiatus",
        ),
    )

class GenreFilter :
    SelectFilter(
        "Genre",
        arrayOf(
            "All" to "",
            "Action" to "action",
            "Adventure" to "adventure",
            "Comedy" to "comedy",
            "Drama" to "drama",
            "Eastern" to "eastern",
            "Fantasy" to "fantasy",
            "Game" to "game",
            "Historical" to "historical",
            "Horror" to "horror",
            "Josei" to "josei",
            "Martial Arts" to "martial-arts",
            "Mystery" to "mystery",
            "Psychological" to "psychological",
            "Romance" to "romance",
            "School Life" to "school-life",
            "Sci-fi" to "sci-fi",
            "Shounen" to "shounen",
            "Slice of Life" to "slice-of-life",
            "Supernatural" to "supernatural",
            "Urban" to "urban",
            "Wuxia" to "wuxia",
            "Xianxia" to "xianxia",
            "Xuanhuan" to "xuanhuan",
        ),
    )
