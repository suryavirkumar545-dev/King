package com.lagradost.cloudstream3.providers

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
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
)

sealed class UrlValidationResult {
    data class Valid(val normalizedUrl: String) : UrlValidationResult()
    data class Invalid(val reason: String) : UrlValidationResult()
}

/**
 * Manages user-added custom websites stored locally in Settings and syncs
 * all custom websites (Web, M3U, and RSS) dynamically into [APIHolder] so they appear
 * in Home & Search Sources just like regular extensions.
 */
object CustomWebsiteManager {
    private const val STORAGE_KEY = "USER_CUSTOM_WEBSITES_V1"
    internal const val CUSTOM_WEBSITE_PLUGIN_TAG = "__custom_user_website__"

    fun getWebsites(): List<UserCustomWebsite> {
        return getKey<Array<UserCustomWebsite>>(STORAGE_KEY)?.toList() ?: emptyList()
    }

    fun saveWebsites(websites: List<UserCustomWebsite>, notifyListeners: Boolean = true) {
        setKey(STORAGE_KEY, websites.toTypedArray())
        syncProvidersToApiHolder(notifyListeners = notifyListeners)
    }

    fun addOrUpdateWebsite(
        name: String,
        url: String,
        type: CustomWebsiteType,
        existingId: String? = null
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

        val current = getWebsites().toMutableList()
        val previousName = existingId?.let { id -> current.firstOrNull { it.id == id }?.name }
        val entry = if (existingId != null) {
            val idx = current.indexOfFirst { it.id == existingId }
            val updated = UserCustomWebsite(
                id = existingId,
                name = cleanName,
                url = normalizedUrl,
                type = type,
                createdAt = current.getOrNull(idx)?.createdAt ?: System.currentTimeMillis()
            )
            if (idx >= 0) current[idx] = updated else current.add(0, updated)
            updated
        } else {
            val created = UserCustomWebsite(
                id = UUID.randomUUID().toString(),
                name = cleanName,
                url = normalizedUrl,
                type = type,
                createdAt = System.currentTimeMillis()
            )
            current.add(0, created)
            created
        }

        // If user previously customized Search source filters, automatically include the new/renamed custom source
        runCatching {
            val selectedSearch = DataStoreHelper.searchPreferenceProviders.toMutableList()
            if (selectedSearch.isNotEmpty()) {
                if (previousName != null && previousName != cleanName) {
                    selectedSearch.remove(previousName)
                }
                if (!selectedSearch.contains(cleanName)) {
                    selectedSearch.add(cleanName)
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
        // Check IPv4 numeric patterns without DNS lookup blocking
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
            // Only parse literal IP addresses; avoid triggering blocking DNS queries here
            if (normalized.contains(":")) {
                val addr = InetAddress.getByName(normalized)
                addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress
            } else {
                false
            }
        }.getOrDefault(false)
    }

    /**
     * Infers the most likely [CustomWebsiteType] from a pasted URL.
     */
    fun inferTypeFromUrl(url: String): CustomWebsiteType {
        val lower = url.trim().lowercase(Locale.ROOT).substringBefore("?")
        return when {
            lower.endsWith(".m3u") || lower.endsWith(".m3u8") -> CustomWebsiteType.M3U_PLAYLIST
            lower.endsWith(".rss") || lower.endsWith(".xml") || lower.contains("/feed") || lower.contains("rss") ->
                CustomWebsiteType.RSS_MEDIA_FEED
            else -> CustomWebsiteType.WEB_BOOKMARK
        }
    }

    /**
     * Registers all user-added custom websites (Web, M3U, and RSS) into [APIHolder.allProviders] and [APIHolder.apis].
     * Set [notifyListeners] to true when triggered by a user edit so Home and Search refresh immediately.
     */
    fun syncProvidersToApiHolder(notifyListeners: Boolean = false) {
        val websites = runCatching { getWebsites() }.getOrElse { emptyList() }
        val customProviders = mutableListOf<MainAPI>()
        val usedNames = HashSet<String>()

        for (site in websites) {
            var uniqueName = site.name.trim()
            if (uniqueName.isBlank()) continue
            var suffix = 2
            while (!usedNames.add(uniqueName.lowercase(Locale.ROOT))) {
                uniqueName = "${site.name.trim()} ($suffix)"
                suffix++
            }

            val provider: MainAPI = when (site.type) {
                CustomWebsiteType.M3U_PLAYLIST -> {
                    CustomM3uWebsiteProvider(
                        siteName = uniqueName,
                        playlistUrl = site.url
                    )
                }
                CustomWebsiteType.RSS_MEDIA_FEED -> {
                    CustomRssWebsiteProvider(
                        siteName = uniqueName,
                        feedUrl = site.url
                    )
                }
                CustomWebsiteType.WEB_BOOKMARK -> {
                    CustomWebWebsiteProvider(
                        siteName = uniqueName,
                        entryUrl = site.url
                    )
                }
            }.apply {
                sourcePlugin = CUSTOM_WEBSITE_PLUGIN_TAG
            }
            customProviders.add(provider)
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
