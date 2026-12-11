package com.lagradost.cloudstream3.providers

import android.util.Base64
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.collectFormSubmits
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.extractRedirectTarget
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.resolveUrl
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.util.Locale

internal data class AdBypassResult(
    val finalUrl: String,
    val finalHtml: String,
    val refererUrl: String,
    val cookieHeader: String,
    val hopsTraversed: Int
)

internal data class ExtractedDirectSource(
    val url: String,
    val label: String,
    val referer: String,
    val headers: Map<String, String> = emptyMap(),
    val isBackupZipperLink: Boolean = false
)

internal data class StreamBetaParseResult(
    val directSources: List<ExtractedDirectSource>,
    val embedUrls: List<String>,
    val backupDownloadLinks: List<Pair<String, String>>
)

internal data class JuicyCodesResult(
    val streamUrl: String,
    val label: String,
    val referer: String,
    val headers: Map<String, String>,
    val subtitleUrls: List<String>
)

/**
 * Automatic multi-step ad-gate & shortener bypass engine + specialized player decoders
 * for Indian anime/movie portals (RareAnimes / AnimeToonHindi `zipper` 3-step verification gates,
 * `streambeta` Base64 configs, `watchbeta` download pages, JuicyCodes `_juicycodes(...)` embeds,
 * and generic multi-step timer/form safelink gates).
 */
internal object CustomWebAdBypassHelper {

    private val AD_GATE_URL_HINTS = listOf(
        "/zipper/",
        "/watchbeta/",
        "/streambeta/",
        "ad_step=",
        "animetoonhindi.com",
        "raretoonsindia",
        "safelink",
        "wp_safelink",
        "soralink",
        "shortxlinks",
        "gplinks",
        "vplink",
        "arolinks",
        "droplink",
        "linkmake",
        "extralinks",
        "fxlinks",
        "hblinks",
        "ozolinks"
    )

