package com.lagradost.cloudstream3.providers

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.extractors.helper.JwPlayerHelper
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.httpsify
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/**
 * Universal MainAPI provider for any user-added custom website URL in Settings -> Custom Websites.
 * Parses movie/series/video catalogs, supports search and pagination, resolves episodes,
 * and extracts playable streams via HTML/JS parsing, CloudStream built-in extractors,
 * and a WebView stream-sniffer fallback so videos play natively inside the app player.
 */
class CustomWebWebsiteProvider(
    siteName: String,
    private val entryUrl: String
) : MainAPI() {

    private val originUrl: String = runCatching {
        val uri = URI(entryUrl)
        val portPart = if (uri.port != -1 && uri.port != 80 && uri.port != 443) ":${uri.port}" else ""
        "${uri.scheme}://${uri.host}$portPart"
    }.getOrElse { entryUrl.trimEnd('/') }

    override var name: String = siteName
    override var mainUrl: String = originUrl
    override var lang: String = "en"
    override val hasMainPage: Boolean = true
    override val hasQuickSearch: Boolean = true
    override val hasDownloadSupport: Boolean = true
    override val hasChromecastSupport: Boolean = true
    override val supportedTypes: Set<TvType> = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.Live,
        TvType.Others
    )

    override val mainPage: List<MainPageData> = listOf(
        MainPageData(name = siteName, data = entryUrl, horizontalImages = false)
    )

    private val cfKiller by lazy { CloudflareKiller() }

    private data class ScrapedCard(
        val title: String,
        val url: String,
        val posterUrl: String?,
        val tvType: TvType
    )

    private data class SearchFormConfig(
        val actionUrl: String,
        val paramName: String
    )

    @Volatile
    private var cachedHomeCards: List<ScrapedCard> = emptyList()

    @Volatile
    private var detectedSearchForm: SearchFormConfig? = null

    @Volatile
    private var nextPagePattern: String? = null

    private fun defaultHeaders(referer: String = "$originUrl/"): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9",
        "Referer" to referer
    )

    private suspend fun fetchDocument(url: String, referer: String = "$originUrl/"): Document? {
        val headers = defaultHeaders(referer)
        val initial = runCatching {
            app.get(url, headers = headers, timeout = 20)
        }.getOrNull()

        val initialText = initial?.text.orEmpty()
        val looksBlocked = initial == null ||
            initial.code in listOf(403, 503, 429) ||
            initialText.contains("Just a moment...", ignoreCase = true) ||
            initialText.contains("cf-browser-verification", ignoreCase = true) ||
            initialText.contains("challenge-platform", ignoreCase = true)

        if (!looksBlocked && initialText.isNotBlank()) {
            return Jsoup.parse(initialText, initial?.url ?: url)
        }

        val cfResponse = runCatching {
            app.get(url, headers = headers, interceptor = cfKiller, timeout = 25)
        }.getOrNull()

        val cfText = cfResponse?.text.orEmpty()
        if (cfText.isNotBlank() && !cfText.contains("Just a moment...", ignoreCase = true)) {
            return Jsoup.parse(cfText, cfResponse?.url ?: url)
        }

        return initialText.takeIf { it.isNotBlank() }?.let { Jsoup.parse(it, initial?.url ?: url) }
    }

    private suspend fun fetchRenderedDocumentWithWebView(url: String): Document? {
        var capturedHtml: String? = null
        val resolver = WebViewResolver(
            interceptUrl = Regex("^$"),
            additionalUrls = emptyList(),
            useOkhttp = false,
            script = """
                (function() {
                    if (document.readyState === 'complete' && document.body && document.body.innerHTML.length > 400) {
                        return document.documentElement.outerHTML;
                    }
                    return '';
                })();
            """.trimIndent(),
            scriptCallback = { raw ->
                if (capturedHtml == null && raw.length > 500 && raw != "null" && raw != "\"\"") {
                    capturedHtml = unescapeJsString(raw)
                }
            },
            timeout = 10_000L
        )
        runCatching {
            resolver.resolveUsingWebView(url = url, referer = "$originUrl/") {
                capturedHtml != null
            }
        }
        return capturedHtml?.let { Jsoup.parse(it, url) }
    }

    private fun unescapeJsString(raw: String): String {
        val trimmed = raw.trim()
        val unwrapped = if (trimmed.startsWith("\"") && trimmed.endsWith("\"") && trimmed.length >= 2) {
            trimmed.substring(1, trimmed.length - 1)
        } else {
            trimmed
        }
        return unwrapped
            .replace("\\u003C", "<")
            .replace("\\u003c", "<")
            .replace("\\u003E", ">")
            .replace("\\u003e", ">")
            .replace("\\u0026", "&")
            .replace("\\\"", "\"")
            .replace("\\/", "/")
            .replace("\\n", "\n")
            .replace("\\t", "\t")
    }

    private fun resolveUrl(raw: String?, baseUrl: String): String? {
        val cleaned = raw?.trim()?.replace("\\/", "/")?.takeIf { it.isNotBlank() } ?: return null
        if (cleaned.startsWith("javascript:", true) ||
            cleaned.startsWith("mailto:", true) ||
            cleaned.startsWith("tel:", true) ||
            cleaned.startsWith("data:", true) ||
            cleaned.startsWith("#")
        ) return null
        val resolved = when {
            cleaned.startsWith("http://", true) || cleaned.startsWith("https://", true) -> cleaned
            cleaned.startsWith("//") -> "https:$cleaned"
            else -> runCatching { URI(baseUrl).resolve(cleaned).toASCIIString() }.getOrNull()
        } ?: return null
        return resolved.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
    }

    private fun isJunkLink(url: String, title: String): Boolean {
        val lowerUrl = url.lowercase(Locale.ROOT)
        val lowerTitle = title.lowercase(Locale.ROOT).trim()
        if (lowerTitle.length < 2 || lowerTitle.length > 140) return true
        val junkPaths = listOf(
            "/login", "/signin", "/sign-in", "/register", "/signup", "/sign-up",
            "/account", "/profile", "/contact", "/about", "/privacy", "/terms",
            "/dmca", "/faq", "/help", "/support", "/policy", "/copyright",
            "/wp-login", "/wp-admin", "/feed", "/rss", "/sitemap", "/cart", "/checkout",
            "facebook.com", "twitter.com", "x.com/", "instagram.com", "t.me/",
            "telegram.me", "discord.gg", "whatsapp.com", "mailto:"
        )
        if (junkPaths.any { lowerUrl.contains(it) }) return true

        val junkTitles = setOf(
            "home", "login", "sign in", "register", "sign up", "contact", "contact us",
            "about", "about us", "privacy", "privacy policy", "terms", "dmca", "faq",
            "menu", "search", "more", "view all", "see all", "next", "previous", "prev",
            "back", "close", "share", "download app", "join telegram"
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

    private fun extractImageUrl(container: Element, baseUrl: String): String? {
        val imgs = container.select("img")
        for (img in imgs) {
            val candidates = listOf(
                img.attr("data-src"),
                img.attr("data-lazy-src"),
                img.attr("data-original"),
                img.attr("data-thumb"),
                img.attr("data-bg"),
                img.attr("data-srcset").substringBefore(",").substringBefore(" "),
                img.attr("srcset").substringBefore(",").substringBefore(" "),
                img.attr("src")
            )
            for (cand in candidates) {
                val resolved = resolveUrl(cand, baseUrl) ?: continue
                val lower = resolved.lowercase(Locale.ROOT)
                if (lower.contains("1x1") || lower.contains("pixel.") || lower.contains("spacer") ||
                    lower.contains("blank.") || lower.contains("loader.") || lower.contains("loading.") ||
                    lower.endsWith(".svg")
                ) continue
                return resolved
            }
        }

        // Check CSS background-image on container or child
        val styled = listOf(container) + container.select("[style*=background], [data-bg], [data-background]")
        val bgRegex = Regex("""url\(['"]?([^'")]+)['"]?\)""", RegexOption.IGNORE_CASE)
        for (el in styled) {
            val dataBg = resolveUrl(el.attr("data-bg").ifBlank { el.attr("data-background") }, baseUrl)
            if (dataBg != null && !dataBg.lowercase(Locale.ROOT).endsWith(".svg")) return dataBg
            val style = el.attr("style")
            val match = bgRegex.find(style)?.groupValues?.getOrNull(1)
            val resolved = resolveUrl(match, baseUrl)
            if (resolved != null && !resolved.lowercase(Locale.ROOT).endsWith(".svg")) return resolved
        }
        return null
    }

    private fun cleanTitle(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.replace(Regex("""\s+"""), " ")
            .replace(Regex("""^(Watch|Stream|Download)\s+""", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun inferTvType(url: String, title: String): TvType {
        val combined = "${url.lowercase(Locale.ROOT)} ${title.lowercase(Locale.ROOT)}"
        return when {
            combined.contains("/anime") -> TvType.Anime
            combined.contains("/live") || combined.contains("/channel") || combined.contains("live tv") -> TvType.Live
            combined.contains("/series") ||
                combined.contains("/tv/") ||
                combined.contains("/tv-") ||
                combined.contains("/show") ||
                combined.contains("/drama") ||
                combined.contains("/season") ||
                combined.contains("/episode") ||
                Regex("""\bs\d{1,2}e\d{1,2}\b|\bseason\s*\d+\b""", RegexOption.IGNORE_CASE).containsMatchIn(title) ->
                TvType.TvSeries
            else -> TvType.Movie
        }
    }

    private fun detectSearchAndPagination(doc: Document, baseUrl: String) {
        if (detectedSearchForm == null) {
            val forms = doc.select("form")
            for (form in forms) {
                val input = form.selectFirst(
                    "input[type=search], input[name=s], input[name=q], input[name=keyword], " +
                        "input[name=search], input[name=query], input[placeholder*=search i]"
                ) ?: continue
                val paramName = input.attr("name").trim().ifBlank { "s" }
                val rawAction = form.attr("action").trim()
                val actionUrl = resolveUrl(rawAction.ifBlank { originUrl }, baseUrl) ?: originUrl
                detectedSearchForm = SearchFormConfig(actionUrl = actionUrl, paramName = paramName)
                break
            }
        }

        if (nextPagePattern == null) {
            val nextHref = doc.selectFirst("a[rel=next], a.next, .pagination a.next, .nav-previous a, a:matchesOwn(^(Next|»|›)$)")
                ?.attr("href")
            val resolvedNext = resolveUrl(nextHref, baseUrl)
            if (resolvedNext != null && (resolvedNext.contains("/page/2") || resolvedNext.contains("page=2") || resolvedNext.contains("paged=2"))) {
                nextPagePattern = resolvedNext
            }
        }
    }

    private fun extractCards(doc: Document, baseUrl: String): List<ScrapedCard> {
        val seenUrls = HashSet<String>()
        val results = ArrayList<ScrapedCard>()

        fun tryAddCard(container: Element, anchor: Element) {
            val rawHref = anchor.attr("href").ifBlank { container.attr("data-href") }
            val resolvedUrl = resolveUrl(rawHref, baseUrl) ?: return
            if (resolvedUrl in seenUrls) return

            val poster = extractImageUrl(container, baseUrl) ?: extractImageUrl(anchor, baseUrl)
            val titleCandidate = listOfNotNull(
                container.selectFirst("h1, h2, h3, h4, h5, .title, .name, .film-name, .entry-title, .movie-title, .video-title, .mli-info h2, .data h3, figcaption")?.text(),
                anchor.attr("title"),
                anchor.attr("aria-label"),
                container.selectFirst("img")?.attr("alt"),
                anchor.text()
            ).map { cleanTitle(it) }.firstOrNull { it.length >= 2 } ?: return

            if (isJunkLink(resolvedUrl, titleCandidate)) return
            // Require a poster or clear media URL pattern to avoid nav links
            val looksLikeMediaUrl = Regex(
                """/(movie|movies|film|films|watch|video|videos|series|tv|show|anime|drama|episode|stream|play|title|detail|post|view)/|-\d{4}|/\d{3,}""",
                RegexOption.IGNORE_CASE
            ).containsMatchIn(resolvedUrl)
            if (poster == null && !looksLikeMediaUrl) return

            seenUrls.add(resolvedUrl)
            results.add(
                ScrapedCard(
                    title = titleCandidate.take(120),
                    url = resolvedUrl,
                    posterUrl = poster,
                    tvType = inferTvType(resolvedUrl, titleCandidate)
                )
            )
        }

        val cardSelectors = listOf(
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
            ".poster",
            ".item",
            "figure",
            ".card"
        )

        for (selector in cardSelectors) {
            val elements = doc.select(selector)
            for (el in elements) {
                if (el.parents().any { it.tagName() in setOf("nav", "footer") }) continue
                val anchor = el.selectFirst("a[href]") ?: if (el.tagName() == "a") el else continue
                tryAddCard(el, anchor)
            }
            if (results.size >= 16) break
        }

        // Generic fallback: any <a> with an <img> inside main content
        if (results.size < 6) {
            val anchors = doc.select("a[href]")
            for (anchor in anchors) {
                if (anchor.parents().any { it.tagName() in setOf("nav", "footer") }) continue
                if (anchor.selectFirst("img, picture") != null || anchor.hasAttr("title")) {
                    val parentCard = anchor.parent()?.takeIf { it.select("a[href]").size <= 3 } ?: anchor
                    tryAddCard(parentCard, anchor)
                }
            }
        }

        // Direct single watch page fallback (if user added a direct video page URL)
        if (results.isEmpty() && pageHasPlayableHints(doc)) {
            val pageTitle = cleanTitle(
                doc.selectFirst("meta[property=og:title]")?.attr("content")
                    ?: doc.selectFirst("h1")?.text()
                    ?: doc.title()
            ).ifBlank { name }
            val pagePoster = resolveUrl(doc.selectFirst("meta[property=og:image]")?.attr("content"), baseUrl)
                ?: extractImageUrl(doc.body(), baseUrl)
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

    private fun pageHasPlayableHints(doc: Document): Boolean {
        if (doc.selectFirst("video, source[src], iframe[src], iframe[data-src]") != null) return true
        val html = doc.html()
        return MEDIA_URL_REGEX.containsMatchIn(html)
    }

    private fun toSearchResponse(card: ScrapedCard): SearchResponse {
        return when (card.tvType) {
            TvType.TvSeries, TvType.Anime -> {
                newTvSeriesSearchResponse(name = card.title, url = card.url, type = card.tvType, fix = false) {
                    this.posterUrl = card.posterUrl
                }
            }
            else -> {
                newMovieSearchResponse(name = card.title, url = card.url, type = card.tvType, fix = false) {
                    this.posterUrl = card.posterUrl
                }
            }
        }
    }

    private fun buildPaginatedUrl(baseUrl: String, page: Int): String? {
        if (page <= 1) return baseUrl
        val pattern = nextPagePattern
        if (pattern != null) {
            return when {
                pattern.contains("/page/2") -> pattern.replace("/page/2", "/page/$page")
                pattern.contains("paged=2") -> pattern.replace("paged=2", "paged=$page")
                pattern.contains("page=2") -> pattern.replace("page=2", "page=$page")
                else -> null
            }
        }
        val cleanBase = baseUrl.trimEnd('/')
        return if (cleanBase.contains("?")) "$cleanBase&page=$page" else "$cleanBase/page/$page/"
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val targetUrl = buildPaginatedUrl(request.data.ifBlank { entryUrl }, page)
            ?: return newHomePageResponse(emptyList<HomePageList>(), hasNext = false)

        var doc = fetchDocument(targetUrl)
        var cards = doc?.let { extractCards(it, it.location().ifBlank { targetUrl }) }.orEmpty()

        // SPA / JS-rendered homepage fallback on page 1
        if (page == 1 && cards.isEmpty()) {
            doc = fetchRenderedDocumentWithWebView(targetUrl)
            cards = doc?.let { extractCards(it, it.location().ifBlank { targetUrl }) }.orEmpty()
        }

        if (doc != null && page == 1) {
            detectSearchAndPagination(doc, doc.location().ifBlank { targetUrl })
            if (cards.isNotEmpty()) {
                cachedHomeCards = cards
            }
        }

        if (cards.isEmpty()) {
            return newHomePageResponse(emptyList<HomePageList>(), hasNext = false)
        }

        val sections = if (page == 1 && cards.size > 16) {
            val movies = cards.filter { it.tvType == TvType.Movie || it.tvType == TvType.Live || it.tvType == TvType.Others }
            val series = cards.filter { it.tvType == TvType.TvSeries || it.tvType == TvType.Anime }
            buildList {
                add(
                    HomePageList(
                        name = "$name — Featured",
                        list = cards.take(24).map(::toSearchResponse),
                        isHorizontalImages = false
                    )
                )
                if (movies.size >= 4 && series.size >= 4) {
                    add(
                        HomePageList(
                            name = "$name — Movies",
                            list = movies.take(24).map(::toSearchResponse),
                            isHorizontalImages = false
                        )
                    )
                    add(
                        HomePageList(
                            name = "$name — Series & Shows",
                            list = series.take(24).map(::toSearchResponse),
                            isHorizontalImages = false
                        )
                    )
                } else if (cards.size > 24) {
                    add(
                        HomePageList(
                            name = "$name — More Titles",
                            list = cards.drop(24).take(30).map(::toSearchResponse),
                            isHorizontalImages = false
                        )
                    )
                }
            }
        } else {
            listOf(
                HomePageList(
                    name = name,
                    list = cards.take(40).map(::toSearchResponse),
                    isHorizontalImages = false
                )
            )
        }

        val hasMore = cards.size >= 8 && page < 5
        return newHomePageResponse(sections, hasNext = hasMore)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(cleanQuery, "UTF-8")

        val candidateUrls = LinkedHashSet<String>()
        detectedSearchForm?.let { form ->
            val sep = if (form.actionUrl.contains("?")) "&" else "?"
            candidateUrls.add("${form.actionUrl}$sep${form.paramName}=$encoded")
        }
        candidateUrls.add("$originUrl/?s=$encoded")
        candidateUrls.add("$originUrl/search?q=$encoded")
        candidateUrls.add("$originUrl/search?keyword=$encoded")
        candidateUrls.add("$originUrl/search/$encoded")

        for (searchUrl in candidateUrls) {
            val doc = fetchDocument(searchUrl) ?: continue
            val cards = extractCards(doc, doc.location().ifBlank { searchUrl })
            if (cards.isNotEmpty()) {
                val queryTokens = cleanQuery.lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.length >= 2 }
                val prioritized = cards.sortedByDescending { card ->
                    val lower = card.title.lowercase(Locale.ROOT)
                    queryTokens.count { lower.contains(it) }
                }
                return prioritized.take(30).map(::toSearchResponse)
            }
        }

        // Local fallback over cached homepage cards (fetch homepage once if cache empty)
        if (cachedHomeCards.isEmpty()) {
            val homeDoc = fetchDocument(entryUrl)
            if (homeDoc != null) {
                cachedHomeCards = extractCards(homeDoc, homeDoc.location().ifBlank { entryUrl })
            }
        }
        val needle = cleanQuery.lowercase(Locale.ROOT)
        return cachedHomeCards
            .filter { it.title.lowercase(Locale.ROOT).contains(needle) }
            .take(30)
            .map(::toSearchResponse)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        if (query.trim().length < 2) return emptyList()
        return search(query).take(12)
    }

    private fun extractEpisodes(doc: Document, baseUrl: String, defaultPoster: String?): List<Episode> {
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

        val seen = LinkedHashSet<String>()
        val rawLinks = ArrayList<Pair<String, String>>()

        for (selector in episodeSelectors) {
            val els = doc.select(selector)
            for (el in els) {
                val epUrl = resolveUrl(el.attr("href"), baseUrl) ?: continue
                if (epUrl == baseUrl || epUrl in seen) continue
                val epTitle = cleanTitle(
                    el.attr("title").ifBlank { el.text() }
                ).ifBlank { "Episode ${rawLinks.size + 1}" }
                if (isJunkLink(epUrl, epTitle)) continue
                seen.add(epUrl)
                rawLinks.add(epUrl to epTitle)
            }
            if (rawLinks.size >= 2) break
        }

        if (rawLinks.size < 2) return emptyList()

        val seasonEpRegex = Regex("""s(\d{1,2})\s*[ex]\s*(\d{1,3})""", RegexOption.IGNORE_CASE)
        val epNumRegex = Regex("""(?:episode|ep\.?|e)\s*[-:#]?\s*(\d{1,3})""", RegexOption.IGNORE_CASE)
        val seasonNumRegex = Regex("""(?:season|s)\s*[-:#]?\s*(\d{1,2})""", RegexOption.IGNORE_CASE)

        return rawLinks.take(200).mapIndexed { index, (epUrl, epTitle) ->
            val combined = "$epTitle $epUrl"
            val seMatch = seasonEpRegex.find(combined)
            val parsedSeason = seMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: seasonNumRegex.find(combined)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: 1
            val parsedEp = seMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
                ?: epNumRegex.find(combined)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: (index + 1)

            newEpisode(
                url = epUrl,
                initializer = {
                    this.name = epTitle
                    this.season = parsedSeason
                    this.episode = parsedEp
                    this.posterUrl = defaultPoster
                },
                fix = false
            )
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = fetchDocument(url) ?: fetchRenderedDocumentWithWebView(url) ?: return null
        val pageUrl = doc.location().ifBlank { url }

        val rawTitle = doc.selectFirst("meta[property=og:title]")?.attr("content")
            ?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: doc.title()
        val title = cleanTitle(rawTitle.substringBefore(" | ").substringBefore(" - $name"))
            .ifBlank { name }

        val poster = resolveUrl(doc.selectFirst("meta[property=og:image]")?.attr("content"), pageUrl)
            ?: doc.selectFirst(".poster, .thumb, .film-poster, article")?.let { extractImageUrl(it, pageUrl) }
            ?: extractImageUrl(doc.body(), pageUrl)

        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")
            ?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[name=description]")?.attr("content")
                ?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst(".synopsis, .description, .plot, .film-description, .entry-content p, article p")
                ?.text()?.trim()?.takeIf { it.length > 20 }

        val yearText = doc.selectFirst(".year, .date, [itemprop=datePublished], .meta")?.text()
            ?: doc.selectFirst("h1")?.text()
            ?: title
        val year = Regex("""\b(19\d{2}|20\d{2})\b""").find(yearText)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val tags = doc.select(".genres a, .sgeneros a, .tags a, a[rel=tag], a[href*=/genre/]")
            .map { it.text().trim() }
            .filter { it.length in 2..28 }
            .distinct()
            .take(8)

        val recommendations = doc.select(".related article, .related .item, .recommendations .item, .srelacionados article")
            .mapNotNull { el ->
                val anchor = el.selectFirst("a[href]") ?: return@mapNotNull null
                val recUrl = resolveUrl(anchor.attr("href"), pageUrl) ?: return@mapNotNull null
                if (recUrl == pageUrl) return@mapNotNull null
                val recTitle = cleanTitle(anchor.attr("title").ifBlank { el.selectFirst("h2,h3,h4,.title")?.text() ?: anchor.text() })
                if (isJunkLink(recUrl, recTitle)) return@mapNotNull null
                val recPoster = extractImageUrl(el, pageUrl)
                toSearchResponse(ScrapedCard(recTitle, recUrl, recPoster, inferTvType(recUrl, recTitle)))
            }
            .distinctBy { it.url }
            .take(12)

        val episodes = extractEpisodes(doc, pageUrl, poster)
        if (episodes.size >= 2) {
            return newTvSeriesLoadResponse(
                name = title,
                url = pageUrl,
                type = TvType.TvSeries,
                episodes = episodes
            ) {
                this.posterUrl = poster
                this.backgroundPosterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                if (recommendations.isNotEmpty()) this.recommendations = recommendations
            }
        }

        val tvType = inferTvType(pageUrl, title).let {
            if (it == TvType.TvSeries) TvType.Movie else it
        }
        return newMovieLoadResponse(
            name = title,
            url = pageUrl,
            type = tvType,
            dataUrl = pageUrl
        ) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.plot = plot
            this.year = year
            this.tags = tags
            if (recommendations.isNotEmpty()) this.recommendations = recommendations
        }
    }

    private suspend fun emitPlayableStream(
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
        // Skip obvious non-video assets
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") ||
            lower.endsWith(".webp") || lower.endsWith(".gif") || lower.endsWith(".svg") ||
            lower.endsWith(".css") || lower.endsWith(".js") || lower.contains("google-analytics") ||
            lower.contains("doubleclick.net") || lower.contains("googlesyndication")
        ) return false

        if (!emittedUrls.add(cleanUrl)) return false

        val mergedHeaders = LinkedHashMap<String, String>().apply {
            put("User-Agent", headers["User-Agent"] ?: USER_AGENT)
            headers.forEach { (k, v) ->
                if (!k.equals("Host", true) && !k.equals("Content-Length", true)) {
                    put(k, v)
                }
            }
        }

        val isHls = lower.contains(".m3u8") || lower.contains("m3u8") || lower.contains("master.txt")
        val isDash = lower.contains(".mpd")

        if (isHls) {
            val generated = runCatching {
                M3u8Helper.generateM3u8(
                    source = this.name,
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
                    source = this.name,
                    name = label,
                    url = cleanUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = refererUrl
                    this.headers = mergedHeaders
                    this.quality = getQualityFromName(cleanUrl)
                }
            )
            return true
        }

        val linkType = if (isDash) ExtractorLinkType.DASH else ExtractorLinkType.VIDEO
        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = label,
                url = cleanUrl,
                type = linkType
            ) {
                this.referer = refererUrl
                this.headers = mergedHeaders
                this.quality = getQualityFromName(cleanUrl).takeIf { it != Qualities.Unknown.value }
                    ?: Qualities.Unknown.value
            }
        )
        return true
    }

    private suspend fun scanHtmlForMedia(
        doc: Document,
        pageUrl: String,
        refererUrl: String,
        emittedUrls: MutableSet<String>,
        emittedSubs: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Pair<Boolean, List<String>> {
        var found = false
        val embedUrls = LinkedHashSet<String>()
        val headers = defaultHeaders(refererUrl)

        // 1. Subtitles from <track> and raw HTML
        doc.select("track[src]").forEach { track ->
            val subUrl = resolveUrl(track.attr("src"), pageUrl) ?: return@forEach
            if (emittedSubs.add(subUrl)) {
                val langLabel = track.attr("label").ifBlank { track.attr("srclang").ifBlank { "Subtitles" } }
                subtitleCallback.invoke(newSubtitleFile(langLabel, subUrl))
            }
        }

        // 2. Direct <video> and <source> tags
        doc.select("video[src], video source[src], source[src]").forEach { el ->
            val src = resolveUrl(el.attr("src"), pageUrl) ?: return@forEach
            val qualityLabel = el.attr("label").ifBlank { el.attr("size") }
            val label = if (qualityLabel.isNotBlank()) "${this.name} ($qualityLabel)" else "${this.name} Direct"
            if (emitPlayableStream(src, pageUrl, headers, label, emittedUrls, callback)) {
                found = true
            }
        }

        // 3. Direct media download/watch links
        doc.select("a[href]").forEach { a ->
            val href = resolveUrl(a.attr("href"), pageUrl) ?: return@forEach
            val lower = href.lowercase(Locale.ROOT)
            if (DIRECT_STREAM_EXT_REGEX.containsMatchIn(lower)) {
                if (emitPlayableStream(href, pageUrl, headers, "${this.name} Stream", emittedUrls, callback)) {
                    found = true
                }
            }
        }

        // 4. Scripts (raw + unpacked JS + JWPlayer)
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
                    name = this.name,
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

        // Regex scan for direct stream URLs inside JS / JSON
        val unescapedText = combinedText.replace("\\/", "/")
        MEDIA_URL_REGEX.findAll(unescapedText).forEach { match ->
            val candidate = match.value.trimEnd('"', '\'', '\\', ')', ',', ' ')
            if (emitPlayableStream(candidate, pageUrl, headers, "${this.name} HLS/MP4", emittedUrls, callback)) {
                found = true
            }
        }
        SUBTITLE_URL_REGEX.findAll(unescapedText).forEach { match ->
            val subUrl = match.value.trimEnd('"', '\'', '\\', ')', ',', ' ')
            if (emittedSubs.add(subUrl)) {
                subtitleCallback.invoke(newSubtitleFile("Subtitles", subUrl))
            }
        }

        // 5. Collect iframes & player embed attributes
        doc.select("iframe[src], iframe[data-src], iframe[data-lazy-src], [data-embed], [data-video], [data-player-src]").forEach { el ->
            val candidates = listOf(
                el.attr("src"),
                el.attr("data-src"),
                el.attr("data-lazy-src"),
                el.attr("data-embed"),
                el.attr("data-video"),
                el.attr("data-player-src")
            )
            for (cand in candidates) {
                val resolved = resolveUrl(cand, pageUrl) ?: continue
                val lower = resolved.lowercase(Locale.ROOT)
                if (lower.contains("googletagmanager") || lower.contains("facebook.com/plugins") ||
                    lower.contains("disqus.com") || lower.contains("recaptcha") ||
                    lower.contains("doubleclick") || lower.contains("adservice")
                ) continue
                embedUrls.add(resolved)
            }
        }

        // 6. Support common WordPress DooPlay AJAX player options
        val dooOptions = doc.select("li.dooplay_player_option[data-post][data-nume][data-type]")
        if (dooOptions.isNotEmpty()) {
            val ajaxUrl = "$originUrl/wp-admin/admin-ajax.php"
            for (opt in dooOptions.take(5)) {
                val post = opt.attr("data-post")
                val nume = opt.attr("data-nume")
                val type = opt.attr("data-type")
                if (post.isBlank() || nume.isBlank() || type.isBlank()) continue
                val ajaxResp = runCatching {
                    app.post(
                        ajaxUrl,
                        headers = defaultHeaders(pageUrl),
                        data = mapOf(
                            "action" to "doo_player_ajax",
                            "post" to post,
                            "nume" to nume,
                            "type" to type
                        ),
                        timeout = 12
                    ).text
                }.getOrNull() ?: continue
                val iframeInJson = Regex("""https?:\\?/\\?/[^"'\\<>\s]+""")
                    .find(ajaxResp.replace("\\/", "/"))?.value
                resolveUrl(iframeInJson, pageUrl)?.let { embedUrls.add(it) }
            }
        }

        return found to embedUrls.toList()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val emittedUrls = HashSet<String>()
        val emittedSubs = HashSet<String>()
        var foundAny = false

        // Stage 1: Direct playable stream URL
        if (DIRECT_STREAM_EXT_REGEX.containsMatchIn(data.lowercase(Locale.ROOT))) {
            return emitPlayableStream(
                rawUrl = data,
                refererUrl = "$originUrl/",
                headers = defaultHeaders(),
                label = "${this.name} Stream",
                emittedUrls = emittedUrls,
                callback = callback
            )
        }

        // Stage 2: Fetch page & inspect HTML/JS/iframes
        val doc = fetchDocument(data)
        val discoveredEmbeds = LinkedHashSet<String>()

        if (doc != null) {
            val pageUrl = doc.location().ifBlank { data }
            val (directFound, embeds) = scanHtmlForMedia(
                doc = doc,
                pageUrl = pageUrl,
                refererUrl = "$originUrl/",
                emittedUrls = emittedUrls,
                emittedSubs = emittedSubs,
                subtitleCallback = subtitleCallback,
                callback = callback
            )
            if (directFound) foundAny = true
            discoveredEmbeds.addAll(embeds)

            // Try built-in CloudStream extractors + 1-level iframe inspection for each embed
            for (embedUrl in embeds.take(8)) {
                val extractorWorked = runCatching {
                    var emittedByExtractor = false
                    loadExtractor(embedUrl, pageUrl, subtitleCallback) { link ->
                        if (emittedUrls.add(link.url)) {
                            emittedByExtractor = true
                            foundAny = true
                            callback(link)
                        }
                    }
                    emittedByExtractor
                }.getOrDefault(false)

                if (!extractorWorked) {
                    val iframeDoc = fetchDocument(embedUrl, referer = pageUrl)
                    if (iframeDoc != null) {
                        val iframeLoc = iframeDoc.location().ifBlank { embedUrl }
                        val (nestedFound, nestedEmbeds) = scanHtmlForMedia(
                            doc = iframeDoc,
                            pageUrl = iframeLoc,
                            refererUrl = pageUrl,
                            emittedUrls = emittedUrls,
                            emittedSubs = emittedSubs,
                            subtitleCallback = subtitleCallback,
                            callback = callback
                        )
                        if (nestedFound) foundAny = true
                        nestedEmbeds.take(3).forEach { nested ->
                            discoveredEmbeds.add(nested)
                            runCatching {
                                loadExtractor(nested, iframeLoc, subtitleCallback) { link ->
                                    if (emittedUrls.add(link.url)) {
                                        foundAny = true
                                        callback(link)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Stage 3: WebView stream sniffer fallback for JS-obfuscated / dynamic streaming players
        if (!foundAny) {
            val snifferTargets = buildList {
                discoveredEmbeds.take(2).forEach { add(it to data) }
                add(data to "$originUrl/")
            }

            val autoPlayScript = """
                (function() {
                    try {
                        var selectors = ['.vjs-big-play-button', '.jw-icon-display', '.plyr__control--overlaid', '.play-button', '.play-btn', 'button[aria-label*="Play"]', 'video'];
                        for (var i = 0; i < selectors.length; i++) {
                            var el = document.querySelector(selectors[i]);
                            if (el && !el.dataset.csClicked) {
                                el.dataset.csClicked = '1';
                                el.click();
                                break;
                            }
                        }
                    } catch (e) {}
                })();
            """.trimIndent()

            for ((targetUrl, targetReferer) in snifferTargets) {
                val resolver = WebViewResolver(
                    interceptUrl = SNIFFER_MEDIA_REGEX,
                    additionalUrls = listOf(SNIFFER_SUB_REGEX),
                    useOkhttp = false,
                    script = autoPlayScript,
                    timeout = 18_000L
                )

                val (streamReq, extraReqs) = runCatching {
                    resolver.resolveUsingWebView(url = targetUrl, referer = targetReferer)
                }.getOrElse { null to emptyList() }

                extraReqs.forEach { subReq ->
                    val subUrl = subReq.url.toString()
                    if (emittedSubs.add(subUrl)) {
                        subtitleCallback.invoke(newSubtitleFile("Subtitles", subUrl))
                    }
                }

                if (streamReq != null) {
                    val capturedHeaders = LinkedHashMap<String, String>()
                    for (i in 0 until streamReq.headers.size) {
                        capturedHeaders[streamReq.headers.name(i)] = streamReq.headers.value(i)
                    }
                    val capturedReferer = capturedHeaders["Referer"]
                        ?: capturedHeaders["referer"]
                        ?: targetUrl

                    val emitted = emitPlayableStream(
                        rawUrl = streamReq.url.toString(),
                        refererUrl = capturedReferer,
                        headers = capturedHeaders,
                        label = "${this.name} Auto Stream",
                        emittedUrls = emittedUrls,
                        callback = callback
                    )
                    if (emitted) {
                        foundAny = true
                        break
                    }
                }
            }
        }

        return foundAny
    }

    companion object {
        private val DIRECT_STREAM_EXT_REGEX = Regex(
            """\.(m3u8|mp4|mpd|webm|mkv|m4v|mov)(\?|$|#)""",
            RegexOption.IGNORE_CASE
        )

        private val MEDIA_URL_REGEX = Regex(
            """https?://[^\s"'<>\\]+?\.(?:m3u8|mp4|mpd|webm|mkv)(?:\?[^\s"'<>\\]*)?""",
            RegexOption.IGNORE_CASE
        )

        private val SUBTITLE_URL_REGEX = Regex(
            """https?://[^\s"'<>\\]+?\.(?:vtt|srt)(?:\?[^\s"'<>\\]*)?""",
            RegexOption.IGNORE_CASE
        )

        private val SNIFFER_MEDIA_REGEX = Regex(
            """(?i)(\.(m3u8|mp4|mpd|webm|mkv)(\?|$|#)|/master\.txt(\?|$)|/playlist\.m3u8|manifest\.mpd)""",
            RegexOption.IGNORE_CASE
        )

        private val SNIFFER_SUB_REGEX = Regex(
            """(?i)\.(vtt|srt)(\?|$)""",
            RegexOption.IGNORE_CASE
        )
    }
}
