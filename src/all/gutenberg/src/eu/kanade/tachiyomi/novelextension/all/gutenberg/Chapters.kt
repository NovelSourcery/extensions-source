package eu.kanade.tachiyomi.novelextension.all.gutenberg

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import java.util.Collections
import java.util.IdentityHashMap

/** A table of contents entry: the anchor it links to, its label, and the element its text starts at. */
class TocEntry(val id: String, val name: String, val start: Element)

/**
 * Gutenberg's HTML editions link their table of contents to anchors, but those also cover illustrations and
 * footnotes, and the anchors sit in many layouts: on the heading, inside it, wrapping it, or in an empty paragraph
 * a spacer or two before it. A chapter is an entry whose anchor leads to a heading.
 */
fun Document.tableOfContents(): List<TocEntry> {
    val seen = mutableSetOf<String>()
    return select("a.pginternal[href^=#]").mapNotNull { link ->
        val id = link.attr("href").removePrefix("#").urlDecoded()
        if (id in seen) return@mapNotNull null
        val target = getElementById(id) ?: return@mapNotNull null
        val start = target.chapterStart() ?: return@mapNotNull null
        seen += id
        val name = link.text().trimEnd(',', '.', ';', ':').trim()
            .ifEmpty { start.text() }
        TocEntry(id, name, start)
    }
}

private fun Element.chapterStart(): Element? {
    if (isHeading()) return this
    parent()?.takeIf { it.isHeading() }?.let { return it }
    if (firstElementChild()?.isHeading() == true) return this
    var node = this
    while (node.isEmpty() && node.parent()?.let { it.isEmpty() && it.tagName() != "body" } == true) node = node.parent()!!
    var next = node.nextElementSibling()
    repeat(3) {
        val sibling = next ?: return null
        if (sibling.isHeading() || sibling.firstElementChild()?.isHeading() == true) return node
        if (!sibling.isEmpty()) return null
        next = sibling.nextElementSibling()
    }
    return null
}

private fun Element.isHeading() = tagName().length == 2 && tagName()[0] == 'h' && tagName()[1] in '1'..'6'

private fun Element.isEmpty() = text().isBlank() && selectFirst("img") == null

private fun String.urlDecoded(): String = java.net.URLDecoder.decode(replace("+", "%2B"), "UTF-8")

/** The markup from [start] up to, not including, [end]. */
fun sliceBetween(start: Element, end: Element?): String {
    val endAncestors = Collections.newSetFromMap(IdentityHashMap<Node, Boolean>())
    end?.parents()?.let(endAncestors::addAll)
    return buildString {
        var node: Node? = start
        while (node != null && node !== end) {
            if (node in endAncestors) {
                node = node.childNode(0)
                continue
            }
            append(node.outerHtml())
            node = node.nextAfter()
        }
    }
}

private fun Node.nextAfter(): Node? {
    var node: Node = this
    while (true) {
        node.nextSibling()?.let { return it }
        node = node.parent() ?: return null
        if (node is Element && node.tagName() == "body") return null
    }
}