    private val NEXT_HREF_REGEX = Regex(
        """(?:var|let|const)\s+(?:nextHref|nextUrl|finalUrl|targetUrl|redirectUrl|downloadUrl|goUrl)\s*=\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE
    )

    private val STREAMBETA_CONFIG_REGEX = Regex(
        """window\.STREAMBETA_PLAYER_CONFIG\s*=\s*(\{.*?\});""",
        setOf(RegexOption.DOT_MATCHES_ALL)
    )

    private val JUICYCODES_CALL_REGEX = Regex(
        """_juicycodes\s*\((.*?)\)""",
        setOf(RegexOption.DOT_MATCHES_ALL)
    )

    private val JUICYCODES_CONFIG_REGEX = Regex(
        """var\s+config\s*=\s*(\{.*?\});""",
        setOf(RegexOption.DOT_MATCHES_ALL)
    )

    private val JUICY_SYMBOL_MAP = listOf("`", "%", "-", "+", "*", "$", "!", "_", "^", "=")

    fun isMultiStepAdGateUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        return AD_GATE_URL_HINTS.any { lower.contains(it) }
    }

    fun isJuicyCodesEmbedUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        return lower.contains("razorshell.") ||
            lower.contains("argon.") ||
            lower.contains("/embed/")
    }

    /**
     * Returns true for direct video CDN URLs (e.g. Cloudflare Workers / Google CDN / R2 / .mkv)
     * or known cloud hosters (HubCloud / Pixeldrain / GDFlix) where we MUST NOT fetch the body
     * inside the ad-step loop (avoiding downloading a 200MB+ video into RAM!).
     */
    fun isTerminalDirectOrHosterUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        return lower.contains(".workers.dev/") ||
            lower.contains("googleusercontent.com") ||
            lower.contains(".r2.dev/") ||
            lower.contains("r2.cloudflarestorage.com") ||
            lower.contains("pixeldra.in/") ||
            lower.contains("pixeldrain.") ||
            lower.contains("hubcloud") ||
            lower.contains("gdflix") ||
            lower.contains("driveseed") ||
            lower.contains("driveleech") ||
            lower.contains("gofile.io") ||
            lower.contains("buzzheavier") ||
            lower.contains("razorshell.") ||
            CustomWebScraperHelper.DIRECT_STREAM_EXT_REGEX.containsMatchIn(lower)
    }

    private fun unescapeJsUrl(raw: String): String {
        return raw.trim()
            .replace("\\u0026", "&")
            .replace("\\u003d", "=")
            .replace("\\u003D", "=")
            .replace("\\u002F", "/")
            .replace("\\u002f", "/")
            .replace("\\/", "/")
            .replace("&amp;", "&")
    }

    private fun mergeSetCookies(cookieJar: MutableMap<String, String>, headers: Map<String, String>) {
        // CloudStream / OkHttp response headers map joins or returns set-cookie entries
        for ((k, v) in headers) {
            if (k.equals("set-cookie", ignoreCase = true)) {
                val pairs = v.split(Regex(""",(?=\s*[A-Za-z0-9_.-]+=)"""))
                for (entry in pairs) {
                    val nameVal = entry.substringBefore(";").trim()
                    val eqIdx = nameVal.indexOf('=')
                    if (eqIdx > 0) {
                        val name = nameVal.substring(0, eqIdx).trim()
                        val value = nameVal.substring(eqIdx + 1).trim()
                        if (name.isNotBlank()) cookieJar[name] = value
                    }
                }
            }
        }
    }

    private fun buildCookieHeader(cookieJar: Map<String, String>, baseCookie: String): String {
        val merged = LinkedHashMap<String, String>()
        if (baseCookie.isNotBlank()) {
            baseCookie.split(";").forEach { part ->
                val eq = part.indexOf('=')
                if (eq > 0) {
                    merged[part.substring(0, eq).trim()] = part.substring(eq + 1).trim()
                }
            }
        }
        merged.putAll(cookieJar)
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    /**
     * Automatically walks through 2-step / 3-step ad verification pages (e.g. `animetoonhindi.com/zipper/`
     * Step 1 -> Step 2 -> `hubcloud.mov` / `/watchbeta/` / `/streambeta/`) without waiting for client-side
     * countdown timers or showing ad popups. Preserves session cookies and Referer across every hop.
     */
    suspend fun bypassAdSteps(
        startUrl: String,
        initialReferer: String,
        userAgent: String,
        baseCookie: String = "",
        maxSteps: Int = 6
    ): AdBypassResult? {
        val cookieJar = LinkedHashMap<String, String>()
        val visited = HashSet<String>()
        var currentUrl = startUrl
        var currentReferer = initialReferer
        var lastHtml = ""
        var hops = 0

        for (step in 1..maxSteps) {
            if (!visited.add(currentUrl)) break
            // Never download a 200MB+ direct video/worker URL into HTML text!
            if (step > 1 && isTerminalDirectOrHosterUrl(currentUrl)) {
                lastHtml = ""
                break
            }
            val headers = LinkedHashMap<String, String>().apply {
                put("User-Agent", userAgent.ifBlank { USER_AGENT })
                put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                put("Accept-Language", "en-US,en;q=0.9,hi;q=0.8")
                if (currentReferer.isNotBlank()) put("Referer", currentReferer)
                val ck = buildCookieHeader(cookieJar, baseCookie)
                if (ck.isNotBlank()) put("Cookie", ck)
            }

            // Follow HTTP 3xx manually so we always capture intermediate Set-Cookie headers
            val resp = runCatching {
                app.get(currentUrl, headers = headers, allowRedirects = false, timeout = 15)
            }.getOrNull() ?: break

            mergeSetCookies(cookieJar, resp.headers.toMap())

            if (resp.code in 300..399) {
                val loc = resp.headers["Location"] ?: resp.headers["location"]
                val next = resolveUrl(loc, currentUrl)
                if (next != null && next != currentUrl) {
                    currentReferer = currentUrl
                    currentUrl = next
                    hops++
                    continue
                }
            }

            val finalStepUrl = resp.url.ifBlank { currentUrl }
            val html = resp.text
            lastHtml = html
            currentUrl = finalStepUrl

            if (html.isBlank()) break

            // If we already reached streambeta, watchbeta, or a real media hoster (HubCloud/Pixeldrain/etc.), stop stepping!
            val lowerFinal = finalStepUrl.lowercase(Locale.ROOT)
            if (lowerFinal.contains("/streambeta") ||
                lowerFinal.contains("/watchbeta") ||
                lowerFinal.contains("hubcloud") ||
                lowerFinal.contains("pixeldrain") ||
                lowerFinal.contains("gdflix") ||
                lowerFinal.contains("driveseed") ||
                lowerFinal.contains("gofile") ||
                lowerFinal.contains("razorshell") ||
                html.contains("STREAMBETA_PLAYER_CONFIG")
            ) {
                break
            }

            // 1. Check JS `var nextHref = "/zipper/?url=...&ad_step=2"` (or final direct worker / host URL)
            val nextHrefRaw = NEXT_HREF_REGEX.find(html)?.groupValues?.getOrNull(1)
            if (!nextHrefRaw.isNullOrBlank()) {
                val unescaped = unescapeJsUrl(nextHrefRaw)
                val nextUrl = resolveUrl(unescaped, finalStepUrl)
                if (nextUrl != null && nextUrl != finalStepUrl && nextUrl !in visited) {
                    currentReferer = finalStepUrl
                    currentUrl = nextUrl
                    hops++
                    if (isTerminalDirectOrHosterUrl(nextUrl)) {
                        lastHtml = ""
                        break
                    }
                    continue
                }
            }

            val doc = Jsoup.parse(html, finalStepUrl)

            // 2. Check explicit go/continue/verify button anchors with direct href
            val goBtnHref = doc.selectFirst("a#goBtn[href], a#continueBtn[href], a.get-link[href], a#get-link[href], a.btn-continue[href]")
                ?.attr("href")
                ?.let { resolveUrl(unescapeJsUrl(it), finalStepUrl) }
            if (goBtnHref != null && goBtnHref != finalStepUrl && goBtnHref !in visited) {
                currentReferer = finalStepUrl
                currentUrl = goBtnHref
                hops++
                continue
            }

            // 3. Check meta-refresh / JS window.location redirect
            val jsRedir = extractRedirectTarget(doc, finalStepUrl)
            if (jsRedir != null && jsRedir != finalStepUrl && jsRedir !in visited) {
                currentReferer = finalStepUrl
                currentUrl = jsRedir
                hops++
                continue
            }

            // 4. Check hidden verification/safelink <form> auto-submit step
            val forms = collectFormSubmits(doc, finalStepUrl)
            val stepForm = forms.firstOrNull { f ->
                f.fields.isNotEmpty() && (
                    finalStepUrl.contains("zipper", true) ||
                        finalStepUrl.contains("safelink", true) ||
                        finalStepUrl.contains("step", true) ||
                        doc.title().contains("Step ", true) ||
                        doc.title().contains("Verif", true) ||
                        doc.title().contains("Link", true)
                    )
            }
            if (stepForm != null) {
                val formHeaders = LinkedHashMap<String, String>(headers).apply {
                    put("Referer", finalStepUrl)
                    val ck = buildCookieHeader(cookieJar, baseCookie)
                    if (ck.isNotBlank()) put("Cookie", ck)
                }
                val formResp = runCatching {
                    if (stepForm.method.equals("POST", true)) {
                        app.post(stepForm.actionUrl, headers = formHeaders, data = stepForm.fields, allowRedirects = true, timeout = 15)
                    } else {
                        app.get(stepForm.actionUrl, headers = formHeaders, params = stepForm.fields, allowRedirects = true, timeout = 15)
                    }
                }.getOrNull()
                if (formResp != null && formResp.text.isNotBlank()) {
                    mergeSetCookies(cookieJar, formResp.headers.toMap())
                    val newUrl = formResp.url.ifBlank { stepForm.actionUrl }
                    lastHtml = formResp.text
                    currentReferer = finalStepUrl
                    currentUrl = newUrl
                    hops++
                    // Continue loop in case there's another step (Step 2 -> Step 3)
                    val nextInForm = NEXT_HREF_REGEX.find(lastHtml)?.groupValues?.getOrNull(1)
                    if (!nextInForm.isNullOrBlank()) {
                        val resolved = resolveUrl(unescapeJsUrl(nextInForm), newUrl)
                        if (resolved != null && resolved != newUrl) {
                            currentReferer = newUrl
                            currentUrl = resolved
                            hops++
                            continue
                        }
                    }
                    if (newUrl != finalStepUrl) continue
                }
            }

            break
        }

        if (lastHtml.isBlank() && currentUrl == startUrl) return null
        return AdBypassResult(
            finalUrl = currentUrl,
            finalHtml = lastHtml,
            refererUrl = currentReferer,
            cookieHeader = buildCookieHeader(cookieJar, baseCookie),
            hopsTraversed = hops
        )
    }

    /**
     * Parses `window.STREAMBETA_PLAYER_CONFIG` embedded on `animetoonhindi.com/streambeta/?url=...`
     * to extract:
     * 1. Direct instant-play video URLs from `playerSourcesB64` (e.g. `video-downloads.googleusercontent.com`)
     * 2. Multi-quality embed URLs from `mq.embedUrl` (e.g. `https://argon.razorshell.space/embed/...`)
     * 3. Backup direct download links from `downloadSourcesB64`
     */
    fun parseStreamBetaPage(html: String, pageUrl: String, labelHint: String = ""): StreamBetaParseResult {
        val directSources = ArrayList<ExtractedDirectSource>()
        val embedUrls = LinkedHashSet<String>()
        val backupLinks = ArrayList<Pair<String, String>>()

        val match = STREAMBETA_CONFIG_REGEX.find(html) ?: return StreamBetaParseResult(directSources, emptyList(), backupLinks)
        val jsonStr = match.groupValues[1]

        runCatching {
            val cfg = JSONObject(jsonStr)
            val quality = cfg.optString("currentQuality").ifBlank { "" }
            val dubLabel = cfg.optString("currentDubLabel").ifBlank { "" }
            val extraMeta = listOf(quality, dubLabel, labelHint).filter { it.isNotBlank() }.distinct().joinToString(" • ")

            // 1. Decode playerSourcesB64 -> direct instant stream URLs (Google CDN / Vault)
            val playerB64 = cfg.optString("playerSourcesB64")
            if (playerB64.isNotBlank()) {
                val decodedJson = decodeBase64String(playerB64)
                if (decodedJson.startsWith("[")) {
                    val arr = JSONArray(decodedJson)
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val rawUrl = item.optString("url").replace("\\/", "/").trim()
                        if (rawUrl.startsWith("http://", true) || rawUrl.startsWith("https://", true)) {
                            val name = item.optString("name").ifBlank { item.optString("label").ifBlank { "WatchNow" } }
                            val finalLabel = if (extraMeta.isNotBlank()) "$name • $extraMeta" else name
                            directSources.add(
                                ExtractedDirectSource(
                                    url = rawUrl,
                                    label = finalLabel,
                                    referer = pageUrl
                                )
                            )
                        }
                    }
                }
            }

            // 2. Extract multi-quality embedUrl (e.g. https://argon.razorshell.space/embed/...)
            val mqObj = cfg.optJSONObject("mq")
            if (mqObj != null) {
                val mqEmbed = mqObj.optString("embedUrl").replace("\\/", "/").trim()
                if (mqEmbed.startsWith("http://", true) || mqEmbed.startsWith("https://", true)) {
                    embedUrls.add(mqEmbed)
                }
            }

            // 3. Decode downloadSourcesB64 -> backup direct download / zipper links
            val dlB64 = cfg.optString("downloadSourcesB64")
            if (dlB64.isNotBlank()) {
                val decodedJson = decodeBase64String(dlB64)
                if (decodedJson.startsWith("[")) {
                    val arr = JSONArray(decodedJson)
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val rawUrl = item.optString("url").replace("\\/", "/").trim()
                        if (rawUrl.startsWith("http://", true) || rawUrl.startsWith("https://", true)) {
                            val name = item.optString("name").ifBlank { "Download" }
                            backupLinks.add(rawUrl to name)
                        }
                    }
                }
            }
        }

        return StreamBetaParseResult(
            directSources = directSources,
            embedUrls = embedUrls.toList(),
            backupDownloadLinks = backupLinks
        )
    }

    /**
     * Parses `animetoonhindi.com/watchbeta/` download landing pages to extract direct
     * Pixeldrain / HubCloud / Direct MP4-MKV URLs.
     */
    fun extractWatchBetaLinks(html: String, pageUrl: String): List<Pair<String, String>> {
        val out = LinkedHashSet<Pair<String, String>>()
        val doc = Jsoup.parse(html, pageUrl)
        val pixelRegex = Regex("""https?://(?:www\.)?pixeldrain\.(?:com|net|dev|xyz)/u/[A-Za-z0-9_-]+(?:\?[^\s"'<>]*)?""", RegexOption.IGNORE_CASE)

        for (m in pixelRegex.findAll(html.replace("\\/", "/"))) {
            out.add(m.value to "DLBeta Pixeldrain")
        }

        for (a in doc.select("a[href]")) {
            val href = resolveUrl(a.attr("href"), pageUrl) ?: continue
            val lower = href.lowercase(Locale.ROOT)
            if (lower.contains("pixeldrain") || lower.contains("hubcloud") || lower.contains("gofile") ||
                lower.contains("googleusercontent") || lower.contains(".mp4") || lower.contains(".mkv")
            ) {
                val txt = a.text().trim().ifBlank { "DLBeta" }
                out.add(href to txt)
            }
        }
        return out.toList()
    }

