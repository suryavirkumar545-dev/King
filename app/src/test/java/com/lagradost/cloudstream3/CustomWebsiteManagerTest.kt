package com.lagradost.cloudstream3

import com.lagradost.cloudstream3.providers.CustomWebsiteManager
import com.lagradost.cloudstream3.providers.CustomWebsiteType
import com.lagradost.cloudstream3.providers.UrlValidationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomWebsiteManagerTest {

    @Test
    fun `accepts valid https and auto-prepends https for bare domains`() {
        val httpsResult = CustomWebsiteManager.validateWebsiteUrl("https://archive.org/details/movies")
        assertTrue(httpsResult is UrlValidationResult.Valid)
        assertEquals("https://archive.org/details/movies", (httpsResult as UrlValidationResult.Valid).normalizedUrl)

        val bareResult = CustomWebsiteManager.validateWebsiteUrl("example.com/videos")
        assertTrue(bareResult is UrlValidationResult.Valid)
        assertEquals("https://example.com/videos", (bareResult as UrlValidationResult.Valid).normalizedUrl)
    }

    @Test
    fun `blocks dangerous non-web schemes`() {
        val blocked = listOf(
            "javascript:alert(1)",
            "file:///etc/passwd",
            "content://com.android.providers/data",
            "data:text/html,<h1>x</h1>",
            "intent://scan/#Intent;end"
        )
        for (url in blocked) {
            val res = CustomWebsiteManager.validateWebsiteUrl(url, blockPrivateNetwork = false)
            assertTrue("Expected $url to be rejected", res is UrlValidationResult.Invalid)
        }
    }

    @Test
    fun `blocks private and loopback hosts for automated media feeds`() {
        val privateUrls = listOf(
            "http://127.0.0.1:8080/playlist.m3u",
            "http://localhost/feed.xml",
            "http://169.254.169.254/latest/meta-data",
            "http://192.168.1.10/live.m3u8",
            "http://10.0.0.5/list.m3u"
        )
        for (url in privateUrls) {
            val res = CustomWebsiteManager.validateWebsiteUrl(url, blockPrivateNetwork = true)
            assertTrue("Expected $url to be blocked", res is UrlValidationResult.Invalid)
        }
    }

    @Test
    fun `infers website type from url extension`() {
        assertEquals(CustomWebsiteType.M3U_PLAYLIST, CustomWebsiteManager.inferTypeFromUrl("https://iptv-org.github.io/iptv/countries/in.m3u"))
        assertEquals(CustomWebsiteType.M3U_PLAYLIST, CustomWebsiteManager.inferTypeFromUrl("https://example.com/live/master.m3u8?token=1"))
        assertEquals(CustomWebsiteType.RSS_MEDIA_FEED, CustomWebsiteManager.inferTypeFromUrl("https://example.com/podcasts/videos.rss"))
        assertEquals(CustomWebsiteType.WEB_BOOKMARK, CustomWebsiteManager.inferTypeFromUrl("https://archive.org"))
    }
}
