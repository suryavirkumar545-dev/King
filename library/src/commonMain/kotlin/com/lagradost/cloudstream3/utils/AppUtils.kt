@file:Suppress("UNUSED")

package com.lagradost.cloudstream3.utils

import com.fasterxml.jackson.core.type.TypeReference
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.mvvm.logError
import kotlin.reflect.KClass

object AppUtils {
    fun Any.toJson(): String {
        return mapper.writeValueAsString(this)
    }

    fun Any.toJsonLiteral(): String {
        return mapper.writeValueAsString(this)
    }

    fun <T : Any> parseJson(value: String, kClass: KClass<T>): T {
        return mapper.readValue(value, kClass.java)
    }

    inline fun <reified T> parseJson(value: String): T {
        return mapper.readValue(value, object : TypeReference<T>() {})
    }

    inline fun <reified T> tryParseJson(value: String?): T? {
        if (value.isNullOrBlank()) return null
        return try {
            parseJson<T>(value)
        } catch (e: Exception) {
            logError(e)
            null
        }
    }
}
