@file:Suppress("UNUSED")

package com.lagradost.cloudstream3.utils

import kotlin.math.pow

class JsUnpacker(private val packedJS: String?) {
    companion object {
        val c: List<String> = emptyList()
        val z: List<String> = emptyList()

        fun String.load(): String {
            return JsUnpacker(this).unpack() ?: this
        }
    }

    fun detect(): Boolean {
        val js = packedJS ?: return false
        return Regex("""eval\s*\(\s*function\s*\(\s*p\s*,\s*a\s*,\s*c\s*,\s*k\s*,\s*e\s*,\s*[rd]\s*\)""").containsMatchIn(js)
    }

    fun unpack(): String? {
        val js = packedJS ?: return null
        return try {
            val regex = Regex(
                """\}\s*\(\s*'(.*)'\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*'([^']*)'\.split\('\|'\)""",
                RegexOption.DOT_MATCHES_ALL
            )
            val match = regex.find(js) ?: return null
            val payload = match.groupValues[1].replace("\\'", "'").replace("\\\\", "\\")
            val radix = match.groupValues[2].toIntOrNull() ?: return null
            val count = match.groupValues[3].toIntOrNull() ?: return null
            val symtab = match.groupValues[4].split("|")
            if (symtab.size < count) return null
            val unbaser = Unbaser(radix)
            Regex("""\b\w+\b""").replace(payload) { m ->
                val word = m.value
                val idx = unbaser.unbase(word)
                if (idx in symtab.indices && symtab[idx].isNotEmpty()) symtab[idx] else word
            }
        } catch (_: Exception) {
            null
        }
    }

    private class Unbaser(private val base: Int) {
        private val alphabet: String? = when {
            base in 2..36 -> null
            base == 62 -> "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
            base == 95 -> " !\"#$%&'()*+,-./0123456789:;<=>?@ABCDEFGHIJKLMNOPQRSTUVWXYZ[\\]^_`abcdefghijklmnopqrstuvwxyz{|}~"
            else -> "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        }

        fun unbase(value: String): Int {
            return if (alphabet == null) {
                value.toIntOrNull(base) ?: -1
            } else {
                var result = 0
                val reversed = value.reversed()
                for (i in reversed.indices) {
                    val idx = alphabet.indexOf(reversed[i])
                    if (idx < 0) return -1
                    result += idx * base.toDouble().pow(i.toDouble()).toInt()
                }
                result
            }
        }
    }
}
