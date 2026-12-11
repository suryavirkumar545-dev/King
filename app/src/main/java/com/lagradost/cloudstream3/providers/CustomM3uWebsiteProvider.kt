package com.lagradost.cloudstream3.providers

import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newLiveStreamLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale

/**
 * Dynamic MainAPI provider for any user-added M3U / M3U8 playlist URL in Settings -> Custom Websites.
 */
class CustomM3uWebsiteProvider(
    siteName: String,
    private val playlistUrl: String
) : MainAPI() {
    override var name: String = siteName
    override var mainUrl: String = playlistUrl
    override var lang: String = "en"
    override val hasMainPage: Boolean = true
    override val hasQuickSearch: Boolean = true
    override val hasDownloadSupport: Boolean = false
    override val hasChromecastSupport: Boolean = true
    override val supportedTypes: Set<TvType> = setOf(TvType.Live, TvType.Movie, TvType.Others)

    override val mainPage: List<MainPageData> = listOf(
        MainPageData(name = siteName, data = playlistUrl, horizontalImages = true)
    )

    private data class PlaylistItem(
        val title: String,
        val streamUrl: String,
        val logoUrl: String?,
        val group: String,
        val referer: String? = null,
        val userAgent: String? = null
    )

    @Volatile
    private var cachedItems: List<PlaylistItem>? = null

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")
    private fun decode(s: String): String = URLDecoder.decode(s, "UTF-8")

    private fun originOf(url: String): String = runCatching {
        val uri = URI(url)
        "${uri.scheme}://${uri.host}/"
    }.getOrDefault("")

    private fun buildItemUrl(item: PlaylistItem): String {
        val sb = StringBuilder("$playlistUrl#custom_m3u?name=${encode(item.title)}&stream=${encode(item.streamUrl)}&group=${encode(item.group)}")
        if (!item.logoUrl.isNullOrBlank()) sb.append("&logo=${encode(item.logoUrl)}")
        if (!item.referer.isNullOrBlank()) sb.append("&ref=${encode(item.referer)}")
        if (!item.userAgent.isNullOrBlank()) sb.append("&ua=${encode(item.userAgent)}")
        return sb.toString()
    }

    private fun parseItemUrl(url: String): PlaylistItem? {
        val query = url.substringAfter("?", "")
        if (query.isBlank()) return null
        val params = query.split("&").mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) null else part.substring(0, idx) to decode(part.substring(idx + 1))
        }.toMap()
        val title = params["name"]?.takeIf { it.isNotBlank() } ?: return null
        val stream = params["stream"]?.takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: return null
        return PlaylistItem(
            title = title,
            streamUrl = stream,
            logoUrl = params["logo"]?.takeIf { it.startsWith("http://") || it.startsWith("https://") },
            group = params["group"]?.takeIf { it.isNotBlank() } ?: name,
            referer = params["ref"]?.takeIf { it.isNotBlank() },
            userAgent = params["ua"]?.takeIf { it.isNotBlank() }
        )
    }

    private suspend fun loadPlaylist(): List<PlaylistItem> {
        cachedItems?.let { if (it.isNotEmpty()) return it }

        val text = app.get(playlistUrl, headers = mapOf("User-Agent" to USER_AGENT), timeout = 20).text
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val logoRegex = Regex("""tvg-logo="([^"]+)"""")
        val groupRegex = Regex("""group-title="([^"]+)"""")
        val out = ArrayList<PlaylistItem>()

        // If the user pasted a direct single HLS master playlist (#EXT-X-STREAM-INF), expose it directly as 1 playable stream
        if (lines.any { it.startsWith("#EXT-X-STREAM-INF") || (it.startsWith("#EXTINF:") && !it.contains(",")) }) {
            val single = listOf(PlaylistItem(title = name, streamUrl = playlistUrl, logoUrl = null, group = name))
            cachedItems = single
            return single
        }

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("#EXTINF")) {
                val logo = logoRegex.find(line)?.groupValues?.getOrNull(1)
                    ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                val group = groupRegex.find(line)?.groupValues?.getOrNull(1)
                    ?.takeIf { it.isNotBlank() } ?: name
                val title = line.substringAfterLast(",").trim().ifBlank { "$name #${out.size + 1}" }
                var extRef: String? = null
                var extUa: String? = null
                var j = i + 1
                while (j < lines.size && lines[j].startsWith("#")) {
                    val opt = lines[j]
                    if (opt.startsWith("#EXTVLCOPT:http-referrer=", ignoreCase = true)) {
                        extRef = opt.substringAfter("=").trim()
                    } else if (opt.startsWith("#EXTVLCOPT:http-user-agent=", ignoreCase = true)) {
                        extUa = opt.substringAfter("=").trim()
                    }
                    j++
                }
                if (j < lines.size) {
                    val stream = lines[j]
                    if (stream.startsWith("http://") || stream.startsWith("https://")) {
                        out.add(PlaylistItem(title, stream, logo, group, extRef, extUa))
                    }
                    i = j + 1
                    continue
                }
            }
            i++
        }

        val distinct = out.distinctBy { it.streamUrl }
        if (distinct.isNotEmpty()) cachedItems = distinct
        return distinct
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList<HomePageList>(), hasNext = false)
        val items = loadPlaylist()
        val grouped = items.groupBy { it.group }
        val sections = grouped.entries.take(12).map { (groupName, list) ->
            HomePageList(
                name = groupName,
                list = list.take(40).map { ch ->
                    newLiveSearchResponse(name = ch.title, url = buildItemUrl(ch), type = TvType.Live, fix = false) {
                        this.posterUrl = ch.logoUrl
                    }
                },
                isHorizontalImages = true
            )
        }
        return newHomePageResponse(sections, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val needle = query.trim().lowercase()
        if (needle.isBlank()) return emptyList()
        return loadPlaylist()
            .filter { it.title.lowercase().contains(needle) || it.group.lowercase().contains(needle) }
            .take(40)
            .map { ch ->
                newLiveSearchResponse(name = ch.title, url = buildItemUrl(ch), type = TvType.Live, fix = false) {
                    this.posterUrl = ch.logoUrl
                }
            }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        if (query.trim().length < 2) return emptyList()
        return search(query).take(12)
    }

    override suspend fun load(url: String): LoadResponse? {
        val item = parseItemUrl(url) ?: return null
        return newLiveStreamLoadResponse(name = item.title, url = url, dataUrl = url) {
            this.posterUrl = item.logoUrl
            this.backgroundPosterUrl = item.logoUrl
            this.plot = "Custom M3U source: ${this@CustomM3uWebsiteProvider.name} (${item.group})"
            this.tags = listOf(item.group)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parsed = parseItemUrl(data)
        val streamUrl = parsed?.streamUrl ?: data.takeIf {
            (it.startsWith("http://") || it.startsWith("https://")) && !it.contains("#custom_m3u?")
        } ?: return false

        val lower = streamUrl.lowercase(Locale.ROOT)
        val linkType = when {
            lower.contains(".m3u8") || lower.contains("m3u8") -> ExtractorLinkType.M3U8
            lower.contains(".mpd") -> ExtractorLinkType.DASH
            else -> ExtractorLinkType.VIDEO
        }
        val streamHeaders = LinkedHashMap<String, String>().apply {
            put("User-Agent", parsed?.userAgent ?: USER_AGENT)
        }
        val ref = parsed?.referer ?: originOf(streamUrl)

        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = "${this.name} Stream",
                url = streamUrl,
                type = linkType
            ) {
                this.referer = ref
                this.headers = streamHeaders
                this.quality = Qualities.Unknown.value
            }
        )
        return true
    }
}
