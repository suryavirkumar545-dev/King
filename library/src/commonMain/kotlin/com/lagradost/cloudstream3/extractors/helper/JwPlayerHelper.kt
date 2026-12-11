@file:Suppress("UNUSED")

package com.lagradost.cloudstream3.extractors.helper

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.httpsify
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

object JwPlayerHelper {
    @Serializable
    data class Track(
        @JsonProperty("file") @SerialName("file") val file: String? = null,
        @JsonProperty("label") @SerialName("label") val label: String? = null,
        @JsonProperty("kind") @SerialName("kind") val kind: String? = null,
    )

    fun canParseJwScript(script: String): Boolean {
        return script.contains("sources:") || script.contains("jwplayer")
    }

    suspend fun extractStreamLinks(
        script: String,
        name: String,
        mainUrl: String,
        callback: (ExtractorLink) -> Unit,
        subtitleCallback: (SubtitleFile) -> Unit,
        headers: Map<String, String> = emptyMap(),
    ): Boolean {
        var found = false
        val fileRegex = Regex("""file\s*:\s*["']([^"']+)["']""")
        val urls = fileRegex.findAll(script).map { it.groupValues[1] }.distinct().toList()
        for (rawUrl in urls) {
            val url = httpsify(rawUrl)
            when {
                url.contains(".m3u8") -> {
                    val links = M3u8Helper.generateM3u8(
                        source = name,
                        streamUrl = url,
                        referer = mainUrl,
                        headers = headers,
                    )
                    if (links.isNotEmpty()) found = true
                    links.forEach(callback)
                }
                url.contains(".vtt") || url.contains(".srt") -> {
                    subtitleCallback.invoke(newSubtitleFile("English", url))
                }
                url.startsWith("http") -> {
                    found = true
                    callback.invoke(
                        newExtractorLink(
                            source = name,
                            name = name,
                            url = url,
                        ) {
                            this.referer = mainUrl
                            this.headers = headers
                            this.quality = getQualityFromName(url).takeIf { it != Qualities.Unknown.value }
                                ?: Qualities.Unknown.value
                        }
                    )
                }
            }
        }

        val tracksBlock = Regex("""tracks\s*:\s*(\[[^\]]*\])""").find(script)?.groupValues?.getOrNull(1)
        if (tracksBlock != null) {
            tryParseJson<List<Track>>(tracksBlock)?.forEach { track ->
                val file = track.file ?: return@forEach
                if (track.kind == "captions" || file.endsWith(".vtt") || file.endsWith(".srt")) {
                    subtitleCallback.invoke(
                        newSubtitleFile(track.label ?: "Subtitles", httpsify(file))
                    )
                }
            }
        }
        return found
    }
}
