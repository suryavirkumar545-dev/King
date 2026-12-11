@file:Suppress("UNUSED", "DEPRECATION")
@file:OptIn(ExperimentalUuidApi::class)

package com.lagradost.cloudstream3.utils

import com.lagradost.cloudstream3.AudioFile
import com.lagradost.cloudstream3.IDownloadableMinimum
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.extractors.*
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.safeAsync
import com.lagradost.cloudstream3.utils.Coroutines.atomicListOf
import io.ktor.http.Url
import kotlinx.serialization.Serializable
import java.util.UUID
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

val WIDEVINE_DRM_UUID: Uuid = Uuid.parse("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")
val PLAYREADY_DRM_UUID: Uuid = Uuid.parse("9a04f079-9840-4286-ab92-e65be0885f95")
val CLEARKEY_DRM_UUID: Uuid = Uuid.parse("e2719d58-a985-b3c9-781a-b030af78d30e")

val WIDEVINE_UUID: UUID = WIDEVINE_DRM_UUID.toJavaUuid()
val PLAYREADY_UUID: UUID = PLAYREADY_DRM_UUID.toJavaUuid()
val CLEARKEY_UUID: UUID = CLEARKEY_DRM_UUID.toJavaUuid()

enum class Qualities(var value: Int, val defaultPriority: Int) {
    Unknown(400, 1),
    P144(144, 2),
    P240(240, 3),
    P360(360, 4),
    P480(480, 5),
    P720(720, 6),
    P1080(1080, 7),
    P1440(1440, 8),
    P2160(2160, 9);

    companion object {
        fun getStringByInt(qual: Int?): String {
            return when (qual) {
                null, Unknown.value -> ""
                else -> "${qual}p"
            }
        }

        fun getStringByIntFull(quality: Int): String {
            return when (quality) {
                Unknown.value -> "Unknown"
                P2160.value -> "4K"
                else -> "${quality}p"
            }
        }
    }
}

enum class ExtractorLinkType(private val mime: String) {
    VIDEO("video/mp4"),
    M3U8("application/x-mpegURL"),
    DASH("application/dash+xml"),
    TORRENT("application/x-bittorrent"),
    MAGNET("application/x-bittorrent");

    fun getMimeType(): String = mime
}

val INFER_TYPE: ExtractorLinkType = ExtractorLinkType.VIDEO

fun getQualityFromName(qualityName: String?): Int {
    if (qualityName == null) return Qualities.Unknown.value
    val match = Regex("(\\d{3,4})[pP]").find(qualityName)?.groupValues?.getOrNull(1)?.toIntOrNull()
    if (match != null) return match
    val lower = qualityName.lowercase()
    return when {
        lower.contains("4k") || lower.contains("2160") || lower.contains("uhd") -> Qualities.P2160.value
        lower.contains("1440") || lower.contains("2k") || lower.contains("qhd") -> Qualities.P1440.value
        lower.contains("1080") || lower.contains("fullhd") || lower.contains("fhd") -> Qualities.P1080.value
        lower.contains("720") || lower.contains("hd") -> Qualities.P720.value
        lower.contains("480") || lower.contains("sd") -> Qualities.P480.value
        lower.contains("360") -> Qualities.P360.value
        lower.contains("240") -> Qualities.P240.value
        lower.contains("144") -> Qualities.P144.value
        else -> qualityName.filter { it.isDigit() }.toIntOrNull() ?: Qualities.Unknown.value
    }
}

fun httpsify(url: String): String {
    val trimmed = url.trim()
    return when {
        trimmed.startsWith("//") -> "https:$trimmed"
        trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
        else -> trimmed
    }
}

val schemaStripRegex = Regex("""^(https?:)?//(www\.)?""")

