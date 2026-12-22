package eu.kanade.tachiyomi.novelextension.en.openchapter

import kotlinx.serialization.Serializable
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.util.Collections
import java.util.IdentityHashMap

/** Where a chapter's text lies in the EPUB: the spine files it spans, and the anchors it starts and ends at. */
@Serializable
class ChapterSpan(
    val files: List<String>,
    val start: String?,
    val end: String?,
)

class TocChapter(val name: String, val src: String, val span: ChapterSpan)

private class NavPoint(val label: String, val src: String, val children: List<NavPoint>)

/**
 * The chapters of an EPUB 2 table of contents, in reading order. A part with sub-entries ("The Mask" with "I", "II")
 * is no chapter of its own; its sub-entries carry its name, and the first one starts where the part does. Project
 * Gutenberg's license ("pg-..." anchors) only bounds the last chapter.
 *
 * @param spine the spine's file paths, relative to the EPUB root
 * @param base the directory of the NCX and OPF, which their hrefs are relative to
 */
fun Document.epubChapters(spine: List<String>, base: String): List<TocChapter> {
    fun parse(element: Element): NavPoint = NavPoint(
        label = element.selectFirst("> navLabel > text")?.text().orEmpty(),
        src = base + element.selectFirst("> content")?.attr("src").orEmpty(),
        children = element.select("> navPoint").map(::parse),
    )

    val entries = mutableListOf<Pair<String, String>>()
    fun flatten(point: NavPoint, prefix: String?, startOverride: String?) {
        val name = listOfNotNull(prefix, point.label.ifBlank { null }).joinToString(" — ")
        val src = startOverride ?: point.src
        if (point.children.isEmpty()) {
            entries += name to src
        } else {
            point.children.forEachIndexed { index, child -> flatten(child, name, if (index == 0) src else null) }
        }
    }
    selectFirst("navMap")?.select("> navPoint")?.map(::parse)?.forEach { flatten(it, null, null) }

    val chapters = entries.withIndex().filter { (_, entry) ->
        !entry.second.substringAfter('#', "").startsWith("pg-") && entry.second.substringBefore('#') in spine
    }
    return chapters.mapIndexed { index, (position, entry) ->
        val (name, src) = entry
        val (file, anchor) = src.split('#', limit = 2).let { it[0] to it.getOrNull(1) }
        val next = entries.getOrNull(position + 1)?.second
        // An entry outside the spine (the license) ends the book.
        val nextFile = next?.substringBefore('#')?.takeIf { it in spine }
        val nextAnchor = next?.takeIf { nextFile != null }?.substringAfter('#', "")?.ifEmpty { null }
        val from = spine.indexOf(file)
        val to = when {
            nextFile == null -> spine.lastIndex
            nextAnchor == null -> spine.indexOf(nextFile) - 1
            else -> spine.indexOf(nextFile)
        }.coerceAtLeast(from)
        TocChapter(
            name = name.ifBlank { "Chapter ${index + 1}" },
            src = src,
            span = ChapterSpan(spine.subList(from, to + 1), anchor, nextAnchor.takeIf { nextFile == spine[to] }),
        )
    }
}

/**
 * Gutenberg lists each line of the title page ("HYMNS,", "FOR", "YOUNG PEOPLE.") in the table of contents. Leading
 * entries with nothing but headings join the chapter after them.
 *
 * @param firstFile the spine file the first chapter starts in
 */
fun List<TocChapter>.joinTitleLines(firstFile: Document): List<TocChapter> {
    val file = firstOrNull()?.span?.files?.first() ?: return this
    var count = 0
    while (count < lastIndex && this[count].span.files == listOf(file) && this[count + 1].span.files.first() == file) {
        val body = Jsoup.parseBodyFragment(firstFile.slice(this[count].span.start, this[count].span.end)).body()
        body.select("h1, h2, h3, h4, h5, h6").remove()
        if (body.text().isNotBlank()) break
        count++
    }
    if (count == 0) return this
    val first = this[0]
    val next = this[count]
    return listOf(TocChapter(first.name, first.src, ChapterSpan(next.span.files, first.span.start, next.span.end))) + drop(count + 1)
}

/** The part of one spine file's body that belongs to a chapter starting at [start] and ending at [end]. */
fun Document.slice(start: String?, end: String?): String {
    val body = body()
    val from = start?.let(::getElementById)?.blockStart() ?: body.childNodes().firstOrNull() ?: return ""
    val to = end?.let(::getElementById)?.blockStart()
    val toAncestors = Collections.newSetFromMap(IdentityHashMap<Node, Boolean>())
    to?.parents()?.let(toAncestors::addAll)
    return buildString {
        var node: Node? = from
        while (node != null && node !== to) {
            if (node in toAncestors) {
                node = node.childNode(0)
                continue
            }
            append(node.outerHtml())
            node = node.nextAfter()
        }
    }
}

// Anchors are often empty <a id>s at the head of a heading or block; start at the block so it keeps its markup.
private fun Element.blockStart(): Element {
    var element = this
    while (true) {
        val parent = element.parent() ?: break
        if (parent.tagName() == "body") break
        val first = parent.childNodes().firstOrNull { it !is TextNode || !it.isBlank }
        if (first !== element) break
        element = parent
    }
    return element
}

private fun Node.nextAfter(): Node? {
    var node: Node = this
    while (true) {
        node.nextSibling()?.let { return it }
        node = node.parent() ?: return null
        if (node is Element && node.tagName() == "body") return null
    }
}
