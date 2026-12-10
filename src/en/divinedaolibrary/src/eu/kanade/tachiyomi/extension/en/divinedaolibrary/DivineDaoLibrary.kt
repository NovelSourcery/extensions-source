package eu.kanade.tachiyomi.novelextension.en.divinedaolibrary

import eu.kanade.tachiyomi.multisrc.fictioneer.Fictioneer
import keiyoushi.annotation.Source
import keiyoushi.network.DEFAULT_CACHE_CONTROL
import keiyoushi.network.get
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.utils.formattedText
import keiyoushi.utils.setAltTitles
import keiyoushi.utils.stripChapterNumberPrefix
import okhttp3.Request
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class DivineDaoLibrary : Fictioneer() {
    override val browsePage = "stories"
    override val supportsLatest = true

    // /latest-chapters/ lists chapters, so the same stories repeat over ~2000 pages.
    override fun buildLatestUpdatesRequest(page: Int): Request {
        val pagePath = if (page == 1) "" else "page/$page/"
        return Request.Builder().url("$baseUrl/$browsePage/$pagePath?orderby=modified&order=desc").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    }

    override fun parseMangaDetails(doc: Document): SManga = SManga.create().apply {
        title = doc.selectFirst("h1.story__identity-title")?.text() ?: "Untitled"
        author = doc.selectFirst("div.story__identity-meta a.author")?.text()
            ?: doc.selectFirst("div.story__identity-meta")?.text()
                ?.split("|")?.firstOrNull()?.replace("Author:", "")?.replace("by ", "")?.trim()
        thumbnailUrl = doc.selectFirst("figure.story__thumbnail > a")?.attr("href")
            ?: doc.selectFirst("img.story__thumbnail-image")?.absUrl("src")
        genre = doc.select("div.tag-group > a, section.tag-group > a")
            .joinToString { it.text() }
        description = doc.selectFirst("section.story__summary")?.formattedText()
        status = when (doc.selectFirst("span.story__status")?.text()?.lowercase()) {
            "ongoing" -> SManga.Status.ONGOING
            "completed" -> SManga.Status.COMPLETED
            "cancelled" -> SManga.Status.CANCELLED
            "hiatus" -> SManga.Status.ON_HIATUS
            else -> SManga.Status.UNKNOWN
        }

        val altTitles = doc.select("*").firstOrNull { it.ownText().equals("Other Names", true) }
            ?.nextElementSibling()?.text()
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() && !it.equals(title, true) }
            .orEmpty()
        if (altTitles.isNotEmpty()) setAltTitles(altTitles)
    }

    override fun parseChapterList(doc: Document): List<SChapter> {
        val out = mutableListOf<SChapter>()

        fun Element.isLocked() = className().contains("_password") || selectFirst("i.fa-lock") != null

        fun addItem(li: Element, volNum: String?) {
            if (!li.className().contains("_publish") || li.isLocked()) return
            val a = li.selectFirst("a") ?: return
            val title = a.text().stripChapterNumberPrefix()
            out += SChapter.create().apply {
                url = a.attr("href").replace(baseUrl, "").trimEnd('/')
                name = if (volNum != null) "Vol $volNum • $title" else title
            }
        }

        val groups = doc.select("div.chapter-group")
        if (groups.isNotEmpty()) {
            groups.forEach { group ->
                val volNum = Regex("""(?i)vol(?:ume)?\s*(\d+)""")
                    .find(group.selectFirst(".chapter-group__name")?.text().orEmpty())
                    ?.groupValues?.get(1)
                group.select("li.chapter-group__list-item").forEach { addItem(it, volNum) }
            }
        } else {
            doc.select("li.chapter-group__list-item").forEach { addItem(it, null) }
        }

        // No volume model in-app: number sequentially oldest-first, present newest-first.
        out.forEachIndexed { i, ch -> ch.chapterNumber = (i + 1).toFloat() }
        return out.reversed()
    }
}
