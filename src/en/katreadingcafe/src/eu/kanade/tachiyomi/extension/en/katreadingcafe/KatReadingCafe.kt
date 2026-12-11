package eu.kanade.tachiyomi.novelextension.en.katreadingcafe

import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.multisrc.lightnovelwpnovel.LightNovelWPNovel
import eu.kanade.tachiyomi.source.ConfigurableSource
import keiyoushi.annotation.Source
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.setAltTitles
import org.jsoup.nodes.Document

@Source
abstract class KatReadingCafe :
    LightNovelWPNovel(),
    ConfigurableSource {

    private val preferences by getPreferencesLazy()

    override fun parseMangaDetails(doc: Document): SManga = SManga.create().apply {
        thumbnailUrl = parseImageUrl(doc.selectFirst(".thumb img, .thumbook img, img.ts-post-image"))

        title = doc.selectFirst(".entry-title")?.text()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.substringBefore(" - ")?.trim()
            ?: name

        author = doc.select(".spe span:contains(Author), .serl:contains(Author)").firstOrNull()
            ?.let { it.nextElementSibling()?.text() ?: it.parent()?.text()?.substringAfter("Author")?.replace(":", "")?.trim() }

        genre = doc.select(".genxed a, .sertogenre a, .sztag a, a[rel=tag]")
            .map { it.text() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .joinToString()

        val statusText = doc.select(".sertostat, .spe, .serl").text().lowercase()
        status = when {
            statusText.contains("completed") -> SManga.Status.COMPLETED
            statusText.contains("ongoing") -> SManga.Status.ONGOING
            statusText.contains("hiatus") -> SManga.Status.ON_HIATUS
            statusText.contains("dropped") -> SManga.Status.CANCELLED
            else -> SManga.Status.UNKNOWN
        }

        val altNames = doc.select(".spe span:contains(Alternative), .infox .alternative, .seriestualt")
            .firstOrNull()
            ?.let { it.nextElementSibling()?.text() ?: it.parent()?.text()?.substringAfter("Alternative")?.replace(":", "")?.trim() }
            ?.split(",", ";")?.map { it.trim() }?.filter { it.isNotEmpty() && it != title }
            .orEmpty()
        if (altNames.isNotEmpty()) setAltTitles(altNames)

        description = buildString {
            doc.selectFirst(".rating .num, [itemprop=ratingValue]")?.text()?.takeIf { it.isNotEmpty() }
                ?.let { append("Rating: $it\n") }
            val synopsis = doc.selectFirst("[itemprop=description], .entry-content")?.text()
            if (!synopsis.isNullOrEmpty()) {
                if (isNotEmpty()) append("\n")
                append(synopsis)
            }
        }.trim()
    }

    override fun parseChapterList(doc: Document): List<SChapter> {
        val chapters = super.parseChapterList(doc)
        if (preferences.getBoolean(PREF_SHOW_LOCKED, false)) return chapters
        return chapters.filterNot { it.name.startsWith("🔒") }
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_SHOW_LOCKED
            title = "Show locked chapters"
            summary = "Show chapters that require payment/unlock. Hidden by default."
            setDefaultValue(false)
        }.also(screen::addPreference)
    }

    companion object {
        private const val PREF_SHOW_LOCKED = "pref_show_locked"
    }
}
