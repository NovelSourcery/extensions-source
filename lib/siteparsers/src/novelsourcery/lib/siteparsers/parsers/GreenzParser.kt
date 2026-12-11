package novelsourcery.lib.siteparsers.parsers

import keiyoushi.network.DEFAULT_CACHE_CONTROL
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import novelsourcery.lib.siteparsers.SiteParser
import novelsourcery.lib.siteparsers.combined
import novelsourcery.lib.siteparsers.domainKey
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

class GreenzParser : SiteParser {
    override fun canHandle(doc: Document, url: HttpUrl) = url.domainKey() == "greenz"

    override fun parse(doc: Document, url: HttpUrl, client: OkHttpClient, headers: Headers): String {
        val chapterSlug = url.pathSegments.last()
        val apiUrl = "https://greenz.com/api/chapters/slug/$chapterSlug"

        val response = client.newCall(Request.Builder().url(apiUrl).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()).execute()
        val data = Json.parseToJsonElement(response.body.string())
            .jsonObject["data"]!!.jsonObject

        val chapterName = data["name"]?.jsonPrimitive?.content ?: ""
        val chapterNumber = data["chapterNumber"]?.jsonPrimitive?.content ?: ""
        val rawContent = data["content"]?.jsonPrimitive?.content ?: ""

        val title = "Chapter $chapterNumber - $chapterName"
        val content = Jsoup.parse(rawContent).html()
        return combined(title, content)
    }
}
