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
 * Shared base provider for public-domain and open-archive video collections on Internet Archive.
 * Uses the official public Archive.org Advanced Search & Metadata JSON APIs.
 */
abstract class ArchiveOrgBaseProvider : MainAPI() {
    override var mainUrl = "https://archive.org"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val hasChromecastSupport = true

    /** Additional Lucene filter appended to user search queries (e.g. subject or collection filter). */
    protected open val searchScopeFilter: String = "mediatype:movies"

    /** Default TvType assigned to items returned by this provider. */
    protected open val defaultTvType: TvType = TvType.Movie

    private fun encodeQuery(q: String): String = URLEncoder.encode(q, "UTF-8")

    private fun encodePathSegments(path: String): String {
        return path.split("/").joinToString("/") { segment ->
            URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }
    }

    protected fun buildPosterUrl(identifier: String): String =
        "https://archive.org/services/img/$identifier"

    protected fun buildDetailsUrl(identifier: String): String =
        "$mainUrl/details/$identifier"

    private fun extractIdentifier(urlOrId: String): String {
        val cleaned = urlOrId.trim().substringBefore("?").substringBefore("#").trimEnd('/')
        return when {
            cleaned.contains("/details/") -> cleaned.substringAfter("/details/").substringBefore("/")
            cleaned.contains("/metadata/") -> cleaned.substringAfter("/metadata/").substringBefore("/")
            else -> cleaned
        }
    }

    private fun parseSearchDocs(rawJson: String): List<SearchResponse> {
        val root = JSONObject(rawJson)
        val docs = root.optJSONObject("response")?.optJSONArray("docs") ?: return emptyList()
        val results = ArrayList<SearchResponse>(docs.length())
        for (i in 0 until docs.length()) {
            val doc = docs.optJSONObject(i) ?: continue
            val id = doc.optString("identifier").takeIf { it.isNotBlank() } ?: continue
            val rawTitle = readStringOrFirst(doc, "title")?.trim()
            val title = if (rawTitle.isNullOrBlank()) id.replace('_', ' ') else cleanHtml(rawTitle)
            val year = doc.optString("year").take(4).toIntOrNull()
            results.add(
                newMovieSearchResponse(
                    name = title,
                    url = buildDetailsUrl(id),
                    type = defaultTvType,
                    fix = false
                ) {
                    this.posterUrl = buildPosterUrl(id)
                    this.year = year
                }
            )
        }
        return results
    }

