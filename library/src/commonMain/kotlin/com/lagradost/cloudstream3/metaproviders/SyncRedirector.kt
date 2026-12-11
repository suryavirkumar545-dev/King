@file:Suppress("UNUSED")

package com.lagradost.cloudstream3.metaproviders

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.syncproviders.SyncIdName

object SyncRedirector {
    suspend fun redirect(url: String, api: MainAPI): String {
        val supported = api.supportedSyncNames
        if (supported.isEmpty()) return url

        val lower = url.lowercase()
        val match: Pair<SyncIdName, String>? = when {
            lower.contains("myanimelist.net/anime/") ->
                Regex("""myanimelist\.net/anime/(\d+)""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.getOrNull(1)
                    ?.let { SyncIdName.MyAnimeList to it }
            lower.contains("anilist.co/anime/") ->
                Regex("""anilist\.co/anime/(\d+)""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.getOrNull(1)
                    ?.let { SyncIdName.Anilist to it }
            lower.contains("imdb.com/title/") ->
                Regex("""imdb\.com/title/(tt\d+)""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.getOrNull(1)
                    ?.let { SyncIdName.Imdb to it }
            lower.contains("themoviedb.org/") ->
                Regex("""themoviedb\.org/(?:movie|tv)/(\d+)""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.getOrNull(1)
                    ?.let { SyncIdName.Tmdb to it }
            else -> null
        }

        if (match != null && supported.contains(match.first)) {
            val redirected = runCatching { api.getLoadUrl(match.first, match.second) }.getOrNull()
            if (!redirected.isNullOrBlank()) return redirected
        }

        return url
    }
}
