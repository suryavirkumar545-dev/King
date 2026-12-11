@file:Suppress("UNUSED")

package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.getAndUnpack

open class VidHidePro : ExtractorApi() {
    override val name = "VidHidePro"
    override val mainUrl = "https://vidhidepro.com"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val headers = mapOf("Referer" to (referer ?: "$mainUrl/"))
        val response = app.get(url, headers = headers).text
        val unpacked = getAndUnpack(response)
        val m3u8 = Regex("""https?://[^\s"'<>]+?\.m3u8[^\s"'<>]*""").find(unpacked)?.value
            ?: Regex("""https?://[^\s"'<>]+?\.m3u8[^\s"'<>]*""").find(response)?.value
            ?: return

        M3u8Helper.generateM3u8(
            source = name,
            streamUrl = m3u8,
            referer = "$mainUrl/",
            headers = headers
        ).forEach(callback)
    }
}
