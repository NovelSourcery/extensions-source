package eu.kanade.tachiyomi.novelextension.en.wuxiaworldsite

import eu.kanade.tachiyomi.source.model.Filter

class SortFilter : Filter.Select<String>("Sort", OPTIONS.map { it.first }.toTypedArray()) {
    val selected get() = OPTIONS[state].second

    companion object {
        private val OPTIONS = listOf(
            "Highest rated" to ("rating" to "desc"),
            "Most chapters" to ("chapterCount" to "desc"),
            "Newest" to ("createdAt" to "desc"),
            "Oldest" to ("createdAt" to "asc"),
            "Title A-Z" to ("title" to "asc"),
            "Title Z-A" to ("title" to "desc"),
        )
    }
}

class CheckBoxOption(name: String, val value: String) : Filter.CheckBox(name)

open class CheckBoxGroup(name: String, val parameter: String, options: List<Pair<String, String>>) : Filter.Group<CheckBoxOption>(name, options.map { CheckBoxOption(it.first, it.second) })

class StatusFilter :
    CheckBoxGroup(
        "Status",
        "status",
        listOf(
            "Ongoing" to "ONGOING",
            "Completed" to "COMPLETED",
            "Hiatus" to "HIATUS",
            "Cancelled" to "CANCELLED",
        ),
    )

class TypeFilter :
    CheckBoxGroup(
        "Type",
        "type",
        listOf(
            "Web novel" to "WEB_NOVEL",
            "Light novel" to "LIGHT_NOVEL",
        ),
    )

class OriginFilter :
    CheckBoxGroup(
        "Original language",
        "origin",
        listOf(
            "Chinese" to "CHINESE",
            "Korean" to "KOREAN",
            "Japanese" to "JAPANESE",
            "English" to "ENGLISH",
            "Other" to "OTHER",
        ),
    )

class GenreFilter :
    CheckBoxGroup(
        "Genres",
        "genre",
        listOf(
            "Action" to "action",
            "Adult" to "adult",
            "Adventure" to "adventure",
            "Comedy" to "comedy",
            "Drama" to "drama-genre",
            "Ecchi" to "ecchi",
            "Fantasy" to "fantasy",
            "Gender Bender" to "gender-bender",
            "Harem" to "harems-novel",
            "Historical" to "historical",
            "Horror" to "horror",
            "Isekai" to "isekai",
            "Josei" to "josei",
            "LGBT+" to "lgbt",
            "Magical Realism" to "magical-realism",
            "Manhwa" to "manhwa",
            "Martial Arts" to "martial-arts-genre",
            "Mature" to "mature",
            "Mecha" to "mecha",
            "Mystery" to "mystery",
            "Psychological" to "psychological",
            "Reincarnation" to "reincarnation",
            "Romance" to "romance",
            "School Life" to "school-life",
            "Sci-fi" to "sci-fi",
            "Seinen" to "seinen",
            "Shoujo" to "shoujo-genre",
            "Shoujo Ai" to "shoujo-ai",
            "Shounen" to "shounen",
            "Shounen Ai" to "shounen-ai",
            "Slice of Life" to "slice-of-life",
            "Smut" to "smut",
            "Sports" to "sports",
            "Supernatural" to "supernatural",
            "Teen" to "teen",
            "Thriller" to "thriller",
            "Tragedy" to "tragedy",
            "Video Games" to "video-games",
            "Webcomics" to "webcomics",
            "Wuxia" to "wuxia",
            "Xianxia" to "xianxia",
            "Xuanhuan" to "xuanhuan",
            "Yaoi" to "yaoi",
            "Yuri" to "yuri",
        ),
    )
