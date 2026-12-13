package com.lagradost.cloudstream3.providers

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPageOf

/**
 * Free Documentaries & Science — Public-domain & open-archive documentaries covering
 * Nature, Wildlife, Space/NASA, Science, History, and World Travel on Internet Archive.
 */
class DocumentaryVaultProvider : ArchiveOrgBaseProvider() {
    override var name = "Free Documentaries"
    override var mainUrl = "https://archive.org"
    override var lang = "en"
    override val defaultTvType = TvType.Documentary
    override val supportedTypes = setOf(TvType.Documentary, TvType.Movie)
    override val searchScopeFilter =
        "mediatype:movies AND (subject:documentary OR collection:nasa OR subject:wildlife OR subject:science)"

    override val mainPage = mainPageOf(
        "mediatype:movies AND subject:documentary AND (subject:nature OR subject:wildlife OR subject:animals)" to "Nature & Wildlife",
        "mediatype:movies AND (collection:nasa OR subject:space OR subject:astronomy)" to "Space & NASA Films",
        "mediatype:movies AND subject:documentary AND (subject:science OR subject:technology OR subject:engineering)" to "Science & Technology",
        "mediatype:movies AND subject:documentary AND (subject:history OR subject:biography OR subject:war)" to "History & Biography",
        "mediatype:movies AND subject:documentary AND (subject:india OR subject:asia OR subject:travel)" to "India & World Travel"
    )
}
