package eu.kanade.tachiyomi.novelextension.en.yorunook

import eu.kanade.tachiyomi.source.model.Filter

enum class SortOrder(val label: String) {
    CHAPTERS("Most chapters"),
    UPDATED("Recently updated"),
    TITLE("Title"),
}

class SortFilter : Filter.Select<String>("Sort", SortOrder.entries.map { it.label }.toTypedArray()) {
    val selected get() = SortOrder.entries[state]
}

class StatusFilter : Filter.Select<String>("Status", arrayOf("Any", "Ongoing", "Completed", "Hiatus")) {
    val selected get() = values[state].takeIf { state != 0 }
}

class GenreOption(name: String) : Filter.TriState(name)

class GenreFilter(genres: List<String>) : Filter.Group<GenreOption>("Genres", genres.map { GenreOption(it) })
