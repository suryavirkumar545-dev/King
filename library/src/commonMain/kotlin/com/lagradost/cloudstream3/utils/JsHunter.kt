@file:Suppress("UNUSED")

package com.lagradost.cloudstream3.utils

import kotlin.math.pow

class JsHunter(private val script: String) {
    private val hunterRegex = Regex(
        """eval\(function\(h,u,n,t,e,r\)\{.*?\}\("([^"]+)",(\d+),"([^"]+)",(\d+),(\d+),(\d+)\)\)""",
        RegexOption.DOT_MATCHES_ALL
    )

    fun dehunt(): String? {
        val match = hunterRegex.find(script) ?: return null
        val h = match.groupValues[1]
        val n = match.groupValues[3]
        val t = match.groupValues[4].toIntOrNull() ?: return null
        val e = match.groupValues[5].toIntOrNull() ?: return null

        val sb = StringBuilder()
        var i = 0
        while (i < h.length) {
            val s = StringBuilder()
            while (i < h.length && h[i] != n[e]) {
                s.append(h[i])
                i++
            }
            i++
            var decoded = s.toString()
            for (j in n.indices) {
                decoded = decoded.replace(n[j].toString(), j.toString())
            }
            val code = baseDecode(decoded, e) - t
            if (code >= 0) sb.append(code.toChar())
        }
        return sb.toString()
    }

    private fun baseDecode(str: String, base: Int): Int {
        var result = 0
        val reversed = str.reversed()
        for (i in reversed.indices) {
            val digit = reversed[i].digitToIntOrNull() ?: 0
            result += digit * base.toDouble().pow(i).toInt()
        }
        return result
    }
}
