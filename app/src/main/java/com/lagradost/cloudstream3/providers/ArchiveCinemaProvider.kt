package com.lagradost.cloudstream3.providers

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPageOf

/**
 * Archive Cinema — Free public-domain feature films, sci-fi, horror, comedy, and classic noir movies.
 */
class ArchiveCinemaProvider : ArchiveOrgBaseProvider() {
    override var name = "Archive Cinema"
    override var mainUrl = "https://archive.org"
    override var lang = "en"
    override val defaultTvType = TvType.Movie
    override val supportedTypes = setOf(TvType.Movie, TvType.Documentary)
    override val searchScopeFilter = "mediatype:movies AND collection:(feature_films OR SciFi_Horror OR Comedy_Films OR Film_Noir)"

    override val mainPage = mainPageOf(
        "mediatype:movies AND collection:feature_films" to "Featured Classic Movies",
        "mediatype:movies AND collection:SciFi_Horror" to "Sci-Fi & Horror Classics",
        "mediatype:movies AND collection:Comedy_Films" to "Classic Comedy Films",
        "mediatype:movies AND collection:Film_Noir" to "Crime & Film Noir",
        "mediatype:movies AND collection:feature_films AND (subject:action OR subject:adventure)" to "Action & Adventure",
        "mediatype:movies AND collection:silent_films" to "Vintage Silent Cinema"
    )
}
