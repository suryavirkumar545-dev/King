package com.lagradost.cloudstream3.providers

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPageOf

/**
 * Desi Classic Cinema — Public-domain and open-archive Hindi, Indian, and regional classic films & documentaries.
 */
class IndianClassicCinemaProvider : ArchiveOrgBaseProvider() {
    override var name = "Desi Classic Cinema"
    override var mainUrl = "https://archive.org"
    override var lang = "hi"
    override val defaultTvType = TvType.Movie
    override val supportedTypes = setOf(TvType.Movie, TvType.Documentary)
    override val searchScopeFilter =
        "mediatype:movies AND (subject:hindi OR subject:indian OR subject:india OR subject:bollywood OR subject:tamil OR subject:bengali)"

    override val mainPage = mainPageOf(
        "mediatype:movies AND (subject:hindi OR subject:bollywood)" to "Classic Hindi Cinema",
        "mediatype:movies AND (subject:hindi OR subject:bollywood) AND (subject:comedy OR subject:drama OR subject:romance)" to "Hindi Comedy & Drama Classics",
        "mediatype:movies AND (subject:tamil OR subject:telugu OR subject:malayalam OR subject:bengali)" to "Regional & South Classics",
        "mediatype:movies AND (subject:india OR subject:indian) AND subject:documentary" to "Indian Heritage & Documentaries",
        "mediatype:movies AND (subject:india AND (subject:drama OR subject:classic OR subject:cinema))" to "Golden Era Indian Films",
        "mediatype:movies AND (subject:india OR subject:hindi) AND (subject:short OR subject:culture OR subject:music)" to "Indian Short Films & Culture"
    )
}
