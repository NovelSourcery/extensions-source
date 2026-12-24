package eu.kanade.tachiyomi.novelextension.en.thenovel

import eu.kanade.tachiyomi.source.model.Filter

open class OptionFilter(name: String, val parameter: String, private val options: List<Pair<String, String>>) : Filter.Select<String>(name, options.map { it.first }.toTypedArray()) {
    val selected get() = options[state].second
}

class SortFilter :
    OptionFilter(
        "Sort",
        "sort",
        listOf(
            "Most popular" to "",
            "Highest rated" to "rating",
            "Latest updates" to "latest",
            "Most chapters" to "chapters",
            "Title" to "az",
            "Release year" to "year",
        ),
    )

class GenreFilter(genres: List<GenreDto>) : OptionFilter("Genre", "genre", listOf("All" to "") + genres.map { it.name to it.slug })

class StatusFilter :
    OptionFilter(
        "Status",
        "status",
        listOf(
            "All" to "",
            "Ongoing" to "ongoing",
            "Completed" to "completed",
            "Hiatus" to "hiatus",
        ),
    )

class TypeFilter :
    OptionFilter(
        "Format",
        "type",
        listOf(
            "All" to "",
            "Web novels" to "web_novel",
            "Light novels" to "light_novel",
            "Indie originals" to "original",
        ),
    )

class OriginFilter :
    OptionFilter(
        "Original language",
        "country",
        listOf(
            "All" to "",
            "Chinese" to "cn",
            "Korean" to "kr",
            "Japanese" to "jp",
            "English" to "en",
            "Other" to "other",
        ),
    )

class LeadFilter :
    OptionFilter(
        "Lead",
        "orientation",
        listOf(
            "All" to "",
            "Male lead" to "male_lead",
            "Female lead" to "female_lead",
            "Boys' love" to "bl",
            "Girls' love" to "gl",
        ),
    )

class TranslationFilter :
    OptionFilter(
        "Translation",
        "translation",
        listOf(
            "All" to "",
            "Human translated" to "translated",
            "Machine / AI" to "mtl",
        ),
    )

class RatingFilter :
    OptionFilter(
        "Content rating",
        "rating",
        listOf(
            "All" to "",
            "Safe" to "safe",
            "Mature (18+)" to "explicit",
        ),
    )
