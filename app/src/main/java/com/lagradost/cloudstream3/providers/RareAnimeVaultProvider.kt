package com.lagradost.cloudstream3.providers

import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Rare Anime Vault — Dedicated built-in website for rare, classic, vintage, OVA, and Hindi/English
 * open-archive anime series & films on Internet Archive, with automatic multi-episode detection.
 */
class RareAnimeVaultProvider : ArchiveOrgBaseProvider() {
    override var name = "Rare Anime Vault"
    override var mainUrl = "https://archive.org"
    override var lang = "en"
    override val defaultTvType = TvType.Anime
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA, TvType.Cartoon)
    override val searchScopeFilter =
        "mediatype:movies AND (subject:anime OR title:anime OR subject:ova OR subject:\"japanese animation\")"

    override val mainPage = mainPageOf(
        "mediatype:movies AND subject:anime AND (subject:classic OR subject:vintage OR subject:retro OR subject:rare)" to "Rare & Classic Anime",
        "mediatype:movies AND (subject:anime OR subject:cartoon) AND (subject:hindi OR title:hindi OR subject:dubbed)" to "Hindi & Dubbed Anime Classics",
        "mediatype:movies AND subject:anime AND (subject:ova OR title:ova OR subject:movie OR subject:film)" to "Rare Anime OVAs & Movies",
        "mediatype:movies AND subject:anime AND (year:[1960 TO 1999] OR subject:1980s OR subject:1990s)" to "80s & 90s Retro Anime",
        "mediatype:movies AND subject:anime AND (subject:mecha OR subject:scifi OR subject:action OR subject:fantasy)" to "Mecha, Sci-Fi & Action Anime",
        "mediatype:movies AND (subject:\"japanese animation\" OR (subject:japan AND subject:animation))" to "Vintage Japanese Animation"
    )

    private data class EpisodeFile(
        val fileName: String,
        val stem: String,
        val height: Int,
        val priority: Int,
        val durationSec: Int
    )

    private fun encodePath(path: String): String {
        return path.split("/").joinToString("/") { segment ->
            URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }
    }

    private fun normalizeStem(fileName: String): String {
        val base = fileName.substringAfterLast('/').substringBeforeLast('.')
        return base
            .removeSuffix(".ia")
            .removeSuffix("_512kb")
            .removeSuffix("_720p")
            .removeSuffix("_480p")
            .removeSuffix("_360p")
            .trim()
    }

    private fun extractEpisodeNumber(name: String): Int? {
        val patterns = listOf(
            Regex("""(?i)(?:ep|episode|e)[\s._-]*0*(\d{1,3})"""),
            Regex("""(?i)s\d+e0*(\d{1,3})"""),
            Regex("""[\s._(#-]0*(\d{1,3})(?:[\s._)\]-]|$)""")
        )
        for (regex in patterns) {
            val num = regex.find(name)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (num != null && num in 1..999) return num
        }
        return null
    }

    private fun collectVideoFiles(files: JSONArray?): List<EpisodeFile> {
        if (files == null) return emptyList()
        val list = mutableListOf<EpisodeFile>()
        for (i in 0 until files.length()) {
            val obj = files.optJSONObject(i) ?: continue
            val fileName = obj.optString("name").takeIf { it.isNotBlank() } ?: continue
            val lower = fileName.lowercase()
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
            val durSec = obj.optString("length").toDoubleOrNull()?.toInt() ?: 0
            list.add(
                EpisodeFile(
                    fileName = fileName,
                    stem = normalizeStem(fileName),
                    height = height,
                    priority = priority,
                    durationSec = durSec
                )
            )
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

        val videoFiles = collectVideoFiles(root.optJSONArray("files"))
        val groupedByStem = videoFiles.groupBy { it.stem.lowercase() }

        // Multi-episode anime series or OVA pack -> expose full episode list
        if (groupedByStem.size >= 2) {
            val representativeFiles = groupedByStem.values.map { variants ->
                variants.sortedWith(
                    compareByDescending<EpisodeFile> { it.priority }
                        .thenByDescending { it.height }
                ).first()
            }.sortedWith(
                compareBy<EpisodeFile> { extractEpisodeNumber(it.stem) ?: Int.MAX_VALUE }
                    .thenBy { it.stem.lowercase() }
            )

            val episodes: List<Episode> = representativeFiles.mapIndexed { idx, epFile ->
                val epNum = extractEpisodeNumber(epFile.stem) ?: (idx + 1)
                val cleanEpName = epFile.stem
                    .replace('_', ' ')
                    .replace('.', ' ')
                    .replace(Regex("\\s+"), " ")
                    .trim()
                    .ifBlank { "Episode $epNum" }

                newEpisode(
                    url = "$identifier|${epFile.fileName}",
                    initializer = {
                        this.name = cleanEpName
                        this.episode = epNum
                        this.posterUrl = buildPosterUrl(identifier)
                        if (epFile.durationSec > 0) {
                            this.runTime = epFile.durationSec
                        }
                    },
                    fix = false
                )
            }

            val isDub = title.contains("dub", ignoreCase = true) ||
                title.contains("hindi", ignoreCase = true) ||
                tags.any { it.contains("dub", ignoreCase = true) || it.contains("hindi", ignoreCase = true) }

            return newAnimeLoadResponse(
                name = title,
                url = buildDetailsUrl(identifier),
                type = TvType.Anime
            ) {
                this.posterUrl = buildPosterUrl(identifier)
                this.backgroundPosterUrl = buildPosterUrl(identifier)
                this.plot = description
                this.year = year
                this.tags = tags
                addEpisodes(if (isDub) DubStatus.Dubbed else DubStatus.Subbed, episodes)
            }
        }

        // Single rare anime movie or standalone OVA
        val durationMin = videoFiles.maxOfOrNull { it.durationSec }
            ?.takeIf { it > 0 }
            ?.let { maxOf(1, it / 60) }

        return newMovieLoadResponse(
            name = title,
            url = buildDetailsUrl(identifier),
            type = TvType.AnimeMovie,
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
        val selectedFileName = data.substringAfter("|").trim()
        if (identifier.isBlank() || selectedFileName.isBlank()) return false

        val selectedStem = normalizeStem(selectedFileName).lowercase()
        val metaJson = app.get("https://archive.org/metadata/$identifier", timeout = 20).text
        val files = JSONObject(metaJson).optJSONArray("files")

        val matchedVideos = mutableListOf<EpisodeFile>()
        if (files != null) {
            for (i in 0 until files.length()) {
                val obj = files.optJSONObject(i) ?: continue
                val fileName = obj.optString("name").takeIf { it.isNotBlank() } ?: continue
                val lower = fileName.lowercase()

                if (lower.endsWith(".vtt") || lower.endsWith(".srt")) {
                    val subStem = normalizeStem(fileName).lowercase()
                    if (subStem == selectedStem || subStem.startsWith(selectedStem)) {
                        val subUrl = "https://archive.org/download/$identifier/${encodePath(fileName)}"
                        val label = fileName.substringAfterLast('/').substringBeforeLast('.')
                            .ifBlank { "English" }
                        subtitleCallback.invoke(newSubtitleFile(label, subUrl))
                    }
                    continue
                }

                val isMp4 = lower.endsWith(".mp4") || lower.endsWith(".m4v")
                val isMkv = lower.endsWith(".mkv")
                val isWebm = lower.endsWith(".webm")
                val isOgv = lower.endsWith(".ogv")
                if (!isMp4 && !isMkv && !isWebm && !isOgv) continue

                if (fileName == selectedFileName || normalizeStem(fileName).lowercase() == selectedStem) {
                    val format = obj.optString("format", "")
                    val priority = when {
                        isMp4 && format.contains("h.264", ignoreCase = true) -> 4
                        isMp4 -> 3
                        isMkv -> 2
                        isWebm -> 1
                        else -> 0
                    }
                    val height = obj.optString("height").toIntOrNull() ?: 0
                    matchedVideos.add(EpisodeFile(fileName, selectedStem, height, priority, 0))
                }
            }
        }

        val finalVideos = if (matchedVideos.isNotEmpty()) {
            matchedVideos.sortedWith(
                compareByDescending<EpisodeFile> { it.priority }
                    .thenByDescending { it.height }
            ).take(4)
        } else {
            listOf(EpisodeFile(selectedFileName, selectedStem, 0, 3, 0))
        }

        for (item in finalVideos) {
            val streamUrl = "https://archive.org/download/$identifier/${encodePath(item.fileName)}"
            val qualityVal = when {
                item.height >= 1080 -> Qualities.P1080.value
                item.height >= 720 -> Qualities.P720.value
                item.height >= 480 -> Qualities.P480.value
                item.height >= 360 -> Qualities.P360.value
                else -> Qualities.Unknown.value
            }
            val labelSuffix = if (item.height > 0) "${item.height}p" else item.fileName.substringAfterLast('.').uppercase()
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
}
