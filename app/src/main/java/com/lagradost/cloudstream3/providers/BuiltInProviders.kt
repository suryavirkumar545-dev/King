package com.lagradost.cloudstream3.providers

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI

/**
 * Registers all built-in public-domain, open-license, and Free-To-Air streaming websites
 * directly into [APIHolder.allProviders] and [APIHolder.apis] so they work immediately
 * on Home, Search, and Player screens without requiring external downloads.
 */
object BuiltInProviders {
    private val providers: List<MainAPI> by lazy {
        listOf(
            ArchiveCinemaProvider(),
            IndianClassicCinemaProvider(),
            DailymotionFreeProvider(),
            OdyseeCinemaProvider(),
            RareAnimeVaultProvider(),
            ClassicTvSeriesProvider(),
            RetroToonsProvider(),
            FreeLiveTvProvider(),
            WorldLiveSportsTvProvider(),
            PeerTubeCinemaProvider(),
            NasaVideoProvider(),
            WikimediaFilmsProvider(),
        )
    }

    fun registerAll() {
        APIHolder.allProviders.withLock {
            val existingClasses = APIHolder.allProviders.mapNotNull { it::class.qualifiedName }.toHashSet()
            for (provider in providers) {
                val className = provider::class.qualifiedName
                if (className != null && existingClasses.add(className)) {
                    APIHolder.allProviders.add(provider)
                }
            }
            APIHolder.apis = APIHolder.allProviders.distinctBy {
                it.lang + it.name + it.mainUrl + it::class.qualifiedName
            }
            APIHolder.apiMap = null
        }
        CustomWebsiteManager.syncProvidersToApiHolder()
    }
}
