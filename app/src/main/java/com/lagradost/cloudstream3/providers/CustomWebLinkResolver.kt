package com.lagradost.cloudstream3.providers

import android.annotation.SuppressLint
import android.content.Context
import android.net.http.SslError
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.api.getContext
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.extractors.helper.JwPlayerHelper
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.DIRECT_STREAM_EXT_REGEX
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.MEDIA_URL_REGEX
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.SNIFFER_MEDIA_REGEX
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.SNIFFER_SUB_REGEX
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.SUBTITLE_URL_REGEX
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.cleanTitle
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.collectFormSubmits
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.collectOnClickUrls
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.collectWatchAndDownloadButtons
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.extractBase64Urls
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.extractRedirectTarget
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.inferQualityInt
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.isKnownHosterUrl
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.resolveDirectFileHostUrl
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.resolveUrl
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.httpsify
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.delay
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URI
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Deep multi-hop stream & download link resolver for [CustomWebWebsiteProvider].
 * Handles:
 * 1. Direct stream extensions & HTTP HEAD media probing (catches extensionless CDN/download links safely)
 * 2. TLD-agnostic cloud hosters (HubCloud, GDFlix, VCloud, DriveSeed/DriveLeech, Pixeldrain, GoFile,
 *    BuzzHeavier, MediaFire) + CloudStream built-in extractors
 * 3. Recursive up-to-3-hop watch/download/mirror page & POST form crawling
 * 4. Packed JS, JWPlayer, JSON stream configs, Base64 URLs, DooPlay/ToroPlay AJAX players
 * 5. Enhanced headless WebView stream sniffer with autoplay unlocked + mixed content + DOM/iframe sniffing
 */