    protected suspend fun fetchArchiveQuery(query: String, page: Int, rows: Int = 24): List<SearchResponse> {
        val safePage = maxOf(1, page)
        val playableQuery = "($query) AND (format:MPEG4 OR format:\"h.264\" OR format:\"512Kb MPEG4\")"
        val apiUrl = "https://archive.org/advancedsearch.php" +
            "?q=${encodeQuery(playableQuery)}" +
            "&fl[]=identifier&fl[]=title&fl[]=year&fl[]=mediatype" +
            "&sort[]=downloads+desc" +
            "&rows=$rows&page=$safePage&output=json"
        val responseText = app.get(apiUrl, timeout = 20).text
        return parseSearchDocs(responseText)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = fetchArchiveQuery(request.data, page, rows = 24)
        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = items,
                isHorizontalImages = false
            ),
            hasNext = items.size >= 24
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val sanitized = query.trim().replace("\"", "")
        if (sanitized.isBlank()) return emptyList()
        val lucene = "($searchScopeFilter) AND (title:($sanitized) OR description:($sanitized) OR subject:($sanitized))"
        return fetchArchiveQuery(lucene, page = 1, rows = 30)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        val sanitized = query.trim().replace("\"", "")
        if (sanitized.length < 2) return emptyList()
        val lucene = "($searchScopeFilter) AND title:($sanitized)"
        return fetchArchiveQuery(lucene, page = 1, rows = 12)
    }

    override suspend fun load(url: String): LoadResponse? {
        val identifier = extractIdentifier(url)
        if (identifier.isBlank()) return null

        val metaJson = app.get("https://archive.org/metadata/$identifier", timeout = 20).text
        val root = JSONObject(metaJson)
        val metadata = root.optJSONObject("metadata") ?: return null

        val title = readStringOrFirst(metadata, "title")?.let { cleanHtml(it) }
            ?.takeIf { it.isNotBlank() } ?: identifier.replace('_', ' ')
        val description = readStringJoined(metadata, "description")?.let { cleanHtml(it) }
        val yearStr = readStringOrFirst(metadata, "year") ?: readStringOrFirst(metadata, "date")
        val year = yearStr?.let { Regex("(19|20)\\d{2}").find(it)?.value?.toIntOrNull() }
        val tags = readStringList(metadata, "subject")
            .flatMap { it.split(";", ",") }
            .map { it.trim() }
            .filter { it.isNotBlank() && it.length <= 32 }
            .distinct()
            .take(8)
        val durationMin = parseRuntimeMinutes(readStringOrFirst(metadata, "runtime"))
            ?: parseMaxFileLengthMinutes(root.optJSONArray("files"))

        return newMovieLoadResponse(
            name = title,
            url = buildDetailsUrl(identifier),
            type = defaultTvType,
            dataUrl = identifier
        ) {
            this.posterUrl = buildPosterUrl(identifier)
            this.backgroundPosterUrl = buildPosterUrl(identifier)
            this.plot = description
            this.year = year
            this.tags = tags
            this.duration = durationMin
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val identifier = extractIdentifier(data)
        if (identifier.isBlank()) return false

        val metaJson = app.get("https://archive.org/metadata/$identifier", timeout = 20).text
        val root = JSONObject(metaJson)
        val files = root.optJSONArray("files") ?: return false

        data class VideoCandidate(
            val fileName: String,
            val format: String,
            val height: Int,
            val priority: Int,
            val sizeBytes: Long
        )

        val candidates = mutableListOf<VideoCandidate>()

        for (i in 0 until files.length()) {
            val fileObj = files.optJSONObject(i) ?: continue
            val fileName = fileObj.optString("name").takeIf { it.isNotBlank() } ?: continue
            val lower = fileName.lowercase()

            if (lower.endsWith(".vtt") || lower.endsWith(".srt")) {
                val subUrl = "https://archive.org/download/$identifier/${encodePathSegments(fileName)}"
                val subLabel = fileName.substringAfterLast('/').substringBeforeLast('.')
                    .ifBlank { "English" }
                subtitleCallback.invoke(newSubtitleFile(subLabel, subUrl))
                continue
            }

            // Skip tiny preview thumbnails or non-playable auxiliary files
            if (lower.contains(".thumbs/") || lower.endsWith("_itemimage.jpg")) continue

            val format = fileObj.optString("format", "")
            val isMp4 = lower.endsWith(".mp4") || lower.endsWith(".m4v")
            val isWebm = lower.endsWith(".webm")
            val isMkv = lower.endsWith(".mkv")
            val isOgv = lower.endsWith(".ogv")
            val isOtherVideo = lower.endsWith(".mov") || lower.endsWith(".mpeg") || lower.endsWith(".mpg") || lower.endsWith(".avi")

            if (!isMp4 && !isWebm && !isMkv && !isOgv && !isOtherVideo) continue

            val height = fileObj.optString("height").toIntOrNull()
                ?: inferHeightFromFilename(lower)
            val sizeBytes = fileObj.optString("size").toLongOrNull() ?: 0L
            val priority = when {
                isMp4 && format.contains("h.264", ignoreCase = true) -> 5
                isMp4 -> 4
                isMkv -> 3
                isWebm -> 2
                isOgv -> 1
                else -> 0
            }
            candidates.add(VideoCandidate(fileName, format, height, priority, sizeBytes))
        }

        val sorted = candidates
            .sortedWith(
                compareByDescending<VideoCandidate> { it.priority }
                    .thenByDescending { it.height }
                    .thenByDescending { it.sizeBytes }
            )
            .take(6)

        if (sorted.isEmpty()) return false

        for (item in sorted) {
            val streamUrl = "https://archive.org/download/$identifier/${encodePathSegments(item.fileName)}"
            val qualityVal = when {
                item.height >= 2160 -> Qualities.P2160.value
                item.height >= 1080 -> Qualities.P1080.value
                item.height >= 720 -> Qualities.P720.value
                item.height >= 480 -> Qualities.P480.value
                item.height >= 360 -> Qualities.P360.value
                else -> Qualities.Unknown.value
            }
            val labelSuffix = when {
                item.height > 0 -> "${item.height}p"
                item.format.isNotBlank() -> item.format
                else -> item.fileName.substringAfterLast('.').uppercase()
            }
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "${this.name} ($labelSuffix)",
                    url = streamUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = "$mainUrl/"
                    this.quality = qualityVal
                }
            )
        }
        return true
    }

    private fun inferHeightFromFilename(lowerName: String): Int = when {
        lowerName.contains("2160") || lowerName.contains("4k") -> 2160
        lowerName.contains("1080") -> 1080
        lowerName.contains("720") -> 720
        lowerName.contains("512kb") -> 360
        lowerName.contains("480") -> 480
        lowerName.contains("360") -> 360
        else -> 0
    }

    private fun parseRuntimeMinutes(runtime: String?): Int? {
        if (runtime.isNullOrBlank()) return null
        val trimmed = runtime.trim()
        if (trimmed.contains(":")) {
            val parts = trimmed.split(":").mapNotNull { it.toIntOrNull() }
            return when (parts.size) {
                3 -> parts[0] * 60 + parts[1]
                2 -> parts[0]
                else -> null
            }
        }
        return Regex("\\d+").find(trimmed)?.value?.toIntOrNull()
    }

    private fun parseMaxFileLengthMinutes(files: JSONArray?): Int? {
        if (files == null) return null
        var maxSeconds = 0.0
        for (i in 0 until files.length()) {
            val obj = files.optJSONObject(i) ?: continue
            val lenStr = obj.optString("length")
            val seconds = lenStr.toDoubleOrNull() ?: continue
            if (seconds > maxSeconds) maxSeconds = seconds
        }
        val minutes = (maxSeconds / 60.0).toInt()
        return if (minutes > 0) minutes else null
    }

    protected fun readStringOrFirst(obj: JSONObject, key: String): String? {
        val raw = obj.opt(key) ?: return null
        return when (raw) {
            is String -> raw
            is JSONArray -> if (raw.length() > 0) raw.optString(0) else null
            else -> raw.toString()
        }
    }

    protected fun readStringJoined(obj: JSONObject, key: String): String? {
        val raw = obj.opt(key) ?: return null
        return when (raw) {
            is String -> raw
            is JSONArray -> (0 until raw.length()).mapNotNull { idx ->
                raw.optString(idx).takeIf { it.isNotBlank() }
            }.joinToString("\n\n").takeIf { it.isNotBlank() }
            else -> raw.toString()
        }
    }

    protected fun readStringList(obj: JSONObject, key: String): List<String> {
        val raw = obj.opt(key) ?: return emptyList()
        return when (raw) {
            is String -> listOf(raw)
            is JSONArray -> (0 until raw.length()).mapNotNull { idx ->
                raw.optString(idx).takeIf { it.isNotBlank() }
            }
            else -> emptyList()
        }
    }

    protected fun cleanHtml(text: String): String {
        return text
            .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("<[^>]+>"), " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")
            .replace(Regex("[ \\t]+"), " ")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }
}
