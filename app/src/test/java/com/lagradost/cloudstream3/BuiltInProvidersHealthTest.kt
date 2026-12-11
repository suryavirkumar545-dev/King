package com.lagradost.cloudstream3

import com.lagradost.cloudstream3.providers.ArchiveCinemaProvider
import com.lagradost.cloudstream3.providers.ClassicTvSeriesProvider
import com.lagradost.cloudstream3.providers.DailymotionFreeProvider
import com.lagradost.cloudstream3.providers.FreeLiveTvProvider
import com.lagradost.cloudstream3.providers.IndianClassicCinemaProvider
import com.lagradost.cloudstream3.providers.NasaVideoProvider
import com.lagradost.cloudstream3.providers.OdyseeCinemaProvider
import com.lagradost.cloudstream3.providers.PeerTubeCinemaProvider
import com.lagradost.cloudstream3.providers.RareAnimeVaultProvider
import com.lagradost.cloudstream3.providers.RetroToonsProvider
import com.lagradost.cloudstream3.providers.WikimediaFilmsProvider
import com.lagradost.cloudstream3.providers.WorldLiveSportsTvProvider
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.runBlocking
import org.junit.Test

/**
 * Live diagnostic check for all built-in MOVIE ADDA website providers.
 * Verifies home page listing, search, detail load, and playable stream extraction for each site.
 */
class BuiltInProvidersHealthTest {

    @Test
    fun checkAllBuiltInWebsites() = runBlocking {
        val testMatrix: List<Pair<MainAPI, String>> = listOf(
            ArchiveCinemaProvider() to "night",
            IndianClassicCinemaProvider() to "india",
            DailymotionFreeProvider() to "hindi movie",
            OdyseeCinemaProvider() to "movie",
            RareAnimeVaultProvider() to "anime",
            ClassicTvSeriesProvider() to "comedy",
            RetroToonsProvider() to "popeye",
            FreeLiveTvProvider() to "news",
            WorldLiveSportsTvProvider() to "sports",
            PeerTubeCinemaProvider() to "blender",
            NasaVideoProvider() to "mars",
            WikimediaFilmsProvider() to "chaplin"
        )

        val failures = mutableListOf<String>()
        println("================ MOVIE ADDA WEBSITE HEALTH CHECK ================")
        for ((provider, query) in testMatrix) {
            val firstSection = provider.mainPage.first()
            val req = MainPageRequest(
                name = firstSection.name,
                data = firstSection.data,
                horizontalImages = firstSection.horizontalImages
            )

            var homeCount = 0
            var homeErr: String? = null
            var firstItemUrl: String? = null
            var firstItemTitle: String? = null
            try {
                val homeResp = provider.getMainPage(1, req)
                val items = homeResp?.items?.flatMap { it.list } ?: emptyList()
                homeCount = items.size
                firstItemUrl = items.firstOrNull()?.url
                firstItemTitle = items.firstOrNull()?.name
            } catch (t: Throwable) {
                homeErr = "${t::class.simpleName}: ${t.message}"
            }

            var searchCount = 0
            var searchErr: String? = null
            try {
                val searchRes = provider.search(query) ?: emptyList()
                searchCount = searchRes.size
                if (firstItemUrl == null) {
                    firstItemUrl = searchRes.firstOrNull()?.url
                    firstItemTitle = searchRes.firstOrNull()?.name
                }
            } catch (t: Throwable) {
                searchErr = "${t::class.simpleName}: ${t.message}"
            }

            var loadOk = false
            var loadDetail = ""
            var dataForLinks: String? = null
            if (firstItemUrl != null) {
                try {
                    val loaded = provider.load(firstItemUrl)
                    if (loaded != null) {
                        loadOk = true
                        when (loaded) {
                            is MovieLoadResponse -> {
                                dataForLinks = loaded.dataUrl
                                loadDetail = "Movie(${loaded.name.take(30)})"
                            }
                            is LiveStreamLoadResponse -> {
                                dataForLinks = loaded.dataUrl
                                loadDetail = "Live(${loaded.name.take(30)})"
                            }
                            is AnimeLoadResponse -> {
                                val firstEp = loaded.episodes.values.flatten().firstOrNull()
                                dataForLinks = firstEp?.data
                                loadDetail = "Anime(${loaded.name.take(24)}, eps=${loaded.episodes.values.sumOf { it.size }})"
                            }
                            is TvSeriesLoadResponse -> {
                                val firstEp = loaded.episodes.firstOrNull()
                                dataForLinks = firstEp?.data
                                loadDetail = "TvSeries(${loaded.name.take(24)}, eps=${loaded.episodes.size})"
                            }
                            else -> {
                                loadDetail = loaded::class.simpleName ?: "Loaded"
                            }
                        }
                    } else {
                        loadDetail = "load() returned null"
                    }
                } catch (t: Throwable) {
                    loadDetail = "ERR ${t::class.simpleName}: ${t.message}"
                }
            } else {
                loadDetail = "No item URL to load"
            }

            val links = mutableListOf<ExtractorLink>()
            val subs = mutableListOf<SubtitleFile>()
            var linksErr: String? = null
            if (!dataForLinks.isNullOrBlank()) {
                try {
                    provider.loadLinks(
                        data = dataForLinks,
                        isCasting = false,
                        subtitleCallback = { subs.add(it) },
                        callback = { links.add(it) }
                    )
                } catch (t: Throwable) {
                    linksErr = "${t::class.simpleName}: ${t.message}"
                }
            }

            val status = if (homeCount > 0 && loadOk && links.isNotEmpty()) "WORKING" else "ISSUE"
            println(
                "[${status}] ${provider.name} | Home=$homeCount${homeErr?.let { " ($it)" } ?: ""} " +
                    "| Search('$query')=$searchCount${searchErr?.let { " ($it)" } ?: ""} " +
                    "| Load=$loadDetail " +
                    "| Streams=${links.size}, Subs=${subs.size}${linksErr?.let { " ($it)" } ?: ""}" +
                    (firstItemTitle?.let { " | Sample='$it'" } ?: "")
            )
            if (status != "WORKING") {
                failures.add("${provider.name} (home=$homeCount, loadOk=$loadOk, streams=${links.size})")
            }
        }
        println("=================================================================")
        org.junit.Assert.assertTrue(
            "Failed providers: ${failures.joinToString("; ")}",
            failures.isEmpty()
        )
    }
}
