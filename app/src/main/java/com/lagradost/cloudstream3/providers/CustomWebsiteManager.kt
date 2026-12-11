package com.lagradost.cloudstream3.providers

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.InetAddress
import java.net.URI
import java.util.Locale
import java.util.UUID

@Serializable
enum class CustomWebsiteType {
    @SerialName("web_bookmark")
    WEB_BOOKMARK,

    @SerialName("m3u_playlist")
    M3U_PLAYLIST,

    @SerialName("rss_media_feed")
    RSS_MEDIA_FEED,
}

@Serializable
data class UserCustomWebsite(
    @SerialName("id") val id: String = UUID.randomUUID().toString(),
    @SerialName("name") val name: String,
    @SerialName("url") val url: String,
    @SerialName("type") val type: CustomWebsiteType = CustomWebsiteType.WEB_BOOKMARK,
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("isEnabled") val isEnabled: Boolean = true,
    @SerialName("isPinned") val isPinned: Boolean = false,
    @SerialName("language") val language: String = "en",
    @SerialName("customUserAgent") val customUserAgent: String = "",
    @SerialName("customCookie") val customCookie: String = "",
    @SerialName("customSearchUrl") val customSearchUrl: String = "",
    @SerialName("lastItemCount") val lastItemCount: Int = -1,
    @SerialName("lastLatencyMs") val lastLatencyMs: Long = -1L,
    @SerialName("lastStatusMessage") val lastStatusMessage: String = "",
    @SerialName("lastTestedAt") val lastTestedAt: Long = 0L,
)

@Serializable
private data class CustomWebsitesBackupEnvelope(
    @SerialName("version") val version: Int = 1,
    @SerialName("exportedAt") val exportedAt: Long = System.currentTimeMillis(),
    @SerialName("websites") val websites: List<UserCustomWebsite> = emptyList()
)

data class SiteTestResult(
    val success: Boolean,
    val itemCount: Int,
    val sectionCount: Int,
    val latencyMs: Long,
    val message: String,
    val sampleTitles: List<String> = emptyList()
)

sealed class UrlValidationResult {
    data class Valid(val normalizedUrl: String) : UrlValidationResult()
    data class Invalid(val reason: String) : UrlValidationResult()
}

/**
 * Manages user-added custom websites stored locally in Settings and syncs
 * all enabled custom websites (Web, M3U, and RSS) dynamically into [APIHolder] so they appear
 * in Home & Search Sources just like regular extensions.
 */
object CustomWebsiteManager {
    private const val STORAGE_KEY = "USER_CUSTOM_WEBSITES_V1"
    private const val SEED_RAREANIMES_KEY = "SEEDED_CUSTOM_SITE_RAREANIMES_V1"
    internal const val CUSTOM_WEBSITE_PLUGIN_TAG = "__custom_user_website__"

