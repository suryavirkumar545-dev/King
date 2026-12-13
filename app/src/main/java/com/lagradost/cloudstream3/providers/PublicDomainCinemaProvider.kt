package com.lagradost.cloudstream3.providers

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPageOf

/**
 * Free Hollywood & World Movies — Public-domain and open-license feature films on Internet Archive.
 */
class PublicDomainCinemaProvider : ArchiveOrgBaseProvider() {
    override var name = "Free Hollywood & Movies"
    override var mainUrl = "https://archive.org"
    override var lang = "en"
    override val defaultTvType = TvType.Movie
    override val supportedTypes = setOf(TvType.Movie, TvType.Cartoon)
    override val searchScopeFilter =
        "mediatype:movies AND (collection:feature_films OR collection:sci_fi_horror OR collection:film_noir OR collection:comedy_films)"

    override val mainPage = mainPageOf(
        "collection:feature_films" to "Popular Free Movies",
        "collection:sci_fi_horror" to "Sci-Fi & Horror Classics",
        "collection:film_noir" to "Crime, Action & Film Noir",
        "collection:comedy_films" to "Comedy Classics",
        "collection:feature_films AND (subject:adventure OR subject:action OR subject:thriller)" to "Action & Adventure Films",
        "collection:classic_cartoons" to "Classic Cartoons & Family"
    )
}
