package eu.kanade.tachiyomi.novelextension.en.wuxiabox

import eu.kanade.tachiyomi.multisrc.readwn.ReadWN
import keiyoushi.annotation.Source
import keiyoushi.network.DEFAULT_CACHE_CONTROL
import okhttp3.Request

@Source
abstract class Wuxiabox : ReadWN() {
    // Wuxiabox uses the "all-onclick" pagination for popular (sort by Popular)
    override fun buildPopularMangaRequest(page: Int): Request {
        val idx = page - 1
        return Request.Builder().url("$baseUrl/list/all/all-onclick-$idx.html").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    }

    // Latest/Updates use the lastdotime sort
    override fun buildLatestUpdatesRequest(page: Int): Request {
        val idx = page - 1
        return Request.Builder().url("$baseUrl/list/all/all-lastdotime-$idx.html").headers(headers).cacheControl(DEFAULT_CACHE_CONTROL).build()
    }

    // Pagination uses nav.paging > ul.pagination > li > a
    override fun popularMangaNextPageSelector() = "nav.paging ul.pagination li a[href]"

    override fun latestUpdatesNextPageSelector() = popularMangaNextPageSelector()

    // Search/filter results also use the same pagination; enable next-page for searches
    override fun searchMangaNextPageSelector() = popularMangaNextPageSelector()
}
