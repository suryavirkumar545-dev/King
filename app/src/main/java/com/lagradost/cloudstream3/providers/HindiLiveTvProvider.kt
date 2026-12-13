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
 * Hindi & Indian Free Live TV — Dedicated Free-To-Air Indian language live channels
 * (Hindi, Tamil, Telugu, Bengali, Punjabi, Marathi, Malayalam, Series) from iptv-org.
 */
class HindiLiveTvProvider : MainAPI() {
    override var name = "Hindi & Desi Live TV"
    override var mainUrl = "https://iptv-org.github.io"
    override var lang = "hi"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = false
    override val hasChromecastSupport = true
    override val supportedTypes = setOf(TvType.Live)

    override val mainPage = mainPageOf(
        "iptv/languages/hin.m3u" to "Hindi Live TV Channels",
        "iptv/languages/tam.m3u" to "Tamil Live TV",
        "iptv/languages/tel.m3u" to "Telugu Live TV",
        "iptv/languages/ben.m3u" to "Bengali Live TV",
        "iptv/languages/pan.m3u" to "Punjabi Live TV",
        "iptv/languages/mar.m3u" to "Marathi Live TV",
        "iptv/languages/mal.m3u" to "Malayalam Live TV",
        "iptv/categories/series.m3u" to "Free Series & Drama Live"
    )

    private data class DesiChannel(
        val name: String,
        val streamUrl: String,
        val logoUrl: String?,
        val group: String?
    )

    private val playlistCache = ConcurrentHashMap<String, List<DesiChannel>>()

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")
    private fun decode(s: String): String = URLDecoder.decode(s, "UTF-8")

    private fun buildChannelUrl(ch: DesiChannel): String {
        val sb = StringBuilder("$mainUrl/desitv?name=${encode(ch.name)}&stream=${encode(ch.streamUrl)}")
        if (!ch.logoUrl.isNullOrBlank()) sb.append("&logo=${encode(ch.logoUrl)}")
        if (!ch.group.isNullOrBlank()) sb.append("&group=${encode(ch.group)}")
        return sb.toString()
    }

    private fun parseChannelUrl(url: String): DesiChannel? {
        val query = url.substringAfter("?", "")
        if (query.isBlank()) return null
        val params = query.split("&").mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) null else part.substring(0, idx) to decode(part.substring(idx + 1))
        }.toMap()
        val name = params["name"]?.takeIf { it.isNotBlank() } ?: return null
        val stream = params["stream"]?.takeIf { it.startsWith("http") } ?: return null
        return DesiChannel(
            name = name,
            streamUrl = stream,
            logoUrl = params["logo"]?.takeIf { it.startsWith("http") },
            group = params["group"]?.takeIf { it.isNotBlank() }
        )
    }

    private suspend fun fetchPlaylist(relativePath: String): List<DesiChannel> {
        playlistCache[relativePath]?.let { if (it.isNotEmpty()) return it }
        val text = app.get("$mainUrl/$relativePath", timeout = 20).text
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val logoRegex = Regex("""tvg-logo="([^"]+)"""")
        val groupRegex = Regex("""group-title="([^"]+)"""")
        val out = ArrayList<DesiChannel>()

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
                        out.add(DesiChannel(title, stream, logo, group))
                    }
                    i = j + 1
                    continue
                }
            }
            i++
        }
        val distinct = out.distinctBy { it.streamUrl }
        if (distinct.isNotEmpty()) playlistCache[relativePath] = distinct
        return distinct
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val pageSize = 30
        val all = fetchPlaylist(request.data)
        val start = (maxOf(1, page) - 1) * pageSize
        val slice = if (start < all.size) all.subList(start, minOf(start + pageSize, all.size)) else emptyList()
        val items = slice.map { ch ->
            newLiveSearchResponse(name = ch.name, url = buildChannelUrl(ch), type = TvType.Live, fix = false) {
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
        if (playlistCache.isEmpty()) {
            runCatching { fetchPlaylist("iptv/languages/hin.m3u") }
            runCatching { fetchPlaylist("iptv/languages/tam.m3u") }
            runCatching { fetchPlaylist("iptv/languages/tel.m3u") }
        }
        return playlistCache.values.flatten()
            .distinctBy { it.streamUrl }
            .filter { it.name.lowercase().contains(needle) || (it.group?.lowercase()?.contains(needle) == true) }
            .take(40)
            .map { ch ->
                newLiveSearchResponse(name = ch.name, url = buildChannelUrl(ch), type = TvType.Live, fix = false) {
                    this.posterUrl = ch.logoUrl
                }
            }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        if (query.trim().length < 2) return emptyList()
        return search(query).take(12)
    }

    override suspend fun load(url: String): LoadResponse? {
        val ch = parseChannelUrl(url) ?: return null
        return newLiveStreamLoadResponse(name = ch.name, url = url, dataUrl = ch.streamUrl) {
            this.posterUrl = ch.logoUrl
            this.backgroundPosterUrl = ch.logoUrl
            this.plot = buildString {
                append("Free-to-Air Indian live TV broadcast")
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
        val streamUrl = if (data.startsWith("http") && !data.startsWith("$mainUrl/desitv?")) {
            data
        } else {
            parseChannelUrl(data)?.streamUrl ?: return false
        }
        val linkType = if (streamUrl.lowercase().contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = "Desi Live TV (HLS)",
                url = streamUrl,
                type = linkType
            ) {
                this.quality = Qualities.Unknown.value
            }
        )
        return true
    }
}
