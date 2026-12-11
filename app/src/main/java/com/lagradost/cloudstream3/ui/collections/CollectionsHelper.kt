package com.lagradost.cloudstream3.ui.collections

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
data class CollectionItem(
    @JsonProperty("id") @SerialName("id") val id: Int? = null,
    @JsonProperty("name") @SerialName("name") val name: String = "",
    @JsonProperty("url") @SerialName("url") val url: String = "",
    @JsonProperty("apiName") @SerialName("apiName") val apiName: String = "",
    @JsonProperty("posterUrl") @SerialName("posterUrl") val posterUrl: String? = null,
    @JsonProperty("typeName") @SerialName("typeName") val typeName: String? = null,
) {
    fun toSearchResponse(): SearchResponse {
        val tvType = TvType.entries.firstOrNull { it.name == typeName } ?: TvType.Movie
        return object : SearchResponse {
            override val name: String = this@CollectionItem.name
            override val url: String = this@CollectionItem.url
            override val apiName: String = this@CollectionItem.apiName
            override var type: TvType? = tvType
            override var posterUrl: String? = this@CollectionItem.posterUrl
            override var posterHeaders: Map<String, String>? = null
            override var id: Int? = this@CollectionItem.id
            override var quality: SearchQuality? = null
            override var score: Score? = null
        }
    }
}

@Serializable
data class UserCollection(
    @JsonProperty("id") @SerialName("id") val id: String = UUID.randomUUID().toString(),
    @JsonProperty("name") @SerialName("name") val name: String = "",
    @JsonProperty("description") @SerialName("description") val description: String = "",
    @JsonProperty("badge") @SerialName("badge") val badge: String = "🎬",
    @JsonProperty("items") @SerialName("items") val items: List<CollectionItem> = emptyList(),
    @JsonProperty("createdAt") @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
)

object CollectionsHelper {
    val availableBadges = listOf("🎬", "🍿", "🔥", "⭐", "🌙", "🎭", "🎌", "❤️")

    private val storageKey: String
        get() = "${DataStoreHelper.currentAccount}/user_custom_collections"

    fun getCollections(): List<UserCollection> {
        return getKey<Array<UserCollection>>(storageKey)?.toList() ?: emptyList()
    }

    private fun saveCollections(collections: List<UserCollection>) {
        setKey(storageKey, collections.toTypedArray())
    }

    fun createCollection(name: String, description: String, badge: String): UserCollection {
        val created = UserCollection(
            id = UUID.randomUUID().toString(),
            name = name.trim(),
            description = description.trim(),
            badge = badge.ifBlank { "🎬" },
            items = emptyList(),
            createdAt = System.currentTimeMillis(),
        )
        val updated = listOf(created) + getCollections()
        saveCollections(updated)
        return created
    }

    fun updateCollection(collectionId: String, name: String, description: String, badge: String) {
        val updated = getCollections().map { col ->
            if (col.id == collectionId) {
                col.copy(
                    name = name.trim(),
                    description = description.trim(),
                    badge = badge.ifBlank { col.badge },
                )
            } else col
        }
        saveCollections(updated)
    }

    fun deleteCollection(collectionId: String) {
        saveCollections(getCollections().filterNot { it.id == collectionId })
    }

    fun setCollectionItems(collectionId: String, items: List<CollectionItem>) {
        val updated = getCollections().map { col ->
            if (col.id == collectionId) col.copy(items = items) else col
        }
        saveCollections(updated)
    }

    fun removeItemFromCollection(collectionId: String, itemUrl: String) {
        val updated = getCollections().map { col ->
            if (col.id == collectionId) {
                col.copy(items = col.items.filterNot { it.url == itemUrl })
            } else col
        }
        saveCollections(updated)
    }

    fun getAllLibraryCandidateItems(): List<CollectionItem> {
        val map = linkedMapOf<String, CollectionItem>()
        fun addAll(source: List<DataStoreHelper.LibrarySearchResponse>) {
            for (item in source) {
                if (item.url.isBlank() || item.name.isBlank()) continue
                map.putIfAbsent(
                    item.url,
                    CollectionItem(
                        id = item.id,
                        name = item.name,
                        url = item.url,
                        apiName = item.apiName,
                        posterUrl = item.posterUrl,
                        typeName = item.type?.name,
                    )
                )
            }
        }
        addAll(DataStoreHelper.getAllBookmarkedData())
        addAll(DataStoreHelper.getAllFavorites())
        addAll(DataStoreHelper.getAllSubscriptions())
        return map.values.sortedBy { it.name.lowercase() }
    }
}
