@file:Suppress("UNUSED")

package com.lagradost.cloudstream3.utils.serializers

import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Serializer that strips null and empty collection/object fields when encoding JSON.
 */
open class NonEmptySerializer<T>(
    private val delegate: KSerializer<T>
) : KSerializer<T> {
    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun deserialize(decoder: Decoder): T = delegate.deserialize(decoder)

    override fun serialize(encoder: Encoder, value: T) {
        if (encoder is JsonEncoder) {
            val element = encoder.json.encodeToJsonElement(delegate, value)
            encoder.encodeJsonElement(pruneEmpty(element))
        } else {
            delegate.serialize(encoder, value)
        }
    }

    private fun pruneEmpty(element: JsonElement): JsonElement {
        return when (element) {
            is JsonObject -> {
                val filtered = buildMap {
                    for ((k, v) in element) {
                        val cleaned = pruneEmpty(v)
                        val isEmpty = cleaned is JsonNull ||
                            (cleaned is JsonArray && cleaned.isEmpty()) ||
                            (cleaned is JsonObject && cleaned.isEmpty()) ||
                            (cleaned is JsonPrimitive && cleaned.isString && cleaned.content.isEmpty())
                        if (!isEmpty) put(k, cleaned)
                    }
                }
                JsonObject(filtered)
            }
            is JsonArray -> JsonArray(element.map { pruneEmpty(it) })
            else -> element
        }
    }
}

/**
 * Serializer that strips specified legacy/write-only fields from serialized JSON output
 * while delegating deserialization normally.
 */
open class WriteOnlySerializer<T>(
    private val delegate: KSerializer<T>,
    private val excludedFields: Set<String> = emptySet()
) : KSerializer<T> {
    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun deserialize(decoder: Decoder): T {
        if (decoder is JsonDecoder && excludedFields.isNotEmpty()) {
            val element = decoder.decodeJsonElement()
            if (element is JsonObject) {
                val filtered = JsonObject(element.filterKeys { it !in excludedFields })
                return decoder.json.decodeFromJsonElement(delegate, filtered)
            }
            return decoder.json.decodeFromJsonElement(delegate, element)
        }
        return delegate.deserialize(decoder)
    }

    override fun serialize(encoder: Encoder, value: T) {
        if (encoder is JsonEncoder && excludedFields.isNotEmpty()) {
            val element = encoder.json.encodeToJsonElement(delegate, value)
            if (element is JsonObject) {
                encoder.encodeJsonElement(JsonObject(element.filterKeys { it !in excludedFields }))
                return
            }
        }
        delegate.serialize(encoder, value)
    }
}
