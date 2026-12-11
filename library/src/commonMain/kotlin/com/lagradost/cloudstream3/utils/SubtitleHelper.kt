@file:Suppress("UNUSED")

package com.lagradost.cloudstream3.utils

import com.lagradost.cloudstream3.AllLanguagesName
import java.util.Locale

expect fun getCurrentLocale(): String

expect fun localizedLanguageName(ietfTag: String, localizedTo: String = getCurrentLocale()): String?

data class Language639(
    val languageName: String,
    val nativeName: String,
    val ISO_639_1: String,
    val ISO_639_2_T: String,
    val ISO_639_2_B: String,
    val ISO_639_3: String,
    val IETF_tag: String = ISO_639_1,
    val openSubtitlesTag: String = ISO_639_1,
    val flagEmoji: String = ""
) {
    fun nameNextToFlagEmoji(): String {
        val localized = localizedLanguageName(IETF_tag) ?: languageName
        return if (flagEmoji.isNotBlank()) "$flagEmoji\u00a0$localized" else localized
    }
}

object SubtitleHelper {
    val languages: List<Language639> = listOf(
        Language639("English", "English", "en", "eng", "eng", "eng", "en", "en", "🇺🇸"),
        Language639("Hindi", "हिन्दी", "hi", "hin", "hin", "hin", "hi", "hi", "🇮🇳"),
        Language639("Spanish", "Español", "es", "spa", "spa", "spa", "es", "es", "🇪🇸"),
        Language639("French", "Français", "fr", "fra", "fre", "fra", "fr", "fr", "🇫🇷"),
        Language639("German", "Deutsch", "de", "deu", "ger", "deu", "de", "de", "🇩🇪"),
        Language639("Italian", "Italiano", "it", "ita", "ita", "ita", "it", "it", "🇮🇹"),
        Language639("Portuguese", "Português", "pt", "por", "por", "por", "pt", "pt-pt", "🇵🇹"),
        Language639("Portuguese (Brazil)", "Português (Brasil)", "pt-BR", "por", "por", "por", "pt-BR", "pt-br", "🇧🇷"),
        Language639("Russian", "Русский", "ru", "rus", "rus", "rus", "ru", "ru", "🇷🇺"),
        Language639("Japanese", "日本語", "ja", "jpn", "jpn", "jpn", "ja", "ja", "🇯🇵"),
        Language639("Korean", "한국어", "ko", "kor", "kor", "kor", "ko", "ko", "🇰🇷"),
        Language639("Chinese", "中文", "zh", "zho", "chi", "zho", "zh", "zh-cn", "🇨🇳"),
        Language639("Arabic", "العربية", "ar", "ara", "ara", "ara", "ar", "ar", "🇸🇦"),
        Language639("Turkish", "Türkçe", "tr", "tur", "tur", "tur", "tr", "tr", "🇹🇷"),
        Language639("Indonesian", "Bahasa Indonesia", "id", "ind", "ind", "ind", "id", "id", "🇮🇩"),
        Language639("Vietnamese", "Tiếng Việt", "vi", "vie", "vie", "vie", "vi", "vi", "🇻🇳"),
        Language639("Thai", "ไทย", "th", "tha", "tha", "tha", "th", "th", "🇹🇭"),
        Language639("Polish", "Polski", "pl", "pol", "pol", "pol", "pl", "pl", "🇵🇱"),
        Language639("Dutch", "Nederlands", "nl", "nld", "dut", "nld", "nl", "nl", "🇳🇱"),
        Language639("Swedish", "Svenska", "sv", "swe", "swe", "swe", "sv", "sv", "🇸🇪"),
        Language639("Norwegian", "Norsk", "no", "nor", "nor", "nor", "no", "no", "🇳🇴"),
        Language639("Danish", "Dansk", "da", "dan", "dan", "dan", "da", "da", "🇩🇰"),
        Language639("Finnish", "Suomi", "fi", "fin", "fin", "fin", "fi", "fi", "🇫🇮"),
        Language639("Czech", "Čeština", "cs", "ces", "cze", "ces", "cs", "cs", "🇨🇿"),
        Language639("Greek", "Ελληνικά", "el", "ell", "gre", "ell", "el", "el", "🇬🇷"),
        Language639("Hebrew", "עברית", "he", "heb", "heb", "heb", "he", "he", "🇮🇱"),
        Language639("Hungarian", "Magyar", "hu", "hun", "hun", "hun", "hu", "hu", "🇭🇺"),
        Language639("Romanian", "Română", "ro", "ron", "rum", "ron", "ro", "ro", "🇷🇴"),
        Language639("Ukrainian", "Українська", "uk", "ukr", "ukr", "ukr", "uk", "uk", "🇺🇦"),
        Language639("Malay", "Bahasa Melayu", "ms", "msa", "may", "msa", "ms", "ms", "🇲🇾"),
        Language639("Bengali", "বাংলা", "bn", "ben", "ben", "ben", "bn", "bn", "🇧🇩"),
        Language639("Tamil", "தமிழ்", "ta", "tam", "tam", "tam", "ta", "ta", "🇮🇳"),
        Language639("Telugu", "తెలుగు", "te", "tel", "tel", "tel", "te", "te", "🇮🇳"),
        Language639("Urdu", "اردو", "ur", "urd", "urd", "urd", "ur", "ur", "🇵🇰"),
        Language639("Persian", "فارسی", "fa", "fas", "per", "fas", "fa", "fa", "🇮🇷"),
        Language639("Tagalog", "Tagalog", "tl", "tgl", "tgl", "tgl", "tl", "tl", "🇵🇭"),
        Language639("Bulgarian", "Български", "bg", "bul", "bul", "bul", "bg", "bg", "🇧🇬"),
        Language639("Croatian", "Hrvatski", "hr", "hrv", "hrv", "hrv", "hr", "hr", "🇭🇷"),
        Language639("Serbian", "Српски", "sr", "srp", "srp", "srp", "sr", "sr", "🇷🇸"),
        Language639("Slovak", "Slovenčina", "sk", "slk", "slo", "slk", "sk", "sk", "🇸🇰"),
        Language639("Slovenian", "Slovenščina", "sl", "slv", "slv", "slv", "sl", "sl", "🇸🇮"),
    )