    /**
     * Decodes JuicyCodes JWPlayer embeds (e.g. `https://argon.razorshell.space/embed/...`)
     * directly in Kotlin without needing a WebView!
     *
     * Cipher layout verified directly from `argon.razorshell.space/assets/players/jwplayer/player.js`:
     * - `_juicycodes("chunk1"+"chunk2"+...)`
     * - Last 3 chars encode decimal salt digits via `char.code - 100`
     * - Remaining prefix is URL-safe Base64 (`_` -> `+`, `-` -> `/`)
     * - Decoded symbols from `` [` % - + * $ ! _ ^ =] `` map to digits `0..9`
     * - Every 4 digits decode to `((chunk.toInt() % 1000) - salt).toChar()` -> `var config = {...}`
     */
    suspend fun decodeJuicyCodesEmbed(
        embedUrl: String,
        referer: String,
        userAgent: String
    ): JuicyCodesResult? {
        val embedOrigin = runCatching {
            val uri = URI(embedUrl)
            "${uri.scheme}://${uri.host}"
        }.getOrElse { "https://argon.razorshell.space" }

        val headers = mapOf(
            "User-Agent" to userAgent.ifBlank { USER_AGENT },
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9",
            "Referer" to referer.ifBlank { "$embedOrigin/" }
        )

        val resp = runCatching {
            app.get(embedUrl, headers = headers, timeout = 15)
        }.getOrNull() ?: return null

        val html = resp.text
        if (!html.contains("_juicycodes")) return null

        val decodedJs = decodeJuicyCodesFromHtml(html) ?: return null
        val cfgMatch = JUICYCODES_CONFIG_REGEX.find(decodedJs) ?: return null

        return runCatching {
            val cfg = JSONObject(cfgMatch.groupValues[1])
            val title = cfg.optString("title").ifBlank { "MultiQuality" }
            val sourcesAny = cfg.opt("sources")
            var streamUrl: String? = null
            var qualitySummary = ""

            when (sourcesAny) {
                is JSONObject -> {
                    streamUrl = sourcesAny.optString("file").replace("\\/", "/").trim()
                    val labelsObj = sourcesAny.optJSONObject("labels")
                    if (labelsObj != null) {
                        val qs = ArrayList<String>()
                        val keys = labelsObj.keys()
                        while (keys.hasNext()) qs.add(keys.next())
                        if (qs.isNotEmpty()) qualitySummary = qs.joinToString("/") + "p"
                    }
                }
                is JSONArray -> {
                    for (i in 0 until sourcesAny.length()) {
                        val obj = sourcesAny.optJSONObject(i) ?: continue
                        val f = obj.optString("file").replace("\\/", "/").trim()
                        if (f.startsWith("http")) {
                            streamUrl = f
                            break
                        }
                    }
                }
            }

            val validStream = streamUrl?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                ?: return@runCatching null

            val subs = ArrayList<String>()
            val tracks = cfg.optJSONArray("tracks")
            if (tracks != null) {
                for (i in 0 until tracks.length()) {
                    val tr = tracks.optJSONObject(i) ?: continue
                    val kind = tr.optString("kind")
                    if (kind.equals("captions", true) || kind.equals("subtitles", true)) {
                        val f = tr.optString("file").replace("\\/", "/").trim()
                        if (f.startsWith("http")) subs.add(f)
                    }
                }
            }

            val streamHeaders = linkedMapOf(
                "User-Agent" to userAgent.ifBlank { USER_AGENT },
                "Referer" to "$embedOrigin/",
                "Origin" to embedOrigin,
                "Accept" to "*/*"
            )

            val label = if (qualitySummary.isNotBlank()) "MultiQuality HLS ($qualitySummary)" else "MultiQuality HLS"
            JuicyCodesResult(
                streamUrl = validStream,
                label = label,
                referer = "$embedOrigin/",
                headers = streamHeaders,
                subtitleUrls = subs
            )
        }.getOrNull()
    }

