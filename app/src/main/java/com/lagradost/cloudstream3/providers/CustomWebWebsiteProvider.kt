package com.lagradost.cloudstream3.providers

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
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.DIRECT_STREAM_EXT_REGEX
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.MEDIA_URL_REGEX
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.SNIFFER_MEDIA_REGEX
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.SNIFFER_SUB_REGEX
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.SUBTITLE_URL_REGEX
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.cleanTitle
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.collectWatchAndDownloadButtons
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.discoverCategoryLinks
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.extractAllCards
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.extractBase64Urls
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.extractDurationMinutes
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.extractEpisodes
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.extractHomepageSections
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.extractImageUrl
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.extractRating10
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.extractRedirectTarget
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.inferQualityInt
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.inferTvType
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.isJunkLink
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.resolveDirectFileHostUrl
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper.resolveUrl
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.httpsify
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/**
 * Full-featured universal MainAPI provider for any user-added custom website URL.
 * Fetches complete multi-section catalogs with WordPress REST & SPA fallbacks, deep pagination,
 * rich metadata/episodes, and multi-stage Play + Download stream extraction (direct media,
 * packed JS/JWPlayer, Base64 URLs, DooPlay/ToroPlay AJAX, built-in CloudStream hoster extractors,
 * 2-hop watch/download mirror crawling, and WebView stream sniffing).
 */
