package eu.kanade.tachiyomi.novelextension.en.deroxzone

import eu.kanade.tachiyomi.source.model.Filter

class SortFilter : Filter.Select<String>("Sort", arrayOf("Most viewed", "Latest update", "Newest", "Top rated", "Title")) {
    fun sort(series: List<CatalogSeriesDto>): List<CatalogSeriesDto> = when (state) {
        0 -> series.sortedByDescending { it.visitas }
        1 -> series.sortedByDescending { it.updatedAt }
        2 -> series.sortedByDescending { it.createdAt }
        3 -> series.sortedByDescending { it.averageRating ?: 0.0 }
        else -> series.sortedBy { it.toSManga().title.lowercase() }
    }
}

class StatusFilter : Filter.Select<String>("Status", arrayOf("Any", "Ongoing", "On Hold", "Completed")) {
    // The site's state ids for the options above
    val stateId: Int? get() = listOf(null, 1, 2, 4)[state]
}

class GenreCheckBox(name: String) : Filter.TriState(name)

class GenreFilter(genres: List<String>) : Filter.Group<GenreCheckBox>("Genres", genres.map(::GenreCheckBox))
