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
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * PeerTube Open Cinema — Federated open-source video & independent film network via SepiaSearch API.
 * Supports adaptive HLS (.m3u8) + progressive MP4 streams and captions directly from PeerTube instances.
 */
class PeerTubeCinemaProvider : MainAPI() {
    override var name = "PeerTube Cinema"
    override var mainUrl = "https://sepiasearch.org"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val hasChromecastSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.Documentary, TvType.Cartoon)

    override val mainPage = mainPageOf(
        "search=short+film&categoryOneOf=1" to "Indie Short Films & Cinema",
        "search=blender+open+movie" to "Blender & 3D Open Movies",
        "search=documentary&categoryOneOf=15" to "Science & Tech Documentaries",
        "search=animation&categoryOneOf=1" to "Open Animation Showcase",
        "search=cinema&categoryOneOf=1" to "World Independent Cinema",
        "search=live+concert&categoryOneOf=2" to "Music & Live Performances"
    )

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")
    private fun decode(s: String): String = URLDecoder.decode(s, "UTF-8")

    private fun buildWatchUrl(host: String, uuid: String): String =
        "$mainUrl/watch?host=${encode(host)}&uuid=${encode(uuid)}"

    private fun parseHostAndUuid(url: String): Pair<String, String>? {
        val query = url.substringAfter("?", "")
        if (query.isBlank()) return null
        val params = query.split("&").mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) null else part.substring(0, idx) to decode(part.substring(idx + 1))
        }.toMap()
        val host = params["host"]?.takeIf { it.isNotBlank() } ?: return null
        val uuid = params["uuid"]?.takeIf { it.isNotBlank() } ?: return null
        return host to uuid
    }

    private fun parseSearchResults(rawJson: String): List<SearchResponse> {
        val root = JSONObject(rawJson)
        val data = root.optJSONArray("data") ?: return emptyList()
        val results = ArrayList<SearchResponse>(data.length())

        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val uuid = item.optString("uuid").takeIf { it.isNotBlank() } ?: continue
            val title = item.optString("name").takeIf { it.isNotBlank() } ?: continue
            val account = item.optJSONObject("account")
            val host = account?.optString("host")?.takeIf { it.isNotBlank() }
                ?: item.optString("url").substringAfter("://").substringBefore("/").takeIf { it.isNotBlank() }
                ?: continue

            val thumbUrl = item.optString("thumbnailUrl").takeIf { it.startsWith("http") }
                ?: item.optString("thumbnailPath").takeIf { it.isNotBlank() }?.let { "https://$host$it" }
                ?: item.optString("previewPath").takeIf { it.isNotBlank() }?.let { "https://$host$it" }
            val year = item.optString("publishedAt").take(4).toIntOrNull()

            results.add(
                newMovieSearchResponse(
                    name = title,
                    url = buildWatchUrl(host, uuid),
                    type = TvType.Movie,
                    fix = false
                ) {
                    this.posterUrl = thumbUrl
                    this.year = year
                }
            )
        }
        return results
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val safePage = maxOf(1, page)
        val start = (safePage - 1) * 24
        val apiUrl = "$mainUrl/api/v1/search/videos?${request.data}&start=$start&count=24&nsfw=false&sort=-views"
        val items = parseSearchResults(app.get(apiUrl, timeout = 20).text)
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
        val apiUrl = "$mainUrl/api/v1/search/videos?search=${encode(trimmed)}&start=0&count=30&nsfw=false&sort=-match"
        return parseSearchResults(app.get(apiUrl, timeout = 20).text)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.length < 2) return emptyList()
        val apiUrl = "$mainUrl/api/v1/search/videos?search=${encode(trimmed)}&start=0&count=12&nsfw=false&sort=-match"
        return parseSearchResults(app.get(apiUrl, timeout = 15).text)
    }

    override suspend fun load(url: String): LoadResponse? {
        val (host, uuid) = parseHostAndUuid(url) ?: return null
        val detailsUrl = "https://$host/api/v1/videos/$uuid"
        val root = JSONObject(app.get(detailsUrl, timeout = 20).text)

        val title = root.optString("name").ifBlank { "PeerTube Video" }
        val description = root.optString("description").takeIf { it.isNotBlank() }
        val year = root.optString("publishedAt").take(4).toIntOrNull()
        val durationSec = root.optInt("duration", 0)
        val durationMin = if (durationSec > 0) maxOf(1, durationSec / 60) else null
        val previewPath = root.optString("previewPath").takeIf { it.isNotBlank() }
            ?: root.optString("thumbnailPath").takeIf { it.isNotBlank() }
        val poster = previewPath?.let { if (it.startsWith("http")) it else "https://$host$it" }

        val tags = mutableListOf<String>()
        val categoryLabel = root.optJSONObject("category")?.optString("label")
        if (!categoryLabel.isNullOrBlank()) tags.add(categoryLabel)
        val tagsArr = root.optJSONArray("tags")
        if (tagsArr != null) {
            for (i in 0 until minOf(tagsArr.length(), 7)) {
                val t = tagsArr.optString(i).trim()
                if (t.isNotBlank()) tags.add(t)
            }
        }

        return newMovieLoadResponse(
            name = title,
            url = url,
            type = TvType.Movie,
            dataUrl = url
        ) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.plot = description
            this.year = year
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
        val (host, uuid) = parseHostAndUuid(data) ?: return false
        val detailsUrl = "https://$host/api/v1/videos/$uuid"
        val root = JSONObject(app.get(detailsUrl, timeout = 20).text)
        var emitted = false

        // 1. Adaptive HLS playlists
        val playlists = root.optJSONArray("streamingPlaylists")
        if (playlists != null) {
            for (i in 0 until playlists.length()) {
                val pl = playlists.optJSONObject(i) ?: continue
                val playlistUrl = pl.optString("playlistUrl").takeIf { it.startsWith("http") }
                if (playlistUrl != null) {
                    callback.invoke(
                        newExtractorLink(
                            source = this.name,
                            name = "PeerTube HLS ($host)",
                            url = playlistUrl,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = "https://$host/"
                            this.quality = Qualities.Unknown.value
                        }
                    )
                    emitted = true
                }
                // Also extract individual MP4 files inside playlist if present
                val plFiles = pl.optJSONArray("files")
                if (plFiles != null) {
                    for (j in 0 until plFiles.length()) {
                        val fileObj = plFiles.optJSONObject(j) ?: continue
                        val fileUrl = fileObj.optString("fileUrl")
                            .ifBlank { fileObj.optString("fileDownloadUrl") }
                            .takeIf { it.startsWith("http") } ?: continue
                        val res = fileObj.optJSONObject("resolution")?.optInt("id", 0) ?: 0
                        val q = mapResolutionToQuality(res)
                        val label = if (res > 0) "${res}p" else "MP4"
                        callback.invoke(
                            newExtractorLink(
                                source = this.name,
                                name = "PeerTube MP4 ($label)",
                                url = fileUrl,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.referer = "https://$host/"
                                this.quality = q
                            }
                        )
                        emitted = true
                    }
                }
            }
        }

        // 2. Direct progressive MP4 files
        val files = root.optJSONArray("files")
        if (files != null) {
            for (i in 0 until files.length()) {
                val fileObj = files.optJSONObject(i) ?: continue
                val fileUrl = fileObj.optString("fileUrl")
                    .ifBlank { fileObj.optString("fileDownloadUrl") }
                    .takeIf { it.startsWith("http") } ?: continue
                val res = fileObj.optJSONObject("resolution")?.optInt("id", 0) ?: 0
                val q = mapResolutionToQuality(res)
                val label = if (res > 0) "${res}p" else "Direct"
                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "PeerTube Direct ($label)",
                        url = fileUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "https://$host/"
                        this.quality = q
                    }
                )
                emitted = true
            }
        }

        // 3. Optional captions/subtitles
        runCatching {
            val captionsText = app.get("https://$host/api/v1/videos/$uuid/captions", timeout = 10).text
            val capArr = JSONObject(captionsText).optJSONArray("data")
            if (capArr != null) {
                for (i in 0 until capArr.length()) {
                    val cap = capArr.optJSONObject(i) ?: continue
                    val capPath = cap.optString("captionPath").takeIf { it.isNotBlank() } ?: continue
                    val capUrl = if (capPath.startsWith("http")) capPath else "https://$host$capPath"
                    val langLabel = cap.optJSONObject("language")?.optString("label")
                        ?.takeIf { it.isNotBlank() } ?: "Subtitles"
                    subtitleCallback.invoke(newSubtitleFile(langLabel, capUrl))
                }
            }
        }

        return emitted
    }

    private fun mapResolutionToQuality(res: Int): Int = when {
        res >= 2160 -> Qualities.P2160.value
        res >= 1440 -> Qualities.P1440.value
        res >= 1080 -> Qualities.P1080.value
        res >= 720 -> Qualities.P720.value
        res >= 480 -> Qualities.P480.value
        res >= 360 -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }
}