    internal fun decodeJuicyCodesFromHtml(html: String): String? {
        val callMatch = JUICYCODES_CALL_REGEX.find(html) ?: return null
        val argExpr = callMatch.groupValues[1]
        val full = Regex(""""([^"]*)"""").findAll(argExpr).joinToString("") { it.groupValues[1] }
        if (full.length < 16) return null

        val saltPart = full.takeLast(3)
        val saltStr = buildString {
            for (ch in saltPart) {
                val d = ch.code - 100
                if (d !in 0..9) return null
                append(d)
            }
        }
        val salt = saltStr.toIntOrNull() ?: return null

        val payloadRaw = full.dropLast(3)
            .replace('_', '+')
            .replace('-', '/')
        val padded = payloadRaw + "=".repeat((4 - payloadRaw.length % 4) % 4)
        val symbolBytes = runCatching {
            String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull() ?: return null

        val digits = StringBuilder(symbolBytes.length)
        for (ch in symbolBytes) {
            val idx = JUICY_SYMBOL_MAP.indexOf(ch.toString())
            if (idx >= 0) digits.append(idx)
        }
        if (digits.length < 12) return null

        val out = StringBuilder(digits.length / 4)
        var i = 0
        while (i + 4 <= digits.length) {
            val num = digits.substring(i, i + 4).toIntOrNull()
            if (num != null) {
                val code = (num % 1000) - salt
                if (code in 1..65535) out.append(code.toChar())
            }
            i += 4
        }
        return out.toString().takeIf { it.isNotBlank() }
    }

    private fun decodeBase64String(raw: String): String {
        return runCatching {
            val normalized = raw.trim().replace('-', '+').replace('_', '/')
            val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
            String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8).trim()
        }.getOrDefault("")
    }
}
