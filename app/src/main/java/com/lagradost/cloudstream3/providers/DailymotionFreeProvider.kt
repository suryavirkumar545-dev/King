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
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Dailymotion Free — Official public Dailymotion REST API & player metadata endpoint.
 * Streams free movies, Bollywood/Hindi clips & classics, anime, documentaries, comedy, and sports in HLS.
 */
class DailymotionFreeProvider : MainAPI() {
    override var name = "Dailymotion Free"
    override var mainUrl = "https://www.dailymotion.com"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val hasChromecastSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Documentary, TvType.Anime)

    override val mainPage = mainPageOf(
        "search=hindi+movie&verified=true" to "Hindi Free Movies & Cinema",
        "search=full+movie+english&verified=true" to "English Free Movies",
        "search=anime+episode&verified=true" to "Anime & Animation",
        "search=short+film&verified=true" to "Featured Short Films",
        "search=documentary&verified=true" to "Documentaries & Science",
        "search=comedy+standup&verified=true" to "Comedy & Entertainment"
    )

    private val fields = "id,title,thumbnail_720_url,thumbnail_480_url,duration,created_time,channel"

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun extractVideoId(urlOrId: String): String {
        val trimmed = urlOrId.trim().substringBefore("?").substringBefore("#").trimEnd('/')
        return when {
            trimmed.contains("/video/") -> trimmed.substringAfter("/video/").substringBefore("_")
            else -> trimmed
        }
    }

    private fun parseVideoList(rawJson: String): List<SearchResponse> {
        val list = JSONObject(rawJson).optJSONArray("list") ?: return emptyList()
        val results = ArrayList<SearchResponse>(list.length())
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
            val title = item.optString("title").takeIf { it.isNotBlank() } ?: continue
            val poster = item.optString("thumbnail_720_url")
                .takeIf { it.startsWith("http") }
                ?: item.optString("thumbnail_480_url").takeIf { it.startsWith("http") }

            results.add(
                newMovieSearchResponse(
                    name = title,
                    url = "$mainUrl/video/$id",
                    type = TvType.Movie,
                    fix = false
                ) {
                    this.posterUrl = poster
                }
            )
        }
        return results
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val safePage = maxOf(1, page)
        val apiUrl = "https://api.dailymotion.com/videos" +
            "?${request.data}&fields=$fields&limit=24&page=$safePage&family_filter=true&flags=no_live"
        val text = app.get(apiUrl, timeout = 20).text
        val items = parseVideoList(text)
        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = items,
                isHorizontalImages = true
            ),
            hasNext = items.size >= 24
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return emptyList()
        val apiUrl = "https://api.dailymotion.com/videos" +
            "?search=${encode(trimmed)}&fields=$fields&limit=30&page=1&family_filter=true&verified=true&flags=no_live"
        return parseVideoList(app.get(apiUrl, timeout = 20).text)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.length < 2) return emptyList()
        val apiUrl = "https://api.dailymotion.com/videos" +
            "?search=${encode(trimmed)}&fields=$fields&limit=12&page=1&family_filter=true"
        return parseVideoList(app.get(apiUrl, timeout = 15).text)
    }

    override suspend fun load(url: String): LoadResponse? {
        val id = extractVideoId(url).takeIf { it.isNotBlank() } ?: return null
        val headers = mapOf(
            "Referer" to "$mainUrl/video/$id",
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
        )

        val metaText = runCatching {
            app.get("$mainUrl/player/metadata/video/$id", headers = headers, timeout = 20).text
        }.getOrNull()

        val metaObj = metaText?.let { runCatching { JSONObject(it) }.getOrNull() }
        val apiObj = runCatching {
            val apiUrl = "https://api.dailymotion.com/video/$id?fields=id,title,description,thumbnail_720_url,duration,channel"
            JSONObject(app.get(apiUrl, headers = headers, timeout = 20).text)
        }.getOrNull()

        val title = metaObj?.optString("title")?.takeIf { it.isNotBlank() }
            ?: apiObj?.optString("title")?.takeIf { it.isNotBlank() }
            ?: return null

        val description = apiObj?.optString("description")
            ?.replace(Regex("<[^>]+>"), " ")
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: metaObj?.optJSONObject("owner")?.optString("screenname")?.takeIf { it.isNotBlank() }
                ?.let { "Channel: $it" }

        val postersObj = metaObj?.optJSONObject("posters")
        val poster = postersObj?.optString("720")?.takeIf { it.startsWith("http") }
            ?: postersObj?.optString("480")?.takeIf { it.startsWith("http") }
            ?: metaObj?.optString("poster_url")?.takeIf { it.startsWith("http") }
            ?: apiObj?.optString("thumbnail_720_url")?.takeIf { it.startsWith("http") }

        val durationSec = metaObj?.optInt("duration", 0)?.takeIf { it > 0 }
            ?: apiObj?.optInt("duration", 0) ?: 0
        val durationMin = if (durationSec > 0) maxOf(1, durationSec / 60) else null

        val tags = mutableListOf<String>()
        val channel = metaObj?.optString("channel")?.takeIf { it.isNotBlank() }
            ?: apiObj?.optString("channel")?.takeIf { it.isNotBlank() }
        if (channel != null) tags.add(channel)

        return newMovieLoadResponse(
            name = title,
            url = "$mainUrl/video/$id",
            type = TvType.Movie,
            dataUrl = id
        ) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.plot = description
            this.duration = durationMin
            this.tags = tags.distinct()
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = extractVideoId(data).takeIf { it.isNotBlank() } ?: return false
        val metaUrl = "$mainUrl/player/metadata/video/$id"
        val headers = mapOf(
            "Referer" to "$mainUrl/video/$id",
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
        )
        val root = JSONObject(app.get(metaUrl, headers = headers, timeout = 20).text)
        val qualities = root.optJSONObject("qualities") ?: return false
        var emitted = false

        val keys = qualities.keys()
        while (keys.hasNext()) {
            val qualityKey = keys.next()
            val arr = qualities.optJSONArray(qualityKey) ?: continue
            for (i in 0 until arr.length()) {
                val entry = arr.optJSONObject(i) ?: continue
                val streamUrl = entry.optString("url").takeIf { it.startsWith("http") } ?: continue
                val typeStr = entry.optString("type").lowercase()
                val linkType = if (typeStr.contains("mpegurl") || streamUrl.contains(".m3u8")) {
                    ExtractorLinkType.M3U8
                } else {
                    ExtractorLinkType.VIDEO
                }
                val qNum = qualityKey.toIntOrNull()
                val qualityVal = when {
                    qNum == null -> Qualities.Unknown.value
                    qNum >= 1080 -> Qualities.P1080.value
                    qNum >= 720 -> Qualities.P720.value
                    qNum >= 480 -> Qualities.P480.value
                    qNum >= 360 -> Qualities.P360.value
                    else -> Qualities.Unknown.value
                }
                val label = if (qNum != null) "${qNum}p" else "Auto HLS"
                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "Dailymotion ($label)",
                        url = streamUrl,
                        type = linkType
                    ) {
                        this.referer = "$mainUrl/"
                        this.quality = qualityVal
                    }
                )
                emitted = true
            }
        }

        // Subtitles if available
        val subtitlesData = root.optJSONObject("subtitles")?.optJSONObject("data")
        if (subtitlesData != null) {
            val subKeys = subtitlesData.keys()
            while (subKeys.hasNext()) {
                val langKey = subKeys.next()
                val subObj = subtitlesData.optJSONObject(langKey) ?: continue
                val label = subObj.optString("label").ifBlank { langKey }
                val urlsArr = subObj.optJSONArray("urls")
                val subUrl = urlsArr?.optString(0)?.takeIf { it.startsWith("http") } ?: continue
                subtitleCallback.invoke(newSubtitleFile(label, subUrl))
            }
        }

        return emitted
    }
}
