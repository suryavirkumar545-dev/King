package com.lagradost.cloudstream3.providers

import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newLiveStreamLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Global Sports & Entertainment TV — Free-To-Air live Sports, Entertainment, Classic Movies,
 * Animation, Comedy, and International (US/UK) live TV streams via iptv-org playlists.
 */
class WorldLiveSportsTvProvider : MainAPI() {
    override var name = "Global Sports & TV"
    override var mainUrl = "https://iptv-org.github.io"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = false
    override val hasChromecastSupport = true
    override val supportedTypes = setOf(TvType.Live)

    override val mainPage = mainPageOf(
        "iptv/categories/sports.m3u" to "Live Sports Channels",
        "iptv/categories/entertainment.m3u" to "Live Entertainment TV",
        "iptv/categories/classic.m3u" to "Classic Movies & TV Live",
        "iptv/categories/animation.m3u" to "Live Anime & Animation TV",
        "iptv/categories/comedy.m3u" to "Live Comedy TV",
        "iptv/countries/us.m3u" to "USA Free Live TV",
        "iptv/countries/gb.m3u" to "UK Free Live TV"
    )

    private data class TvChannel(
        val name: String,
        val streamUrl: String,
        val logoUrl: String?,
        val group: String?
    )

    private val cache = ConcurrentHashMap<String, List<TvChannel>>()

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")
    private fun decode(s: String): String = URLDecoder.decode(s, "UTF-8")

    private fun buildUrl(ch: TvChannel): String {
        val sb = StringBuilder("$mainUrl/worldtv?name=${encode(ch.name)}&stream=${encode(ch.streamUrl)}")
        if (!ch.logoUrl.isNullOrBlank()) sb.append("&logo=${encode(ch.logoUrl)}")
        if (!ch.group.isNullOrBlank()) sb.append("&group=${encode(ch.group)}")
        return sb.toString()
    }

    private fun parseUrl(url: String): TvChannel? {
        val query = url.substringAfter("?", "")
        if (query.isBlank()) return null
        val params = query.split("&").mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) null else part.substring(0, idx) to decode(part.substring(idx + 1))
        }.toMap()
        val name = params["name"]?.takeIf { it.isNotBlank() } ?: return null
        val stream = params["stream"]?.takeIf { it.startsWith("http") } ?: return null
        return TvChannel(
            name = name,
            streamUrl = stream,
            logoUrl = params["logo"]?.takeIf { it.startsWith("http") },
            group = params["group"]?.takeIf { it.isNotBlank() }
        )
    }

    private suspend fun fetchList(path: String): List<TvChannel> {
        cache[path]?.let { if (it.isNotEmpty()) return it }
        val text = app.get("$mainUrl/$path", timeout = 20).text
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val logoRegex = Regex("""tvg-logo="([^"]+)"""")
        val groupRegex = Regex("""group-title="([^"]+)"""")
        val out = ArrayList<TvChannel>()

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("#EXTINF")) {
                val logo = logoRegex.find(line)?.groupValues?.getOrNull(1)?.takeIf { it.startsWith("http") }
                val group = groupRegex.find(line)?.groupValues?.getOrNull(1)
                val title = line.substringAfterLast(",").trim()
                var j = i + 1
                while (j < lines.size && lines[j].startsWith("#")) j++
                if (j < lines.size) {
                    val stream = lines[j]
                    if (stream.startsWith("http") && title.isNotBlank()) {
                        out.add(TvChannel(title, stream, logo, group))
                    }
                    i = j + 1
                    continue
                }
            }
            i++
        }
        val distinct = out.distinctBy { it.streamUrl }
        if (distinct.isNotEmpty()) cache[path] = distinct
        return distinct
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val pageSize = 30
        val all = fetchList(request.data)
        val start = (maxOf(1, page) - 1) * pageSize
        val slice = if (start < all.size) all.subList(start, minOf(start + pageSize, all.size)) else emptyList()
        val items = slice.map { ch ->
            newLiveSearchResponse(name = ch.name, url = buildUrl(ch), type = TvType.Live, fix = false) {
                this.posterUrl = ch.logoUrl
            }
        }
        return newHomePageResponse(
            list = HomePageList(name = request.name, list = items, isHorizontalImages = true),
            hasNext = start + pageSize < all.size
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val needle = query.trim().lowercase()
        if (needle.isBlank()) return emptyList()
        if (cache.isEmpty()) {
            runCatching { fetchList("iptv/categories/sports.m3u") }
            runCatching { fetchList("iptv/categories/entertainment.m3u") }
            runCatching { fetchList("iptv/categories/animation.m3u") }
        }
        return cache.values.flatten()
            .distinctBy { it.streamUrl }
            .filter { it.name.lowercase().contains(needle) || (it.group?.lowercase()?.contains(needle) == true) }
            .take(40)
            .map { ch ->
                newLiveSearchResponse(name = ch.name, url = buildUrl(ch), type = TvType.Live, fix = false) {
                    this.posterUrl = ch.logoUrl
                }
            }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        if (query.trim().length < 2) return emptyList()
        return search(query).take(12)
    }

    override suspend fun load(url: String): LoadResponse? {
        val ch = parseUrl(url) ?: return null
        return newLiveStreamLoadResponse(name = ch.name, url = url, dataUrl = ch.streamUrl) {
            this.posterUrl = ch.logoUrl
            this.backgroundPosterUrl = ch.logoUrl
            this.plot = buildString {
                append("Global Free-to-Air live TV stream")
                if (!ch.group.isNullOrBlank()) append(" • Category: ${ch.group}")
            }
            this.tags = ch.group?.split(";")?.map { it.trim() }?.filter { it.isNotBlank() }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val streamUrl = if (data.startsWith("http") && !data.startsWith("$mainUrl/worldtv?")) {
            data
        } else {
            parseUrl(data)?.streamUrl ?: return false
        }
        val linkType = if (streamUrl.lowercase().contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = "Global Live TV (HLS)",
                url = streamUrl,
                type = linkType
            ) {
                this.quality = Qualities.Unknown.value
            }
        )
        return true
    }
}