    private val backupJson = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
        isLenient = true
    }

    private fun ensureDefaultSitesSeeded() {
        val alreadySeeded = runCatching { getKey<Boolean>(SEED_RAREANIMES_KEY) == true }.getOrDefault(false)
        if (alreadySeeded) return

        runCatching {
            val current = (getKey<Array<UserCustomWebsite>>(STORAGE_KEY)?.toList() ?: emptyList()).toMutableList()
            val targetUrl = "https://www.rareanimes.foo/"
            val exists = current.any {
                it.url.trimEnd('/').equals(targetUrl.trimEnd('/'), ignoreCase = true)
            }
            if (!exists) {
                current.add(
                    0,
                    UserCustomWebsite(
                        id = "preset-rareanimes-foo",
                        name = "RareAnimes",
                        url = targetUrl,
                        type = CustomWebsiteType.WEB_BOOKMARK,
                        createdAt = System.currentTimeMillis(),
                        isEnabled = true,
                        isPinned = true,
                        language = "hi",
                        customSearchUrl = "https://www.rareanimes.foo/?s=%s"
                    )
                )
                setKey(STORAGE_KEY, current.toTypedArray())

                // Include in custom search filters if user previously customized search providers
                val selectedSearch = DataStoreHelper.searchPreferenceProviders.toMutableList()
                if (selectedSearch.isNotEmpty() && !selectedSearch.contains("RareAnimes")) {
                    selectedSearch.add("RareAnimes")
                    DataStoreHelper.searchPreferenceProviders = selectedSearch
                }
            }
            setKey(SEED_RAREANIMES_KEY, true)
        }
    }

    fun getWebsites(): List<UserCustomWebsite> {
        ensureDefaultSitesSeeded()
        return getKey<Array<UserCustomWebsite>>(STORAGE_KEY)?.toList() ?: emptyList()
    }

    fun getSortedWebsites(): List<UserCustomWebsite> {
        return getWebsites().sortedWith(
            compareByDescending<UserCustomWebsite> { it.isPinned }
                .thenByDescending { it.isEnabled }
                .thenByDescending { it.createdAt }
        )
    }

    fun saveWebsites(websites: List<UserCustomWebsite>, notifyListeners: Boolean = true) {
        setKey(STORAGE_KEY, websites.toTypedArray())
        syncProvidersToApiHolder(notifyListeners = notifyListeners)
    }

    fun addOrUpdateWebsite(
        name: String,
        url: String,
        type: CustomWebsiteType,
        existingId: String? = null,
        language: String = "en",
        customUserAgent: String = "",
        customCookie: String = "",
        customSearchUrl: String = "",
        isEnabled: Boolean? = null,
        isPinned: Boolean? = null
    ): Result<UserCustomWebsite> {
        val cleanName = name.trim()
        if (cleanName.isBlank()) {
            return Result.failure(IllegalArgumentException("Please enter a website name."))
        }

        val blockPrivate = type != CustomWebsiteType.WEB_BOOKMARK
        val validated = validateWebsiteUrl(url, blockPrivateNetwork = blockPrivate)
        val normalizedUrl = when (validated) {
            is UrlValidationResult.Valid -> validated.normalizedUrl
            is UrlValidationResult.Invalid -> return Result.failure(IllegalArgumentException(validated.reason))
        }

        val cleanLang = language.trim().lowercase(Locale.ROOT).ifBlank { "en" }
        val cleanUa = customUserAgent.trim()
        val cleanCookie = customCookie.trim()
        val cleanSearch = customSearchUrl.trim()

        val current = getWebsites().toMutableList()
        val existing = existingId?.let { id -> current.firstOrNull { it.id == id } }
        val previousName = existing?.name

        val entry = if (existingId != null) {
            val idx = current.indexOfFirst { it.id == existingId }
            val updated = UserCustomWebsite(
                id = existingId,
                name = cleanName,
                url = normalizedUrl,
                type = type,
                createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                isEnabled = isEnabled ?: existing?.isEnabled ?: true,
                isPinned = isPinned ?: existing?.isPinned ?: false,
                language = cleanLang,
                customUserAgent = cleanUa,
                customCookie = cleanCookie,
                customSearchUrl = cleanSearch,
                lastItemCount = if (existing?.url == normalizedUrl) existing.lastItemCount else -1,
                lastLatencyMs = if (existing?.url == normalizedUrl) existing.lastLatencyMs else -1L,
                lastStatusMessage = if (existing?.url == normalizedUrl) existing.lastStatusMessage else "",
                lastTestedAt = if (existing?.url == normalizedUrl) existing.lastTestedAt else 0L,
            )
            if (idx >= 0) current[idx] = updated else current.add(0, updated)
            updated
        } else {
            val created = UserCustomWebsite(
                id = UUID.randomUUID().toString(),
                name = cleanName,
                url = normalizedUrl,
                type = type,
                createdAt = System.currentTimeMillis(),
                isEnabled = isEnabled ?: true,
                isPinned = isPinned ?: false,
                language = cleanLang,
                customUserAgent = cleanUa,
                customCookie = cleanCookie,
                customSearchUrl = cleanSearch,
            )
            current.add(0, created)
            created
        }

        // Automatically include the new/renamed active custom source in search filters
        runCatching {
            val selectedSearch = DataStoreHelper.searchPreferenceProviders.toMutableList()
            if (selectedSearch.isNotEmpty()) {
                if (previousName != null && previousName != cleanName) {
                    selectedSearch.remove(previousName)
                }
                if (entry.isEnabled && !selectedSearch.contains(cleanName)) {
                    selectedSearch.add(cleanName)
                } else if (!entry.isEnabled) {
                    selectedSearch.remove(cleanName)
                }
                DataStoreHelper.searchPreferenceProviders = selectedSearch
            }
            if (previousName != null && previousName != cleanName && DataStoreHelper.currentHomePage == previousName) {
                DataStoreHelper.currentHomePage = cleanName
            }
        }

        saveWebsites(current, notifyListeners = true)
        return Result.success(entry)
    }

    fun toggleEnabled(id: String): UserCustomWebsite? {
        val current = getWebsites().toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val updated = current[idx].copy(isEnabled = !current[idx].isEnabled)
        current[idx] = updated

        runCatching {
            val selectedSearch = DataStoreHelper.searchPreferenceProviders.toMutableList()
            if (selectedSearch.isNotEmpty()) {
                if (updated.isEnabled && !selectedSearch.contains(updated.name)) {
                    selectedSearch.add(updated.name)
                } else if (!updated.isEnabled) {
                    selectedSearch.remove(updated.name)
                }
                DataStoreHelper.searchPreferenceProviders = selectedSearch
            }
        }

        saveWebsites(current, notifyListeners = true)
        return updated
    }

    fun togglePinned(id: String): UserCustomWebsite? {
        val current = getWebsites().toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val updated = current[idx].copy(isPinned = !current[idx].isPinned)
        current[idx] = updated
        saveWebsites(current, notifyListeners = false)
        return updated
    }

    fun updateHealthStatus(
        id: String,
        itemCount: Int,
        latencyMs: Long,
        statusMessage: String
    ) {
        val current = getWebsites().toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return
        current[idx] = current[idx].copy(
            lastItemCount = itemCount,
            lastLatencyMs = latencyMs,
            lastStatusMessage = statusMessage,
            lastTestedAt = System.currentTimeMillis()
        )
        setKey(STORAGE_KEY, current.toTypedArray())
    }

    fun deleteWebsite(id: String) {
        val all = getWebsites()
        val removed = all.firstOrNull { it.id == id }
        val remaining = all.filterNot { it.id == id }
        if (removed != null) {
            runCatching {
                val selectedSearch = DataStoreHelper.searchPreferenceProviders.toMutableList()
                if (selectedSearch.remove(removed.name)) {
                    DataStoreHelper.searchPreferenceProviders = selectedSearch
                }
            }
        }
        saveWebsites(remaining, notifyListeners = true)
    }

    fun exportWebsitesToJson(): String {
        val envelope = CustomWebsitesBackupEnvelope(
            version = 1,
            exportedAt = System.currentTimeMillis(),
            websites = getSortedWebsites()
        )
        return backupJson.encodeToString(envelope)
    }

    fun importWebsitesFromJson(rawJson: String): Result<Int> {
        val trimmed = rawJson.trim()
        if (trimmed.isBlank()) {
            return Result.failure(IllegalArgumentException("Backup JSON is empty."))
        }
        val parsedSites: List<UserCustomWebsite> = runCatching {
            if (trimmed.startsWith("[")) {
                backupJson.decodeFromString<List<UserCustomWebsite>>(trimmed)
            } else {
                backupJson.decodeFromString<CustomWebsitesBackupEnvelope>(trimmed).websites
            }
        }.getOrElse {
            return Result.failure(IllegalArgumentException("Invalid backup JSON format."))
        }

        if (parsedSites.isEmpty()) {
            return Result.failure(IllegalArgumentException("No websites found in backup."))
        }

        val current = getWebsites().toMutableList()
        val existingUrls = current.map { it.url.trimEnd('/').lowercase(Locale.ROOT) }.toHashSet()
        var importedCount = 0

        for (candidate in parsedSites) {
            val blockPrivate = candidate.type != CustomWebsiteType.WEB_BOOKMARK
            val validation = validateWebsiteUrl(candidate.url, blockPrivateNetwork = blockPrivate)
            val normalizedUrl = (validation as? UrlValidationResult.Valid)?.normalizedUrl ?: continue
            val key = normalizedUrl.trimEnd('/').lowercase(Locale.ROOT)
            if (existingUrls.add(key)) {
                val cleanName = candidate.name.trim().ifBlank { suggestNameFromUrl(normalizedUrl) }
                current.add(
                    0,
                    candidate.copy(
                        id = UUID.randomUUID().toString(),
                        name = cleanName,
                        url = normalizedUrl,
                        createdAt = System.currentTimeMillis()
                    )
                )
                importedCount++
            }
        }

        if (importedCount > 0) {
            saveWebsites(current, notifyListeners = true)
        }
        return Result.success(importedCount)
    }

    /**
     * Live health & content scanner for any custom website (Web, M3U, RSS).
     * Fetches page 1 using the actual provider engine, counts discovered items & sections,
     * measures latency, and saves the latest status back into storage.
     */
    suspend fun testWebsiteHealth(site: UserCustomWebsite): SiteTestResult {
        val startMs = System.currentTimeMillis()
        val provider = buildProviderForSite(site, site.name)
        return try {
            val req = MainPageRequest(
                name = site.name,
                data = site.url,
                horizontalImages = site.type != CustomWebsiteType.WEB_BOOKMARK
            )
            val response = provider.getMainPage(1, req)
            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            val sections = response?.items.orEmpty()
            val allItems = sections.flatMap { it.list }.distinctBy { it.url }
            val sampleTitles = allItems.take(5).map { it.name }

            val result = if (allItems.isNotEmpty()) {
                val msg = "${allItems.size} titles • ${sections.size} rows • ${elapsed}ms"
                updateHealthStatus(site.id, allItems.size, elapsed, msg)
                SiteTestResult(
                    success = true,
                    itemCount = allItems.size,
                    sectionCount = sections.size,
                    latencyMs = elapsed,
                    message = msg,
                    sampleTitles = sampleTitles
                )
            } else {
                val msg = "Reachable (${elapsed}ms) • 0 titles parsed"
                updateHealthStatus(site.id, 0, elapsed, msg)
                SiteTestResult(
                    success = false,
                    itemCount = 0,
                    sectionCount = 0,
                    latencyMs = elapsed,
                    message = msg
                )
            }
            result
        } catch (t: Throwable) {
            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            val reason = t.message?.take(60)?.ifBlank { "Connection failed" } ?: "Connection failed"
            updateHealthStatus(site.id, 0, elapsed, "Error: $reason")
            SiteTestResult(
                success = false,
                itemCount = 0,
                sectionCount = 0,
                latencyMs = elapsed,
                message = "Error: $reason"
            )
        }
    }

    fun suggestNameFromUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) return ""
        val withScheme = if (!trimmed.contains("://")) "https://$trimmed" else trimmed
        val host = runCatching { URI(withScheme).host }.getOrNull()?.lowercase(Locale.ROOT) ?: return ""
        val cleaned = host
            .removePrefix("www.")
            .removePrefix("m.")
            .removePrefix("ww1.")
            .removePrefix("ww2.")
            .removePrefix("ww3.")
            .substringBefore(".")
            .replace("-", " ")
            .replace("_", " ")
            .trim()
        if (cleaned.isBlank()) return host
        return cleaned.split(" ").joinToString(" ") { part ->
            part.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
        }
    }

    fun extractHostDisplay(rawUrl: String): String {
        return runCatching {
            val uri = URI(rawUrl)
            val host = uri.host?.removePrefix("www.") ?: rawUrl
            val path = uri.path?.takeIf { it.isNotBlank() && it != "/" }?.take(28).orEmpty()
            host + path
        }.getOrElse { rawUrl }
    }

    /**
     * Validates a user-entered website URL.
     * Enforces http/https schemes only, blocks dangerous schemes (javascript:, file:, content:, data:),
     * and optionally rejects loopback/private network targets for automated playlist/feed fetches.
     */
    fun validateWebsiteUrl(
        rawUrl: String,
        blockPrivateNetwork: Boolean = true
    ): UrlValidationResult {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) {
            return UrlValidationResult.Invalid("Please enter a website URL.")
        }

        val lower = trimmed.lowercase(Locale.ROOT)
        val disallowedPrefixes = listOf("javascript:", "file:", "content:", "data:", "intent:", "vbscript:", "about:")
        if (disallowedPrefixes.any { lower.startsWith(it) }) {
            return UrlValidationResult.Invalid("Only http:// or https:// website URLs are allowed.")
        }

        val withScheme = if (!trimmed.contains("://")) "https://$trimmed" else trimmed
        val uri = try {
            URI(withScheme)
        } catch (_: Exception) {
            return UrlValidationResult.Invalid("Invalid URL format. Example: https://example.com")
        }

        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") {
            return UrlValidationResult.Invalid("Only http:// or https:// website URLs are allowed.")
        }

        val host = uri.host?.lowercase(Locale.ROOT)?.trim()
        if (host.isNullOrBlank() || (!host.contains(".") && host != "localhost")) {
            return UrlValidationResult.Invalid("Please enter a valid website domain (e.g. https://example.com).")
        }

        if (blockPrivateNetwork && isPrivateOrLoopbackHost(host)) {
            return UrlValidationResult.Invalid("Local or private network addresses cannot be added as media feeds.")
        }

        return UrlValidationResult.Valid(uri.toASCIIString())
    }

    internal fun isPrivateOrLoopbackHost(host: String): Boolean {
        val normalized = host.lowercase(Locale.ROOT).trim().removePrefix("[").removeSuffix("]")
        if (normalized == "localhost" || normalized.endsWith(".localhost") || normalized.endsWith(".local")) {
            return true
        }
        if (normalized == "0.0.0.0" || normalized == "::1" || normalized == "::") {
            return true
        }
        val ipv4Match = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""").matchEntire(normalized)
        if (ipv4Match != null) {
            val a = ipv4Match.groupValues[1].toIntOrNull() ?: return true
            val b = ipv4Match.groupValues[2].toIntOrNull() ?: return true
            if (a == 10 || a == 127 || a == 0) return true
            if (a == 169 && b == 254) return true
            if (a == 192 && b == 168) return true
            if (a == 172 && b in 16..31) return true
            return false
        }
        if (normalized.startsWith("fe80:") || normalized.startsWith("fc") || normalized.startsWith("fd")) {
            return true
        }
        return runCatching {
            if (normalized.contains(":")) {
                val addr = InetAddress.getByName(normalized)
                addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress
            } else {
                false
            }
        }.getOrDefault(false)
    }

    fun inferTypeFromUrl(url: String): CustomWebsiteType {
        val lower = url.trim().lowercase(Locale.ROOT).substringBefore("?")
        return when {
            lower.endsWith(".m3u") || lower.endsWith(".m3u8") -> CustomWebsiteType.M3U_PLAYLIST
            lower.endsWith(".rss") || lower.endsWith(".xml") || lower.contains("/feed") || lower.contains("rss") ->
                CustomWebsiteType.RSS_MEDIA_FEED
            else -> CustomWebsiteType.WEB_BOOKMARK
        }
    }

    private fun buildProviderForSite(site: UserCustomWebsite, uniqueName: String): MainAPI {
        return when (site.type) {
            CustomWebsiteType.M3U_PLAYLIST -> {
                CustomM3uWebsiteProvider(
                    siteName = uniqueName,
                    playlistUrl = site.url
                ).apply {
                    lang = site.language.ifBlank { "en" }
                }
            }
            CustomWebsiteType.RSS_MEDIA_FEED -> {
                CustomRssWebsiteProvider(
                    siteName = uniqueName,
                    feedUrl = site.url
                ).apply {
                    lang = site.language.ifBlank { "en" }
                }
            }
            CustomWebsiteType.WEB_BOOKMARK -> {
                CustomWebWebsiteProvider(
                    siteName = uniqueName,
                    entryUrl = site.url,
                    siteLang = site.language.ifBlank { "en" },
                    customUserAgent = site.customUserAgent,
                    customCookie = site.customCookie,
                    customSearchUrl = site.customSearchUrl
                )
            }
        }.apply {
            sourcePlugin = CUSTOM_WEBSITE_PLUGIN_TAG
        }
    }

    /**
     * Registers all enabled user-added custom websites (Web, M3U, and RSS) into [APIHolder.allProviders] and [APIHolder.apis].
     * Pinned websites are registered first.
     */
    fun syncProvidersToApiHolder(notifyListeners: Boolean = false) {
        val websites = runCatching { getSortedWebsites() }.getOrElse { emptyList() }
        val customProviders = mutableListOf<MainAPI>()
        val usedNames = HashSet<String>()

        for (site in websites) {
            if (!site.isEnabled) continue
            var uniqueName = site.name.trim()
            if (uniqueName.isBlank()) continue
            var suffix = 2
            while (!usedNames.add(uniqueName.lowercase(Locale.ROOT))) {
                uniqueName = "${site.name.trim()} ($suffix)"
                suffix++
            }
            customProviders.add(buildProviderForSite(site, uniqueName))
        }

        APIHolder.allProviders.withLock {
            APIHolder.allProviders.removeAll { it.sourcePlugin == CUSTOM_WEBSITE_PLUGIN_TAG }
            for (provider in customProviders) {
                APIHolder.allProviders.add(provider)
            }
            APIHolder.apis = APIHolder.allProviders.distinctBy {
                it.lang + it.name + it.mainUrl + it::class.qualifiedName
            }
            APIHolder.apiMap = null
        }

        if (notifyListeners) {
            runCatching {
                MainActivity.afterPluginsLoadedEvent.invoke(false)
            }
        }
    }
}
