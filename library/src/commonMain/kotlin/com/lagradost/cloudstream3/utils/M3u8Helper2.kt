@file:Suppress("UNUSED")

package com.lagradost.cloudstream3.utils

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.logError
import kotlinx.coroutines.delay
import java.net.URI
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object M3u8Helper2 {
    data class TsLink(
        val url: String,
        val time: Double? = null,
        val keyUrl: String? = null,
        val ivHex: String? = null,
        val sequenceNumber: Long = 0L,
        val initMapUrl: String? = null,
    )

    data class HlsLazyResult(
        val allTsLinks: List<TsLink> = emptyList(),
        val isEncrypted: Boolean = false,
        val headers: Map<String, String> = emptyMap(),
    ) {
        val size: Int get() = allTsLinks.size

        private val keyCache = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
        private val initCache = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

        private suspend fun fetchBytesWithRetry(url: String, retries: Int = 3): ByteArray? {
            var lastError: Throwable? = null
            for (attempt in 0 until retries) {
                try {
                    val response = app.get(url, headers = headers, timeout = 30, verify = false)
                    val code = response.code
                    if (code in 200..299) {
                        val bytes = response.okhttpResponse.body.bytes()
                        if (bytes.isNotEmpty()) return bytes
                    }
                } catch (t: Throwable) {
                    lastError = t
                }
                if (attempt < retries - 1) {
                    delay(350L * (attempt + 1))
                }
            }
            lastError?.let { logError(it) }
            return null
        }

        private suspend fun getAesKey(keyUrl: String): ByteArray? {
            keyCache[keyUrl]?.let { return it }
            val fetched = fetchBytesWithRetry(keyUrl, retries = 3) ?: return null
            if (fetched.size == 16) {
                keyCache[keyUrl] = fetched
                return fetched
            }
            return null
        }

        private fun buildIv(ivHex: String?, sequenceNumber: Long): ByteArray {
            if (!ivHex.isNullOrBlank()) {
                val clean = ivHex.removePrefix("0x").removePrefix("0X").padStart(32, '0').takeLast(32)
                val out = ByteArray(16)
                for (i in 0 until 16) {
                    out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
                }
                return out
            }
            val iv = ByteArray(16)
            var seq = sequenceNumber
            for (i in 15 downTo 8) {
                iv[i] = (seq and 0xFFL).toByte()
                seq = seq ushr 8
            }
            return iv
        }

        private fun decryptAes128(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            return cipher.doFinal(data)
        }

        suspend fun resolveLinkSafe(index: Int): ByteArray? {
            val link = allTsLinks.getOrNull(index) ?: return null
            val raw = fetchBytesWithRetry(link.url, retries = 3) ?: return null
            val payload = if (!link.keyUrl.isNullOrBlank()) {
                val key = getAesKey(link.keyUrl) ?: return null
                runCatching {
                    decryptAes128(raw, key, buildIv(link.ivHex, link.sequenceNumber))
                }.onFailure { logError(it) }.getOrNull() ?: return null
            } else {
                raw
            }

            if (index == 0 && !link.initMapUrl.isNullOrBlank()) {
                val initBytes = initCache[link.initMapUrl] ?: fetchBytesWithRetry(link.initMapUrl, retries = 2)?.also {
                    initCache[link.initMapUrl] = it
                }
                if (initBytes != null) {
                    return initBytes + payload
                }
            }
            return payload
        }
    }

    private val RESOLUTION_REGEX = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE)
    private val EXTINF_REGEX = Regex("""#EXTINF:([\d.]+)""")
    private val MEDIA_SEQUENCE_REGEX = Regex("""#EXT-X-MEDIA-SEQUENCE:(\d+)""", RegexOption.IGNORE_CASE)
    private val KEY_METHOD_REGEX = Regex("""METHOD=([^,\s]+)""", RegexOption.IGNORE_CASE)
    private val URI_ATTR_REGEX = Regex("""URI="([^"]+)"""", RegexOption.IGNORE_CASE)
    private val IV_ATTR_REGEX = Regex("""IV=(0x[0-9a-fA-F]+|[0-9a-fA-F]+)""", RegexOption.IGNORE_CASE)

    private fun resolveRelative(baseUrl: String, target: String): String {
        val clean = target.trim()
        if (clean.startsWith("http://", true) || clean.startsWith("https://", true)) return clean
        return runCatching { URI(baseUrl).resolve(clean).toASCIIString() }.getOrDefault(clean)
    }

    suspend fun m3u8Generation(
        m3u8: M3u8Helper.M3u8Stream,
        returnThis: Boolean = true,
    ): List<M3u8Helper.M3u8Stream> {
        val out = mutableListOf<M3u8Helper.M3u8Stream>()
        if (returnThis) out.add(m3u8)

        try {
            val response = app.get(m3u8.streamUrl, headers = m3u8.headers, timeout = 20, verify = false)
            val effectiveBaseUrl = response.url.takeIf { it.isNotBlank() } ?: m3u8.streamUrl
            val text = response.text
            if (!text.contains("#EXT-X-STREAM-INF")) return out

            val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            var i = 0
            while (i < lines.size) {
                val line = lines[i]
                if (line.startsWith("#EXT-X-STREAM-INF")) {
                    val quality = RESOLUTION_REGEX.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    var j = i + 1
                    while (j < lines.size && lines[j].startsWith("#")) j++
                    if (j < lines.size) {
                        val variantUrl = resolveRelative(effectiveBaseUrl, lines[j])
                        out.add(
                            M3u8Helper.M3u8Stream(
                                streamUrl = variantUrl,
                                quality = quality,
                                headers = m3u8.headers
                            )
                        )
                        i = j + 1
                        continue
                    }
                }
                i++
            }
        } catch (t: Throwable) {
            logError(t)
        }
        return out.distinctBy { it.streamUrl }
    }

    suspend fun generateM3u8(
        source: String,
        streamUrl: String,
        referer: String,
        quality: Int? = null,
        headers: Map<String, String> = mapOf(),
        name: String = source,
    ): List<ExtractorLink> {
        val mergedHeaders = LinkedHashMap<String, String>(headers)
        if (referer.isNotBlank() && mergedHeaders.keys.none { it.equals("Referer", true) }) {
            mergedHeaders["Referer"] = referer
        }

        val streams = m3u8Generation(
            M3u8Helper.M3u8Stream(streamUrl = streamUrl, quality = quality, headers = mergedHeaders),
            returnThis = true
        )

        return streams.map { s ->
            newExtractorLink(
                source = source,
                name = if (s.quality != null && s.quality > 0) "$name (${s.quality}p)" else name,
                url = s.streamUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = referer
                this.headers = s.headers
                this.quality = s.quality ?: quality ?: Qualities.Unknown.value
            }
        }
    }

    suspend fun hslLazy(
        m3u8: M3u8Helper.M3u8Stream,
        selectBest: Boolean = false,
        requireAudio: Boolean = false,
    ): HlsLazyResult {
        return try {
            val streams = m3u8Generation(m3u8, returnThis = false)
            val chosen = if (streams.isNotEmpty()) {
                if (selectBest) streams.maxByOrNull { it.quality ?: 0 } ?: m3u8
                else streams.minByOrNull { it.quality ?: Int.MAX_VALUE } ?: m3u8
            } else {
                m3u8
            }

            val response = app.get(chosen.streamUrl, headers = chosen.headers, timeout = 20, verify = false)
            val effectiveBaseUrl = response.url.takeIf { it.isNotBlank() } ?: chosen.streamUrl
            val text = response.text
            val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()

            val tsLinks = mutableListOf<TsLink>()
            var pendingDuration: Double? = null
            var mediaSequence = 0L
            var segmentCounter = 0L
            var currentKeyUrl: String? = null
            var currentIvHex: String? = null
            var currentInitMapUrl: String? = null
            var anyEncrypted = false

            for (line in lines) {
                when {
                    line.startsWith("#EXT-X-MEDIA-SEQUENCE:", ignoreCase = true) -> {
                        mediaSequence = MEDIA_SEQUENCE_REGEX.find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                    }
                    line.startsWith("#EXT-X-KEY:", ignoreCase = true) -> {
                        val method = KEY_METHOD_REGEX.find(line)?.groupValues?.getOrNull(1)?.uppercase()
                        if (method == "NONE") {
                            currentKeyUrl = null
                            currentIvHex = null
                        } else if (method == "AES-128") {
                            val rawUri = URI_ATTR_REGEX.find(line)?.groupValues?.getOrNull(1)
                            currentKeyUrl = rawUri?.let { resolveRelative(effectiveBaseUrl, it) }
                            currentIvHex = IV_ATTR_REGEX.find(line)?.groupValues?.getOrNull(1)
                            if (!currentKeyUrl.isNullOrBlank()) anyEncrypted = true
                        }
                    }
                    line.startsWith("#EXT-X-MAP:", ignoreCase = true) -> {
                        val rawUri = URI_ATTR_REGEX.find(line)?.groupValues?.getOrNull(1)
                        currentInitMapUrl = rawUri?.let { resolveRelative(effectiveBaseUrl, it) }
                    }
                    line.startsWith("#EXTINF:", ignoreCase = true) -> {
                        pendingDuration = EXTINF_REGEX.find(line)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                    }
                    !line.startsWith("#") -> {
                        tsLinks.add(
                            TsLink(
                                url = resolveRelative(effectiveBaseUrl, line),
                                time = pendingDuration,
                                keyUrl = currentKeyUrl,
                                ivHex = currentIvHex,
                                sequenceNumber = mediaSequence + segmentCounter,
                                initMapUrl = currentInitMapUrl,
                            )
                        )
                        segmentCounter++
                        pendingDuration = null
                    }
                }
            }

            HlsLazyResult(
                allTsLinks = tsLinks,
                isEncrypted = anyEncrypted,
                headers = chosen.headers
            )
        } catch (t: Throwable) {
            logError(t)
            HlsLazyResult(headers = m3u8.headers)
        }
    }
}
