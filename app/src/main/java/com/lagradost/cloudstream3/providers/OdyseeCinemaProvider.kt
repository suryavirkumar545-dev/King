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
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Odysee Open Video — Free decentralized open video platform using Odysee Lighthouse Search API
 * and public LBRY claim resolve API for direct video streaming.
 */
class OdyseeCinemaProvider : MainAPI() {
    override var name = "Odysee Open Video"
    override var mainUrl = "https://odysee.com"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val hasChromecastSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.Documentary, TvType.Anime)

    override val mainPage = mainPageOf(
        "full movie free" to "Free Full Movies",
        "hindi movie classic" to "Hindi & Desi Videos",
        "anime review episode" to "Anime & Animation",
        "documentary space science" to "Science & Documentaries",
        "gaming walkthrough" to "Gaming & Cinema",
        "music live performance" to "Music & Concerts"
    )

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")

    private suspend fun searchOdysee(query: String, from: Int, size: Int): List<SearchResponse> {
        val searchUrl = "https://lighthouse.odysee.tv/search" +
            "?s=${encode(query)}&size=$size&from=$from&mediaType=video&nsfw=false&free_only=true"
        val raw = app.get(searchUrl, timeout = 20).text
        val arr = JSONArray(raw)
        if (arr.length() == 0) return emptyList()

        val lbryUrls = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val claimName = item.optString("name").takeIf { it.isNotBlank() } ?: continue
            val claimId = item.optString("claimId").takeIf { it.isNotBlank() } ?: continue
            lbryUrls.add("lbry://$claimName#$claimId")
        }
        if (lbryUrls.isEmpty()) return emptyList()

        val resolved = resolveClaims(lbryUrls)
        val results = ArrayList<SearchResponse>(lbryUrls.size)
        for (lbryUrl in lbryUrls) {
            val claim = resolved.optJSONObject(lbryUrl) ?: continue
            val claimId = claim.optString("claim_id").takeIf { it.isNotBlank() } ?: continue
            val claimName = claim.optString("name").takeIf { it.isNotBlank() } ?: continue
            val value = claim.optJSONObject("value") ?: continue
            val title = value.optString("title").takeIf { it.isNotBlank() } ?: claimName.replace('-', ' ')
            val thumb = value.optJSONObject("thumbnail")?.optString("url")
                ?.takeIf { it.startsWith("http") }

            results.add(
                newMovieSearchResponse(
                    name = title,
                    url = "$mainUrl/$claimName:$claimId",
                    type = TvType.Movie,
                    fix = false
                ) {
                    this.posterUrl = thumb
                }
            )
        }
        return results
    }

    private suspend fun resolveClaims(lbryUrls: List<String>): JSONObject {
        val paramsObj = JSONObject().put("urls", JSONArray(lbryUrls))
        val payload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("method", "resolve")
            .put("params", paramsObj)
            .toString()

        val body = payload.toRequestBody("application/json; charset=utf-8".toMediaType())
        val respText = app.post(
            url = "https://api.na-backend.odysee.com/api/v1/proxy",
            requestBody = body,
            timeout = 20
        ).text
        return JSONObject(respText).optJSONObject("result") ?: JSONObject()
    }

    private fun extractLbryUri(url: String): Pair<String, String>? {
        val cleaned = url.trim().removePrefix("$mainUrl/").substringBefore("?").substringBefore("#").trim('/')
        val idx = cleaned.lastIndexOf(':')
        if (idx <= 0 || idx >= cleaned.length - 1) return null
        val name = cleaned.substring(0, idx).substringAfterLast('/')
        val id = cleaned.substring(idx + 1)
        if (name.isBlank() || id.isBlank()) return null
        return name to id
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val size = 20
        val from = (maxOf(1, page) - 1) * size
        val items = searchOdysee(request.data, from, size)
        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = items,
                isHorizontalImages = true
            ),
            hasNext = items.size >= size
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return emptyList()
        return searchOdysee(trimmed, from = 0, size = 24)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.length < 2) return emptyList()
        return searchOdysee(trimmed, from = 0, size = 10)
    }

    override suspend fun load(url: String): LoadResponse? {
        val (claimName, claimId) = extractLbryUri(url) ?: return null
        val lbryUri = "lbry://$claimName#$claimId"
        val claim = resolveClaims(listOf(lbryUri)).optJSONObject(lbryUri) ?: return null
        val value = claim.optJSONObject("value") ?: return null

        val title = value.optString("title").ifBlank { claimName.replace('-', ' ') }
        val description = value.optString("description").takeIf { it.isNotBlank() }
        val thumb = value.optJSONObject("thumbnail")?.optString("url")?.takeIf { it.startsWith("http") }
        val durationSec = value.optJSONObject("video")?.optInt("duration", 0) ?: 0
        val durationMin = if (durationSec > 0) maxOf(1, durationSec / 60) else null
        val sdHash = value.optJSONObject("source")?.optString("sd_hash")?.take(6) ?: ""
        val tags = mutableListOf<String>()
        val tagsArr = value.optJSONArray("tags")
        if (tagsArr != null) {
            for (i in 0 until minOf(tagsArr.length(), 8)) {
                val t = tagsArr.optString(i).trim()
                if (t.isNotBlank()) tags.add(t)
            }
        }

        val dataPayload = "$claimName|$claimId|$sdHash"
        return newMovieLoadResponse(
            name = title,
            url = "$mainUrl/$claimName:$claimId",
            type = TvType.Movie,
            dataUrl = dataPayload
        ) {
            this.posterUrl = thumb
            this.backgroundPosterUrl = thumb
            this.plot = description
            this.duration = durationMin
            this.tags = tags
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.split("|")
        if (parts.size < 2) return false
        val claimName = parts[0].trim()
        val claimId = parts[1].trim()
        val sdHashPrefix = parts.getOrNull(2)?.trim().orEmpty()
        if (claimName.isBlank() || claimId.isBlank()) return false

        // Odysee direct streaming endpoint (returns MP4 or HLS redirect cleanly handled by ExoPlayer)
        val primaryUrl = if (sdHashPrefix.isNotBlank()) {
            "https://player.odycdn.com/api/v4/streams/free/${encode(claimName)}/$claimId/$sdHashPrefix"
        } else {
            "https://odysee.com/\$/stream/${encode(claimName)}/$claimId"
        }

        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = "Odysee Stream",
                url = primaryUrl,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = "$mainUrl/"
                this.quality = Qualities.P720.value
            }
        )
        return true
    }
}
