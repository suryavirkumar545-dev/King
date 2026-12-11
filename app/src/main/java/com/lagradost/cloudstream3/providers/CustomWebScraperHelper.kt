package com.lagradost.cloudstream3.providers

import android.util.Base64
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.getQualityFromString
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.util.Locale

internal data class ScrapedCard(
    val title: String,
    val url: String,
    val posterUrl: String?,
    val tvType: TvType,
    val quality: SearchQuality? = null,
    val score: Score? = null
)

internal data class ScrapedSection(
    val title: String,
    val cards: List<ScrapedCard>
)

internal data class SearchFormConfig(
    val actionUrl: String,
    val paramName: String
)

internal data class CategoryLink(
    val title: String,
    val url: String
)

internal data class DiscoveredButtonLink(
    val url: String,
    val label: String,
    val isKnownHoster: Boolean,
    val isIntermediatePage: Boolean
)

internal data class DiscoveredFormSubmit(
    val actionUrl: String,
    val method: String,
    val fields: Map<String, String>
)

/**
 * Modular HTML/JSON-LD/Base64 scraping & link-discovery helpers used by [CustomWebWebsiteProvider].
 * Designed to extract complete catalogs, homepage sections, multi-season episodes,
 * streaming embeds, and downloadable watch/mirror links across diverse movie & series websites.
 */
internal object CustomWebScraperHelper {

    val DIRECT_STREAM_EXT_REGEX = Regex(
        """\.(m3u8|mp4|mpd|webm|mkv|m4v|mov|ts|avi)(\?|$|#)""",
        RegexOption.IGNORE_CASE
    )

    val MEDIA_URL_REGEX = Regex(
        """https?://[^\s"'<>\\]+?\.(?:m3u8|mp4|mpd|webm|mkv|m4v|mov)(?:\?[^\s"'<>\\]*)?""",
        RegexOption.IGNORE_CASE
    )

    val SUBTITLE_URL_REGEX = Regex(
        """https?://[^\s"'<>\\]+?\.(?:vtt|srt)(?:\?[^\s"'<>\\]*)?""",
        RegexOption.IGNORE_CASE
    )

    val SNIFFER_MEDIA_REGEX = Regex(
        """(?i)(\.(m3u8|mp4|mpd|webm|mkv|m4v)(\?|$|#)|/master\.txt(\?|$)|/playlist\.m3u8|manifest\.mpd|videoplayback|googleusercontent\.com|/api/file/|mime=video|/hls/|\.r2\.dev/|hubcdn)""",
        RegexOption.IGNORE_CASE
    )

    val SNIFFER_SUB_REGEX = Regex(
        """(?i)\.(vtt|srt)(\?|$)""",
        RegexOption.IGNORE_CASE
    )

    private val CARD_SELECTORS = listOf(
        "article",
        ".flw-item",
        ".ml-item",
        ".movie-item",
        ".video-item",
        ".film-poster",
        ".TPost",
        ".post-item",
        ".result-item",
        ".grid-item",
        ".bw_thumb",
        ".movie-card",
        ".show-card",
        ".video-card",
        ".poster",
        ".item",
        ".post",
        ".entry",
        "figure",
        ".card",
        "li.thumb",
        ".col-6",
        ".col-md-2",
        ".col-md-3"
    )

    private val KNOWN_HOSTER_DOMAINS = listOf(
        "hubcloud", "hubcdn", "gdflix", "gdshare", "vcloud", "cloudhub", "filepress", "gdtot",
        "hubdrive", "nexdrive", "driveseed", "driveleech", "katdrive", "pixeldrain", "gofile",
        "streamtape", "strtape", "dood", "ds2play", "d000d", "d0000d", "do0od", "filemoon",
        "moonmov", "vidhide", "dhtpre", "peytonepre", "mixdrop", "mdy48tn97", "voe.sx", "voe.",
        "mp4upload", "streamwish", "wishfast", "awish", "dwish", "mwish", "luluvdo", "lulustream",
        "ok.ru", "odnoklassniki", "vk.com", "send.cm", "buzzheavier", "bzzhr", "mediafire",
        "mega.nz", "racaty", "krakenfiles", "streamlare", "upstream", "vidoza", "vidmoly",
        "vidsrc", "embedsu", "2embed", "superembed", "moviesapi", "multiembed", "fastdl",
        "fembed", "dropload", "filelions", "sbembed", "uqload", "vudeo", "yourupload",
        "sibnet", "rubystream", "streamruby", "vidguard", "listeamed", "abyss", "hydrax",
        "short.icu", "rpmvid", "upnshare", "fastlinks", "gdlink", "filebee", "directlink",
        "myvidplay", "vidplay", "megacloud", "rabbitstream", "kwik.", "aniwave", "dailymotion",
        "vimeo.com", "archive.org", "odysee.com", "rumble.com", "bitchute.com", "streamable.com",
        "dropbox.com", "drive.google.com", "mdrive", "hblinks", "fxlinks", "ozolinks", "moviesleech",
        "vplink", "droplink", "extralinks", "linkmake", "gamerxyt", "carnewz", "cryptoinsights",
        "animetoonhindi", "razorshell", "streambeta", "watchbeta", "/zipper/", "pixeldra.in"
    )

    private val WATCH_DOWNLOAD_KEYWORDS = listOf(
        "download", "watch", "play", "stream", "server", "mirror", "direct", "online",
        "instant", "fast", "g-direct", "gdrive", "hubcloud", "gdflix", "vcloud", "fsl",
        "480p", "720p", "1080p", "2160p", "4k", "hevc", "web-dl", "webrip", "bluray",
        "hdrip", "dual audio", "hindi", "english", "get link", "click here", "links",
        "mb]", "gb]", " mb", " gb", "episode", "ep ", "part ", "zip", "single", "cloud",
        "player", "embed", "hd ", "sd ", "cam", "hq "
    )

    fun resolveUrl(raw: String?, baseUrl: String): String? {
        val cleaned = raw?.trim()
            ?.replace("\\/", "/")
            ?.replace("&amp;", "&")
            ?.takeIf { it.isNotBlank() } ?: return null
        if (cleaned.startsWith("javascript:", true) ||
            cleaned.startsWith("mailto:", true) ||
            cleaned.startsWith("tel:", true) ||
            cleaned.startsWith("data:", true) ||
            cleaned.startsWith("blob:", true) ||
            cleaned.startsWith("#")
        ) return null
        val resolved = when {
            cleaned.startsWith("http://", true) || cleaned.startsWith("https://", true) -> cleaned
            cleaned.startsWith("//") -> "https:$cleaned"
            else -> runCatching { URI(baseUrl).resolve(cleaned).toASCIIString() }.getOrNull()
        } ?: return null
        return resolved.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
    }

