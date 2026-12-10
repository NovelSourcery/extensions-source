package eu.kanade.tachiyomi.novelextension.en.novelfull

import eu.kanade.tachiyomi.multisrc.readnovelfull.ReadNovelFull
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.DEFAULT_CACHE_CONTROL
import kotlinx.serialization.json.JsonElement
import okhttp3.Request

@Source
abstract class NovelFull : ReadNovelFull() {
    override val latestPage = "latest-release-novel"
    override val searchPage = "search"
    override val chapterListing = "ajax-chapter-option"

    override fun buildPopularMangaRequest(page: Int): Request = Request.Builder().url("$baseUrl/most-popular?page=$page").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    // ======================== Filters ========================

    override fun getFilterList(data: JsonElement?) = FilterList(
        Filter.Header("Type filters"),
        TypeFilter(),
        Filter.Header("Genre filters"),
        GenreFilter(),
    )

    private class TypeFilter :
        Filter.Select<String>(
            "Type",
            arrayOf("Most Popular", "Hot Novel", "Completed Novel"),
            0,
        ) {
        fun toUriPart() = when (state) {
            0 -> "most-popular"
            1 -> "hot-novel"
            2 -> "completed-novel"
            else -> "most-popular"
        }
    }

    private class GenreFilter :
        Filter.Select<String>(
            "Genre",
            genres.map { it.first }.toTypedArray(),
            0,
        ) {
        fun toUriPart() = genres[state].second
    }

    override fun buildSearchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        if (query.isNotBlank()) {
            return Request.Builder().url("$baseUrl/search?keyword=$query&page=$page").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
        }

        var typePath = ""
        var genrePath = ""

        filters.forEach { filter ->
            when (filter) {
                is TypeFilter -> typePath = filter.toUriPart()
                is GenreFilter -> genrePath = filter.toUriPart()
                else -> {}
            }
        }

        // Genre takes priority over type
        return if (genrePath.isNotEmpty()) {
            Request.Builder().url("$baseUrl/$genrePath?page=$page").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
        } else {
            Request.Builder().url("$baseUrl/$typePath?page=$page").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
        }
    }

    override fun getGenreList() = genres.drop(1).map { Genre(it.first, it.second) }

    companion object {
        private val genres = listOf(
            Pair("All", ""),
            Pair("Shounen", "genre/Shounen"),
            Pair("Harem", "genre/Harem"),
            Pair("Comedy", "genre/Comedy"),
            Pair("Martial Arts", "genre/Martial+Arts"),
            Pair("School Life", "genre/School+Life"),
            Pair("Mystery", "genre/Mystery"),
            Pair("Shoujo", "genre/Shoujo"),
            Pair("Romance", "genre/Romance"),
            Pair("Sci-fi", "genre/Sci-fi"),
            Pair("Gender Bender", "genre/Gender+Bender"),
            Pair("Mature", "genre/Mature"),
            Pair("Fantasy", "genre/Fantasy"),
            Pair("Horror", "genre/Horror"),
            Pair("Drama", "genre/Drama"),
            Pair("Tragedy", "genre/Tragedy"),
            Pair("Supernatural", "genre/Supernatural"),
            Pair("Ecchi", "genre/Ecchi"),
            Pair("Xuanhuan", "genre/Xuanhuan"),
            Pair("Adventure", "genre/Adventure"),
            Pair("Action", "genre/Action"),
            Pair("Psychological", "genre/Psychological"),
            Pair("Xianxia", "genre/Xianxia"),
            Pair("Wuxia", "genre/Wuxia"),
            Pair("Historical", "genre/Historical"),
            Pair("Slice of Life", "genre/Slice+of+Life"),
            Pair("Seinen", "genre/Seinen"),
            Pair("Lolicon", "genre/Lolicon"),
            Pair("Adult", "genre/Adult"),
            Pair("Josei", "genre/Josei"),
            Pair("Sports", "genre/Sports"),
            Pair("Smut", "genre/Smut"),
            Pair("Mecha", "genre/Mecha"),
            Pair("Yaoi", "genre/Yaoi"),
            Pair("Shounen Ai", "genre/Shounen+Ai"),
            Pair("History", "genre/History"),
            Pair("Martial", "genre/Martial"),
        )
    }
}
