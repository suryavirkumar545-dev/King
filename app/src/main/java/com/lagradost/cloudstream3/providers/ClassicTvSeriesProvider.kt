package com.lagradost.cloudstream3.providers

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Classic TV Series — Free public-domain TV shows, classic sitcoms, sci-fi series, mystery & drama serials
 * with automatic multi-episode series support.
 */
class ClassicTvSeriesProvider : ArchiveOrgBaseProvider() {
    override var name = "Classic TV Series"
    override var mainUrl = "https://archive.org"
    override var lang = "en"
    override val defaultTvType = TvType.TvSeries
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)
    override val searchScopeFilter =
        "mediatype:movies AND (collection:classic_tv OR collection:television OR subject:\"tv series\" OR subject:sitcom OR subject:serial)"

    override val mainPage = mainPageOf(
        "mediatype:movies AND collection:classic_tv" to "Classic TV Shows",
        "mediatype:movies AND (collection:classic_tv OR collection:television) AND (subject:comedy OR subject:sitcom)" to "Classic Comedy & Sitcoms",
        "mediatype:movies AND (collection:classic_tv OR collection:SciFi_Horror) AND (subject:scifi OR subject:\"science fiction\" OR subject:mystery)" to "Sci-Fi & Mystery Series",
        "mediatype:movies AND (collection:classic_tv OR collection:feature_films) AND (subject:detective OR subject:crime OR subject:thriller)" to "Crime & Detective Shows",
        "mediatype:movies AND (subject:serial OR subject:adventure) AND (collection:classic_tv OR collection:feature_films)" to "Classic Adventure Serials"
    )

    private data class TvEpFile(
        val fileName: String,
        val stem: String,
        val height: Int,
        val priority: Int,
        val durationSec: Int
    )

    private fun encodePath(path: String): String =
        path.split("/").joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    private fun normalizeStem(fileName: String): String {
        return fileName.substringAfterLast('/').substringBeforeLast('.')
            .removeSuffix(".ia")
            .removeSuffix("_512kb")
            .removeSuffix("_720p")
            .removeSuffix("_480p")
            .trim()
    }

    private fun extractEpisodeNum(stem: String): Int? {
        val patterns = listOf(
            Regex("""(?i)(?:ep|episode|e)[\s._-]*0*(\d{1,3})"""),
            Regex("""(?i)s\d+e0*(\d{1,3})"""),
            Regex("""[\s._(#-]0*(\d{1,3})(?:[\s._)\]-]|$)""")
        )
        for (p in patterns) {
            val n = p.find(stem)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (n != null && n in 1..999) return n
        }
        return null
    }

    private fun collectVideos(files: JSONArray?): List<TvEpFile> {
        if (files == null) return emptyList()
        val list = mutableListOf<TvEpFile>()
        for (i in 0 until files.length()) {
            val obj = files.optJSONObject(i) ?: continue
            val name = obj.optString("name").takeIf { it.isNotBlank() } ?: continue
            val lower = name.lowercase()
            if (lower.contains(".thumbs/")) continue
            val isMp4 = lower.endsWith(".mp4") || lower.endsWith(".m4v")
            val isMkv = lower.endsWith(".mkv")
            val isWebm = lower.endsWith(".webm")
            val isOgv = lower.endsWith(".ogv")
            if (!isMp4 && !isMkv && !isWebm && !isOgv) continue
            val format = obj.optString("format", "")
            val priority = when {
                isMp4 && format.contains("h.264", ignoreCase = true) -> 4
                isMp4 -> 3
                isMkv -> 2
                isWebm -> 1
                else -> 0
            }
            val height = obj.optString("height").toIntOrNull() ?: 0
            val dur = obj.optString("length").toDoubleOrNull()?.toInt() ?: 0
            list.add(TvEpFile(name, normalizeStem(name), height, priority, dur))
        }
        return list
    }

    override suspend fun load(url: String): LoadResponse? {
        val cleaned = url.trim().substringBefore("?").substringBefore("#").trimEnd('/')
        val identifier = if (cleaned.contains("/details/")) {
            cleaned.substringAfter("/details/").substringBefore("/")
        } else {
            cleaned
        }
        if (identifier.isBlank()) return null

        val root = JSONObject(app.get("https://archive.org/metadata/$identifier", timeout = 20).text)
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

        val videos = collectVideos(root.optJSONArray("files"))
        val grouped = videos.groupBy { it.stem.lowercase() }

        if (grouped.size >= 2) {
            val reps = grouped.values.map { variants ->
                variants.sortedWith(
                    compareByDescending<TvEpFile> { it.priority }
                        .thenByDescending { it.height }
                ).first()
            }.sortedWith(
                compareBy<TvEpFile> { extractEpisodeNum(it.stem) ?: Int.MAX_VALUE }
                    .thenBy { it.stem.lowercase() }
            )

            val episodes: List<Episode> = reps.mapIndexed { idx, ep ->
                val epNum = extractEpisodeNum(ep.stem) ?: (idx + 1)
                val cleanName = ep.stem.replace('_', ' ').replace('.', ' ')
                    .replace(Regex("\\s+"), " ").trim().ifBlank { "Episode $epNum" }
                newEpisode(
                    url = "$identifier|${ep.fileName}",
                    initializer = {
                        this.name = cleanName
                        this.episode = epNum
                        this.posterUrl = buildPosterUrl(identifier)
                        if (ep.durationSec > 0) this.runTime = ep.durationSec
                    },
                    fix = false
                )
            }

            return newTvSeriesLoadResponse(
                name = title,
                url = buildDetailsUrl(identifier),
                type = TvType.TvSeries,
                episodes = episodes
            ) {
                this.posterUrl = buildPosterUrl(identifier)
                this.backgroundPosterUrl = buildPosterUrl(identifier)
                this.plot = description
                this.year = year
                this.tags = tags
            }
        }

        val durationMin = videos.maxOfOrNull { it.durationSec }?.takeIf { it > 0 }?.let { maxOf(1, it / 60) }
        return newMovieLoadResponse(
            name = title,
            url = buildDetailsUrl(identifier),
            type = TvType.Movie,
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
        if (!data.contains("|")) {
            return super.loadLinks(data, isCasting, subtitleCallback, callback)
        }
        val identifier = data.substringBefore("|").trim()
        val selectedFile = data.substringAfter("|").trim()
        if (identifier.isBlank() || selectedFile.isBlank()) return false

        val selectedStem = normalizeStem(selectedFile).lowercase()
        val files = JSONObject(app.get("https://archive.org/metadata/$identifier", timeout = 20).text)
            .optJSONArray("files")
        val matched = mutableListOf<TvEpFile>()

        if (files != null) {
            for (i in 0 until files.length()) {
                val obj = files.optJSONObject(i) ?: continue
                val fileName = obj.optString("name").takeIf { it.isNotBlank() } ?: continue
                val lower = fileName.lowercase()
                if (lower.endsWith(".vtt") || lower.endsWith(".srt")) {
                    val subStem = normalizeStem(fileName).lowercase()
                    if (subStem == selectedStem || subStem.startsWith(selectedStem)) {
                        subtitleCallback.invoke(
                            newSubtitleFile("English", "https://archive.org/download/$identifier/${encodePath(fileName)}")
                        )
                    }
                    continue
                }
                val isMp4 = lower.endsWith(".mp4") || lower.endsWith(".m4v")
                val isMkv = lower.endsWith(".mkv")
                val isWebm = lower.endsWith(".webm")
                val isOgv = lower.endsWith(".ogv")
                if (!isMp4 && !isMkv && !isWebm && !isOgv) continue
                if (fileName == selectedFile || normalizeStem(fileName).lowercase() == selectedStem) {
                    val format = obj.optString("format", "")
                    val priority = when {
                        isMp4 && format.contains("h.264", ignoreCase = true) -> 4
                        isMp4 -> 3
                        isMkv -> 2
                        isWebm -> 1
                        else -> 0
                    }
                    matched.add(TvEpFile(fileName, selectedStem, obj.optString("height").toIntOrNull() ?: 0, priority, 0))
                }
            }
        }

        val finalList = if (matched.isNotEmpty()) {
            matched.sortedWith(compareByDescending<TvEpFile> { it.priority }.thenByDescending { it.height }).take(4)
        } else {
            listOf(TvEpFile(selectedFile, selectedStem, 0, 3, 0))
        }

        for (item in finalList) {
            val streamUrl = "https://archive.org/download/$identifier/${encodePath(item.fileName)}"
            val qualityVal = when {
                item.height >= 1080 -> Qualities.P1080.value
                item.height >= 720 -> Qualities.P720.value
                item.height >= 480 -> Qualities.P480.value
                item.height >= 360 -> Qualities.P360.value
                else -> Qualities.Unknown.value
            }
            val label = if (item.height > 0) "${item.height}p" else item.fileName.substringAfterLast('.').uppercase()
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "${this.name} ($label)",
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
}
