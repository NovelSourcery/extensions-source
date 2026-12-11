package keiyoushi.utils

import keiyoushi.source.model.NUMBER
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.VOLUME
import eu.kanade.tachiyomi.source.model.SChapter as LibSChapter

fun SChapter.setNumber(number: String?) {
    tsundokuExtras[NUMBER] = number
}

fun SChapter.setVolume(volume: String?) {
    tsundokuExtras[VOLUME] = volume
}

// Reflection keeps extensions working in apps whose SChapter has no number or volume.
internal fun LibSChapter.setStringProperty(name: String, value: String?) {
    try {
        this::class.java.getMethod("set$name", String::class.java).invoke(this, value)
    } catch (_: Exception) {
    }
}

internal fun LibSChapter.getStringProperty(name: String): String? = try {
    this::class.java.getMethod("get$name").invoke(this) as? String
} catch (_: Exception) {
    null
}
