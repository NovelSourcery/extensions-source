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
import org.jsoup.nodes.Document

class JadeScrollsParser : SiteParser {
    override fun canHandle(doc: Document, url: HttpUrl) = url.domainKey() == "jadescrolls"

    override fun parse(doc: Document, url: HttpUrl, client: OkHttpClient, headers: Headers): String {
        val parts = url.toString().split("/")
        if (parts.size < 6) throw Exception("Invalid chapter URL structure")
        val novelSlug = parts[4]
        val chapterSlug = parts[5]
        val apiUrl = "${parts[0]}//api.${parts[2]}/api/novels-chapter/$novelSlug/chapters/$chapterSlug"

        val response = client.newCall(Request.Builder().url(apiUrl).headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()).execute()
        val data = Json.parseToJsonElement(response.body.string()).jsonObject

        val chapterNumber = data["chapter_number"]?.jsonPrimitive?.content ?: ""
        val titleText = data["title"]?.jsonPrimitive?.content ?: ""
        val content = data["content"]?.jsonPrimitive?.content ?: ""

        val title = titleText.ifEmpty { "Chapter $chapterNumber" }
        return combined(title, content)
    }
}
