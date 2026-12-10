package novelsourcery.lib.siteparsers.parsers

import keiyoushi.network.DEFAULT_CACHE_CONTROL
import novelsourcery.lib.siteparsers.SiteParser
import novelsourcery.lib.siteparsers.combined
import novelsourcery.lib.siteparsers.domainKey
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

class VampiraMtlParser : SiteParser {
    override fun canHandle(doc: Document, url: HttpUrl) = url.domainKey() == "vampiramtl"

    override fun parse(doc: Document, url: HttpUrl, client: OkHttpClient, headers: Headers): String {
        val redirectUrl = doc.select(".entry-content a").first()?.attr("href") ?: ""
        val targetDoc = if (redirectUrl.isNotEmpty()) {
            val targetUrl = url.toString() + redirectUrl
            val resp = client.newCall(Request.Builder().url(targetUrl).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()).execute()
            Jsoup.parse(resp.body.string(), targetUrl)
        } else {
            doc
        }
        val title = targetDoc.select(".entry-title").first()?.text() ?: ""
        val content = targetDoc.select(".entry-content").html()
        return combined(title, content)
    }
}