class CustomWebWebsiteProvider(
    siteName: String,
    private val entryUrl: String,
    siteLang: String = "en",
    private val customUserAgent: String = "",
    private val customCookie: String = "",
    private val customSearchUrl: String = ""
) : MainAPI() {

    private val originUrl: String = runCatching {
        val uri = URI(entryUrl)
        val portPart = if (uri.port != -1 && uri.port != 80 && uri.port != 443) ":${uri.port}" else ""
        "${uri.scheme}://${uri.host}$portPart"
    }.getOrElse { entryUrl.trimEnd('/') }

    override var name: String = siteName
    override var mainUrl: String = originUrl
    override var lang: String = siteLang.ifBlank { "en" }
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

    @Volatile
    private var cachedHomeCards: List<ScrapedCard> = emptyList()

    @Volatile
    private var detectedSearchForm: SearchFormConfig? = null

    @Volatile
    private var nextPagePattern: String? = null

    @Volatile
    private var wpRestSupported: Boolean? = null

    private fun effectiveUserAgent(): String = customUserAgent.trim().ifBlank { USER_AGENT }

    private fun defaultHeaders(referer: String = "$originUrl/"): Map<String, String> = buildMap {
        put("User-Agent", effectiveUserAgent())
        put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8")
        put("Accept-Language", "en-US,en;q=0.9,hi;q=0.8")
        put("Referer", referer)
        if (customCookie.isNotBlank()) {
            put("Cookie", customCookie.trim())
        }
    }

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
            timeout = 12_000L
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

    /**
     * WordPress REST API fallback (`/wp-json/wp/v2/posts?_embed&per_page=40&page=N`)
     * used automatically when HTML scraping yields too few items or during search.
     */
    private suspend fun fetchWordPressApiCards(page: Int, searchQuery: String? = null): List<ScrapedCard> {
        if (wpRestSupported == false) return emptyList()
        val queryPart = if (!searchQuery.isNullOrBlank()) {
            "&search=${URLEncoder.encode(searchQuery.trim(), "UTF-8")}"
        } else {
            ""
        }
        val apiUrl = "$originUrl/wp-json/wp/v2/posts?_embed&per_page=36&page=$page$queryPart"
        val text = runCatching {
            app.get(apiUrl, headers = defaultHeaders(), timeout = 14).text
        }.getOrNull()?.trim().orEmpty()

        if (!text.startsWith("[")) {
            if (searchQuery == null && page == 1) wpRestSupported = false
            return emptyList()
        }

        val out = ArrayList<ScrapedCard>()
        runCatching {
            val arr = JSONArray(text)
            wpRestSupported = true
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val link = obj.optString("link").takeIf { it.startsWith("http") } ?: continue
                val rawTitle = obj.optJSONObject("title")?.optString("rendered").orEmpty()
                val title = cleanTitle(Jsoup.parse(rawTitle).text())
                if (title.length < 2) continue

                var poster: String? = null
                val embedded = obj.optJSONObject("_embedded")
                val mediaArr = embedded?.optJSONArray("wp:featuredmedia")
                if (mediaArr != null && mediaArr.length() > 0) {
                    poster = mediaArr.optJSONObject(0)?.optString("source_url")
                        ?.takeIf { it.startsWith("http") }
                }
                if (poster == null) {
                    val contentHtml = obj.optJSONObject("content")?.optString("rendered").orEmpty()
                    if (contentHtml.contains("<img", ignoreCase = true)) {
                        poster = extractImageUrl(Jsoup.parseBodyFragment(contentHtml, link), link)
                    }
                }
                out.add(
                    ScrapedCard(
                        title = title.take(140),
                        url = link,
                        posterUrl = poster,
                        tvType = inferTvType(link, title),
                        quality = CustomWebScraperHelper.extractQualityHint(null, title)
                    )
                )
            }
        }
        return out
    }

    private fun detectSearchAndPagination(doc: Document, baseUrl: String) {
        if (detectedSearchForm == null) {
            for (form in doc.select("form")) {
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
            val nextHref = doc.selectFirst(
                "a[rel=next], a.next, .pagination a.next, .nav-previous a, " +
                    ".wp-pagenavi a.nextpostslink, a.page-numbers.next, a:matchesOwn(^(Next|»|›|Older)$)"
            )?.attr("href")
            val resolvedNext = resolveUrl(nextHref, baseUrl)
            if (resolvedNext != null && (
                    resolvedNext.contains("/page/2") ||
                        resolvedNext.contains("page=2") ||
                        resolvedNext.contains("paged=2") ||
                        resolvedNext.contains("p=2")
                )
            ) {
                nextPagePattern = resolvedNext
            }
        }
    }

    private fun toSearchResponse(card: ScrapedCard): SearchResponse {
        return when (card.tvType) {
            TvType.TvSeries, TvType.Anime -> {
                newTvSeriesSearchResponse(name = card.title, url = card.url, type = card.tvType, fix = false) {
                    this.posterUrl = card.posterUrl
                    if (card.quality != null) this.quality = card.quality
                }
            }
            else -> {
                newMovieSearchResponse(name = card.title, url = card.url, type = card.tvType, fix = false) {
                    this.posterUrl = card.posterUrl
                    if (card.quality != null) this.quality = card.quality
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
                pattern.contains("p=2") -> pattern.replace("p=2", "p=$page")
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
        var pageBase = doc?.location()?.ifBlank { targetUrl } ?: targetUrl
        var (namedSections, cards) = if (doc != null) {
            extractHomepageSections(doc, pageBase, entryUrl, originUrl, name)
        } else {
            emptyList<ScrapedSection>() to emptyList()
        }

        // Fallback 1: WordPress REST API if HTML returned fewer than 4 items
        if (cards.size < 4) {
            val wpCards = fetchWordPressApiCards(page)
            if (wpCards.size > cards.size) {
                cards = wpCards
            }
        }

        // Fallback 2: SPA / JS-rendered homepage via WebView on page 1
        if (page == 1 && cards.isEmpty()) {
            doc = fetchRenderedDocumentWithWebView(targetUrl)
            if (doc != null) {
                pageBase = doc.location().ifBlank { targetUrl }
                val res = extractHomepageSections(doc, pageBase, entryUrl, originUrl, name)
                namedSections = res.first
                cards = res.second
            }
        }

        if (doc != null && page == 1) {
            detectSearchAndPagination(doc, pageBase)
            if (cards.isNotEmpty()) {
                cachedHomeCards = cards
            }
        }

        if (cards.isEmpty()) {
            return newHomePageResponse(emptyList<HomePageList>(), hasNext = false)
        }

        val homeRows = ArrayList<HomePageList>()

        if (page == 1) {
            // 1. If the site has real named sections on its homepage, show every single one!
            if (namedSections.size >= 2) {
                val shownUrls = HashSet<String>()
                for (section in namedSections.take(10)) {
                    homeRows.add(
                        HomePageList(
                            name = section.title,
                            list = section.cards.map(::toSearchResponse),
                            isHorizontalImages = false
                        )
                    )
                    section.cards.forEach { shownUrls.add(it.url) }
                }
                val remaining = cards.filterNot { it.url in shownUrls }
                if (remaining.size >= 4) {
                    homeRows.add(
                        HomePageList(
                            name = "$name — More Releases",
                            list = remaining.map(::toSearchResponse),
                            isHorizontalImages = false
                        )
                    )
                }
            } else {
                // 2. Otherwise show complete homepage catalog cleanly grouped + enrich from top menu categories!
                val movies = cards.filter { it.tvType == TvType.Movie || it.tvType == TvType.Live || it.tvType == TvType.Others }
                val series = cards.filter { it.tvType == TvType.TvSeries || it.tvType == TvType.Anime }

                homeRows.add(
                    HomePageList(
                        name = "$name — Latest & Featured",
                        list = cards.map(::toSearchResponse),
                        isHorizontalImages = false
                    )
                )

                if (movies.size >= 4 && series.size >= 4) {
                    homeRows.add(
                        HomePageList(
                            name = "$name — Movies",
                            list = movies.map(::toSearchResponse),
                            isHorizontalImages = false
                        )
                    )
                    homeRows.add(
                        HomePageList(
                            name = "$name — Series & Shows",
                            list = series.map(::toSearchResponse),
                            isHorizontalImages = false
                        )
                    )
                }

                // Crawl up to 3 top site categories (e.g. Bollywood, Hollywood, Web Series, Dual Audio) for full extension feel
                if (doc != null) {
                    val existingUrls = cards.map { it.url }.toHashSet()
                    val catLinks = discoverCategoryLinks(doc, pageBase, originUrl)
                    var addedCats = 0
                    for (cat in catLinks) {
                        if (addedCats >= 3) break
                        val catDoc = fetchDocument(cat.url, referer = pageBase) ?: continue
                        val catCards = extractAllCards(
                            doc = catDoc,
                            baseUrl = catDoc.location().ifBlank { cat.url },
                            entryUrl = entryUrl,
                            originUrl = originUrl,
                            siteName = name
                        )
                        val freshCount = catCards.count { it.url !in existingUrls }
                        if (catCards.size >= 4 && freshCount >= 2) {
                            homeRows.add(
                                HomePageList(
                                    name = cat.title,
                                    list = catCards.take(36).map(::toSearchResponse),
                                    isHorizontalImages = false
                                )
                            )
                            catCards.forEach { existingUrls.add(it.url) }
                            addedCats++
                        }
                    }
                }
            }
        } else {
            // Paginated pages return ALL cards extracted on that page (no cap at 40)
            homeRows.add(
                HomePageList(
                    name = name,
                    list = cards.map(::toSearchResponse),
                    isHorizontalImages = false
                )
            )
        }

        val hasMore = cards.size >= 6 && page < 25
        return newHomePageResponse(homeRows, hasNext = hasMore)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(cleanQuery, "UTF-8")

        val candidateUrls = LinkedHashSet<String>()

        // 1. User-configured custom search URL override (e.g. https://site.com/?s=%s)
        if (customSearchUrl.isNotBlank()) {
            val formatted = when {
                customSearchUrl.contains("%s") -> customSearchUrl.replace("%s", encoded)
                customSearchUrl.contains("{query}") -> customSearchUrl.replace("{query}", encoded)
                else -> "$customSearchUrl$encoded"
            }
            resolveUrl(formatted, originUrl)?.let { candidateUrls.add(it) }
        }

        // 2. Detected <form> search action
        detectedSearchForm?.let { form ->
            val sep = if (form.actionUrl.contains("?")) "&" else "?"
            candidateUrls.add("${form.actionUrl}$sep${form.paramName}=$encoded")
        }

        // 3. Common movie-site search endpoints
        candidateUrls.add("$originUrl/?s=$encoded")
        candidateUrls.add("$originUrl/search?q=$encoded")
        candidateUrls.add("$originUrl/search?keyword=$encoded")
        candidateUrls.add("$originUrl/search/$encoded")

        val queryTokens = cleanQuery.lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.length >= 2 }

        for (searchUrl in candidateUrls) {
            val doc = fetchDocument(searchUrl) ?: continue
            val cards = extractAllCards(
                doc = doc,
                baseUrl = doc.location().ifBlank { searchUrl },
                entryUrl = entryUrl,
                originUrl = originUrl,
                siteName = name
            )
            if (cards.isNotEmpty()) {
                val prioritized = cards.sortedByDescending { card ->
                    val lower = card.title.lowercase(Locale.ROOT)
                    queryTokens.count { lower.contains(it) }
                }
                return prioritized.take(50).map(::toSearchResponse)
            }
        }

        // 4. WordPress REST API search fallback
        val wpMatches = fetchWordPressApiCards(page = 1, searchQuery = cleanQuery)
        if (wpMatches.isNotEmpty()) {
            return wpMatches.take(50).map(::toSearchResponse)
        }

        // 5. Local fallback over cached homepage cards
        if (cachedHomeCards.isEmpty()) {
            val homeDoc = fetchDocument(entryUrl)
            if (homeDoc != null) {
                cachedHomeCards = extractAllCards(
                    doc = homeDoc,
                    baseUrl = homeDoc.location().ifBlank { entryUrl },
                    entryUrl = entryUrl,
                    originUrl = originUrl,
                    siteName = name
                )
            }
        }
        val needle = cleanQuery.lowercase(Locale.ROOT)
        return cachedHomeCards
            .filter { it.title.lowercase(Locale.ROOT).contains(needle) }
            .take(40)
            .map(::toSearchResponse)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        if (query.trim().length < 2) return emptyList()
        return search(query).take(15)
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
            ?: doc.body()?.let { extractImageUrl(it, pageUrl) }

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
        val ratingScore = extractRating10(doc)
        val durationMin = extractDurationMinutes(doc)

        val tags = doc.select(".genres a, .sgeneros a, .tags a, a[rel=tag], a[href*=/genre/], a[href*=/category/]")
            .map { it.text().trim() }
            .filter { it.length in 2..28 }
            .distinct()
            .take(10)

        val recommendations = doc.select(".related article, .related .item, .recommendations .item, .srelacionados article, .similar .item")
            .mapNotNull { el ->
                val anchor = el.selectFirst("a[href]") ?: return@mapNotNull null
                val recUrl = resolveUrl(anchor.attr("href"), pageUrl) ?: return@mapNotNull null
                if (recUrl == pageUrl) return@mapNotNull null
                val recTitle = cleanTitle(anchor.attr("title").ifBlank { el.selectFirst("h2,h3,h4,.title")?.text() ?: anchor.text() })
                if (isJunkLink(recUrl, recTitle, entryUrl, originUrl)) return@mapNotNull null
                val recPoster = extractImageUrl(el, pageUrl)
                toSearchResponse(ScrapedCard(recTitle, recUrl, recPoster, inferTvType(recUrl, recTitle)))
            }
            .distinctBy { it.url }
            .take(16)

        val episodes = extractEpisodes(
            doc = doc,
            baseUrl = pageUrl,
            defaultPoster = poster,
            entryUrl = entryUrl,
            originUrl = originUrl
        ) { epUrl, epTitle, seasonNum, epNum, epPoster ->
            newEpisode(
                url = epUrl,
                initializer = {
                    this.name = epTitle
                    this.season = seasonNum
                    this.episode = epNum
                    this.posterUrl = epPoster
                },
                fix = false
            )
        }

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
                this.score = ratingScore
                this.duration = durationMin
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
            this.score = ratingScore
            this.duration = durationMin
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
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") ||
            lower.endsWith(".webp") || lower.endsWith(".gif") || lower.endsWith(".svg") ||
            lower.endsWith(".css") || lower.endsWith(".js") || lower.contains("google-analytics") ||
            lower.contains("doubleclick.net") || lower.contains("googlesyndication")
        ) return false

        if (!emittedUrls.add(cleanUrl)) return false

        val mergedHeaders = LinkedHashMap<String, String>().apply {
            put("User-Agent", headers["User-Agent"] ?: effectiveUserAgent())
            if (customCookie.isNotBlank()) put("Cookie", customCookie.trim())
            headers.forEach { (k, v) ->
                if (!k.equals("Host", true) && !k.equals("Content-Length", true)) {
                    put(k, v)
                }
            }
        }

        val isHls = lower.contains(".m3u8") || lower.contains("m3u8") || lower.contains("master.txt")
        val isDash = lower.contains(".mpd")
        val inferredQuality = inferQualityInt(label, cleanUrl)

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
                    this.quality = inferredQuality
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
                this.quality = inferredQuality
            }
        )
        return true
    }

    private data class PageScanResult(
        val foundDirect: Boolean,
        val embedUrls: List<String>,
        val buttonLinks: List<DiscoveredButtonLink>,
        val redirectUrl: String?
    )

    private suspend fun scanHtmlForMedia(
        doc: Document,
        pageUrl: String,
        refererUrl: String,
        emittedUrls: MutableSet<String>,
        emittedSubs: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): PageScanResult {
        var found = false
        val embedUrls = LinkedHashSet<String>()
        val headers = defaultHeaders(refererUrl)

        // 1. Subtitles from <track>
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

        // 3. Direct media download/watch <a href> (mp4, mkv, m3u8, webm, etc.)
        doc.select("a[href]").forEach { a ->
            val href = resolveUrl(a.attr("href"), pageUrl) ?: return@forEach
            val lower = href.lowercase(Locale.ROOT)
            val btnLabel = cleanTitle(a.text()).take(32)
            if (DIRECT_STREAM_EXT_REGEX.containsMatchIn(lower) ||
                lower.contains("videoplayback") ||
                lower.contains("googleusercontent.com")
            ) {
                val label = if (btnLabel.isNotBlank()) "${this.name} • $btnLabel" else "${this.name} Direct"
                if (emitPlayableStream(href, pageUrl, headers, label, emittedUrls, callback)) {
                    found = true
                }
            }
        }

        // 4. Scripts (raw + unpacked JS + JWPlayer + Base64 URLs)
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

        // Regex scan for direct stream URLs & subtitles inside JS / JSON
        val unescapedText = combinedText.replace("\\/", "/")
        MEDIA_URL_REGEX.findAll(unescapedText).forEach { match ->
            val candidate = match.value.trimEnd('"', '\'', '\\', ')', ',', ' ')
            if (emitPlayableStream(candidate, pageUrl, headers, "${this.name} Stream", emittedUrls, callback)) {
                found = true
            }
        }
        SUBTITLE_URL_REGEX.findAll(unescapedText).forEach { match ->
            val subUrl = match.value.trimEnd('"', '\'', '\\', ')', ',', ' ')
            if (emittedSubs.add(subUrl)) {
                subtitleCallback.invoke(newSubtitleFile("Subtitles", subUrl))
            }
        }

        // Base64-encoded stream or embed URLs
        for (decoded in extractBase64Urls(combinedText).take(10)) {
            if (DIRECT_STREAM_EXT_REGEX.containsMatchIn(decoded.lowercase(Locale.ROOT))) {
                if (emitPlayableStream(decoded, pageUrl, headers, "${this.name} Direct", emittedUrls, callback)) {
                    found = true
                }
            } else {
                embedUrls.add(decoded)
            }
        }

        // 5. Collect iframes & player embed attributes
        doc.select(
            "iframe[src], iframe[data-src], iframe[data-lazy-src], iframe[data-litespeed-src], " +
                "[data-embed], [data-video], [data-player-src], [data-iframe], [data-link]"
        ).forEach { el ->
            val candidates = listOf(
                el.attr("src"),
                el.attr("data-src"),
                el.attr("data-lazy-src"),
                el.attr("data-litespeed-src"),
                el.attr("data-embed"),
                el.attr("data-video"),
                el.attr("data-player-src"),
                el.attr("data-iframe"),
                el.attr("data-link")
            )
            for (cand in candidates) {
                val resolved = resolveUrl(cand, pageUrl) ?: continue
                val lower = resolved.lowercase(Locale.ROOT)
                if (lower.contains("googletagmanager") || lower.contains("facebook.com/plugins") ||
                    lower.contains("disqus.com") || lower.contains("recaptcha") ||
                    lower.contains("doubleclick") || lower.contains("adservice") ||
                    lower.contains("youtube.com/embed") && doc.select("iframe").size > 1
                ) continue
                embedUrls.add(resolved)
            }
        }

        // 6. Support WordPress DooPlay AJAX player options
        val dooOptions = doc.select("li.dooplay_player_option[data-post][data-nume][data-type]")
        if (dooOptions.isNotEmpty()) {
            val ajaxUrl = "$originUrl/wp-admin/admin-ajax.php"
            for (opt in dooOptions.take(6)) {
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

        // 7. Collect Watch / Download / Hoster buttons on the page
        val buttonLinks = collectWatchAndDownloadButtons(doc, pageUrl, originUrl)
        val redirectUrl = extractRedirectTarget(doc, pageUrl)

        return PageScanResult(
            foundDirect = found,
            embedUrls = embedUrls.toList(),
            buttonLinks = buttonLinks,
            redirectUrl = redirectUrl
        )
    }

    private suspend fun tryResolveUrlWithExtractorOrFastPath(
        targetUrl: String,
        refererUrl: String,
        labelHint: String,
        emittedUrls: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // Fast-path direct open file host (Pixeldrain, Dropbox) -> instant Play + Download
        resolveDirectFileHostUrl(targetUrl)?.let { (directUrl, hostLabel) ->
            val label = if (labelHint.isNotBlank()) "$hostLabel • $labelHint" else hostLabel
            if (emitPlayableStream(directUrl, refererUrl, defaultHeaders(refererUrl), label, emittedUrls, callback)) {
                return true
            }
        }

        // Direct stream extension check
        if (DIRECT_STREAM_EXT_REGEX.containsMatchIn(targetUrl.lowercase(Locale.ROOT))) {
            val label = if (labelHint.isNotBlank()) "${this.name} • $labelHint" else "${this.name} Stream"
            if (emitPlayableStream(targetUrl, refererUrl, defaultHeaders(refererUrl), label, emittedUrls, callback)) {
                return true
            }
        }

        // CloudStream built-in 100+ extractors (Streamtape, Dood, Filemoon, Vidhide, Mixdrop, HubCloud, GDFlix, etc.)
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

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val emittedUrls = HashSet<String>()
        val emittedSubs = HashSet<String>()
        val visitedPages = HashSet<String>()
        var foundAny = false

        // Stage 1: Direct playable stream or fast-path file host URL
        if (tryResolveUrlWithExtractorOrFastPath(data, "$originUrl/", "", emittedUrls, subtitleCallback, callback)) {
            if (DIRECT_STREAM_EXT_REGEX.containsMatchIn(data.lowercase(Locale.ROOT))) return true
            foundAny = true
        }

        // Stage 2: Fetch movie/episode page & deeply scan media, iframes, hosters, and download/watch mirrors
        val discoveredEmbeds = LinkedHashSet<String>()
        val doc = fetchDocument(data)

        if (doc != null) {
            val pageUrl = doc.location().ifBlank { data }
            visitedPages.add(pageUrl)

            val scan = scanHtmlForMedia(
                doc = doc,
                pageUrl = pageUrl,
                refererUrl = "$originUrl/",
                emittedUrls = emittedUrls,
                emittedSubs = emittedSubs,
                subtitleCallback = subtitleCallback,
                callback = callback
            )
            if (scan.foundDirect) foundAny = true
            discoveredEmbeds.addAll(scan.embedUrls)

            // 2a. Resolve iframes & embed URLs via CloudStream extractors + 1-level iframe inspection
            for (embedUrl in scan.embedUrls.take(10)) {
                val worked = tryResolveUrlWithExtractorOrFastPath(
                    targetUrl = embedUrl,
                    refererUrl = pageUrl,
                    labelHint = "",
                    emittedUrls = emittedUrls,
                    subtitleCallback = subtitleCallback,
                    callback = callback
                )
                if (worked) {
                    foundAny = true
                    continue
                }
                if (visitedPages.add(embedUrl)) {
                    val iframeDoc = fetchDocument(embedUrl, referer = pageUrl) ?: continue
                    val iframeLoc = iframeDoc.location().ifBlank { embedUrl }
                    val nestedScan = scanHtmlForMedia(
                        doc = iframeDoc,
                        pageUrl = iframeLoc,
                        refererUrl = pageUrl,
                        emittedUrls = emittedUrls,
                        emittedSubs = emittedSubs,
                        subtitleCallback = subtitleCallback,
                        callback = callback
                    )
                    if (nestedScan.foundDirect) foundAny = true
                    nestedScan.embedUrls.take(4).forEach { nested ->
                        discoveredEmbeds.add(nested)
                        if (tryResolveUrlWithExtractorOrFastPath(nested, iframeLoc, "", emittedUrls, subtitleCallback, callback)) {
                            foundAny = true
                        }
                    }
                    nestedScan.buttonLinks.filter { it.isKnownHoster }.take(4).forEach { btn ->
                        if (tryResolveUrlWithExtractorOrFastPath(btn.url, iframeLoc, btn.label, emittedUrls, subtitleCallback, callback)) {
                            foundAny = true
                        }
                    }
                }
            }

            // 2b. Resolve Watch / Download / Hoster buttons on the page (enables BOTH Play & Download on WP movie sites!)
            val hosterButtons = scan.buttonLinks.filter { it.isKnownHoster }.take(10)
            for (btn in hosterButtons) {
                if (tryResolveUrlWithExtractorOrFastPath(btn.url, pageUrl, btn.label, emittedUrls, subtitleCallback, callback)) {
                    foundAny = true
                } else if (visitedPages.add(btn.url)) {
                    // Inspect hoster/cloud landing page directly for direct download/stream buttons
                    val hostDoc = fetchDocument(btn.url, referer = pageUrl) ?: continue
                    val hostLoc = hostDoc.location().ifBlank { btn.url }
                    val hostScan = scanHtmlForMedia(
                        doc = hostDoc,
                        pageUrl = hostLoc,
                        refererUrl = pageUrl,
                        emittedUrls = emittedUrls,
                        emittedSubs = emittedSubs,
                        subtitleCallback = subtitleCallback,
                        callback = callback
                    )
                    if (hostScan.foundDirect) foundAny = true
                    hostScan.redirectUrl?.let { redir ->
                        if (tryResolveUrlWithExtractorOrFastPath(redir, hostLoc, btn.label, emittedUrls, subtitleCallback, callback)) {
                            foundAny = true
                        }
                    }
                    hostScan.embedUrls.take(3).forEach { u ->
                        discoveredEmbeds.add(u)
                        if (tryResolveUrlWithExtractorOrFastPath(u, hostLoc, btn.label, emittedUrls, subtitleCallback, callback)) {
                            foundAny = true
                        }
                    }
                }
            }

            // 2c. Follow intermediate Watch / Download landing pages (e.g. "Download 720p/1080p", "Watch Online")
            val intermediateButtons = scan.buttonLinks
                .filter { it.isIntermediatePage && it.url !in visitedPages }
                .take(5)
            for (btn in intermediateButtons) {
                if (!visitedPages.add(btn.url)) continue
                val hopDoc = fetchDocument(btn.url, referer = pageUrl) ?: continue
                var hopLoc = hopDoc.location().ifBlank { btn.url }
                var hopScan = scanHtmlForMedia(
                    doc = hopDoc,
                    pageUrl = hopLoc,
                    refererUrl = pageUrl,
                    emittedUrls = emittedUrls,
                    emittedSubs = emittedSubs,
                    subtitleCallback = subtitleCallback,
                    callback = callback
                )
                if (hopScan.foundDirect) foundAny = true

                // Follow client-side meta/JS redirect 1 extra hop if present
                hopScan.redirectUrl?.let { redir ->
                    if (visitedPages.add(redir)) {
                        if (tryResolveUrlWithExtractorOrFastPath(redir, hopLoc, btn.label, emittedUrls, subtitleCallback, callback)) {
                            foundAny = true
                        } else {
                            val hop2Doc = fetchDocument(redir, referer = hopLoc)
                            if (hop2Doc != null) {
                                hopLoc = hop2Doc.location().ifBlank { redir }
                                hopScan = scanHtmlForMedia(
                                    doc = hop2Doc,
                                    pageUrl = hopLoc,
                                    refererUrl = btn.url,
                                    emittedUrls = emittedUrls,
                                    emittedSubs = emittedSubs,
                                    subtitleCallback = subtitleCallback,
                                    callback = callback
                                )
                                if (hopScan.foundDirect) foundAny = true
                            }
                        }
                    }
                }

                for (embed in hopScan.embedUrls.take(4)) {
                    discoveredEmbeds.add(embed)
                    if (tryResolveUrlWithExtractorOrFastPath(embed, hopLoc, btn.label, emittedUrls, subtitleCallback, callback)) {
                        foundAny = true
                    }
                }
                for (subBtn in hopScan.buttonLinks.filter { it.isKnownHoster }.take(6)) {
                    if (tryResolveUrlWithExtractorOrFastPath(subBtn.url, hopLoc, subBtn.label, emittedUrls, subtitleCallback, callback)) {
                        foundAny = true
                    }
                }
            }
        }

        // Stage 3: WebView stream sniffer fallback for JS-obfuscated / dynamic streaming players
        if (!foundAny) {
            val snifferTargets = buildList {
                discoveredEmbeds.take(3).forEach { add(it to data) }
                add(data to "$originUrl/")
            }

            val autoPlayScript = """
                (function() {
                    try {
                        var selectors = ['.vjs-big-play-button', '.jw-icon-display', '.plyr__control--overlaid', '.play-button', '.play-btn', 'button[aria-label*="Play"]', '.watch-btn', 'video'];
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
}
