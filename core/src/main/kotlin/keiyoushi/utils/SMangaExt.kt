package keiyoushi.utils

import keiyoushi.source.model.ALT_TITLES
import keiyoushi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SManga as LibSManga

fun SManga.setAltTitles(titles: List<String>) {
    tsundokuExtras[ALT_TITLES] = titles
}

// Reflection keeps extensions working in apps whose SManga has no altTitles.
internal fun LibSManga.setAltTitles(titles: List<String>) {
    try {
        this::class.java.getMethod("setAltTitles", List::class.java).invoke(this, titles)
    } catch (_: Exception) {
    }
}

@Suppress("UNCHECKED_CAST")
internal fun LibSManga.getAltTitles(): List<String> = try {
    this::class.java.getMethod("getAltTitles").invoke(this) as? List<String> ?: emptyList()
} catch (_: Exception) {
    emptyList()
}
