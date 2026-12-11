@file:Suppress("UNUSED")

package com.lagradost.cloudstream3.utils

import java.net.URLDecoder
import java.net.URLEncoder

object StringUtils {
    fun String.encodeUrl(): String = runCatching { URLEncoder.encode(this, "UTF-8") }.getOrDefault(this)

    fun String.decodeUrl(): String = runCatching { URLDecoder.decode(this, "UTF-8") }.getOrDefault(this)
}