internal class CustomWebLinkResolver(
    private val siteName: String,
    private val originUrl: String,
    private val userAgent: String,
    private val customCookie: String,
    private val cfKiller: CloudflareKiller
) {

    private fun headersFor(referer: String = "$originUrl/"): Map<String, String> = buildMap {
        put("User-Agent", userAgent.ifBlank { USER_AGENT })
        put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        put("Accept-Language", "en-US,en;q=0.9,hi;q=0.8")
        put("Referer", referer)
        if (customCookie.isNotBlank()) put("Cookie", customCookie)
    }

    private fun baseOriginOf(url: String): String = runCatching {
        val uri = URI(url)
        val port = if (uri.port != -1 && uri.port != 80 && uri.port != 443) ":${uri.port}" else ""
        "${uri.scheme}://${uri.host}$port"
    }.getOrElse { originUrl }

    private suspend fun fetchHtmlSafely(
        url: String,
        referer: String = "$originUrl/",
        emittedUrls: MutableSet<String>,
        labelHint: String,
        callback: (ExtractorLink) -> Unit
    ): Pair<Document?, Boolean> {
        val headers = headersFor(referer)

        // Probe HEAD first for links that look like direct CDN / download / redirect endpoints
        // so we NEVER accidentally download a 2GB video body into Jsoup text!
        if (shouldProbeHeadFirst(url)) {
            val headProbe = probeMediaUrl(url, referer, labelHint, emittedUrls, callback)
            if (headProbe.emittedMedia) return null to true
            if (headProbe.redirectLocation != null && headProbe.redirectLocation != url) {
                val redir = headProbe.redirectLocation
                if (DIRECT_STREAM_EXT_REGEX.containsMatchIn(redir.lowercase(Locale.ROOT))) {
                    val ok = emitStream(redir, referer, headers, labelHint.ifBlank { "$siteName Direct" }, emittedUrls, callback)
                    if (ok) return null to true
                }
            }
        }

        val resp = runCatching {
            app.get(url, headers = headers, timeout = 10)
        }.getOrNull()

        if (resp != null) {
            val contentType = resp.headers["Content-Type"].orEmpty().lowercase(Locale.ROOT)
            val contentDisp = resp.headers["Content-Disposition"].orEmpty().lowercase(Locale.ROOT)
            val finalUrl = resp.url.ifBlank { url }
            if (isBinaryMediaHeaders(contentType, contentDisp, finalUrl)) {
                val ok = emitStream(finalUrl, referer, headers, labelHint.ifBlank { "$siteName Direct" }, emittedUrls, callback)
                return null to ok
            }
            val text = resp.text
            val looksBlocked = resp.code in listOf(403, 503, 429) ||
                text.contains("Just a moment...", ignoreCase = true) ||
                text.contains("cf-browser-verification", ignoreCase = true)
            if (!looksBlocked && text.isNotBlank()) {
                return Jsoup.parse(text, finalUrl) to false
            }
        }

        // Cloudflare bypass retry
        val cfResp = runCatching {
            app.get(url, headers = headers, interceptor = cfKiller, timeout = 22)
        }.getOrNull()
        val cfText = cfResp?.text.orEmpty()
        if (cfText.isNotBlank() && !cfText.contains("Just a moment...", ignoreCase = true)) {
            return Jsoup.parse(cfText, cfResp?.url?.ifBlank { url } ?: url) to false
        }

        val fallbackText = resp?.text.orEmpty()
        return if (fallbackText.isNotBlank()) Jsoup.parse(fallbackText, resp?.url ?: url) to false else null to false
    }

    private fun shouldProbeHeadFirst(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        return lower.contains("/api/file/") ||
            lower.contains("googleusercontent.com") ||
            lower.contains("videoplayback") ||
            lower.contains("r2.dev") ||
            lower.contains("workers.dev") ||
            lower.contains("b-cdn.net") ||
            lower.contains("fsl") ||
            lower.contains("download=") ||
            lower.contains("dl=1") ||
            lower.contains("hubcdn") ||
            lower.contains("fastcdn") ||
            lower.contains("/cdn/") ||
            lower.contains("/stream/") ||
            lower.contains("/getfile") ||
            lower.contains("/dl/")
    }

    private fun isBinaryMediaHeaders(contentType: String, contentDisp: String, url: String): Boolean {
        if (contentType.startsWith("video/") ||
            contentType.contains("mpegurl") ||
            contentType.contains("dash+xml")
        ) return true
        if (contentType.contains("octet-stream") || contentType.contains("force-download")) {
            if (contentDisp.contains(".mp4") || contentDisp.contains(".mkv") ||
                contentDisp.contains(".webm") || contentDisp.contains(".avi") ||
                contentDisp.contains(".mov") || DIRECT_STREAM_EXT_REGEX.containsMatchIn(url.lowercase(Locale.ROOT))
            ) return true
            return true
        }
        return false
    }

    private data class HeadProbeResult(
        val emittedMedia: Boolean,
        val redirectLocation: String?
    )

    private suspend fun probeMediaUrl(
        url: String,
        referer: String,
        labelHint: String,
        emittedUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): HeadProbeResult {
        val headers = headersFor(referer)
        val resp = runCatching {
            app.head(url, headers = headers, timeout = 10, allowRedirects = false)
        }.getOrNull() ?: return HeadProbeResult(false, null)

        val location = resolveUrl(resp.headers["Location"] ?: resp.headers["location"], url)
        val contentType = resp.headers["Content-Type"].orEmpty().lowercase(Locale.ROOT)
        val contentDisp = resp.headers["Content-Disposition"].orEmpty().lowercase(Locale.ROOT)
        val contentLength = resp.headers["Content-Length"]?.toLongOrNull() ?: 0L

        if (isBinaryMediaHeaders(contentType, contentDisp, url) || contentLength >= 8_000_000L) {
            val ok = emitStream(url, referer, headers, labelHint.ifBlank { "$siteName Direct" }, emittedUrls, callback)
            return HeadProbeResult(ok, location)
        }
        if (location != null && DIRECT_STREAM_EXT_REGEX.containsMatchIn(location.lowercase(Locale.ROOT))) {
            val ok = emitStream(location, referer, headers, labelHint.ifBlank { "$siteName Direct" }, emittedUrls, callback)
            return HeadProbeResult(ok, location)
        }
        return HeadProbeResult(false, location)
    }

    suspend fun emitStream(
        rawUrl: String,
        refererUrl: String,
        headers: Map<String, String>,
        label: String,
        emittedUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val cleanUrl = httpsify(rawUrl.trim().replace("\\/", "/").replace("&amp;", "&"))
        if (!cleanUrl.startsWith("http://", true) && !cleanUrl.startsWith("https://", true)) return false
        val lower = cleanUrl.lowercase(Locale.ROOT)
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") ||
            lower.endsWith(".webp") || lower.endsWith(".gif") || lower.endsWith(".svg") ||
            lower.endsWith(".css") || lower.endsWith(".js") || lower.endsWith(".ico") ||
            lower.endsWith(".woff") || lower.endsWith(".woff2") || lower.endsWith(".ttf") ||
            lower.contains("google-analytics") || lower.contains("doubleclick.net") ||
            lower.contains("googlesyndication") || lower.contains("googletagmanager")
        ) return false

        if (!emittedUrls.add(cleanUrl)) return false

        val mergedHeaders = LinkedHashMap<String, String>().apply {
            put("User-Agent", headers["User-Agent"] ?: userAgent.ifBlank { USER_AGENT })
            if (customCookie.isNotBlank()) put("Cookie", customCookie)
            headers.forEach { (k, v) ->
                if (!k.equals("Host", true) && !k.equals("Content-Length", true) && !k.equals("Range", true)) {
                    put(k, v)
                }
            }
        }

        val isHls = lower.contains(".m3u8") || lower.contains("m3u8") ||
            lower.contains("master.txt") || lower.contains("playlist.txt") ||
            lower.contains("/hls/")
        val isDash = lower.contains(".mpd")
        val inferredQuality = inferQualityInt(label, cleanUrl)

        if (isHls) {
            val generated = runCatching {
                M3u8Helper.generateM3u8(
                    source = siteName,
                    streamUrl = cleanUrl,
                    referer = refererUrl,
                    headers = mergedHeaders,
                    name = label
                )
            }.getOrDefault(emptyList())

            if (generated.isNotEmpty()) {
                generated.forEach(callback)
                return true
            }

            callback.invoke(
                newExtractorLink(
                    source = siteName,
                    name = label,
                    url = cleanUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = refererUrl
                    this.headers = mergedHeaders
                    this.quality = inferredQuality
                }
            )
            return true
        }

        val linkType = if (isDash) ExtractorLinkType.DASH else ExtractorLinkType.VIDEO
        callback.invoke(
            newExtractorLink(
                source = siteName,
                name = label,
                url = cleanUrl,
                type = linkType
            ) {
                this.referer = refererUrl
                this.headers = mergedHeaders
                this.quality = inferredQuality
            }
        )
        return true
    }

    /**
     * Main entry point called by [CustomWebWebsiteProvider.loadLinks].
     * Supports both single URLs and encoded multi-mirror episode lists (`cs_multi_v1::...`).
     */
    suspend fun resolveAllLinks(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val emittedUrls = Collections.synchronizedSet(HashSet<String>())
        val emittedSubs = Collections.synchronizedSet(HashSet<String>())
        val visitedPages = Collections.synchronizedSet(HashSet<String>())
        val discoveredEmbeds = Collections.synchronizedSet(LinkedHashSet<String>())
        var foundAny = false

        // Multi-mirror episode payload (e.g. RareAnimes episode row with WatchNow + DLBeta + HubCloud + WatchMultQuality)
        val multiMirrors = CustomWebScraperHelper.decodeMultiMirrorData(data)
        if (multiMirrors != null) {
            val deadlineMs = System.currentTimeMillis() + 18_000L
            for ((mirrorUrl, mirrorLabel) in multiMirrors.take(8)) {
                if (emittedUrls.size >= 8 || System.currentTimeMillis() > deadlineMs) break
                if (resolveHosterOrDirect(mirrorUrl, "$originUrl/", mirrorLabel, emittedUrls, subtitleCallback, callback)) {
                    foundAny = true
                }
            }
            if (!foundAny) {
                for ((mirrorUrl, mirrorLabel) in multiMirrors.take(3)) {
                    if (System.currentTimeMillis() > deadlineMs) break
                    if (crawlPageRecursive(
                            url = mirrorUrl,
                            referer = "$originUrl/",
                            labelHint = mirrorLabel,
                            depth = 0,
                            maxDepth = 3,
                            deadlineMs = deadlineMs,
                            visitedPages = visitedPages,
                            discoveredEmbeds = discoveredEmbeds,
                            emittedUrls = emittedUrls,
                            emittedSubs = emittedSubs,
                            subtitleCallback = subtitleCallback,
                            callback = callback
                        )
                    ) {
                        foundAny = true
                    }
                }
            }
            if (!foundAny) {
                val fallbackUrl = multiMirrors.first().first
                if (sniffStreamsWithWebView(fallbackUrl, "$originUrl/", emittedUrls, emittedSubs, subtitleCallback, callback)) {
                    foundAny = true
                }
            }
            return foundAny
        }

        // Stage 1: Direct URL / multi-step ad-gate bypass / known hoster fast-path
        if (resolveHosterOrDirect(data, "$originUrl/", "", emittedUrls, subtitleCallback, callback)) {
            if (DIRECT_STREAM_EXT_REGEX.containsMatchIn(data.lowercase(Locale.ROOT))) return true
            foundAny = true
        }

        // Stage 2: Deep recursive crawl (time-boxed to 16s so WebView sniffer always runs promptly)
        val crawlDeadlineMs = System.currentTimeMillis() + 16_000L
        if (!foundAny || emittedUrls.size < 3) {
            if (crawlPageRecursive(
                    url = data,
                    referer = "$originUrl/",
                    labelHint = "",
                    depth = 0,
                    maxDepth = 3,
                    deadlineMs = crawlDeadlineMs,
                    visitedPages = visitedPages,
                    discoveredEmbeds = discoveredEmbeds,
                    emittedUrls = emittedUrls,
                    emittedSubs = emittedSubs,
                    subtitleCallback = subtitleCallback,
                    callback = callback
                )
            ) {
                foundAny = true
            }
        }

        // Stage 3: Enhanced Headless WebView Stream Sniffer (handles SPA/AJAX/obfuscated JS players)
        if (!foundAny) {
            val targets = buildList {
                discoveredEmbeds.take(3).forEach { add(it to data) }
                add(data to "$originUrl/")
            }
            for ((targetUrl, targetRef) in targets) {
                val sniffed = sniffStreamsWithWebView(
                    targetUrl = targetUrl,
                    referer = targetRef,
                    emittedUrls = emittedUrls,
                    emittedSubs = emittedSubs,
                    subtitleCallback = subtitleCallback,
                    callback = callback
                )
                if (sniffed) {
                    foundAny = true
                    break
                }
            }
        }

        return foundAny
    }

    private suspend fun crawlPageRecursive(
        url: String,
        referer: String,
        labelHint: String,
        depth: Int,
        maxDepth: Int,
        deadlineMs: Long,
        visitedPages: MutableSet<String>,
        discoveredEmbeds: MutableSet<String>,
        emittedUrls: MutableSet<String>,
        emittedSubs: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (depth > maxDepth) return false
        if (depth > 0 && System.currentTimeMillis() > deadlineMs) return false
        if (!visitedPages.add(url)) return false
        if (emittedUrls.size >= 14) return true

        // First try TLD-agnostic built-in hosters & CloudStream extractors before generic HTML scraping
        if (depth > 0 || isKnownHosterUrl(url)) {
            if (resolveHosterOrDirect(url, referer, labelHint, emittedUrls, subtitleCallback, callback)) {
                return true
            }
        }

        val (doc, emittedFromProbe) = fetchHtmlSafely(url, referer, emittedUrls, labelHint, callback)
        if (emittedFromProbe) return true
        if (doc == null) return false

        val pageUrl = doc.location().ifBlank { url }
        visitedPages.add(pageUrl)
        var found = false

        // Scan direct streams, subtitles, scripts, JWPlayer, Base64, DooPlay/ToroPlay AJAX, iframes
        val scan = scanDocument(doc, pageUrl, referer, labelHint, emittedUrls, emittedSubs, subtitleCallback, callback)
        if (scan.foundDirect) found = true
        discoveredEmbeds.addAll(scan.embedUrls)

        // Follow client-side redirect if present (meta refresh / window.location / var url = "...")
        scan.redirectUrl?.let { redir ->
            if (redir !in visitedPages && emittedUrls.size < 14 && System.currentTimeMillis() < deadlineMs) {
                if (crawlPageRecursive(
                        url = redir,
                        referer = pageUrl,
                        labelHint = labelHint,
                        depth = depth + 1,
                        maxDepth = maxDepth,
                        deadlineMs = deadlineMs,
                        visitedPages = visitedPages,
                        discoveredEmbeds = discoveredEmbeds,
                        emittedUrls = emittedUrls,
                        emittedSubs = emittedSubs,
                        subtitleCallback = subtitleCallback,
                        callback = callback
                    )
                ) {
                    found = true
                }
            }
        }

        // Process iframes & embed URLs
        val embedBudget = if (depth == 0) 6 else 3
        for (embedUrl in scan.embedUrls.take(embedBudget)) {
            if (emittedUrls.size >= 14 || System.currentTimeMillis() > deadlineMs) break
            if (resolveHosterOrDirect(embedUrl, pageUrl, labelHint, emittedUrls, subtitleCallback, callback)) {
                found = true
                continue
            }
            if (depth < maxDepth && embedUrl !in visitedPages) {
                if (crawlPageRecursive(
                        url = embedUrl,
                        referer = pageUrl,
                        labelHint = labelHint,
                        depth = depth + 1,
                        maxDepth = maxDepth,
                        deadlineMs = deadlineMs,
                        visitedPages = visitedPages,
                        discoveredEmbeds = discoveredEmbeds,
                        emittedUrls = emittedUrls,
                        emittedSubs = emittedSubs,
                        subtitleCallback = subtitleCallback,
                        callback = callback
                    )
                ) {
                    found = true
                }
            }
        }

        // Process Watch / Download / Hoster / Quality buttons
        val hosterBudget = if (depth == 0) 8 else 5
        for (btn in scan.buttonLinks.filter { it.isKnownHoster }.take(hosterBudget)) {
            if (emittedUrls.size >= 14 || System.currentTimeMillis() > deadlineMs) break
            val btnLabel = btn.label.ifBlank { labelHint }
            if (resolveHosterOrDirect(btn.url, pageUrl, btnLabel, emittedUrls, subtitleCallback, callback)) {
                found = true
            } else if (depth < maxDepth && btn.url !in visitedPages) {
                if (crawlPageRecursive(
                        url = btn.url,
                        referer = pageUrl,
                        labelHint = btnLabel,
                        depth = depth + 1,
                        maxDepth = maxDepth,
                        deadlineMs = deadlineMs,
                        visitedPages = visitedPages,
                        discoveredEmbeds = discoveredEmbeds,
                        emittedUrls = emittedUrls,
                        emittedSubs = emittedSubs,
                        subtitleCallback = subtitleCallback,
                        callback = callback
                    )
                ) {
                    found = true
                }
            }
        }

        // Process intermediate Watch / Download landing pages (e.g. "Download 720p", "Watch Online", "Server 1")
        if (depth < maxDepth && emittedUrls.size < 10 && System.currentTimeMillis() < deadlineMs) {
            val hopBudget = if (depth == 0) 5 else 3
            for (btn in scan.buttonLinks.filter { it.isIntermediatePage && it.url !in visitedPages }.take(hopBudget)) {
                if (emittedUrls.size >= 14 || System.currentTimeMillis() > deadlineMs) break
                val btnLabel = btn.label.ifBlank { labelHint }
                if (crawlPageRecursive(
                        url = btn.url,
                        referer = pageUrl,
                        labelHint = btnLabel,
                        depth = depth + 1,
                        maxDepth = maxDepth,
                        deadlineMs = deadlineMs,
                        visitedPages = visitedPages,
                        discoveredEmbeds = discoveredEmbeds,
                        emittedUrls = emittedUrls,
                        emittedSubs = emittedSubs,
                        subtitleCallback = subtitleCallback,
                        callback = callback
                    )
                ) {
                    found = true
                }
            }
        }

        // Process onclick URLs
        if (depth < maxDepth && !found && System.currentTimeMillis() < deadlineMs) {
            for (clickUrl in scan.onClickUrls.take(3)) {
                if (emittedUrls.size >= 14 || System.currentTimeMillis() > deadlineMs) break
                if (resolveHosterOrDirect(clickUrl, pageUrl, labelHint, emittedUrls, subtitleCallback, callback)) {
                    found = true
                } else if (clickUrl !in visitedPages) {
                    if (crawlPageRecursive(
                            url = clickUrl,
                            referer = pageUrl,
                            labelHint = labelHint,
                            depth = depth + 1,
                            maxDepth = maxDepth,
                            deadlineMs = deadlineMs,
                            visitedPages = visitedPages,
                            discoveredEmbeds = discoveredEmbeds,
                            emittedUrls = emittedUrls,
                            emittedSubs = emittedSubs,
                            subtitleCallback = subtitleCallback,
                            callback = callback
                        )
                    ) {
                        found = true
                    }
                }
            }
        }

        // Process hidden POST/GET download/continue forms (common in shorteners & link-lockers)
        if (depth < maxDepth && !found) {
            for (form in scan.forms.take(2)) {
                val formResp = runCatching {
                    if (form.method.equals("POST", true)) {
                        app.post(form.actionUrl, headers = headersFor(pageUrl), data = form.fields, timeout = 14)
                    } else {
                        app.get(form.actionUrl, headers = headersFor(pageUrl), params = form.fields, timeout = 14)
                    }
                }.getOrNull() ?: continue
                val formLoc = formResp.url.ifBlank { form.actionUrl }
                val contentType = formResp.headers["Content-Type"].orEmpty().lowercase(Locale.ROOT)
                if (isBinaryMediaHeaders(contentType, formResp.headers["Content-Disposition"].orEmpty().lowercase(Locale.ROOT), formLoc)) {
                    if (emitStream(formLoc, pageUrl, headersFor(pageUrl), labelHint.ifBlank { "$siteName Direct" }, emittedUrls, callback)) {
                        found = true
                    }
                } else if (formResp.text.isNotBlank()) {
                    val formDoc = Jsoup.parse(formResp.text, formLoc)
                    val formScan = scanDocument(formDoc, formLoc, pageUrl, labelHint, emittedUrls, emittedSubs, subtitleCallback, callback)
                    if (formScan.foundDirect) found = true
                    for (u in formScan.embedUrls.take(4)) {
                        discoveredEmbeds.add(u)
                        if (resolveHosterOrDirect(u, formLoc, labelHint, emittedUrls, subtitleCallback, callback)) found = true
                    }
                    for (b in formScan.buttonLinks.take(5)) {
                        if (resolveHosterOrDirect(b.url, formLoc, b.label.ifBlank { labelHint }, emittedUrls, subtitleCallback, callback)) {
                            found = true
                        }
                    }
                }
            }
        }

        return found
    }

    private data class DocumentScanResult(
        val foundDirect: Boolean,
        val embedUrls: List<String>,
        val buttonLinks: List<DiscoveredButtonLink>,
        val onClickUrls: List<String>,
        val forms: List<DiscoveredFormSubmit>,
        val redirectUrl: String?
    )

    private suspend fun scanDocument(
        doc: Document,
        pageUrl: String,
        refererUrl: String,
        labelHint: String,
        emittedUrls: MutableSet<String>,
        emittedSubs: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): DocumentScanResult {
        var found = false
        val embedUrls = LinkedHashSet<String>()
        val headers = headersFor(refererUrl)

        // 1. Subtitles from <track>
        doc.select("track[src]").forEach { track ->
            val subUrl = resolveUrl(track.attr("src"), pageUrl) ?: return@forEach
            if (emittedSubs.add(subUrl)) {
                val langLabel = track.attr("label").ifBlank { track.attr("srclang").ifBlank { "Subtitles" } }
                subtitleCallback.invoke(newSubtitleFile(langLabel, subUrl))
            }
        }

        // 2. Direct <video> and <source>
        doc.select("video[src], video source[src], source[src], video[data-src], source[data-src]").forEach { el ->
            val src = resolveUrl(el.attr("src").ifBlank { el.attr("data-src") }, pageUrl) ?: return@forEach
            val qLabel = el.attr("label").ifBlank { el.attr("size") }
            val label = buildLabel(siteName, qLabel.ifBlank { labelHint }, "Direct")
            if (emitStream(src, pageUrl, headers, label, emittedUrls, callback)) found = true
        }

        // 3. Direct media <a href>
        doc.select("a[href]").forEach { a ->
            val href = resolveUrl(a.attr("href"), pageUrl) ?: return@forEach
            val lower = href.lowercase(Locale.ROOT)
            if (DIRECT_STREAM_EXT_REGEX.containsMatchIn(lower) ||
                lower.contains("videoplayback") ||
                lower.contains("googleusercontent.com") ||
                lower.contains("/api/file/")
            ) {
                val btnText = cleanTitle(a.text()).take(32)
                val label = buildLabel(siteName, btnText.ifBlank { labelHint }, "Direct")
                if (emitStream(href, pageUrl, headers, label, emittedUrls, callback)) found = true
            }
        }

        // 4. Scripts (raw + unpacked p,a,c,k,e,d + JWPlayer + JSON configs + Base64)
        val rawHtml = doc.html()
        val unpackedChunks = StringBuilder()
        doc.select("script").forEach { script ->
            val scriptData = script.data()
            if (scriptData.contains("eval(function(p,a,c,k,e,")) {
                runCatching { getAndUnpack(scriptData) }.getOrNull()?.let { unpacked ->
                    unpackedChunks.append('\n').append(unpacked)
                }
            }
        }
        val combinedText = rawHtml + "\n" + unpackedChunks.toString()

        if (JwPlayerHelper.canParseJwScript(combinedText)) {
            val jwFound = runCatching {
                JwPlayerHelper.extractStreamLinks(
                    script = combinedText,
                    name = siteName,
                    mainUrl = pageUrl,
                    callback = { link ->
                        if (emittedUrls.add(link.url)) {
                            found = true
                            callback(link)
                        }
                    },
                    subtitleCallback = { sub ->
                        if (emittedSubs.add(sub.url)) subtitleCallback(sub)
                    },
                    headers = headers
                )
            }.getOrDefault(false)
            if (jwFound) found = true
        }

        val unescaped = combinedText.replace("\\/", "/").replace("&amp;", "&")
        MEDIA_URL_REGEX.findAll(unescaped).forEach { m ->
            val candidate = m.value.trimEnd('"', '\'', '\\', ')', ',', ' ', ';', '}')
            if (emitStream(candidate, pageUrl, headers, buildLabel(siteName, labelHint, "Stream"), emittedUrls, callback)) {
                found = true
            }
        }
        // Also catch JSON player fields like "file":"https://.../master.txt" or "hls":"https://..."
        JSON_STREAM_FIELD_REGEX.findAll(unescaped).forEach { m ->
            val candidate = m.groupValues[1].trim()
            val lower = candidate.lowercase(Locale.ROOT)
            if (lower.contains("m3u8") || lower.contains("mp4") || lower.contains("mkv") ||
                lower.contains("master") || lower.contains("playlist") || lower.contains("hls") ||
                lower.contains("stream") || lower.contains("video")
            ) {
                if (emitStream(candidate, pageUrl, headers, buildLabel(siteName, labelHint, "Player"), emittedUrls, callback)) {
                    found = true
                }
            }
        }

        SUBTITLE_URL_REGEX.findAll(unescaped).forEach { m ->
            val subUrl = m.value.trimEnd('"', '\'', '\\', ')', ',', ' ')
            if (emittedSubs.add(subUrl)) {
                subtitleCallback.invoke(newSubtitleFile("Subtitles", subUrl))
            }
        }

        for (decoded in extractBase64Urls(combinedText).take(12)) {
            if (DIRECT_STREAM_EXT_REGEX.containsMatchIn(decoded.lowercase(Locale.ROOT))) {
                if (emitStream(decoded, pageUrl, headers, buildLabel(siteName, labelHint, "Direct"), emittedUrls, callback)) {
                    found = true
                }
            } else {
                embedUrls.add(decoded)
            }
        }

        // 5. Iframes & player embed attributes
        doc.select(
            "iframe[src], iframe[data-src], iframe[data-lazy-src], iframe[data-litespeed-src], " +
                "[data-embed], [data-video], [data-player-src], [data-iframe], [data-link], [data-stream], [data-url]"
        ).forEach { el ->
            val cands = listOf(
                el.attr("src"), el.attr("data-src"), el.attr("data-lazy-src"),
                el.attr("data-litespeed-src"), el.attr("data-embed"), el.attr("data-video"),
                el.attr("data-player-src"), el.attr("data-iframe"), el.attr("data-link"),
                el.attr("data-stream"), el.attr("data-url")
            )
            for (cand in cands) {
                val resolved = resolveUrl(cand, pageUrl) ?: continue
                val lower = resolved.lowercase(Locale.ROOT)
                if (lower.contains("googletagmanager") || lower.contains("facebook.com/plugins") ||
                    lower.contains("disqus.com") || lower.contains("recaptcha") ||
                    lower.contains("doubleclick") || lower.contains("adservice") ||
                    (lower.contains("youtube.com/embed") && doc.select("iframe").size > 1)
                ) continue
                embedUrls.add(resolved)
            }
        }

        // 6. WordPress DooPlay AJAX players
        val dooOptions = doc.select("li.dooplay_player_option[data-post][data-nume][data-type]")
        if (dooOptions.isNotEmpty()) {
            val ajaxUrl = "${baseOriginOf(pageUrl)}/wp-admin/admin-ajax.php"
            for (opt in dooOptions.take(6)) {
                val post = opt.attr("data-post")
                val nume = opt.attr("data-nume")
                val type = opt.attr("data-type")
                if (post.isBlank() || nume.isBlank() || type.isBlank()) continue
                val ajaxResp = runCatching {
                    app.post(
                        ajaxUrl,
                        headers = headersFor(pageUrl),
                        data = mapOf("action" to "doo_player_ajax", "post" to post, "nume" to nume, "type" to type),
                        timeout = 12
                    ).text
                }.getOrNull() ?: continue
                val iframeInJson = Regex("""https?:\\?/\\?/[^"'\\<>\s]+""")
                    .find(ajaxResp.replace("\\/", "/"))?.value
                resolveUrl(iframeInJson, pageUrl)?.let { embedUrls.add(it) }
            }
        }

        // 7. ToroPlay / Torofilm trembed links
        doc.select("[data-tplayernv], a[href*=trembed=], iframe[src*=trembed=]").forEach { el ->
            val href = el.attr("href").ifBlank { el.attr("src") }
            resolveUrl(href, pageUrl)?.let { embedUrls.add(it) }
        }

        val buttonLinks = collectWatchAndDownloadButtons(doc, pageUrl, originUrl)
        val onClickUrls = collectOnClickUrls(doc, pageUrl)
        val forms = collectFormSubmits(doc, pageUrl)
        val redirectUrl = extractRedirectTarget(doc, pageUrl)

        return DocumentScanResult(
            foundDirect = found,
            embedUrls = embedUrls.toList(),
            buttonLinks = buttonLinks,
            onClickUrls = onClickUrls,
            forms = forms,
            redirectUrl = redirectUrl
        )
    }

    /**
     * TLD-agnostic cloud hoster resolvers + CloudStream built-in extractors.
     * Fixes CloudStream's wildcard `hubcloud.*` mismatch and directly resolves the most popular
     * Indian & global movie cloud hosters!
     */
    private suspend fun resolveHosterOrDirect(
        targetUrl: String,
        refererUrl: String,
        labelHint: String,
        emittedUrls: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val lower = targetUrl.lowercase(Locale.ROOT)

        // 0. Automatic 2/3-step ad-gate & shortener bypass (e.g. RareAnimes / animetoonhindi.com/zipper/)
        if (CustomWebAdBypassHelper.isMultiStepAdGateUrl(targetUrl)) {
            if (resolveMultiStepAdGate(targetUrl, refererUrl, labelHint, emittedUrls, subtitleCallback, callback)) {
                return true
            }
        }

        // 0b. JuicyCodes JWPlayer embeds (e.g. argon.razorshell.space/embed/...)
        if (CustomWebAdBypassHelper.isJuicyCodesEmbedUrl(targetUrl) && lower.contains("razorshell")) {
            if (resolveJuicyCodesEmbed(targetUrl, refererUrl, labelHint, emittedUrls, subtitleCallback, callback)) {
                return true
            }
        }

        // 1. Direct file host fast-paths (Pixeldrain any TLD, Dropbox)
        resolveDirectFileHostUrl(targetUrl)?.let { (directUrl, hostLabel) ->
            if (emitStream(directUrl, refererUrl, headersFor(refererUrl), buildLabel(hostLabel, labelHint, ""), emittedUrls, callback)) {
                return true
            }
        }

        // 2. Direct stream extension or direct video CDN (Cloudflare Workers / Google CDN / R2)
        if (DIRECT_STREAM_EXT_REGEX.containsMatchIn(lower) ||
            lower.contains(".workers.dev/") ||
            lower.contains("googleusercontent.com") ||
            lower.contains(".r2.dev/") ||
            lower.contains("r2.cloudflarestorage.com") ||
            lower.contains("videoplayback")
        ) {
            if (emitStream(targetUrl, refererUrl, headersFor(refererUrl), buildLabel(siteName, labelHint, "Direct"), emittedUrls, callback)) {
                return true
            }
        }

        // 3. HubCloud / HubCDN / VCloud (TLD-agnostic!)
        if (lower.contains("hubcloud") || lower.contains("hubcdn") || lower.contains("vcloud") || lower.contains("cloudhub")) {
            if (resolveHubCloudOrVCloud(targetUrl, refererUrl, labelHint, emittedUrls, subtitleCallback, callback)) {
                return true
            }
        }

        // 4. GDFlix / GDLink / FilePress / DriveSeed / DriveLeech (TLD-agnostic!)
        if (lower.contains("gdflix") || lower.contains("gdlink") || lower.contains("filepress") ||
            lower.contains("driveseed") || lower.contains("driveleech") || lower.contains("hubdrive")
        ) {
            if (resolveGdFlixOrDriveSeed(targetUrl, refererUrl, labelHint, emittedUrls, subtitleCallback, callback)) {
                return true
            }
        }

        // 5. GoFile API resolver
        if (lower.contains("gofile.io/d/")) {
            if (resolveGoFile(targetUrl, labelHint, emittedUrls, callback)) {
                return true
            }
        }

        // 6. BuzzHeavier resolver
        if (lower.contains("buzzheavier") || lower.contains("bzzhr")) {
            if (resolveBuzzHeavier(targetUrl, labelHint, emittedUrls, callback)) {
                return true
            }
        }

        // 7. MediaFire direct button resolver
        if (lower.contains("mediafire.com/file/")) {
            if (resolveMediaFire(targetUrl, labelHint, emittedUrls, callback)) {
                return true
            }
        }

        // 8. CloudStream built-in extractors (Streamtape, Dood, Filemoon, Vidhide, Mixdrop, LuluStream, etc.)
        return runCatching {
            var emittedByExtractor = false
            loadExtractor(targetUrl, refererUrl, subtitleCallback) { link ->
                if (emittedUrls.add(link.url)) {
                    emittedByExtractor = true
                    callback(link)
                }
            }
            emittedByExtractor
        }.getOrDefault(false)
    }

    /**
     * Automatically bypasses 2/3-step ad verification pages (e.g. `animetoonhindi.com/zipper/` ->
     * Step 1 -> Step 2 -> `streambeta` / `watchbeta` / `hubcloud` / `pixeldrain`) and extracts
     * playable & downloadable video links directly without showing ad countdown pages.
     */
    private suspend fun resolveMultiStepAdGate(
        gateUrl: String,
        refererUrl: String,
        labelHint: String,
        emittedUrls: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val bypassed = CustomWebAdBypassHelper.bypassAdSteps(
            startUrl = gateUrl,
            initialReferer = refererUrl,
            userAgent = userAgent,
            baseCookie = customCookie,
            maxSteps = 6
        ) ?: return false

        var found = false
        val finalUrl = bypassed.finalUrl
        val finalLower = finalUrl.lowercase(Locale.ROOT)
        val finalHtml = bypassed.finalHtml

        // Case A: StreamBeta player page (`window.STREAMBETA_PLAYER_CONFIG`)
        if (finalLower.contains("/streambeta") || finalHtml.contains("STREAMBETA_PLAYER_CONFIG")) {
            val sb = CustomWebAdBypassHelper.parseStreamBetaPage(finalHtml, finalUrl, labelHint)
            for (direct in sb.directSources) {
                val hdrs = LinkedHashMap<String, String>(headersFor(direct.referer)).apply {
                    putAll(direct.headers)
                }
                if (emitStream(direct.url, direct.referer, hdrs, direct.label, emittedUrls, callback)) {
                    found = true
                }
            }
            for (embedUrl in sb.embedUrls.take(2)) {
                if (resolveJuicyCodesEmbed(embedUrl, finalUrl, labelHint, emittedUrls, subtitleCallback, callback)) {
                    found = true
                }
            }
            // Follow up to 2 backup download zipper links (e.g. Direct High-Speed Node / Pixeldrain)
            // so both Play and Download get reliable direct 1080p/720p sources!
            if (emittedUrls.size < 4 && sb.backupDownloadLinks.isNotEmpty()) {
                for ((dlUrl, dlName) in sb.backupDownloadLinks.take(3)) {
                    if (emittedUrls.size >= 5) break
                    if (dlUrl == gateUrl) continue
                    val dlBypass = CustomWebAdBypassHelper.bypassAdSteps(
                        startUrl = dlUrl,
                        initialReferer = finalUrl,
                        userAgent = userAgent,
                        baseCookie = bypassed.cookieHeader.ifBlank { customCookie },
                        maxSteps = 5
                    ) ?: continue
                    val dlFinal = dlBypass.finalUrl
                    if (dlFinal.contains("/watchbeta", true)) {
                        for ((wbUrl, _) in CustomWebAdBypassHelper.extractWatchBetaLinks(dlBypass.finalHtml, dlFinal)) {
                            resolveDirectFileHostUrl(wbUrl)?.let { (direct, hostLbl) ->
                                if (emitStream(direct, dlFinal, headersFor(dlFinal), buildLabel(hostLbl, dlName, ""), emittedUrls, callback)) {
                                    found = true
                                }
                            }
                        }
                    } else if (!CustomWebAdBypassHelper.isMultiStepAdGateUrl(dlFinal)) {
                        if (resolveHosterOrDirect(dlFinal, dlBypass.refererUrl, buildLabel(dlName, labelHint, ""), emittedUrls, subtitleCallback, callback)) {
                            found = true
                        }
                    }
                }
            }
            if (found) return true
        }

        // Case B: WatchBeta download page (extracts Pixeldrain / HubCloud / Direct MP4-MKV)
        if (finalLower.contains("/watchbeta")) {
            val wbLinks = CustomWebAdBypassHelper.extractWatchBetaLinks(finalHtml, finalUrl)
            for ((wbUrl, wbLbl) in wbLinks) {
                val combinedLbl = buildLabel(wbLbl, labelHint, "")
                val directPair = resolveDirectFileHostUrl(wbUrl)
                if (directPair != null) {
                    if (emitStream(directPair.first, finalUrl, headersFor(finalUrl), buildLabel(directPair.second, labelHint, ""), emittedUrls, callback)) {
                        found = true
                    }
                } else if (!CustomWebAdBypassHelper.isMultiStepAdGateUrl(wbUrl)) {
                    if (resolveHosterOrDirect(wbUrl, finalUrl, combinedLbl, emittedUrls, subtitleCallback, callback)) {
                        found = true
                    }
                }
            }
            if (found) return true
        }

        // Case C: Bypassed directly onto a real hoster (HubCloud, GDFlix, Pixeldrain, GoFile, Razorshell, etc.)
        if (finalUrl != gateUrl && !CustomWebAdBypassHelper.isMultiStepAdGateUrl(finalUrl)) {
            if (resolveHosterOrDirect(finalUrl, bypassed.refererUrl, labelHint, emittedUrls, subtitleCallback, callback)) {
                return true
            }
        }

        return found
    }

    private suspend fun resolveJuicyCodesEmbed(
        embedUrl: String,
        refererUrl: String,
        labelHint: String,
        emittedUrls: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val result = CustomWebAdBypassHelper.decodeJuicyCodesEmbed(
            embedUrl = embedUrl,
            referer = refererUrl,
            userAgent = userAgent
        ) ?: return false

        result.subtitleUrls.forEach { sub ->
            subtitleCallback.invoke(newSubtitleFile("Subtitles", sub))
        }

        val label = buildLabel(result.label, labelHint, "")
        return emitStream(
            rawUrl = result.streamUrl,
            refererUrl = result.referer,
            headers = result.headers,
            label = label,
            emittedUrls = emittedUrls,
            callback = callback
        )
    }

    private suspend fun resolveHubCloudOrVCloud(
        url: String,
        referer: String,
        labelHint: String,
        emittedUrls: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val base = baseOriginOf(url)
        val firstResp = runCatching { app.get(url, headers = headersFor(referer), timeout = 16) }.getOrNull() ?: return false
        val firstText = firstResp.text
        val firstDoc = Jsoup.parse(firstText, firstResp.url.ifBlank { url })

        // Find the HubCloud/VCloud generator link (#download or JS `var url = '...'`)
        val nextUrl = if (url.contains("hubcloud.php", true)) {
            url
        } else {
            val btnHref = firstDoc.selectFirst("a#download, a.btn-primary[href*=hubcloud], a[href*=hubcloud.php], a[href*=gamerxyt], a[href*=carnewz], a[href*=cryptoinsights]")
                ?.attr("href")
            val jsVarUrl = Regex("""var\s+url\s*=\s*['"](https?://[^'"]+)['"]""", RegexOption.IGNORE_CASE)
                .find(firstText)?.groupValues?.getOrNull(1)
            resolveUrl(btnHref?.ifBlank { jsVarUrl } ?: jsVarUrl, firstResp.url.ifBlank { url }) ?: url
        }

        val finalDoc = if (nextUrl == url) firstDoc else {
            runCatching { app.get(nextUrl, headers = headersFor(url), timeout = 16).document }.getOrNull() ?: firstDoc
        }
        val finalBase = finalDoc.location().ifBlank { nextUrl }
        val headerTitle = finalDoc.selectFirst("div.card-header, h4, h5")?.text().orEmpty()
        val qualityHint = labelHint.ifBlank { headerTitle }

        var found = false
        val buttons = finalDoc.select("div.card-body a.btn, a.btn-success, a.btn-danger, a.btn-primary, a.btn-warning, a[href]")
        for (el in buttons) {
            val link = resolveUrl(el.attr("href"), finalBase) ?: continue
            val text = el.text().trim()
            val lowerText = text.lowercase(Locale.ROOT)
            val lowerLink = link.lowercase(Locale.ROOT)
            if (lowerLink.contains("telegram") || lowerLink.contains("t.me/") || lowerLink == finalBase) continue

            when {
                lowerText.contains("pixeldra") || lowerLink.contains("pixeldrain") -> {
                    resolveDirectFileHostUrl(link)?.let { (direct, _) ->
                        if (emitStream(direct, finalBase, headersFor(finalBase), buildLabel("Pixeldrain", qualityHint, ""), emittedUrls, callback)) {
                            found = true
                        }
                    }
                }
                lowerText.contains("buzz") || lowerLink.contains("buzzheavier") -> {
                    if (resolveBuzzHeavier(link, qualityHint, emittedUrls, callback)) found = true
                }
                lowerText.contains("fsl") || lowerText.contains("download file") ||
                    lowerText.contains("s3 server") || lowerText.contains("mega server") ||
                    lowerText.contains("10gbps") || lowerText.contains("direct") ||
                    lowerText.contains("zipdisk") || lowerText.contains("cloudflare") ||
                    DIRECT_STREAM_EXT_REGEX.containsMatchIn(lowerLink) ||
                    lowerLink.contains("r2.dev") || lowerLink.contains("workers.dev") ||
                    lowerLink.contains("googleusercontent.com") -> {
                    val srvLabel = buildLabel(text.ifBlank { "HubCloud" }, qualityHint, "")
                    if (emitStream(link, finalBase, headersFor(finalBase), srvLabel, emittedUrls, callback)) {
                        found = true
                    }
                }
            }
        }
        return found
    }

    private suspend fun resolveGdFlixOrDriveSeed(
        url: String,
        referer: String,
        labelHint: String,
        emittedUrls: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val resp = runCatching { app.get(url, headers = headersFor(referer), timeout = 16) }.getOrNull() ?: return false
        val pageUrl = resp.url.ifBlank { url }
        val doc = Jsoup.parse(resp.text, pageUrl)

        // Follow JS window.location.replace("/file/...") used by DriveSeed/DriveLeech
        val jsReplace = Regex("""window\.location\.replace\(['"]([^'"]+)['"]\)""")
            .find(resp.text)?.groupValues?.getOrNull(1)
        val activeDoc = if (jsReplace != null) {
            val target = resolveUrl(jsReplace, pageUrl)
            if (target != null && target != pageUrl) {
                runCatching { app.get(target, headers = headersFor(pageUrl), timeout = 16).document }.getOrNull() ?: doc
            } else doc
        } else doc

        val activeUrl = activeDoc.location().ifBlank { pageUrl }
        var found = false

        for (a in activeDoc.select("a.btn[href], a[href]")) {
            val href = resolveUrl(a.attr("href"), activeUrl) ?: continue
            val text = a.text().trim()
            val lowerText = text.lowercase(Locale.ROOT)
            val lowerHref = href.lowercase(Locale.ROOT)
            if (lowerHref.contains("telegram") || lowerHref.contains("t.me/") || lowerHref == activeUrl) continue

            when {
                lowerText.contains("pixeldra") || lowerHref.contains("pixeldrain") -> {
                    resolveDirectFileHostUrl(href)?.let { (direct, _) ->
                        if (emitStream(direct, activeUrl, headersFor(activeUrl), buildLabel("Pixeldrain", labelHint, ""), emittedUrls, callback)) {
                            found = true
                        }
                    }
                }
                lowerText.contains("gofile") || lowerHref.contains("gofile.io/d/") -> {
                    if (resolveGoFile(href, labelHint, emittedUrls, callback)) found = true
                }
                lowerText.contains("instant") || lowerText.contains("direct download") ||
                    lowerText.contains("fast cloud") || lowerText.contains("cloud download") ||
                    lowerText.contains("resume cloud") || lowerText.contains("worker") ||
                    lowerHref.contains("zfile") || lowerHref.contains("wfile") ||
                    lowerHref.contains("video-seed") || lowerHref.contains("googleusercontent") -> {
                    // Check if instant link redirects directly to video or opens a subpage with direct link
                    val probe = probeMediaUrl(href, activeUrl, buildLabel(text.ifBlank { "GDFlix" }, labelHint, ""), emittedUrls, callback)
                    if (probe.emittedMedia) {
                        found = true
                    } else {
                        val subDoc = runCatching { app.get(href, headers = headersFor(activeUrl), timeout = 14).document }.getOrNull()
                        val subLoc = subDoc?.location()?.ifBlank { href } ?: href
                        subDoc?.select("a[href]")?.forEach { subA ->
                            val subHref = resolveUrl(subA.attr("href"), subLoc) ?: return@forEach
                            val subLower = subHref.lowercase(Locale.ROOT)
                            val subText = subA.text().lowercase(Locale.ROOT)
                            if (DIRECT_STREAM_EXT_REGEX.containsMatchIn(subLower) ||
                                subLower.contains("googleusercontent.com") ||
                                subLower.contains("r2.dev") || subLower.contains("workers.dev") ||
                                subText.contains("download here") || subText.contains("cloud resume")
                            ) {
                                if (emitStream(subHref, subLoc, headersFor(subLoc), buildLabel("Cloud Direct", labelHint, ""), emittedUrls, callback)) {
                                    found = true
                                }
                            }
                        }
                    }
                }
            }
        }
        return found
    }

    private suspend fun resolveGoFile(
        url: String,
        labelHint: String,
        emittedUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val contentId = url.substringAfter("/d/").substringBefore("?").substringBefore("/").trim()
        if (contentId.isBlank()) return false
        val token = runCatching {
            val accResp = app.post("https://api.gofile.io/accounts", timeout = 12).text
            JSONObject(accResp).optJSONObject("data")?.optString("token")
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return false

        val contentResp = runCatching {
            app.get(
                "https://api.gofile.io/contents/$contentId?wt=4fd6sg89d7s6",
                headers = mapOf("Authorization" to "Bearer $token", "User-Agent" to USER_AGENT),
                timeout = 14
            ).text
        }.getOrNull() ?: return false

        var found = false
        runCatching {
            val children = JSONObject(contentResp).optJSONObject("data")?.optJSONObject("children") ?: return@runCatching
            val keys = children.keys()
            while (keys.hasNext()) {
                val item = children.optJSONObject(keys.next()) ?: continue
                val link = item.optString("link").takeIf { it.startsWith("http") } ?: continue
                val fileName = item.optString("name").ifBlank { labelHint }
                val goHeaders = mapOf("Cookie" to "accountToken=$token", "User-Agent" to USER_AGENT)
                if (emitStream(link, "https://gofile.io/", goHeaders, buildLabel("GoFile", fileName, ""), emittedUrls, callback)) {
                    found = true
                }
            }
        }
        return found
    }

    private suspend fun resolveBuzzHeavier(
        url: String,
        labelHint: String,
        emittedUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val dlUrl = if (url.trimEnd('/').endsWith("/download")) url else "${url.trimEnd('/')}/download"
        val resp = runCatching {
            app.get(dlUrl, headers = headersFor(url), allowRedirects = false, timeout = 12)
        }.getOrNull() ?: return false
        val redirect = resp.headers["hx-redirect"] ?: resp.headers["Location"] ?: return false
        val resolved = resolveUrl(redirect, url) ?: return false
        return emitStream(resolved, url, headersFor(url), buildLabel("BuzzServer", labelHint, ""), emittedUrls, callback)
    }

    private suspend fun resolveMediaFire(
        url: String,
        labelHint: String,
        emittedUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = runCatching { app.get(url, headers = headersFor(url), timeout = 14).document }.getOrNull() ?: return false
        val direct = resolveUrl(doc.selectFirst("a#downloadButton")?.attr("href"), url) ?: return false
        return emitStream(direct, url, headersFor(url), buildLabel("MediaFire", labelHint, ""), emittedUrls, callback)
    }

    /**
     * Enhanced headless Android WebView sniffer:
     * - Unlocks autoplay (`mediaPlaybackRequiresUserGesture = false`) and mixed content
     * - Intercepts both network stream requests AND JS-discovered `<video>`/`<source>`/`fetch`/`XHR` URLs
     * - Auto-clicks play buttons inside dynamic streaming embeds
     */
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffStreamsWithWebView(
        targetUrl: String,
        referer: String,
        emittedUrls: MutableSet<String>,
        emittedSubs: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val ctx = (getContext() as? Context) ?: CloudStreamApp.context ?: return false
        val capturedStreams = Collections.synchronizedList(ArrayList<Triple<String, String, Map<String, String>>>())
        val capturedIframes = Collections.synchronizedSet(LinkedHashSet<String>())
        val capturedSubs = Collections.synchronizedSet(HashSet<String>())
        val done = AtomicBoolean(false)
        var webView: WebView? = null

        val snifferJs = """
            (function() {
                try {
                    if (!window.__csHooked) {
                        window.__csHooked = true;
                        window.__csFound = '';
                        var checkUrl = function(u) {
                            if (typeof u === 'string' && /(?:\.(?:m3u8|mp4|mpd|mkv|webm|m4v)(?:\?|${'$'}|#)|\/master\.txt|\/playlist\.m3u8|videoplayback|googleusercontent\.com|\/api\/file\/|\/hls\/)/i.test(u)) {
                                window.__csFound = u;
                            }
                        };
                        var origFetch = window.fetch;
                        if (origFetch) {
                            window.fetch = function(input) {
                                try { checkUrl(typeof input === 'string' ? input : (input && input.url)); } catch(e) {}
                                return origFetch.apply(this, arguments);
                            };
                        }
                        var origOpen = XMLHttpRequest.prototype.open;
                        if (origOpen) {
                            XMLHttpRequest.prototype.open = function(m, u) {
                                try { checkUrl(u); } catch(e) {}
                                return origOpen.apply(this, arguments);
                            };
                        }
                    }
                    var v = document.querySelector('video[src], video source[src], source[src]');
                    if (v) {
                        var s = v.currentSrc || v.src || v.getAttribute('src');
                        if (s && s.indexOf('http') === 0) return 'STREAM:' + s;
                    }
                    if (window.__csFound) return 'STREAM:' + window.__csFound;
                    var iframes = document.querySelectorAll('iframe[src]');
                    for (var f = 0; f < iframes.length; f++) {
                        var isrc = iframes[f].src;
                        if (isrc && isrc.indexOf('http') === 0 && !/google|facebook|disqus|recaptcha|doubleclick|adservice/i.test(isrc)) {
                            return 'IFRAME:' + isrc;
                        }
                    }
                    var selectors = ['.vjs-big-play-button', '.jw-icon-display', '.plyr__control--overlaid', '.play-button', '.play-btn', 'button[aria-label*="Play"]', '.watch-btn', '#play', 'a[href*="watch"]', 'video'];
                    for (var i = 0; i < selectors.length; i++) {
                        var el = document.querySelector(selectors[i]);
                        if (el && !el.dataset.csClicked) {
                            el.dataset.csClicked = '1';
                            el.click();
                            break;
                        }
                    }
                } catch (e) {}
                return '';
            })();
        """.trimIndent()

        main {
            try {
                webView = WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    settings.setSupportMultipleWindows(false)
                    if (userAgent.isNotBlank()) settings.userAgentString = userAgent
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                }

                webView?.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val u = request?.url?.toString()?.lowercase(Locale.ROOT).orEmpty()
                        return AD_DOMAIN_HINTS.any { u.contains(it) }
                    }

                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest
                    ): WebResourceResponse? {
                        val reqUrl = request.url?.toString().orEmpty()
                        val lower = reqUrl.lowercase(Locale.ROOT)

                        if (AD_DOMAIN_HINTS.any { lower.contains(it) }) {
                            return WebResourceResponse("text/plain", "utf-8", null)
                        }

                        if (SNIFFER_SUB_REGEX.containsMatchIn(lower)) {
                            capturedSubs.add(reqUrl)
                        }

                        if (!done.get() && SNIFFER_MEDIA_REGEX.containsMatchIn(lower)) {
                            val reqHeaders = LinkedHashMap<String, String>()
                            request.requestHeaders?.forEach { (k, v) -> reqHeaders[k] = v }
                            val cookie = runCatching { CookieManager.getInstance().getCookie(reqUrl) }.getOrNull()
                            if (!cookie.isNullOrBlank()) reqHeaders["Cookie"] = cookie
                            val ref = reqHeaders["Referer"] ?: reqHeaders["referer"] ?: targetUrl
                            capturedStreams.add(Triple(reqUrl, ref, reqHeaders))
                            done.set(true)
                        }

                        return super.shouldInterceptRequest(view, request)
                    }

                    @SuppressLint("WebViewClientOnReceivedSslError")
                    override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                        handler?.proceed()
                    }
                }

                val loadHeaders = mutableMapOf("Referer" to referer)
                if (customCookie.isNotBlank()) loadHeaders["Cookie"] = customCookie
                webView?.loadUrl(targetUrl, loadHeaders)
            } catch (_: Throwable) {
                done.set(true)
            }
        }

        // Poll up to 12 seconds, evaluating JS hook + autoplay clicker + dynamic iframe extraction
        val start = System.currentTimeMillis()
        var ticks = 0
        while (!done.get() && System.currentTimeMillis() - start < 12_000L) {
            delay(400L)
            ticks++
            if (ticks % 3 == 0 && !done.get()) {
                main {
                    runCatching {
                        webView?.evaluateJavascript(snifferJs) { raw ->
                            val cleaned = raw?.trim()?.trim('"')?.replace("\\/", "/").orEmpty()
                            when {
                                cleaned.startsWith("STREAM:http", true) -> {
                                    val streamUrl = cleaned.removePrefix("STREAM:")
                                    capturedStreams.add(Triple(streamUrl, targetUrl, headersFor(targetUrl)))
                                    done.set(true)
                                }
                                cleaned.startsWith("IFRAME:http", true) -> {
                                    val iframeUrl = cleaned.removePrefix("IFRAME:")
                                    capturedIframes.add(iframeUrl)
                                }
                            }
                        }
                    }
                }
            }
        }

        main {
            runCatching {
                webView?.stopLoading()
                webView?.destroy()
                webView = null
            }
        }

        capturedSubs.forEach { subUrl ->
            if (emittedSubs.add(subUrl)) {
                subtitleCallback.invoke(newSubtitleFile("Subtitles", subUrl))
            }
        }

        var emittedAny = false
        for ((streamUrl, ref, hdrs) in capturedStreams) {
            if (emitStream(streamUrl, ref, hdrs, "$siteName Auto Stream", emittedUrls, callback)) {
                emittedAny = true
            }
        }

        // If JS dynamically injected an embed iframe, try resolving it directly via our hoster/extractor engine!
        if (!emittedAny && capturedIframes.isNotEmpty()) {
            for (iframeUrl in capturedIframes.take(3)) {
                if (resolveHosterOrDirect(iframeUrl, targetUrl, "", emittedUrls, subtitleCallback, callback)) {
                    emittedAny = true
                    break
                }
            }
        }

        return emittedAny
    }

    private fun buildLabel(primary: String, detail: String, fallback: String): String {
        val cleanPrimary = primary.trim()
        val cleanDetail = detail.trim().take(36)
        return when {
            cleanDetail.isNotBlank() && !cleanPrimary.equals(cleanDetail, true) -> "$cleanPrimary • $cleanDetail"
            cleanPrimary.isNotBlank() && fallback.isNotBlank() -> "$cleanPrimary $fallback"
            cleanPrimary.isNotBlank() -> cleanPrimary
            else -> fallback.ifBlank { "Stream" }
        }
    }

    companion object {
        private val JSON_STREAM_FIELD_REGEX = Regex(
            """"(?:file|src|source|hls|mp4|stream|streamUrl|videoUrl|video_url|play_url)"\s*:\s*"(https?://[^"\\]+)"""",
            RegexOption.IGNORE_CASE
        )

        internal val AD_DOMAIN_HINTS = listOf(
            "doubleclick.net", "googlesyndication", "googletagmanager", "google-analytics",
            "popads.net", "popcash.net", "adsterra", "propellerads", "exoclick",
            "juicyads", "clickadu", "onclickalgo", "hilltopads", "monetag", "adcash",
            "bet365", "1xbet", "trafficjunky", "histats.com", "mc.yandex.ru",
            "highperformanceformat", "profitablegate", "waytogotech", "acscdn.com",
            "llvpn.com", "alwingulla", "onmarshtompor", "tzegilo.com", "groleegni.net"
        )
    }
}