    fun cleanTitle(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.replace(Regex("""\s+"""), " ")
            .replace(Regex("""^(Watch|Stream|Download|Free\s+Download)\s+""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+(Full\s+Movie\s+Online\s+Free|Online\s+Free)$""", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    fun isJunkLink(url: String, title: String, entryUrl: String, originUrl: String): Boolean {
        val lowerUrl = url.lowercase(Locale.ROOT)
        val lowerTitle = title.lowercase(Locale.ROOT).trim()
        if (lowerTitle.length < 2 || lowerTitle.length > 160) return true

        val junkPaths = listOf(
            "/login", "/signin", "/sign-in", "/register", "/signup", "/sign-up",
            "/account", "/profile", "/contact", "/about", "/privacy", "/terms",
            "/dmca", "/faq", "/help", "/support", "/policy", "/copyright",
            "/wp-login", "/wp-admin", "/feed", "/rss", "/sitemap", "/cart", "/checkout",
            "/disclaimer", "/request", "/how-to-download", "/join-", "/author/",
            "/?s=", "&s=", "/search?", "/?q=", "/?page_id=", "/cookie-policy",
            "facebook.com", "twitter.com", "x.com/", "instagram.com", "t.me/",
            "telegram.me", "discord.gg", "whatsapp.com", "mailto:", "pinterest.com",
            "youtube.com/channel", "youtube.com/@"
        )
        if (junkPaths.any { lowerUrl.contains(it) }) return true

        val junkTitles = setOf(
            "home", "login", "sign in", "register", "sign up", "contact", "contact us",
            "about", "about us", "privacy", "privacy policy", "terms", "dmca", "faq",
            "menu", "search", "more", "view all", "see all", "next", "previous", "prev",
            "back", "close", "share", "download app", "join telegram", "disclaimer",
            "how to download", "request movie", "request", "skip to content"
        )
        if (lowerTitle in junkTitles) return true

        val normalizedEntry = entryUrl.trimEnd('/')
        val normalizedOrigin = originUrl.trimEnd('/')
        val normalizedUrl = url.trimEnd('/')
        if (normalizedUrl.equals(normalizedEntry, true) || normalizedUrl.equals(normalizedOrigin, true)) {
            return true
        }
        return false
    }

    fun inferTvType(url: String, title: String): TvType {
        val combined = "${url.lowercase(Locale.ROOT)} ${title.lowercase(Locale.ROOT)}"
        return when {
            combined.contains("/anime") || combined.contains("anime series") -> TvType.Anime
            combined.contains("/live") || combined.contains("/channel") || combined.contains("live tv") -> TvType.Live
            combined.contains("/series") ||
                combined.contains("/tv/") ||
                combined.contains("/tv-") ||
                combined.contains("/web-series") ||
                combined.contains("/show") ||
                combined.contains("/drama") ||
                combined.contains("/season") ||
                combined.contains("/episode") ||
                Regex("""\b(s\d{1,2}\s*e\d{1,2}|season\s*\d+|all\s+episodes|complete\s+season)\b""", RegexOption.IGNORE_CASE)
                    .containsMatchIn(title) -> TvType.TvSeries
            else -> TvType.Movie
        }
    }

    fun extractQualityHint(container: Element?, title: String): SearchQuality? {
        val badgeText = container?.selectFirst(
            ".quality, .mli-quality, .qlty, .badge, .tag, .ribbon, .label, .res, .resolution"
        )?.text().orEmpty()
        val combined = "$badgeText $title"
        getQualityFromString(badgeText)?.let { return it }
        val lower = combined.lowercase(Locale.ROOT)
        return when {
            lower.contains("4k") || lower.contains("2160p") || lower.contains("uhd") -> SearchQuality.UHD
            lower.contains("bluray") || lower.contains("blu-ray") || lower.contains("brrip") -> SearchQuality.BlueRay
            lower.contains("1080p") || lower.contains("720p") || lower.contains("web-dl") || lower.contains("webrip") || lower.contains("hdrip") -> SearchQuality.HD
            lower.contains("hdcam") || lower.contains("camrip") || lower.contains("hdts") -> SearchQuality.Cam
            lower.contains("dvd") -> SearchQuality.DVD
            else -> null
        }
    }

    fun extractRating10(doc: Document): Score? {
        val candidates = listOfNotNull(
            doc.selectFirst("[itemprop=ratingValue]")?.attr("content")?.ifBlank { null },
            doc.selectFirst("[itemprop=ratingValue]")?.text(),
            doc.selectFirst(".imdb, .rating, .vote, .dt_rating_vgs, .star-rating, .score")?.text()
        )
        val numRegex = Regex("""\b(\d(?:\.\d)?)\s*(?:/\s*10)?\b""")
        for (raw in candidates) {
            val match = numRegex.find(raw)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
            if (match != null && match in 1.0..10.0) {
                return Score.from10(match)
            }
        }
        val bodyMatch = Regex("""IMDb[:\s]*(\d(?:\.\d)?)\s*/?\s*10""", RegexOption.IGNORE_CASE)
            .find(doc.text())?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        return if (bodyMatch != null && bodyMatch in 1.0..10.0) Score.from10(bodyMatch) else null
    }

    fun extractDurationMinutes(doc: Document): Int? {
        val text = doc.selectFirst(".runtime, .duration, [itemprop=duration], .meta, .info")?.text()
            ?: return null
        val hourMin = Regex("""(\d+)\s*h(?:r|ours?)?\s*(\d+)\s*m""", RegexOption.IGNORE_CASE).find(text)
        if (hourMin != null) {
            val h = hourMin.groupValues[1].toIntOrNull() ?: 0
            val m = hourMin.groupValues[2].toIntOrNull() ?: 0
            return (h * 60 + m).takeIf { it > 0 }
        }
        val minsOnly = Regex("""(\d{2,3})\s*(?:min|mins|minutes|m\b)""", RegexOption.IGNORE_CASE).find(text)
        return minsOnly?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 5..600 }
    }

    fun extractImageUrl(container: Element, baseUrl: String): String? {
        fun pickValidImage(raw: String?): String? {
            val resolved = resolveUrl(raw, baseUrl) ?: return null
            val lower = resolved.lowercase(Locale.ROOT)
            if (lower.contains("1x1") || lower.contains("pixel.") || lower.contains("spacer") ||
                lower.contains("blank.") || lower.contains("loader.") || lower.contains("loading.") ||
                lower.contains("placeholder") || lower.endsWith(".svg") || lower.contains("gravatar.com/avatar")
            ) return null
            return resolved
        }

        // 1. Standard & lazy <img> attributes
        for (img in container.select("img")) {
            val srcsetBest = img.attr("data-srcset").ifBlank { img.attr("srcset") }
                .split(",")
                .map { it.trim().substringBefore(" ") }
                .lastOrNull { it.isNotBlank() }
            val candidates = listOf(
                img.attr("data-src"),
                img.attr("data-lazy-src"),
                img.attr("data-original"),
                img.attr("data-thumb"),
                img.attr("data-bg"),
                img.attr("data-echo"),
                img.attr("data-image"),
                srcsetBest,
                img.attr("src")
            )
            for (cand in candidates) {
                pickValidImage(cand)?.let { return it }
            }
        }

        // 2. <picture><source srcset="...">
        for (source in container.select("picture source[srcset], picture source[data-srcset]")) {
            val firstSrc = source.attr("data-srcset").ifBlank { source.attr("srcset") }
                .substringBefore(",").substringBefore(" ")
            pickValidImage(firstSrc)?.let { return it }
        }

        // 3. <noscript> lazy-load fallback (very common on WordPress / WP Rocket / LiteSpeed)
        for (noscript in container.select("noscript")) {
            val innerHtml = noscript.html()
            if (innerHtml.contains("<img", ignoreCase = true)) {
                val parsed = Jsoup.parseBodyFragment(innerHtml, baseUrl)
                val noscriptImg = parsed.selectFirst("img")?.attr("src")
                pickValidImage(noscriptImg)?.let { return it }
            }
        }

        // 4. CSS background-image or data-bg
        val styled = listOf(container) + container.select("[style*=background], [data-bg], [data-background]")
        val bgRegex = Regex("""url\(['"]?([^'")]+)['"]?\)""", RegexOption.IGNORE_CASE)
        for (el in styled) {
            pickValidImage(el.attr("data-bg").ifBlank { el.attr("data-background") })?.let { return it }
            val match = bgRegex.find(el.attr("style"))?.groupValues?.getOrNull(1)
            pickValidImage(match)?.let { return it }
        }
        return null
    }

    private fun tryBuildCard(
        container: Element,
        anchor: Element,
        baseUrl: String,
        entryUrl: String,
        originUrl: String,
        seenUrls: MutableSet<String>
    ): ScrapedCard? {
        val rawHref = anchor.attr("href").ifBlank { container.attr("data-href") }
        val resolvedUrl = resolveUrl(rawHref, baseUrl) ?: return null
        if (resolvedUrl in seenUrls) return null

        val poster = extractImageUrl(container, baseUrl) ?: extractImageUrl(anchor, baseUrl)
        val titleCandidate = listOfNotNull(
            container.selectFirst("h1, h2, h3, h4, h5, .title, .name, .film-name, .entry-title, .movie-title, .video-title, .mli-info h2, .data h3, figcaption")?.text(),
            anchor.attr("title"),
            anchor.attr("aria-label"),
            container.selectFirst("img")?.attr("alt"),
            anchor.text()
        ).map { cleanTitle(it) }.firstOrNull { it.length >= 2 } ?: return null

        if (isJunkLink(resolvedUrl, titleCandidate, entryUrl, originUrl)) return null

        val looksLikeMediaUrl = Regex(
            """/(movie|movies|film|films|watch|video|videos|series|tv|show|anime|drama|episode|stream|play|title|detail|post|view|download)/|-\d{4}|/\d{3,}""",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(resolvedUrl)
        if (poster == null && !looksLikeMediaUrl) return null

        seenUrls.add(resolvedUrl)
        return ScrapedCard(
            title = titleCandidate.take(140),
            url = resolvedUrl,
            posterUrl = poster,
            tvType = inferTvType(resolvedUrl, titleCandidate),
            quality = extractQualityHint(container, titleCandidate)
        )
    }

    fun extractCardsFromRoot(
        root: Element,
        baseUrl: String,
        entryUrl: String,
        originUrl: String,
        seenUrls: MutableSet<String> = HashSet()
    ): List<ScrapedCard> {
        val results = ArrayList<ScrapedCard>()

        // Scan ALL card selectors without premature cutoff so every row/grid on the page is fetched
        for (selector in CARD_SELECTORS) {
            val elements = root.select(selector)
            for (el in elements) {
                if (el.parents().any { it.tagName() in setOf("nav", "footer") }) continue
                val anchor = el.selectFirst("a[href]") ?: if (el.tagName() == "a") el else continue
                tryBuildCard(el, anchor, baseUrl, entryUrl, originUrl, seenUrls)?.let { results.add(it) }
            }
        }

        // Broad fallback: any <a> with an image/picture or strong title inside main content
        val anchors = root.select("a[href]")
        for (anchor in anchors) {
            if (anchor.parents().any { it.tagName() in setOf("nav", "footer", "header") }) continue
            if (anchor.selectFirst("img, picture, noscript") != null || anchor.attr("title").length >= 4) {
                val parentCard = anchor.parent()?.takeIf { it.select("a[href]").size <= 3 } ?: anchor
                tryBuildCard(parentCard, anchor, baseUrl, entryUrl, originUrl, seenUrls)?.let { results.add(it) }
            }
        }

        return results
    }

    /**
     * Extracts ALL cards on a page (HTML selectors + JSON-LD structured data + direct watch-page fallback).
     */
    fun extractAllCards(
        doc: Document,
        baseUrl: String,
        entryUrl: String,
        originUrl: String,
        siteName: String
    ): List<ScrapedCard> {
        val seenUrls = LinkedHashSet<String>()
        val results = ArrayList<ScrapedCard>()
        val body = doc.body() ?: return emptyList()

        results.addAll(extractCardsFromRoot(body, baseUrl, entryUrl, originUrl, seenUrls))

        // Supplement with JSON-LD ItemList / Movie / TVSeries / VideoObject entries if present
        val jsonLdCards = extractJsonLdCards(doc, baseUrl, entryUrl, originUrl, seenUrls)
        results.addAll(jsonLdCards)

        // Direct single watch-page fallback (if user added a direct video page URL)
        if (results.isEmpty() && pageHasPlayableHints(doc)) {
            val pageTitle = cleanTitle(
                doc.selectFirst("meta[property=og:title]")?.attr("content")
                    ?: doc.selectFirst("h1")?.text()
                    ?: doc.title()
            ).ifBlank { siteName }
            val pagePoster = resolveUrl(doc.selectFirst("meta[property=og:image]")?.attr("content"), baseUrl)
                ?: extractImageUrl(body, baseUrl)
            results.add(
                ScrapedCard(
                    title = pageTitle,
                    url = baseUrl,
                    posterUrl = pagePoster,
                    tvType = inferTvType(baseUrl, pageTitle)
                )
            )
        }

        return results
    }

    private fun extractJsonLdCards(
        doc: Document,
        baseUrl: String,
        entryUrl: String,
        originUrl: String,
        seenUrls: MutableSet<String>
    ): List<ScrapedCard> {
        val out = ArrayList<ScrapedCard>()
        val urlRegex = Regex(""""url"\s*:\s*"(https?:[^"]+)"""")
        val nameRegex = Regex(""""name"\s*:\s*"([^"]{2,120})"""")
        val imageRegex = Regex(""""(?:image|thumbnailUrl)"\s*:\s*"(https?:[^"]+)"""")

        for (script in doc.select("script[type=application/ld+json]")) {
            val raw = script.data().replace("\\/", "/")
            if (!raw.contains("ItemList", ignoreCase = true) &&
                !raw.contains("Movie", ignoreCase = true) &&
                !raw.contains("TVSeries", ignoreCase = true) &&
                !raw.contains("VideoObject", ignoreCase = true)
            ) continue

            // Split rough object chunks for ListItem / Media entries
            val chunks = raw.split(Regex("""\}\s*,\s*\{"""))
            for (chunk in chunks) {
                val u = urlRegex.find(chunk)?.groupValues?.getOrNull(1)?.let { resolveUrl(it, baseUrl) } ?: continue
                if (u in seenUrls) continue
                val n = nameRegex.find(chunk)?.groupValues?.getOrNull(1)?.let { cleanTitle(it) } ?: continue
                if (isJunkLink(u, n, entryUrl, originUrl)) continue
                val img = imageRegex.find(chunk)?.groupValues?.getOrNull(1)?.let { resolveUrl(it, baseUrl) }
                seenUrls.add(u)
                out.add(ScrapedCard(title = n, url = u, posterUrl = img, tvType = inferTvType(u, n)))
            }
        }
        return out
    }

    /**
     * Discovers named homepage category sections (e.g., "Latest Movies", "Bollywood", "Web Series")
     * so Home displays rich multi-row rails just like native extensions, while also returning
     * any remaining uncategorized cards so zero titles are ever dropped.
     */
    fun extractHomepageSections(
        doc: Document,
        baseUrl: String,
        entryUrl: String,
        originUrl: String,
        siteName: String
    ): Pair<List<ScrapedSection>, List<ScrapedCard>> {
        val allCards = extractAllCards(doc, baseUrl, entryUrl, originUrl, siteName)
        if (allCards.isEmpty()) return emptyList<ScrapedSection>() to emptyList()

        val sections = ArrayList<ScrapedSection>()
        val usedSectionTitles = HashSet<String>()
        val sectionContainers = doc.select(
            "section, .module, .block_area, .movies-list-wrap, .widget, .content-block, .home-section, .row-section"
        )

        for (block in sectionContainers) {
            if (block.parents().any { it.tagName() in setOf("nav", "footer", "header") }) continue
            val headingText = block.selectFirst(
                "> header h1, > header h2, > header h3, > .section-title, > .cat-heading, > .block_area-header h2, > .widget-title, > h2, > h3, .module-title, .heading"
            )?.text()?.let { cleanTitle(it) }?.takeIf { it.length in 3..48 } ?: continue

            val lowerHeading = headingText.lowercase(Locale.ROOT)
            if (lowerHeading in setOf("menu", "navigation", "search", "categories", "tags", "disclaimer", "about", "footer")) {
                continue
            }
            if (!usedSectionTitles.add(lowerHeading)) continue

            val blockSeen = LinkedHashSet<String>()
            val blockCards = extractCardsFromRoot(block, baseUrl, entryUrl, originUrl, blockSeen)
            if (blockCards.size >= 3 && blockCards.size < allCards.size) {
                sections.add(ScrapedSection(title = headingText, cards = blockCards))
            }
        }

        return sections to allCards
    }

    /**
     * Discovers top category/genre menu URLs (Bollywood, Hollywood, Web Series, Dual Audio, etc.)
     * so we can load additional rows when a site's homepage only shows one small list.
     */
    fun discoverCategoryLinks(doc: Document, baseUrl: String, originUrl: String): List<CategoryLink> {
        val originHost = runCatching { URI(originUrl).host?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
        val seen = HashSet<String>()
        val out = ArrayList<CategoryLink>()
        val categoryKeywords = listOf(
            "movie", "movies", "bollywood", "hollywood", "south", "hindi", "dual",
            "web-series", "series", "tv", "show", "anime", "korean", "kdrama",
            "1080p", "4k", "latest", "trending", "popular", "action", "comedy", "thriller"
        )

        val navAnchors = doc.select("nav a[href], header a[href], .menu a[href], .navbar a[href], .categories a[href]")
        for (a in navAnchors) {
            val href = resolveUrl(a.attr("href"), baseUrl) ?: continue
            val host = runCatching { URI(href).host?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
            if (originHost.isNotBlank() && host != originHost) continue
            val text = cleanTitle(a.text())
            if (text.length !in 3..32) continue
            if (isJunkLink(href, text, baseUrl, originUrl)) continue
            val combined = "${href.lowercase(Locale.ROOT)} ${text.lowercase(Locale.ROOT)}"
            if (categoryKeywords.any { combined.contains(it) } && seen.add(href)) {
                out.add(CategoryLink(title = text, url = href))
            }
            if (out.size >= 6) break
        }
        return out
    }

    fun pageHasPlayableHints(doc: Document): Boolean {
        if (doc.selectFirst("video, source[src], iframe[src], iframe[data-src]") != null) return true
        return MEDIA_URL_REGEX.containsMatchIn(doc.html())
    }

    /**
     * Extracts multi-season & multi-episode lists from DooPlay/ToroPlay season blocks,
     * standard episode lists, AND WordPress download-style "Episode 1 / Ep 01 / S01E01" sections.
     */
    fun extractEpisodes(
        doc: Document,
        baseUrl: String,
        defaultPoster: String?,
        entryUrl: String,
        originUrl: String,
        newEpisodeFactory: (url: String, name: String, season: Int, episode: Int, poster: String?) -> Episode
    ): List<Episode> {
        val seen = LinkedHashSet<String>()
        val collected = ArrayList<Episode>()
        val seasonEpRegex = Regex("""s(\d{1,2})\s*[ex]\s*(\d{1,3})""", RegexOption.IGNORE_CASE)
        val epNumRegex = Regex("""(?:episode|ep\.?|e)\s*[-:#]?\s*(\d{1,3})""", RegexOption.IGNORE_CASE)
        val seasonNumRegex = Regex("""(?:season|s)\s*[-:#]?\s*(\d{1,2})""", RegexOption.IGNORE_CASE)

        // 0. RareAnimes / Indian Anime <p><span class="ra-ep-title">Episode 01 ...</span> [Watch] [HubCloud] [DLBeta]</p>
        val raEpSpans = doc.select("span.ra-ep-title")
        if (raEpSpans.size >= 2) {
            val raEpisodes = ArrayList<Episode>()
            val pageTitleSeason = seasonNumRegex.find(doc.title())?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
            raEpSpans.forEachIndexed { idx, span ->
                val epHeader = cleanTitle(span.text()).ifBlank { "Episode ${idx + 1}" }
                val epNum = seasonEpRegex.find(epHeader)?.groupValues?.getOrNull(2)?.toIntOrNull()
                    ?: epNumRegex.find(epHeader)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: (idx + 1)
                val seasonNum = seasonEpRegex.find(epHeader)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: pageTitleSeason

                val mirrorPairs = LinkedHashSet<Pair<String, String>>()
                val startP = span.closest("p") ?: span.parent()
                if (startP != null) {
                    fun collectMirrorsFromBlock(block: Element, defaultLang: String) {
                        val langLabel = block.selectFirst("span[class^=ra-l-]")?.text()?.trim()
                            ?.takeIf { it.isNotBlank() } ?: defaultLang
                        for (a in block.select("a[href]")) {
                            val href = resolveUrl(a.attr("href"), baseUrl) ?: continue
                            val btnName = cleanTitle(a.text()).ifBlank { "Server" }
                            if (btnName.equals("Mega", true) && mirrorPairs.isNotEmpty()) continue
                            val fullLabel = if (langLabel.isNotBlank()) "$langLabel • $btnName" else btnName
                            mirrorPairs.add(href to fullLabel)
                        }
                    }

                    collectMirrorsFromBlock(startP, "")
                    // Also gather immediate sibling language rows (e.g. Tamil / Telugu <p> right below Hindi <p>)
                    var sibling = startP.nextElementSibling()
                    var steps = 0
                    while (sibling != null && steps < 4) {
                        if (sibling.tagName() != "p") break
                        if (sibling.selectFirst("span.ra-ep-title") != null) break
                        if (sibling.selectFirst("span[class^=ra-l-]") != null ||
                            sibling.select("a[href*=zipper], a[href*=animetoonhindi], a[href*=hubcloud]").isNotEmpty()
                        ) {
                            collectMirrorsFromBlock(sibling, "")
                        } else {
                            break
                        }
                        sibling = sibling.nextElementSibling()
                        steps++
                    }
                }

                if (mirrorPairs.isNotEmpty()) {
                    val orderedMirrors = prioritizeMirrorPairs(mirrorPairs.toList())
                    val encodedData = if (orderedMirrors.size == 1) {
                        orderedMirrors.first().first
                    } else {
                        encodeMultiMirrorData(orderedMirrors)
                    }
                    raEpisodes.add(newEpisodeFactory(encodedData, epHeader, seasonNum, epNum, defaultPoster))
                }
            }
            if (raEpisodes.size >= 2) return raEpisodes.take(300)
        }

        // 0b. Plain paragraph/heading Episode rows (e.g. `<p>Episode 01 – The Lawless City</p><p>Hindi Sub – [WatchMultQuality] [HubCloud] [WatchNow] [DLBeta]</p>`)
        val contentArea = doc.selectFirst(".entry-content, .post-content, article, main") ?: doc.body()
        if (contentArea != null) {
            val headingEpRegex = Regex("""^(?:episode|ep\.?)\s*0*(\d{1,3})\b""", RegexOption.IGNORE_CASE)
            val pageTitleSeason = seasonNumRegex.find(doc.title())?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
            val plainEpisodes = ArrayList<Episode>()
            val headerBlocks = contentArea.select("p, h2, h3, h4, h5, div").filter { el ->
                val own = cleanTitle(el.text())
                own.length in 6..140 &&
                    headingEpRegex.containsMatchIn(own) &&
                    el.select("p, h2, h3, h4, h5").size <= 1
            }
            if (headerBlocks.size >= 2) {
                val usedEpNums = HashSet<String>()
                for (block in headerBlocks) {
                    val rawHeader = cleanTitle(block.text())
                    val epNum = headingEpRegex.find(rawHeader)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: continue
                    val mirrorPairs = LinkedHashSet<Pair<String, String>>()

                    fun collectRowMirrors(row: Element) {
                        val rowText = row.text()
                        val langPrefix = Regex("""\b(Hindi\s*FanDub|Hindi\s*Sub|Hindi|Tamil|Telugu|Bengali|Malayalam|English|Japanese|Multi\s*Audio)\b""", RegexOption.IGNORE_CASE)
                            .find(rowText)?.value?.trim().orEmpty()
                        for (a in row.select("a[href]")) {
                            val href = resolveUrl(a.attr("href"), baseUrl) ?: continue
                            if (href == baseUrl) continue
                            val btnName = cleanTitle(a.text()).ifBlank { "Server" }
                            if (btnName.equals("Mega", true) && mirrorPairs.isNotEmpty()) continue
                            val lowerHref = href.lowercase(Locale.ROOT)
                            if (isKnownHosterUrl(href) || lowerHref.contains("zipper") ||
                                lowerHref.contains("animetoonhindi") || btnName.contains("watch", true) ||
                                btnName.contains("hubcloud", true) || btnName.contains("dlbeta", true) ||
                                btnName.contains("download", true)
                            ) {
                                val fullLabel = if (langPrefix.isNotBlank()) "$langPrefix • $btnName" else btnName
                                mirrorPairs.add(href to fullLabel)
                            }
                        }
                    }

                    // Collect links in the heading element itself (if inline) + following sibling rows until <hr> or next Episode heading
                    collectRowMirrors(block)
                    var sib = block.nextElementSibling()
                    var steps = 0
                    while (sib != null && steps < 5) {
                        val tag = sib.tagName().lowercase(Locale.ROOT)
                        if (tag == "hr") break
                        val sibText = cleanTitle(sib.text())
                        if (headingEpRegex.containsMatchIn(sibText)) break
                        collectRowMirrors(sib)
                        sib = sib.nextElementSibling()
                        steps++
                    }

                    if (mirrorPairs.isNotEmpty() && usedEpNums.add("$pageTitleSeason:$epNum:$rawHeader")) {
                        val ordered = prioritizeMirrorPairs(mirrorPairs.toList())
                        val encodedData = if (ordered.size == 1) ordered.first().first else encodeMultiMirrorData(ordered)
                        plainEpisodes.add(newEpisodeFactory(encodedData, rawHeader, pageTitleSeason, epNum, defaultPoster))
                    }
                }
                if (plainEpisodes.size >= 2) return plainEpisodes.take(300)
            }
        }

        // 1. DooPlay / ToroPlay structured season containers (.se-c, .season-block)
        val seasonBlocks = doc.select(".se-c, .season-block, .seasons .season, .tvseason")
        if (seasonBlocks.isNotEmpty()) {
            seasonBlocks.forEachIndexed { sIdx, block ->
                val seasonHeader = block.selectFirst(".se-t, .season-title, h2, h3, .title")?.text().orEmpty()
                val defaultSeason = seasonNumRegex.find(seasonHeader)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: (sIdx + 1)
                val epLinks = block.select("a[href]")
                epLinks.forEachIndexed { eIdx, el ->
                    val epUrl = resolveUrl(el.attr("href"), baseUrl) ?: return@forEachIndexed
                    if (epUrl == baseUrl || !seen.add(epUrl)) return@forEachIndexed
                    val epTitle = cleanTitle(el.attr("title").ifBlank { el.text() })
                        .ifBlank { "Episode ${eIdx + 1}" }
                    if (isJunkLink(epUrl, epTitle, entryUrl, originUrl)) return@forEachIndexed
                    val combined = "$epTitle $epUrl"
                    val seMatch = seasonEpRegex.find(combined)
                    val s = seMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: defaultSeason
                    val e = seMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
                        ?: epNumRegex.find(combined)?.groupValues?.getOrNull(1)?.toIntOrNull()
                        ?: (eIdx + 1)
                    val epPoster = extractImageUrl(el.parent() ?: el, baseUrl) ?: defaultPoster
                    collected.add(newEpisodeFactory(epUrl, epTitle, s, e, epPoster))
                }
            }
            if (collected.size >= 2) return collected.take(300)
        }

        // 2. Standard episode list selectors
        val episodeSelectors = listOf(
            ".episodios li a[href]",
            ".episodes a[href]",
            ".episode-list a[href]",
            ".ep-list a[href]",
            ".ss-list a[href]",
            "a.ep-item[href]",
            "a[href*=/episode]",
            "a[href*=-episode-]",
            "a[href*=episode=]",
            "a[data-episode][href]"
        )

        val rawLinks = ArrayList<Pair<String, String>>()
        for (selector in episodeSelectors) {
            for (el in doc.select(selector)) {
                val epUrl = resolveUrl(el.attr("href"), baseUrl) ?: continue
                if (epUrl == baseUrl || epUrl in seen) continue
                val epTitle = cleanTitle(el.attr("title").ifBlank { el.text() })
                    .ifBlank { "Episode ${rawLinks.size + 1}" }
                if (isJunkLink(epUrl, epTitle, entryUrl, originUrl)) continue
                seen.add(epUrl)
                rawLinks.add(epUrl to epTitle)
            }
            if (rawLinks.size >= 2) break
        }

        // 3. WordPress / Anime-site download & table episodes ("Episode 1", "Ep 01", "S01E01")
        if (rawLinks.size < 2) {
            val contentRoot = doc.selectFirst(".entry-content, .post-content, article, main") ?: doc.body()
            val epLabelRegex = Regex("""\b(?:episode|ep\.?)\s*0*(\d{1,3})\b|\bs\d{1,2}\s*e\d{1,3}\b""", RegexOption.IGNORE_CASE)
            for (a in contentRoot?.select("a[href]").orEmpty()) {
                val anchorText = cleanTitle(a.text().ifBlank { a.attr("title") })
                val rowContext = a.closest("tr")?.text()?.let { cleanTitle(it) }.orEmpty()
                val label = when {
                    epLabelRegex.containsMatchIn(anchorText) -> anchorText
                    rowContext.length in 4..120 && epLabelRegex.containsMatchIn(rowContext) -> {
                        val epMatch = epLabelRegex.find(rowContext)?.value.orEmpty()
                        if (anchorText.isNotBlank() && !anchorText.equals(epMatch, true)) "$epMatch — $anchorText" else epMatch
                    }
                    else -> continue
                }
                val epUrl = resolveUrl(a.attr("href"), baseUrl) ?: continue
                if (epUrl == baseUrl || epUrl in seen) continue
                if (isJunkLink(epUrl, label, entryUrl, originUrl)) continue
                seen.add(epUrl)
                rawLinks.add(epUrl to label)
            }
        }

        if (rawLinks.size < 2) return emptyList()

        return rawLinks.take(300).mapIndexed { index, (epUrl, epTitle) ->
            val combined = "$epTitle $epUrl"
            val seMatch = seasonEpRegex.find(combined)
            val parsedSeason = seMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: seasonNumRegex.find(combined)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: 1
            val parsedEp = seMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
                ?: epNumRegex.find(combined)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: (index + 1)
            newEpisodeFactory(epUrl, epTitle, parsedSeason, parsedEp, defaultPoster)
        }
    }

    /**
     * Decodes Base64-encoded http(s) URLs commonly hidden in `atob("aHR0c...")`,
     * `data-url="aHR0c..."`, or query parameters like `?url=aHR0c...`.
     */
    fun extractBase64Urls(text: String): List<String> {
        val found = LinkedHashSet<String>()
        val b64Regex = Regex("""(aHR0c[A-Za-z0-9+/=_-]{12,})""")
        for (match in b64Regex.findAll(text)) {
            val token = match.groupValues[1]
            val decoded = runCatching {
                val normalized = token.replace('-', '+').replace('_', '/')
                val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
                String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull()?.trim() ?: continue
            if ((decoded.startsWith("http://", true) || decoded.startsWith("https://", true)) &&
                !decoded.contains(" ") && decoded.length in 12..600
            ) {
                found.add(decoded)
            }
        }
        return found.toList()
    }

    fun isKnownHosterUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        return KNOWN_HOSTER_DOMAINS.any { lower.contains(it) }
    }

    const val MULTI_MIRROR_PREFIX = "cs_multi_v1::"

    fun encodeMultiMirrorData(mirrors: List<Pair<String, String>>): String {
        return MULTI_MIRROR_PREFIX + mirrors.joinToString("\n") { (u, lbl) ->
            "${u.trim()}\t${lbl.replace("\t", " ").replace("\n", " ").trim()}"
        }
    }

    fun decodeMultiMirrorData(data: String): List<Pair<String, String>>? {
        if (!data.startsWith(MULTI_MIRROR_PREFIX)) return null
        val body = data.removePrefix(MULTI_MIRROR_PREFIX)
        return body.split("\n").mapNotNull { line ->
            val trimmed = line.trim()
            if (trimmed.isBlank()) return@mapNotNull null
            val parts = trimmed.split("\t", limit = 2)
            val url = parts[0].trim()
            val label = parts.getOrNull(1)?.trim().orEmpty()
            if (url.startsWith("http://", true) || url.startsWith("https://", true)) url to label else null
        }.takeIf { it.isNotEmpty() }
    }

    private fun prioritizeMirrorPairs(mirrors: List<Pair<String, String>>): List<Pair<String, String>> {
        return mirrors.sortedByDescending { (_, label) ->
            val l = label.lowercase(Locale.ROOT)
            var s = 0
            if (l.contains("hindi")) s += 30
            if (l.contains("watchnow")) s += 55
            if (l.contains("dlbeta")) s += 50
            if (l.contains("hubcloud")) s += 45
            if (l.contains("watchmult") || l.contains("multi")) s += 40
            if (l.contains("mega")) s -= 30
            s
        }
    }

    /**
     * Detects an external episode-index archive page linked from a season post
     * (e.g. RareAnimes season posts linking to `https://store.animetoonhindi.com/archives/13238`).
     */
    fun findExternalEpisodeArchiveUrl(doc: Document, baseUrl: String): String? {
        val contentRoot = doc.selectFirst(".entry-content, .post-content, article, main") ?: doc.body()
        val anchors = contentRoot?.select("a[href]") ?: return null
        var fallback: String? = null
        for (a in anchors) {
            val href = resolveUrl(a.attr("href"), baseUrl) ?: continue
            val lower = href.lowercase(Locale.ROOT)
            val text = a.text().lowercase(Locale.ROOT)
            if (lower.contains("store.animetoonhindi.com/archives/") ||
                (lower.contains("/archives/") && (text.contains("watch") || text.contains("episode") || text.contains("multi")))
            ) {
                if (text.contains("watch") || text.contains("multi")) return href
                if (fallback == null && !text.contains("mega")) fallback = href
            }
        }
        return fallback
    }

    /**
     * Fast-path direct stream/download URL converter for open file hosts (Pixeldrain any TLD, Dropbox, etc.)
     * so they work for both ExoPlayer playback AND direct download without extra hops.
     */
    fun resolveDirectFileHostUrl(url: String): Pair<String, String>? {
        val pixeldrainShortMatch = Regex(
            """https?://(?:www\.)?pixeldra\.in/u/([A-Za-z0-9_-]+)""",
            RegexOption.IGNORE_CASE
        ).find(url)
        if (pixeldrainShortMatch != null) {
            val id = pixeldrainShortMatch.groupValues[1]
            return "https://pixeldrain.com/api/file/$id?download" to "Pixeldrain Direct"
        }
        val pixeldrainMatch = Regex(
            """https?://(?:www\.)?(pixeldrain\.(?:com|net|dev|xyz|io))/u/([A-Za-z0-9_-]+)""",
            RegexOption.IGNORE_CASE
        ).find(url)
        if (pixeldrainMatch != null) {
            val host = pixeldrainMatch.groupValues[1].lowercase(Locale.ROOT)
            val id = pixeldrainMatch.groupValues[2]
            return "https://$host/api/file/$id?download" to "Pixeldrain Direct"
        }
        if (url.contains("dropbox.com/", ignoreCase = true) && !url.contains("dl=1")) {
            val direct = if (url.contains("dl=0")) url.replace("dl=0", "dl=1")
            else if (url.contains("?")) "$url&dl=1" else "$url?dl=1"
            return direct to "Dropbox Direct"
        }
        return null
    }

    /**
     * Scans a movie/episode/mirror page for Watch/Download/Server/Hoster buttons.
     */
    fun collectWatchAndDownloadButtons(
        doc: Document,
        pageUrl: String,
        originUrl: String
    ): List<DiscoveredButtonLink> {
        val pageHost = runCatching { URI(pageUrl).host?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
        val seen = LinkedHashSet<String>()
        val results = ArrayList<DiscoveredButtonLink>()

        val linkSelectors = listOf(
            ".entry-content a[href]",
            ".post-content a[href]",
            ".download-links a[href]",
            ".downloads a[href]",
            ".links a[href]",
            ".servers a[href]",
            ".btn[href]",
            "a.button[href]",
            "a.btn[href]",
            "main a[href]",
            "article a[href]",
            "a[href]"
        )

        val candidates = LinkedHashSet<Element>()
        for (sel in linkSelectors) {
            candidates.addAll(doc.select(sel))
            if (candidates.size >= 120) break
        }

        for (a in candidates) {
            if (a.parents().any { it.tagName() in setOf("nav", "footer", "header") }) continue
            val href = resolveUrl(a.attr("href"), pageUrl) ?: continue
            if (href == pageUrl || href in seen) continue
            val lowerHref = href.lowercase(Locale.ROOT)
            if (lowerHref.contains("facebook.com") || lowerHref.contains("twitter.com") ||
                lowerHref.contains("instagram.com") || lowerHref.contains("t.me/") ||
                lowerHref.contains("telegram") || lowerHref.contains("whatsapp") ||
                lowerHref.contains("imdb.com") || lowerHref.contains("themoviedb.org") ||
                lowerHref.contains("wikipedia.org") || lowerHref.contains("/genre/") ||
                lowerHref.contains("/tag/") || lowerHref.contains("/category/") ||
                lowerHref.contains("/page/") || lowerHref.endsWith(".jpg") ||
                lowerHref.endsWith(".png") || lowerHref.endsWith(".webp")
            ) continue

            val label = cleanTitle(
                a.text().ifBlank { a.attr("title").ifBlank { a.attr("aria-label") } }
            )
            val lowerLabel = label.lowercase(Locale.ROOT)
            val hoster = isKnownHosterUrl(href)
            val hasWatchKeyword = WATCH_DOWNLOAD_KEYWORDS.any { lowerLabel.contains(it) || lowerHref.contains(it) }

            val hrefHost = runCatching { URI(href).host?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
            val intermediatePath = Regex(
                """/(download|watch|play|link|links|dl|mirror|get|go|out|redirect|embed|player|file|drive|cloud|pack|archives|episode|ep|d|f|v)/""",
                RegexOption.IGNORE_CASE
            ).containsMatchIn(lowerHref)

            // Also treat button-styled anchors or external content-area links on movie pages as valid mirror hops
            val isStyledButton = a.hasClass("btn") || a.hasClass("button") || a.hasClass("maxbutton") ||
                a.hasClass("dwd-button") || a.hasClass("dl-btn") || a.hasClass("wp-block-button__link") ||
                a.selectFirst("button") != null || a.parent()?.tagName() in setOf("h3", "h4", "h5", "strong")

            if (hoster || isStyledButton || (hasWatchKeyword && (intermediatePath || hrefHost != pageHost || label.length in 2..80))) {
                seen.add(href)
                results.add(
                    DiscoveredButtonLink(
                        url = href,
                        label = label.ifBlank { hrefHost.ifBlank { "Server" } }.take(48),
                        isKnownHoster = hoster,
                        isIntermediatePage = !hoster && (intermediatePath || hasWatchKeyword || isStyledButton)
                    )
                )
            }
        }

        // Prioritize known hosters and explicit high-res download/watch buttons
        return results.sortedByDescending { btn ->
            var score = 0
            if (btn.isKnownHoster) score += 100
            val l = btn.label.lowercase(Locale.ROOT)
            if (l.contains("hubcloud") || l.contains("gdflix") || l.contains("vcloud") || l.contains("pixeldrain")) score += 45
            if (l.contains("1080p") || l.contains("4k") || l.contains("2160p")) score += 30
            if (l.contains("720p")) score += 25
            if (l.contains("480p")) score += 15
            if (l.contains("instant") || l.contains("direct") || l.contains("fast") || l.contains("watch") || l.contains("online")) score += 25
            score
        }
    }

    /**
     * Collects URLs hidden inside onclick="..." attributes on buttons/divs/anchors.
     */
    fun collectOnClickUrls(doc: Document, pageUrl: String): List<String> {
        val out = LinkedHashSet<String>()
        val urlRegex = Regex("""(?:window\.open|location\.href|window\.location|openLink)\s*[=(]\s*['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE)
        for (el in doc.select("[onclick]")) {
            val attr = el.attr("onclick")
            urlRegex.findAll(attr).forEach { m ->
                resolveUrl(m.groupValues[1], pageUrl)?.let { u ->
                    if (u != pageUrl && !u.contains("facebook.com") && !u.contains("t.me/")) {
                        out.add(u)
                    }
                }
            }
        }
        return out.toList()
    }

    /**
     * Collects hidden-field download/continue/verify forms used by movie link shorteners.
     */
    fun collectFormSubmits(doc: Document, pageUrl: String): List<DiscoveredFormSubmit> {
        val out = ArrayList<DiscoveredFormSubmit>()
        for (form in doc.select("form")) {
            // Skip search & login/comment forms
            if (form.selectFirst("input[type=search], input[name=s], input[type=password], textarea") != null) continue
            val hiddenInputs = form.select("input[type=hidden][name]")
            val submitText = form.select("button, input[type=submit]").text().lowercase(Locale.ROOT)
            val action = resolveUrl(form.attr("action").ifBlank { pageUrl }, pageUrl) ?: continue
            val looksLikeDownloadForm = hiddenInputs.isNotEmpty() ||
                submitText.contains("download") || submitText.contains("continue") ||
                submitText.contains("get link") || submitText.contains("verify") ||
                submitText.contains("generate") || submitText.contains("watch")
            if (!looksLikeDownloadForm) continue

            val fields = LinkedHashMap<String, String>()
            for (inp in form.select("input[name]")) {
                val n = inp.attr("name").trim()
                if (n.isNotBlank()) fields[n] = inp.attr("value")
            }
            val method = form.attr("method").trim().ifBlank { "POST" }
            out.add(DiscoveredFormSubmit(actionUrl = action, method = method, fields = fields))
        }
        return out
    }

    /**
     * Detects client-side redirects (`<meta http-equiv="refresh">`, `window.location`, `location.replace`).
     */
    fun extractRedirectTarget(doc: Document, pageUrl: String): String? {
        val metaRefresh = doc.selectFirst("meta[http-equiv~=refresh i]")?.attr("content")
        if (!metaRefresh.isNullOrBlank()) {
            val urlPart = Regex("""url\s*=\s*['"]?([^'"\s;]+)""", RegexOption.IGNORE_CASE)
                .find(metaRefresh)?.groupValues?.getOrNull(1)
            resolveUrl(urlPart, pageUrl)?.let { if (it != pageUrl) return it }
        }

        val html = doc.html()
        val jsRedirectRegex = Regex(
            """(?:window\.location(?:\.href)?|location\.replace|location\.assign)\s*[=(]\s*['"](https?://[^'"]+|/[^'"]+)['"]""",
            RegexOption.IGNORE_CASE
        )
        val jsTarget = jsRedirectRegex.find(html)?.groupValues?.getOrNull(1)
        return resolveUrl(jsTarget, pageUrl)?.takeIf { it != pageUrl }
    }

    fun inferQualityInt(label: String, url: String): Int {
        val combined = "$label $url"
        val q = getQualityFromName(combined)
        if (q != Qualities.Unknown.value) return q
        val lower = combined.lowercase(Locale.ROOT)
        return when {
            lower.contains("2160") || lower.contains("4k") -> Qualities.P2160.value
            lower.contains("1440") -> Qualities.P1440.value
            lower.contains("1080") -> Qualities.P1080.value
            lower.contains("720") -> Qualities.P720.value
            lower.contains("480") -> Qualities.P480.value
            lower.contains("360") -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
    }
}
