@file:Suppress("UNUSED")

package com.lagradost.cloudstream3.utils

class M3u8Helper {
    data class M3u8Stream(
        val streamUrl: String,
        val quality: Int? = null,
        val headers: Map<String, String> = mapOf(),
    )

    companion object {
        suspend fun generateM3u8(
            source: String,
            streamUrl: String,
            referer: String,
            quality: Int? = null,
            headers: Map<String, String> = mapOf(),
            name: String = source,
        ): List<ExtractorLink> {
            return M3u8Helper2.generateM3u8(
                source = source,
                streamUrl = streamUrl,
                referer = referer,
                quality = quality,
                headers = headers,
                name = name,
            )
        }
    }

    suspend fun m3u8Generation(
        m3u8: M3u8Stream,
        returnThis: Boolean? = true,
    ): List<M3u8Stream> {
        return M3u8Helper2.m3u8Generation(m3u8, returnThis ?: true)
    }
}
