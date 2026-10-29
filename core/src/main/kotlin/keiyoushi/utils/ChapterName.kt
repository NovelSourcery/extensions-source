package keiyoushi.utils

import eu.kanade.tachiyomi.source.model.SChapter

private val chapterPrefixRegex =
    Regex(
        """^\s*(?:chapter|chap|ch|episode|ep|vol(?:ume)?)\.?\s*\d+(?:\.\d+)?\s*[:,\-–—.)]*\s*""",
        RegexOption.IGNORE_CASE,
    )

/**
 * Strip a leading chapter/volume-number prefix from a chapter name so the title alone remains.
 * Examples: "Chapter 12 - Foo" -> "Foo", "12. Foo" -> "Foo", "Ch 3: Bar" -> "Bar".
 * Falls back to the trimmed original when nothing meaningful is left.
 */
fun String.stripChapterNumberPrefix(): String {
    val cleaned = chapterPrefixRegex.replaceFirst(this, "").trim()
    return cleaned.ifBlank { trim() }
}

private val leadingChapterNumberRegex =
    Regex(
        """^\s*(?:chapter|chap|ch|episode|ep|section)\s*\.?\s*(\d+(?:\.\d+)?)(?:\s*[:：,\-–—.)]+\s*|\s+|$)""",
        RegexOption.IGNORE_CASE,
    )

private val leadingNumberRegex = Regex("""^\s*(\d+(?:\.\d+)?)(?:\s*[:：.\-–—)]+\s*|$)""")

/**
 * Sets [SChapter.name] to [rawName] without its leading "Chapter N" style prefix, and [SChapter.chapter_number]
 * from that prefix when it is not set yet. The name stays whole when the source already set a different number,
 * since the app would show that number instead. See [splitChapterNumber].
 */
fun SChapter.setNameWithoutNumber(rawName: String) {
    val (title, number) = nameWithoutNumber(rawName, chapter_number)
    name = title
    chapter_number = number
}

internal fun nameWithoutNumber(rawName: String, chapterNumber: Float): Pair<String, Float> {
    val (number, title) = splitChapterNumber(rawName)
    if (number == null || (chapterNumber >= 0f && chapterNumber != number)) return rawName.trim() to chapterNumber
    return title to number
}

/**
 * Splits a leading "Chapter N" style prefix off [rawName], returning its number and the remaining title. A name
 * that was only the prefix leaves an empty title; the app shows "Chapter N" for it. A repeated number
 * ("Chapter 1: 1. Prologue") is dropped too, but only when punctuation follows it, so "Chapter 7: 7 Days" keeps
 * its title. Volume, book and arc prefixes are kept since the chapter number carries no volume.
 */
fun splitChapterNumber(rawName: String): Pair<Float?, String> {
    val match = leadingChapterNumberRegex.find(rawName) ?: return null to rawName.trim()
    val number = match.groupValues[1]
    var rest = rawName.substring(match.range.last + 1)
    leadingChapterNumberRegex.find(rest)?.takeIf { it.groupValues[1] == number }
        ?.let { rest = rest.substring(it.range.last + 1) }
    leadingNumberRegex.find(rest)?.takeIf { it.groupValues[1] == number }
        ?.let { rest = rest.substring(it.range.last + 1) }
    return number.toFloatOrNull() to rest.trim()
}