fun ExtractorApi.fixUrl(url: String): String {
    if (url.startsWith("http") || url.isEmpty()) return url
    val startsWithNoHttp = url.startsWith("//")
    if (startsWithNoHttp) return "https:$url"
    return if (url.startsWith('/')) {
        mainUrl.trimEnd('/') + url
    } else {
        mainUrl.trimEnd('/') + "/" + url
    }
}

fun getPacked(string: String): String? {
    return Regex("""eval\(function\(p,a,c,k,e,d\).*?\.split\('\|'\).*?\)\)""", RegexOption.DOT_MATCHES_ALL)
        .find(string)?.value
}

fun getAndUnpack(string: String): String {
    val packedText = getPacked(string) ?: return string
    return JsUnpacker(packedText).unpack() ?: string
}

suspend fun getPostForm(requestUrl: String, html: String): String? {
    val op = Regex("""name="op"\s+value="([^"]+)"""").find(html)?.groupValues?.getOrNull(1) ?: return null
    val id = Regex("""name="id"\s+value="([^"]+)"""").find(html)?.groupValues?.getOrNull(1) ?: return null
    val rand = Regex("""name="rand"\s+value="([^"]+)"""").find(html)?.groupValues?.getOrNull(1) ?: ""
    val referer = Regex("""name="referer"\s+value="([^"]+)"""").find(html)?.groupValues?.getOrNull(1) ?: ""
    val methodFree = Regex("""name="method_free"\s+value="([^"]+)"""").find(html)?.groupValues?.getOrNull(1) ?: ""
    val methodPremium = Regex("""name="method_premium"\s+value="([^"]+)"""").find(html)?.groupValues?.getOrNull(1) ?: ""
    return app.post(
        requestUrl,
        data = mapOf(
            "op" to op,
            "id" to id,
            "rand" to rand,
            "referer" to referer,
            "method_free" to methodFree,
            "method_premium" to methodPremium,
        )
    ).text
}

fun Long.toUs(): Long = this * 1000L

@Serializable
open class ExtractorLink(
    open val source: String,
    open val name: String,
    override val url: String,
    override var referer: String = "",
    open var quality: Int = Qualities.Unknown.value,
    override var headers: Map<String, String> = mapOf(),
    open var extractorData: String? = null,
    open var type: ExtractorLinkType = ExtractorLinkType.VIDEO,
    open var audioTracks: List<AudioFile> = emptyList(),
) : IDownloadableMinimum {

    constructor(
        source: String,
        name: String,
        url: String,
        referer: String,
        quality: Int,
        type: ExtractorLinkType,
        headers: Map<String, String> = mapOf(),
        extractorData: String? = null,
    ) : this(source, name, url, referer, quality, headers, extractorData, type, emptyList())

    constructor(
        source: String,
        name: String,
        url: String,
        referer: String,
        quality: Int?,
        type: ExtractorLinkType,
        headers: Map<String, String> = mapOf(),
        extractorData: String? = null,
    ) : this(source, name, url, referer, quality ?: Qualities.Unknown.value, headers, extractorData, type, emptyList())

    constructor(
        source: String,
        name: String,
        url: String,
        referer: String,
        quality: Int,
        isM3u8: Boolean = false,
        headers: Map<String, String> = mapOf(),
        extractorData: String? = null,
        isDash: Boolean = false,
    ) : this(
        source = source,
        name = name,
        url = url,
        referer = referer,
        quality = quality,
        headers = headers,
        extractorData = extractorData,
        type = when {
            isDash -> ExtractorLinkType.DASH
            isM3u8 -> ExtractorLinkType.M3U8
            else -> ExtractorLinkType.VIDEO
        },
        audioTracks = emptyList(),
    )

    val isM3u8: Boolean
        get() = type == ExtractorLinkType.M3U8

    val isDash: Boolean
        get() = type == ExtractorLinkType.DASH

    fun getAllHeaders(): Map<String, String> {
        return if (referer.isBlank()) {
            headers
        } else if (headers.keys.none { it.equals("referer", ignoreCase = true) }) {
            headers + mapOf("referer" to referer)
        } else {
            headers
        }
    }

    suspend fun getVideoSize(timeoutSeconds: Long = 10L): Long? {
        return safeAsync {
            val response = app.head(url, headers = getAllHeaders(), timeout = timeoutSeconds)
            response.headers["Content-Length"]?.toLongOrNull()
        }
    }

    override fun toString(): String {
        return "ExtractorLink(source=$source, name=$name, url=$url, quality=$quality, type=$type)"
    }
}

open class DrmExtractorLink(
    override val source: String,
    override val name: String,
    override val url: String,
    override var referer: String = "",
    override var quality: Int = Qualities.Unknown.value,
    override var type: ExtractorLinkType = ExtractorLinkType.DASH,
    override var headers: Map<String, String> = mapOf(),
    override var extractorData: String? = null,
    open var kid: String? = null,
    open var key: String? = null,
    open var uuid: Uuid = WIDEVINE_DRM_UUID,
    open var kty: String = "oct",
    open var keyRequestParameters: HashMap<String, String> = hashMapOf(),
    open var licenseUrl: String? = null,
) : ExtractorLink(source, name, url, referer, quality, headers, extractorData, type) {
    constructor(
        source: String,
        name: String,
        url: String,
        referer: String,
        quality: Int?,
        type: ExtractorLinkType,
        headers: Map<String, String> = mapOf(),
        extractorData: String? = null,
        kid: String? = null,
        key: String? = null,
        uuid: Uuid = WIDEVINE_DRM_UUID,
        kty: String = "oct",
        keyRequestParameters: HashMap<String, String> = hashMapOf(),
        licenseUrl: String? = null,
    ) : this(
        source, name, url, referer, quality ?: Qualities.Unknown.value,
        type, headers, extractorData, kid, key, uuid, kty, keyRequestParameters, licenseUrl
    )
}

data class PlayListItem(
    val url: String,
    val durationUs: Long,
)

data class ExtractorLinkPlayList(
    override val source: String,
    override val name: String,
    val playlist: List<PlayListItem>,
    override var referer: String = "",
    override var quality: Int = Qualities.Unknown.value,
    override var headers: Map<String, String> = mapOf(),
    override var extractorData: String? = null,
    override var type: ExtractorLinkType = ExtractorLinkType.VIDEO,
    override var audioTracks: List<AudioFile> = emptyList(),
) : ExtractorLink(
    source, name, playlist.firstOrNull()?.url ?: "", referer, quality, headers, extractorData, type, audioTracks
) {
    constructor(
        source: String,
        name: String,
        playlist: List<PlayListItem>,
        referer: String,
        quality: Int,
        isM3u8: Boolean = false,
        headers: Map<String, String> = mapOf(),
        extractorData: String? = null,
    ) : this(
        source, name, playlist, referer, quality, headers, extractorData,
        if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO, emptyList()
    )
}

private fun inferExtractorLinkType(url: String, requestedType: ExtractorLinkType): ExtractorLinkType {
    if (requestedType != INFER_TYPE) return requestedType
    val lower = url.substringBefore('?').lowercase()
    return when {
        lower.endsWith(".m3u8") || lower.contains(".m3u8") -> ExtractorLinkType.M3U8
        lower.endsWith(".mpd") -> ExtractorLinkType.DASH
        url.startsWith("magnet:") -> ExtractorLinkType.MAGNET
        lower.endsWith(".torrent") -> ExtractorLinkType.TORRENT
        else -> ExtractorLinkType.VIDEO
    }
}

suspend fun newExtractorLink(
    source: String,
    name: String,
    url: String,
    type: ExtractorLinkType = INFER_TYPE,
    initializer: suspend ExtractorLink.() -> Unit = {},
): ExtractorLink {
    val resolvedType = inferExtractorLinkType(url, type)
    val link = ExtractorLink(
        source = source,
        name = name,
        url = url,
        type = resolvedType,
    )
    link.initializer()
    return link
}

suspend fun newDrmExtractorLink(
    source: String,
    name: String,
    url: String,
    type: ExtractorLinkType = ExtractorLinkType.DASH,
    uuid: UUID = WIDEVINE_UUID,
    initializer: suspend DrmExtractorLink.() -> Unit = {},
): DrmExtractorLink {
    val link = DrmExtractorLink(
        source = source,
        name = name,
        url = url,
        type = type,
        uuid = uuid.toKotlinUuid(),
    )
    link.initializer()
    return link
}

abstract class ExtractorApi {
    abstract val name: String
    abstract val mainUrl: String
    abstract val requiresReferer: Boolean

    var sourcePlugin: String? = null

    open fun getExtractorUrl(id: String): String = id

    open suspend fun getUrl(
        url: String,
        referer: String? = null,
    ): List<ExtractorLink>? = null

    open suspend fun getUrl(
        url: String,
        referer: String? = null,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        getUrl(url, referer)?.forEach(callback)
    }

    suspend fun getSafeUrl(
        url: String,
        referer: String? = null,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        try {
            getUrl(url, referer, subtitleCallback, callback)
        } catch (e: Exception) {
            logError(e)
        }
    }
}

val extractorApis: AtomicMutableList<ExtractorApi> = atomicListOf(
    Dailymotion(),
    DoodLaExtractor(),
    FileMoon(),
    FilemoonV2(),
    Filesim(),
    GDMirrorbot(),
    Gofile(),
    InternetArchive(),
    JWPlayer(),
    LuluStream(),
    Mediafire(),
    MixDrop(),
    Mp4Upload(),
    OkRuSSL(),
    OkRuHTTP(),
    PixelDrain(),
    StreamSB(),
    StreamTape(),
    VidHidePro(),
    VidStack(),
    GenericM3U8(),
)

fun getExtractorApiFromName(name: String): ExtractorApi {
    return extractorApis.firstOrNull { it.name.equals(name, ignoreCase = true) }
        ?: throw IllegalArgumentException("No extractor found for name: $name")
}

fun requireReferer(name: String): Boolean {
    return extractorApis.firstOrNull { it.name.equals(name, ignoreCase = true) }?.requiresReferer ?: false
}

suspend fun unshortenLinkSafe(url: String): String {
    return try {
        if (ShortLink.isShortLink(url)) ShortLink.unshorten(url) else url
    } catch (_: Exception) {
        url
    }
}

suspend fun loadExtractor(
    url: String,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit,
): Boolean = loadExtractor(url, null, subtitleCallback, callback)

suspend fun loadExtractor(
    url: String,
    referer: String? = null,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit,
): Boolean {
    val cleanUrl = httpsify(unshortenLinkSafe(url))
    val cleanHost = try {
        Url(cleanUrl).host.removePrefix("www.").lowercase()
    } catch (_: Exception) {
        schemaStripRegex.replace(cleanUrl, "").substringBefore('/').lowercase()
    }
    for (extractor in extractorApis) {
        val extractorHost = try {
            Url(extractor.mainUrl).host.removePrefix("www.").lowercase()
        } catch (_: Exception) {
            schemaStripRegex.replace(extractor.mainUrl, "").substringBefore('/').lowercase()
        }
        val wildcardMatch = extractorHost.endsWith(".*") && run {
            val prefix = extractorHost.removeSuffix("*")
            cleanHost.startsWith(prefix) || cleanHost.contains(".$prefix")
        }
        if (extractorHost.isNotEmpty() && (wildcardMatch || cleanHost == extractorHost || cleanHost.endsWith(".$extractorHost") || cleanUrl.startsWith(extractor.mainUrl, ignoreCase = true))) {
            extractor.getSafeUrl(cleanUrl, referer, subtitleCallback, callback)
            return true
        }
    }
    return false
}
