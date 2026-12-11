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
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Open Film Library — Public-domain and Creative Commons films hosted on Wikimedia Commons.
 * Uses the official MediaWiki Action API to browse, search, and stream open-license videos.
 */
class WikimediaFilmsProvider : MainAPI() {
    override var name = "Open Film Library"
    override var mainUrl = "https://commons.wikimedia.org"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val hasChromecastSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.Documentary, TvType.Cartoon)

    override val mainPage = mainPageOf(
        "filetype:video Blender Foundation" to "Blender Open Movies",
        "filetype:video Charlie Chaplin" to "Charlie Chaplin Classics",
        "filetype:video public domain film" to "Public Domain Feature Films",
        "filetype:video documentary cinema" to "Open Documentaries",
        "filetype:video animation short film" to "Open Animation Shorts"
    )

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")
    private fun decode(s: String): String = URLDecoder.decode(s, "UTF-8")

    private fun cleanTitle(rawFileTitle: String): String {
        return rawFileTitle
            .removePrefix("File:")
            .substringBeforeLast('.')
            .replace('_', ' ')
            .trim()
    }

    private fun buildFileUrl(fileTitle: String): String =
        "$mainUrl/wiki/${encode(fileTitle.replace(' ', '_'))}"

    private fun extractFileTitle(url: String): String {
        val raw = url.substringAfter("/wiki/", "")
        return decode(raw).replace('_', ' ')
    }

    private fun stripHtml(html: String?): String? {
        if (html.isNullOrBlank()) return null
        return html
            .replace(Regex("<[^>]+>"), " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .takeIf { it.isNotBlank() }
    }

    private suspend fun queryCommonsVideos(searchTerm: String, offset: Int, limit: Int): List<SearchResponse> {
        val apiUrl = "$mainUrl/w/api.php" +
            "?action=query&generator=search" +
            "&gsrsearch=${encode(searchTerm)}" +
            "&gsrnamespace=6&gsrlimit=$limit&gsroffset=$offset" +
            "&prop=imageinfo&iiprop=url|size|mime&iiurlwidth=480&format=json"

        val headers = mapOf("User-Agent" to "MovieAddaAndroid/1.0 (Open Film Library)")
        val text = app.get(apiUrl, headers = headers, timeout = 20).text
        val pages = JSONObject(text).optJSONObject("query")?.optJSONObject("pages")
            ?: return emptyList()

        val results = mutableListOf<SearchResponse>()
        val keys = pages.keys()
        while (keys.hasNext()) {
            val pageObj = pages.optJSONObject(keys.next()) ?: continue
            val fileTitle = pageObj.optString("title").takeIf { it.startsWith("File:") } ?: continue
            val info = pageObj.optJSONArray("imageinfo")?.optJSONObject(0) ?: continue
            val mime = info.optString("mime").lowercase()
            if (!mime.startsWith("video/") && !mime.contains("ogg") && !mime.contains("webm")) continue

            val thumb = info.optString("thumburl").takeIf { it.startsWith("http") }
            results.add(
                newMovieSearchResponse(
                    name = cleanTitle(fileTitle),
                    url = buildFileUrl(fileTitle),
                    type = TvType.Movie,
                    fix = false
                ) {
                    this.posterUrl = thumb
                }
            )
        }
        return results
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val limit = 20
        val offset = (maxOf(1, page) - 1) * limit
        val items = queryCommonsVideos(request.data, offset, limit)
        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = items,
                isHorizontalImages = true
            ),
            hasNext = items.size >= limit
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return emptyList()
        return queryCommonsVideos("filetype:video $trimmed", offset = 0, limit = 24)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.length < 2) return emptyList()
        return queryCommonsVideos("filetype:video $trimmed", offset = 0, limit = 10)
    }

    override suspend fun load(url: String): LoadResponse? {
        val fileTitle = extractFileTitle(url).takeIf { it.isNotBlank() } ?: return null
        val apiUrl = "$mainUrl/w/api.php" +
            "?action=query&titles=${encode(fileTitle)}" +
            "&prop=videoinfo|imageinfo&viprop=url|size|mime|derivatives|extmetadata" +
            "&iiprop=url|size|mime|extmetadata&iiurlwidth=720&format=json"

        val headers = mapOf("User-Agent" to "MovieAddaAndroid/1.0 (Open Film Library)")
        val pages = JSONObject(app.get(apiUrl, headers = headers, timeout = 20).text)
            .optJSONObject("query")?.optJSONObject("pages") ?: return null
        val firstKey = pages.keys().takeIf { it.hasNext() }?.next() ?: return null
        val pageObj = pages.optJSONObject(firstKey) ?: return null
        val info = pageObj.optJSONArray("videoinfo")?.optJSONObject(0)
            ?: pageObj.optJSONArray("imageinfo")?.optJSONObject(0)
            ?: return null

        val extMeta = info.optJSONObject("extmetadata")
        val description = stripHtml(extMeta?.optJSONObject("ImageDescription")?.optString("value"))
        val license = stripHtml(extMeta?.optJSONObject("LicenseShortName")?.optString("value"))
        val dateText = stripHtml(extMeta?.optJSONObject("DateTimeOriginal")?.optString("value"))
        val year = dateText?.let { Regex("(19|20)\\d{2}").find(it)?.value?.toIntOrNull() }
        val durationSec = info.optDouble("duration", 0.0).toInt()
        val durationMin = if (durationSec > 0) maxOf(1, durationSec / 60) else null
        val poster = info.optString("thumburl").takeIf { it.startsWith("http") }

        val fullPlot = buildString {
            if (!description.isNullOrBlank()) append(description)
            if (!license.isNullOrBlank()) {
                if (isNotEmpty()) append("\n\n")
                append("License: ").append(license)
            }
        }.takeIf { it.isNotBlank() }

        return newMovieLoadResponse(
            name = cleanTitle(fileTitle),
            url = url,
            type = TvType.Movie,
            dataUrl = fileTitle
        ) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.plot = fullPlot
            this.year = year
            this.duration = durationMin
            this.tags = listOfNotNull("Open License", license)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val fileTitle = if (data.startsWith("http")) extractFileTitle(data) else data
        if (fileTitle.isBlank()) return false

        val apiUrl = "$mainUrl/w/api.php" +
            "?action=query&titles=${encode(fileTitle)}" +
            "&prop=videoinfo&viprop=url|size|mime|derivatives&format=json"
        val headers = mapOf("User-Agent" to "MovieAddaAndroid/1.0 (Open Film Library)")
        val pages = JSONObject(app.get(apiUrl, headers = headers, timeout = 20).text)
            .optJSONObject("query")?.optJSONObject("pages") ?: return false
        val firstKey = pages.keys().takeIf { it.hasNext() }?.next() ?: return false
        val info = pages.optJSONObject(firstKey)?.optJSONArray("videoinfo")?.optJSONObject(0)
            ?: return false

        var emitted = false
        val derivatives = info.optJSONArray("derivatives")
        if (derivatives != null) {
            for (i in 0 until derivatives.length()) {
                val deriv = derivatives.optJSONObject(i) ?: continue
                val src = deriv.optString("src").takeIf { it.startsWith("http") } ?: continue
                val height = deriv.optInt("height", 0)
                val shortTitle = deriv.optString("shorttitle").ifBlank { "${height}p" }
                val qualityVal = when {
                    height >= 2160 -> Qualities.P2160.value
                    height >= 1080 -> Qualities.P1080.value
                    height >= 720 -> Qualities.P720.value
                    height >= 480 -> Qualities.P480.value
                    height >= 360 -> Qualities.P360.value
                    else -> Qualities.Unknown.value
                }
                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "Wikimedia ($shortTitle)",
                        url = src,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "$mainUrl/"
                        this.quality = qualityVal
                    }
                )
                emitted = true
            }
        }

        val directUrl = info.optString("url").takeIf { it.startsWith("http") }
        if (directUrl != null) {
            val height = info.optInt("height", 0)
            val qualityVal = when {
                height >= 2160 -> Qualities.P2160.value
                height >= 1080 -> Qualities.P1080.value
                height >= 720 -> Qualities.P720.value
                height >= 480 -> Qualities.P480.value
                else -> Qualities.Unknown.value
            }
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "Wikimedia Original",
                    url = directUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = "$mainUrl/"
                    this.quality = qualityVal
                }
            )
            emitted = true
        }

        return emitted
    }
}
