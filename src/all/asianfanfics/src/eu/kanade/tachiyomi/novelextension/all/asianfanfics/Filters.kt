package eu.kanade.tachiyomi.novelextension.all.asianfanfics

import eu.kanade.tachiyomi.source.model.Filter

open class SelectFilter(name: String, private val options: List<Pair<String, String>>) : Filter.Select<String>(name, options.map { it.first }.toTypedArray()) {
    val selected: String get() = options[state].second
}

class SortFilter :
    SelectFilter(
        "Sort",
        listOf(
            "Trending" to "trending",
            "Latest" to "latest",
            "Newest" to "newest",
            "Completed" to "completed",
            "One Shots" to "one-shots",
            "Featured" to "featured",
            "Views" to "views",
            "Subscriptions" to "favorited",
            "Commented" to "commented",
        ),
    )

class LanguageFilter :
    SelectFilter(
        "Language",
        listOf(
            "All languages" to "",
            "Arabic" to "ar",
            "Chinese" to "zh",
            "English" to "en",
            "French" to "fr",
            "German" to "de",
            "Indonesian" to "id",
            "Japanese" to "ja",
            "Korean" to "ko",
            "Malay" to "ms",
            "Portuguese" to "pt",
            "Russian" to "ru",
            "Spanish" to "es",
            "Tagalog / Filipino" to "tl",
            "Thai" to "th",
            "Vietnamese" to "vi",
        ),
    )