    private fun findByCode(code: String?): Language639? {
        val clean = code?.trim()?.lowercase(Locale.ROOT)?.replace("_", "-") ?: return null
        if (clean.isBlank()) return null
        return languages.firstOrNull {
            it.IETF_tag.equals(clean, true) ||
                it.ISO_639_1.equals(clean, true) ||
                it.ISO_639_2_T.equals(clean, true) ||
                it.ISO_639_2_B.equals(clean, true) ||
                it.ISO_639_3.equals(clean, true) ||
                it.openSubtitlesTag.equals(clean, true)
        } ?: languages.firstOrNull {
            val prefix = clean.substringBefore("-")
            it.ISO_639_1.equals(prefix, true)
        }
    }

    fun fromCodeToLangTagIETF(code: String?): String? {
        val clean = code?.trim() ?: return null
        if (clean.isBlank()) return null
        return findByCode(clean)?.IETF_tag
    }

    fun fromLanguageToTagIETF(languageName: String?, halfMatch: Boolean = false): String? {
        val clean = languageName?.trim() ?: return null
        if (clean.isBlank()) return null
        findByCode(clean)?.let { return it.IETF_tag }
        val lower = clean.lowercase(Locale.ROOT)
        val exact = languages.firstOrNull {
            it.languageName.equals(lower, true) || it.nativeName.equals(lower, true)
        }
        if (exact != null) return exact.IETF_tag
        if (halfMatch) {
            return languages.firstOrNull {
                lower.contains(it.languageName.lowercase(Locale.ROOT)) ||
                    it.languageName.lowercase(Locale.ROOT).contains(lower)
            }?.IETF_tag
        }
        return null
    }

    fun fromTagToLanguageName(tag: String?): String? {
        val clean = tag?.trim() ?: return null
        if (clean.isBlank()) return null
        if (clean.equals(AllLanguagesName, true)) return "Universal"
        return localizedLanguageName(clean) ?: findByCode(clean)?.languageName
    }

    fun fromTagToEnglishLanguageName(tag: String?): String? {
        val clean = tag?.trim() ?: return null
        if (clean.isBlank()) return null
        return findByCode(clean)?.languageName ?: localizedLanguageName(clean, "en")
    }

    fun fromCodeToOpenSubtitlesTag(code: String?): String? {
        return findByCode(code)?.openSubtitlesTag
    }

    fun getFlagFromIso(iso: String?): String? {
        val clean = iso?.trim() ?: return null
        if (clean.isBlank()) return null
        if (clean.equals(AllLanguagesName, true)) return "🌐"
        return findByCode(clean)?.flagEmoji?.takeIf { it.isNotBlank() }
    }

    fun getNameNextToFlagEmoji(tag: String?): String? {
        val clean = tag?.trim() ?: return null
        if (clean.isBlank()) return null
        if (clean.equals(AllLanguagesName, true)) return "🌐\u00a0Universal"
        findByCode(clean)?.let { return it.nameNextToFlagEmoji() }
        return fromTagToLanguageName(clean)
    }
}
