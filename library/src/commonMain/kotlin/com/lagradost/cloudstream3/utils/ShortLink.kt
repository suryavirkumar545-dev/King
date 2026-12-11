@file:Suppress("UNUSED")

package com.lagradost.cloudstream3.utils

import com.lagradost.cloudstream3.app

object ShortLink {
    private val shortenerHosts = listOf(
        "bit.ly", "tinyurl.com", "t.co", "goo.gl", "ow.ly", "is.gd",
        "buff.ly", "cutt.ly", "rb.gy", "shorturl.at", "ouo.io", "ouo.press"
    )

    fun isShortLink(url: String): Boolean {
        val lower = url.lowercase()
        return shortenerHosts.any { lower.contains("://$it/") || lower.contains("://www.$it/") }
    }

    suspend fun unshorten(url: String): String {
        return runCatching {
            app.get(url, allowRedirects = true, timeout = 10).url.ifBlank { url }
        }.getOrDefault(url)
    }
}
