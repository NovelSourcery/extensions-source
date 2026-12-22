package eu.kanade.tachiyomi.novelextension.en.standardebooks

import eu.kanade.tachiyomi.source.model.Filter

class SortFilter :
    Filter.Select<String>(
        "Sort",
        arrayOf("Popularity", "Release date (new → old)", "Author name (a → z)", "Reading ease (easy → hard)", "Length (short → long)"),
    ) {
    val value: String get() = listOf("popularity", "default", "author-alpha", "reading-ease", "length")[state]
}

class SubjectCheckBox(name: String, val value: String) : Filter.CheckBox(name)

class SubjectFilter :
    Filter.Group<SubjectCheckBox>(
        "Subjects",
        listOf(
            "Adventure" to "adventure",
            "Autobiography" to "autobiography",
            "Biography" to "biography",
            "Children’s" to "childrens",
            "Comedy" to "comedy",
            "Drama" to "drama",
            "Fantasy" to "fantasy",
            "Fiction" to "fiction",
            "Horror" to "horror",
            "Memoir" to "memoir",
            "Mystery" to "mystery",
            "Nonfiction" to "nonfiction",
            "Philosophy" to "philosophy",
            "Poetry" to "poetry",
            "Satire" to "satire",
            "Science Fiction" to "science-fiction",
            "Shorts" to "shorts",
            "Spirituality" to "spirituality",
            "Travel" to "travel",
        ).map { SubjectCheckBox(it.first, it.second) },
    )
