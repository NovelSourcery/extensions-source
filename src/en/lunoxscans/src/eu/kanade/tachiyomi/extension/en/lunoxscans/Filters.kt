package eu.kanade.tachiyomi.novelextension.en.lunoxscans

import eu.kanade.tachiyomi.source.model.Filter

class SortFilter :
    Filter.Sort(
        "Sort",
        OPTIONS.map { it.first }.toTypedArray(),
        Selection(0, false),
    ) {
    val selected get() = OPTIONS[state?.index ?: 0].second

    companion object {
        private val OPTIONS = listOf(
            "Most viewed" to "total_views",
            "Last updated" to "latest",
            "Newest" to "created_at",
            "Top rated" to "rating",
            "Title" to "title",
        )
    }
}

class StatusFilter : Filter.Select<String>("Status", arrayOf("Any", "Ongoing", "Completed", "Hiatus", "Dropped")) {
    val selected get() = if (state == 0) "" else values[state]
}

class TagCheckBox(name: String, val id: Int) : Filter.CheckBox(name)

class TagGroup(name: String, tags: List<TagDto>) : Filter.Group<TagCheckBox>(name, tags.map { TagCheckBox(it.name, it.id) })
