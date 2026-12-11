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
 * Free Live TV (FTA) — Publicly available Free-To-Air live TV streams from iptv-org playlists.
 * Includes India Live TV, Movies, News, Documentaries, Kids, and Music live channels.
 */
class FreeLiveTvProvider : MainAPI() {
    override var name = "Free Live TV"
    override var mainUrl = "https://iptv-org.github.io"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = false
    override val hasChromecastSupport = true
    override val supportedTypes = setOf(TvType.Live)

    override val mainPage = mainPageOf(
        "iptv/countries/in.m3u" to "India Live TV",
        "iptv/categories/movies.m3u" to "Live Movie Channels",
        "iptv/categories/news.m3u" to "World & India News Live",
        "iptv/categories/documentary.m3u" to "Live Documentaries",
        "iptv/categories/kids.m3u" to "Kids & Cartoons Live",
        "iptv/categories/music.m3u" to "Music & Entertainment Live"
    )

    private data class LiveChannel(
        val name: String,
        val streamUrl: String,
        val logoUrl: String?,
        val group: String?
    )

    private val playlistCache = ConcurrentHashMap<String, List<LiveChannel>>()

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")
    private fun decode(s: String): String = URLDecoder.decode(s, "UTF-8")

    private fun buildChannelUrl(channel: LiveChannel): String {
        val sb = StringBuilder("$mainUrl/channel?name=${encode(channel.name)}&stream=${encode(channel.streamUrl)}")
        if (!channel.logoUrl.isNullOrBlank()) {
            sb.append("&logo=${encode(channel.logoUrl)}")
        }
        if (!channel.group.isNullOrBlank()) {
            sb.append("&group=${encode(channel.group)}")
        }
        return sb.toString()
    }

    private fun parseChannelUrl(url: String): LiveChannel? {
        val query = url.substringAfter("?", "")
        if (query.isBlank()) return null
        val params = query.split("&").mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) null else part.substring(0, idx) to decode(part.substring(idx + 1))
        }.toMap()
        val name = params["name"]?.takeIf { it.isNotBlank() } ?: return null
        val stream = params["stream"]?.takeIf { it.startsWith("http") } ?: return null
        return LiveChannel(
            name = name,
            streamUrl = stream,
            logoUrl = params["logo"]?.takeIf { it.startsWith("http") },
            group = params["group"]?.takeIf { it.isNotBlank() }
        )
    }

    private suspend fun fetchPlaylist(relativePath: String): List<LiveChannel> {
        playlistCache[relativePath]?.let { if (it.isNotEmpty()) return it }

        val m3uText = app.get("$mainUrl/$relativePath", timeout = 20).text
        val parsed = parseM3u(m3uText)
        if (parsed.isNotEmpty()) {
            playlistCache[relativePath] = parsed
        }
        return parsed
    }

    private fun parseM3u(content: String): List<LiveChannel> {
        val lines = content.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val channels = ArrayList<LiveChannel>()
        val logoRegex = Regex("""tvg-logo="([^"]+)"""")
        val groupRegex = Regex("""group-title="([^"]+)"""")

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("#EXTINF")) {
                val logo = logoRegex.find(line)?.groupValues?.getOrNull(1)
                    ?.takeIf { it.startsWith("http") }
                val group = groupRegex.find(line)?.groupValues?.getOrNull(1)
                val channelName = line.substringAfterLast(",").trim()

                // Find the next non-comment stream URL line
                var j = i + 1
                while (j < lines.size && lines[j].startsWith("#")) {
                    j++
                }
                if (j < lines.size) {
                    val streamUrl = lines[j]
                    if (streamUrl.startsWith("http") && channelName.isNotBlank()) {
                        channels.add(LiveChannel(channelName, streamUrl, logo, group))
                    }
                    i = j + 1
                    continue
                }
            }
            i++
        }
        return channels.distinctBy { it.streamUrl }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val pageSize = 30
        val allChannels = fetchPlaylist(request.data)
        val startIndex = (maxOf(1, page) - 1) * pageSize
        val slice = if (startIndex < allChannels.size) {
            allChannels.subList(startIndex, minOf(startIndex + pageSize, allChannels.size))
        } else {
            emptyList()
        }

        val items = slice.map { ch ->
            newLiveSearchResponse(
                name = ch.name,
                url = buildChannelUrl(ch),
                type = TvType.Live,
                fix = false
            ) {
                this.posterUrl = ch.logoUrl
            }
        }

        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = items,
                isHorizontalImages = true
            ),
            hasNext = startIndex + pageSize < allChannels.size
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val needle = query.trim().lowercase()
        if (needle.isBlank()) return emptyList()

        // Ensure core playlists are populated if user goes straight to Search
        if (playlistCache.isEmpty()) {
            runCatching { fetchPlaylist("iptv/countries/in.m3u") }
            runCatching { fetchPlaylist("iptv/categories/movies.m3u") }
            runCatching { fetchPlaylist("iptv/categories/news.m3u") }
        }

        return playlistCache.values
            .flatten()
            .distinctBy { it.streamUrl }
            .filter { ch ->
                ch.name.lowercase().contains(needle) ||
                    (ch.group?.lowercase()?.contains(needle) == true)
            }
            .take(40)
            .map { ch ->
                newLiveSearchResponse(
                    name = ch.name,
                    url = buildChannelUrl(ch),
                    type = TvType.Live,
                    fix = false
                ) {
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
        return newLiveStreamLoadResponse(
            name = ch.name,
            url = url,
            dataUrl = ch.streamUrl
        ) {
            this.posterUrl = ch.logoUrl
            this.backgroundPosterUrl = ch.logoUrl
            this.plot = buildString {
                append("Free-to-Air live broadcast stream")
                if (!ch.group.isNullOrBlank()) {
                    append(" • Category: ")
                    append(ch.group)
                }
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
        val streamUrl = if (data.startsWith("http") && !data.startsWith("$mainUrl/channel?")) {
            data
        } else {
            parseChannelUrl(data)?.streamUrl ?: return false
        }

        val linkType = if (streamUrl.lowercase().contains(".m3u8")) {
            ExtractorLinkType.M3U8
        } else {
            ExtractorLinkType.VIDEO
        }

        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = "Live Stream (HLS)",
                url = streamUrl,
                type = linkType
            ) {
                this.quality = Qualities.Unknown.value
            }
        )
        return true
    }
}
