package com.lagradost.cloudstream3.providers

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPageOf

/**
 * Retro Toons & Anime — Classic public-domain cartoons, animation shorts, and vintage animated films.
 */
class RetroToonsProvider : ArchiveOrgBaseProvider() {
    override var name = "Retro Toons & Anime"
    override var mainUrl = "https://archive.org"
    override var lang = "en"
    override val defaultTvType = TvType.Cartoon
    override val supportedTypes = setOf(TvType.Cartoon, TvType.Anime, TvType.Movie)
    override val searchScopeFilter =
        "mediatype:movies AND (collection:classic_cartoons OR collection:animationandcartoons OR subject:cartoon OR subject:animation)"

    override val mainPage = mainPageOf(
        "mediatype:movies AND collection:classic_cartoons" to "Classic Cartoons",
        "mediatype:movies AND collection:animationandcartoons" to "Vintage Animation Vault",
        "mediatype:movies AND (subject:anime OR subject:animation) AND NOT collection:classic_cartoons" to "Animated Features & Anime",
        "mediatype:movies AND collection:short_films" to "Classic & Indie Short Films"
    )
}
