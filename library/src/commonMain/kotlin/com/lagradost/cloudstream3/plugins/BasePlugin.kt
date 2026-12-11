@file:Suppress("UNUSED")

package com.lagradost.cloudstream3.plugins

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.api.Log
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.extractorApis
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

const val PLUGIN_TAG = "PluginInstance"

@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class CloudstreamPlugin

abstract class BasePlugin {
    var filename: String? = null

    @Throws(Throwable::class)
    open fun load() {
    }

    @Throws(Throwable::class)
    open fun beforeUnload() {
    }

    fun registerMainAPI(api: MainAPI) {
        api.sourcePlugin = this.filename
        Log.i(PLUGIN_TAG, "Adding ${api.name} (${api.mainUrl}) MainAPI")
        APIHolder.allProviders.add(api)
    }

    fun registerExtractorAPI(api: ExtractorApi) {
        api.sourcePlugin = this.filename
        Log.i(PLUGIN_TAG, "Adding ${api.name} (${api.mainUrl}) ExtractorApi")
        extractorApis.add(api)
    }

    @Serializable
    data class Manifest(
        @JsonProperty("name") @SerialName("name") val name: String? = null,
        @JsonProperty("pluginClassName") @SerialName("pluginClassName") val pluginClassName: String = "",
        @JsonProperty("version") @SerialName("version") val version: Int? = null,
        @JsonProperty("requiresResources") @SerialName("requiresResources") val requiresResources: Boolean = false,
    )
}
