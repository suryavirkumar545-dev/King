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
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Dynamic MainAPI provider for user-added Video RSS / Atom feeds in Settings -> Custom Websites.
 * Parses standard RSS <item> / Atom <entry> video enclosures and thumbnails using safe XML parsing.
 */
class CustomRssWebsiteProvider(
    siteName: String,
    private val feedUrl: String
) : MainAPI() {
    override var name: String = siteName
    override var mainUrl: String = feedUrl
    override var lang: String = "en"
    override val hasMainPage: Boolean = true
    override val hasQuickSearch: Boolean = true
    override val hasDownloadSupport: Boolean = true
    override val hasChromecastSupport: Boolean = true
    override val supportedTypes: Set<TvType> = setOf(TvType.Movie, TvType.Documentary)

    override val mainPage: List<MainPageData> = listOf(
        MainPageData(name = siteName, data = feedUrl, horizontalImages = true)
    )

    private data class FeedEntry(
        val title: String,
        val mediaUrl: String,
        val posterUrl: String?,
        val description: String?
    )

    @Volatile
    private var cachedEntries: List<FeedEntry>? = null

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")
    private fun decode(s: String): String = URLDecoder.decode(s, "UTF-8")

    private fun buildEntryUrl(entry: FeedEntry): String {
        val sb = StringBuilder("$feedUrl#custom_rss?title=${encode(entry.title)}&media=${encode(entry.mediaUrl)}")
        if (!entry.posterUrl.isNullOrBlank()) sb.append("&poster=${encode(entry.posterUrl)}")
        return sb.toString()
    }

    private fun parseEntryUrl(url: String): FeedEntry? {
        val query = url.substringAfter("?", "")
        if (query.isBlank()) return null
        val params = query.split("&").mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) null else part.substring(0, idx) to decode(part.substring(idx + 1))
        }.toMap()
        val title = params["title"]?.takeIf { it.isNotBlank() } ?: return null
        val media = params["media"]?.takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: return null
        val cachedDesc = cachedEntries?.firstOrNull { it.mediaUrl == media }?.description
        return FeedEntry(
            title = title,
            mediaUrl = media,
            posterUrl = params["poster"]?.takeIf { it.startsWith("http://") || it.startsWith("https://") },
            description = cachedDesc
        )
    }

    private suspend fun loadFeed(): List<FeedEntry> {
        cachedEntries?.let { if (it.isNotEmpty()) return it }

        val xml = app.get(feedUrl, timeout = 20).text
        val doc = Jsoup.parse(xml, feedUrl, Parser.xmlParser())
        val items = doc.select("item, entry")
        val out = ArrayList<FeedEntry>(items.size)

        for (el in items) {
            val title = el.selectFirst("title")?.text()?.trim()?.takeIf { it.isNotBlank() } ?: continue
            val mediaUrl = el.select("enclosure, media\\:content, content")
                .mapNotNull { node ->
                    val u = node.attr("url").ifBlank { node.attr("href") }
                    val t = node.attr("type").lowercase()
                    if (u.startsWith("http://") || u.startsWith("https://")) u to t else null
                }
                .firstOrNull { (u, t) ->
                    val lower = u.lowercase()
                    t.startsWith("video/") || t.contains("mpegurl") ||
                        lower.contains(".mp4") || lower.contains(".m3u8") ||
                        lower.contains(".webm") || lower.contains(".mkv")
                }?.first
                ?: continue

            val poster = el.selectFirst("media\\:thumbnail")?.attr("url")
                ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                ?: el.selectFirst("itunes\\:image")?.attr("href")
                    ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }

            val rawDesc = el.selectFirst("description, summary")?.text()
            val cleanDesc = rawDesc?.let { Jsoup.parse(it).text().trim() }?.takeIf { it.isNotBlank() }
            out.add(FeedEntry(title, mediaUrl, poster, cleanDesc))
        }

        val distinct = out.distinctBy { it.mediaUrl }
        if (distinct.isNotEmpty()) cachedEntries = distinct
        return distinct
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList<HomePageList>(), hasNext = false)
        val entries = loadFeed()
        val list = entries.take(40).map { entry ->
            newMovieSearchResponse(name = entry.title, url = buildEntryUrl(entry), type = TvType.Movie, fix = false) {
                this.posterUrl = entry.posterUrl
            }
        }
        return newHomePageResponse(
            list = HomePageList(name = name, list = list, isHorizontalImages = true),
            hasNext = false
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val needle = query.trim().lowercase()
        if (needle.isBlank()) return emptyList()
        return loadFeed()
            .filter {
                it.title.lowercase().contains(needle) ||
                    (it.description?.lowercase()?.contains(needle) == true)
            }
            .take(30)
            .map { entry ->
                newMovieSearchResponse(name = entry.title, url = buildEntryUrl(entry), type = TvType.Movie, fix = false) {
                    this.posterUrl = entry.posterUrl
                }
            }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        if (query.trim().length < 2) return emptyList()
        return search(query).take(12)
    }

    override suspend fun load(url: String): LoadResponse? {
        val entry = parseEntryUrl(url) ?: return null
        return newMovieLoadResponse(
            name = entry.title,
            url = url,
            type = TvType.Movie,
            dataUrl = entry.mediaUrl
        ) {
            this.posterUrl = entry.posterUrl
            this.backgroundPosterUrl = entry.posterUrl
            this.plot = entry.description ?: "Custom media feed from $name"
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val mediaUrl = if ((data.startsWith("http://") || data.startsWith("https://")) && !data.contains("#custom_rss?")) {
            data
        } else {
            parseEntryUrl(data)?.mediaUrl ?: return false
        }
        val lower = mediaUrl.lowercase()
        val isDirectStream = lower.contains(".m3u8") || lower.contains(".mpd") ||
            lower.contains(".mp4") || lower.contains(".mkv") || lower.contains(".webm")
        if (!isDirectStream) {
            return CustomWebWebsiteProvider(name, feedUrl).loadLinks(mediaUrl, isCasting, subtitleCallback, callback)
        }
        val linkType = when {
            lower.contains(".m3u8") -> ExtractorLinkType.M3U8
            lower.contains(".mpd") -> ExtractorLinkType.DASH
            else -> ExtractorLinkType.VIDEO
        }
        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = "${this.name} Feed",
                url = mediaUrl,
                type = linkType
            ) {
                this.referer = feedUrl
                this.headers = mapOf("User-Agent" to com.lagradost.cloudstream3.USER_AGENT)
                this.quality = Qualities.Unknown.value
            }
        )
        return true
    }
}
