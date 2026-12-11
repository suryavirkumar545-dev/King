@file:Suppress("UNUSED")

package com.lagradost.cloudstream3.utils

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object Levenshtein {
    fun distance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length

        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)

        for (i in 1..a.length) {
            curr[0] = i
            val ca = a[i - 1]
            for (j in 1..b.length) {
                val cost = if (ca == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }

    fun ratio(a: String, b: String): Int {
        if (a.isEmpty() && b.isEmpty()) return 100
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 100
        val dist = distance(a, b)
        return (((maxLen - dist).toDouble() / maxLen.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
    }

    fun partialRatio(a: String, b: String): Int {
        if (a.isEmpty() || b.isEmpty()) return 0
        val shorter = if (a.length <= b.length) a else b
        val longer = if (a.length <= b.length) b else a
        if (longer.contains(shorter)) return 100

        val window = shorter.length
        var best = 0
        for (start in 0..(longer.length - window)) {
            val sub = longer.substring(start, start + window)
            val score = ratio(shorter, sub)
            if (score > best) best = score
            if (best == 100) return 100
        }
        return best
    }
}
