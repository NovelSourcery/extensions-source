package novelsourcery.lib.siteparsers.parsers

import keiyoushi.network.DEFAULT_CACHE_CONTROL
import novelsourcery.lib.siteparsers.SiteParser
import novelsourcery.lib.siteparsers.domainKey
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.nodes.Document

class YoruParser : SiteParser {
    override fun canHandle(doc: Document, url: HttpUrl) = url.domainKey() == "yoru"

    override fun parse(doc: Document, url: HttpUrl, client: OkHttpClient, headers: Headers): String {
        val chapterId = url.pathSegments.last()
        val apiUrl = "https://pxp-main-531j.onrender.com/api/v1/book_chapters/$chapterId/content"
        val jsonUrl = client.newCall(Request.Builder().url(apiUrl).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()).execute().body.string().trim().removeSurrounding("\"")
        return client.newCall(Request.Builder().url(jsonUrl).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()).execute().body.string()
    }
}
