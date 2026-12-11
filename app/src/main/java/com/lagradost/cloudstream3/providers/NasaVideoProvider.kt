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
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * NASA+ Space & Docs — Official NASA Image and Video Library public REST API.
 * Streams real HD/4K space documentaries, rocket launches, ISS Earth views, and Mars/Webb missions.
 */
class NasaVideoProvider : MainAPI() {
    override var name = "NASA+ Space & Docs"
    override var mainUrl = "https://images-api.nasa.gov"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val hasChromecastSupport = true
    override val supportedTypes = setOf(TvType.Documentary, TvType.Movie)

    override val mainPage = mainPageOf(
        "earth from space" to "Earth From Space (ISS & HD)",
        "artemis moon mission" to "Moon & Artemis Missions",
        "mars rover perseverance" to "Mars Rovers & Exploration",
        "james webb telescope" to "James Webb & Deep Space",
        "rocket launch" to "Rockets & Space Launches",
        "black hole nebula" to "Universe & Black Holes"
    )

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun parseItems(rawJson: String): List<SearchResponse> {
        val root = JSONObject(rawJson)
        val items = root.optJSONObject("collection")?.optJSONArray("items") ?: return emptyList()
        val results = ArrayList<SearchResponse>(items.length())

        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val dataArr = item.optJSONArray("data") ?: continue
            val meta = dataArr.optJSONObject(0) ?: continue
            val nasaId = meta.optString("nasa_id").takeIf { it.isNotBlank() } ?: continue
            val title = meta.optString("title").takeIf { it.isNotBlank() } ?: nasaId
            val year = meta.optString("date_created").take(4).toIntOrNull()
            val poster = extractPreviewUrl(item.optJSONArray("links"))

            val detailsUrl = "$mainUrl/search?nasa_id=${encode(nasaId)}&media_type=video"
            results.add(
                newMovieSearchResponse(
                    name = title,
                    url = detailsUrl,
                    type = TvType.Documentary,
                    fix = false
                ) {
                    this.posterUrl = poster
                    this.year = year
                }
            )
        }
        return results
    }

    private fun extractPreviewUrl(links: JSONArray?): String? {
        if (links == null) return null
        for (i in 0 until links.length()) {
            val link = links.optJSONObject(i) ?: continue
            if (link.optString("rel") == "preview" || link.optString("render") == "image") {
                val href = link.optString("href").takeIf { it.isNotBlank() }
                if (href != null) return href.replace(" ", "%20")
            }
        }
        return null
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val safePage = maxOf(1, page)
        val apiUrl = "$mainUrl/search?media_type=video&q=${encode(request.data)}&page=$safePage&page_size=24"
        val items = parseItems(app.get(apiUrl, timeout = 20).text)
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
        val apiUrl = "$mainUrl/search?media_type=video&q=${encode(trimmed)}&page=1&page_size=30"
        return parseItems(app.get(apiUrl, timeout = 20).text)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.length < 2) return emptyList()
        val apiUrl = "$mainUrl/search?media_type=video&q=${encode(trimmed)}&page=1&page_size=12"
        return parseItems(app.get(apiUrl, timeout = 15).text)
    }

    override suspend fun load(url: String): LoadResponse? {
        val responseText = app.get(url, timeout = 20).text
        val root = JSONObject(responseText)
        val item = root.optJSONObject("collection")?.optJSONArray("items")?.optJSONObject(0)
            ?: return null
        val meta = item.optJSONArray("data")?.optJSONObject(0) ?: return null
        val collectionHref = item.optString("href").takeIf { it.isNotBlank() } ?: return null

        val title = meta.optString("title").ifBlank { meta.optString("nasa_id", "NASA Video") }
        val description = meta.optString("description")
            .ifBlank { meta.optString("description_508", "") }
            .takeIf { it.isNotBlank() }
        val year = meta.optString("date_created").take(4).toIntOrNull()
        val poster = extractPreviewUrl(item.optJSONArray("links"))
        val tags = mutableListOf<String>()
        val kwArr = meta.optJSONArray("keywords")
        if (kwArr != null) {
            for (i in 0 until minOf(kwArr.length(), 8)) {
                val kw = kwArr.optString(i).trim()
                if (kw.isNotBlank()) tags.add(kw)
            }
        }

        return newMovieLoadResponse(
            name = title,
            url = url,
            type = TvType.Documentary,
            dataUrl = collectionHref
        ) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.plot = description
            this.year = year
            this.tags = tags
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val raw = app.get(data.replace(" ", "%20"), timeout = 20).text
        val assets = JSONArray(raw)
        val mp4Urls = mutableListOf<Pair<String, Int>>()

        for (i in 0 until assets.length()) {
            val assetUrl = assets.optString(i).takeIf { it.isNotBlank() } ?: continue
            val safeUrl = assetUrl.replace(" ", "%20")
            val lower = safeUrl.lowercase()

            if (lower.endsWith(".vtt") || lower.endsWith(".srt")) {
                subtitleCallback.invoke(newSubtitleFile("English", safeUrl))
                continue
            }
            if (!lower.endsWith(".mp4")) continue

            val quality = when {
                lower.contains("~orig") -> Qualities.P1080.value
                lower.contains("~large") -> Qualities.P1080.value
                lower.contains("~medium") -> Qualities.P720.value
                lower.contains("~mobile") -> Qualities.P480.value
                lower.contains("~small") -> Qualities.P360.value
                else -> Qualities.P720.value
            }
            mp4Urls.add(safeUrl to quality)
        }

        val distinctSorted = mp4Urls
            .distinctBy { it.first }
            .sortedByDescending { it.second }

        if (distinctSorted.isEmpty()) return false

        for ((streamUrl, qualityVal) in distinctSorted) {
            val tag = when (qualityVal) {
                Qualities.P1080.value -> "HD / Original"
                Qualities.P720.value -> "720p"
                Qualities.P480.value -> "480p"
                Qualities.P360.value -> "360p"
                else -> "MP4"
            }
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "NASA CDN ($tag)",
                    url = streamUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.quality = qualityVal
                }
            )
        }
        return true
    }
}
