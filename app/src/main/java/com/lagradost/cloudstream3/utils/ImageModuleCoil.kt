package com.lagradost.cloudstream3.utils

import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Build.VERSION.SDK_INT
import android.util.Log
import android.util.TypedValue
import android.widget.ImageView
import androidx.annotation.DrawableRes
import coil3.EventListener
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.decode.BitmapFactoryDecoder
import coil3.disk.DiskCache
import coil3.dispose
import coil3.load
import coil3.memory.MemoryCache
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.bitmapConfig
import coil3.request.crossfade
import coil3.size.Precision
import coil3.util.DebugLogger
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.network.buildDefaultClient
import com.lagradost.cloudstream3.ui.settings.Globals
import okio.Path.Companion.toOkioPath
import java.io.File
import java.nio.ByteBuffer

object ImageLoader {
    private const val TAG = "CoilImgLoader"
    private val tmdbSizeRegex = Regex("""(/t/p/)(?:w\d+|h\d+)/""", RegexOption.IGNORE_CASE)
    private val imdbResizeRegex = Regex("""\._V1_[^/]*\.(jpg|jpeg|png|webp)$""", RegexOption.IGNORE_CASE)
    private val anilistCoverRegex = Regex("""(/media/[^/]+/cover/)(?:small|medium)/""", RegexOption.IGNORE_CASE)
    private val malThumbRegex = Regex("""t\.(jpg|webp)$""", RegexOption.IGNORE_CASE)

    /**
     * Upgrades known low/medium resolution movie & anime CDN URLs to crisp high/4K quality.
     * On very low-RAM devices (e.g., 1-1.5 GB Fire TV Sticks), caps at 1280px instead of 4K original
     * so software bitmaps do not trigger Fire OS Low Memory Killer (LMK) during video playback.
     * Falls back automatically to the original URL if an upgraded URL fails to load.
     */
    internal fun upgradeTo4kImageUrl(url: String, veryLowRam: Boolean = false): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return trimmed
        val lower = trimmed.lowercase()
        val tmdbTarget = if (veryLowRam) "${'$'}1w1280/" else "${'$'}1original/"
        val imdbTarget = if (veryLowRam) "._V1_FMjpg_UX1280_.${'$'}1" else "._V1_FMjpg_UX2160_.${'$'}1"
        return when {
            lower.contains("image.tmdb.org/t/p/") ->
                trimmed.replace(tmdbSizeRegex, tmdbTarget)

            lower.contains("media-amazon.com/images/m/") ||
                lower.contains("ssl-images-amazon.com/images/m/") ->
                trimmed.replace(imdbResizeRegex, imdbTarget)

            lower.contains("assets.fanart.tv/preview/") ->
                if (veryLowRam) trimmed else trimmed.replace("/preview/", "/fanart/", ignoreCase = true)

            lower.contains("anilist.co/") && anilistCoverRegex.containsMatchIn(trimmed) ->
                trimmed.replace(anilistCoverRegex, "$1large/")

            lower.contains("artworks.thetvdb.com/banners/") && lower.endsWith("_t.jpg") ->
                trimmed.dropLast(6) + ".jpg"

            lower.contains("cdn.myanimelist.net/images/") && malThumbRegex.containsMatchIn(trimmed) ->
                trimmed.replace(malThumbRegex, "l.$1")

            else -> trimmed
        }
    }

    private fun ImageView.isRasterDrawableRes(@DrawableRes resId: Int): Boolean {
        return try {
            val tv = TypedValue()
            resources.getValue(resId, tv, true)
            val name = tv.string?.toString()?.lowercase() ?: return false
            name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".png") || name.endsWith(".webp")
        } catch (_: Throwable) {
            false
        }
    }

    internal fun buildImageLoader(context: PlatformContext): ImageLoader {
        val isBrokenHardware = hasPotentialBrokenHardware()
        val isVeryLowRam = Globals.isVeryLowRamDevice(context)
        val isLowRamOrTv = Globals.isLowRamOrTv(context)
        val isTvDevice = Globals.isTvDevice(context)
        val memCachePercent = when {
            isVeryLowRam -> 0.03
            isLowRamOrTv -> 0.05
            else -> 0.1
        }
        val diskCacheMaxBytes = when {
            isVeryLowRam -> 64L * 1024 * 1024
            isLowRamOrTv -> 128L * 1024 * 1024
            else -> 512L * 1024 * 1024
        }
        return ImageLoader.Builder(context)
            .crossfade(if (isLowRamOrTv) 100 else 200)
            // Use RGB_565 + INEXACT on 1-2 GB Fire TV Sticks to cut poster RAM in half and avoid LMK kills;
            // keep full 32-bit ARGB_8888 + EXACT on phones & higher-RAM devices for ultra-crisp 4K rendering.
            .bitmapConfig(if (isVeryLowRam) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888)
            .precision(if (isVeryLowRam) Precision.INEXACT else Precision.EXACT)
            // On Android TV, hardware bitmaps share limited GPU/CMA surfaces with 1080p/4K MediaCodec decoders
            .allowHardware(SDK_INT >= 28 && !isBrokenHardware && !isTvDevice)
            .diskCachePolicy(CachePolicy.ENABLED)
            .networkCachePolicy(CachePolicy.ENABLED)
            .memoryCache {
                MemoryCache.Builder().maxSizePercent(context, memCachePercent)
                    .strongReferencesEnabled(false)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(context.cacheDir.resolve("cs3_image_cache").toOkioPath())
                    .maxSizeBytes(diskCacheMaxBytes)
                    .maxSizePercent(0.04) // max 4% of storage for disk caching
                    .build()
            }
            /** Pass interceptors with care, unnecessary passing tokens to servers
            or image hosting services causes unauthorized exceptions **/
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { buildDefaultClient(context) }))
                if (isBrokenHardware) {
                    add(BitmapFactoryDecoder.Factory())
                } // sw decoder
            }
            .apply {
                setupCoilLogger()
            }
            .build()
    }

    /** DebugLogger on debug builds which won't slow down release builds & use EventListener for
    Errors on release builds. **/
    internal fun ImageLoader.Builder.setupCoilLogger() {
        if (BuildConfig.DEBUG) {
            logger(DebugLogger())
        } else {
            eventListener(object : EventListener() {
                override fun onError(request: ImageRequest, result: ErrorResult) {
                    super.onError(request, result)
                    Log.e(TAG, "Image load error: ${result.throwable.message ?: result.throwable}")
                    Log.e(TAG, "  URL: ${request.data}")
                    Log.e(TAG, "  allowHardware: ${request.allowHardware}")
                    Log.e(TAG, "  hardware: ${Build.HARDWARE}, board: ${Build.BOARD}")
                }
            })
        }
    }

    /** coil's built in loader attached w/ global synchronized instance **/
    private fun ImageView.loadImageInternal(
        imageData: Any?,
        headers: Map<String, String>? = null,
        builder: ImageRequest.Builder.() -> Unit = {} // for placeholder, error & transformations
    ) {
        // clear image to avoid loading & flickering issue at fast scrolling (~recycler view/lazy column)
        this.dispose()
        if (imageData == null) return
        // Vector/attr XML resources use setImageResource directly; 4K raster drawables load via Coil
        // so Coil decodes off the main thread at exact display resolution without OOM on Fire TV.
        if (imageData is Int) {
            if (!isRasterDrawableRes(imageData)) {
                this.setImageResource(imageData)
                return
            }
            this.load(imageData, SingletonImageLoader.get(context)) {
                builder()
            }
            return
        }

        val rawUrl = imageData as? String
        val veryLowRam = Globals.isVeryLowRamDevice(context)
        val upgradedUrl = rawUrl?.let { upgradeTo4kImageUrl(it, veryLowRam = veryLowRam) }
        val finalData: Any = upgradedUrl ?: imageData
        val hasFallback = rawUrl != null && upgradedUrl != null && upgradedUrl != rawUrl

        val builtHeaders = NetworkHeaders.Builder().also { headerBuilder ->
            headerBuilder["User-Agent"] = USER_AGENT
            headers?.forEach { (key, value) ->
                headerBuilder[key] = value
            }
        }.build()

        // headers can be overridden by extensions.
        this.load(finalData, SingletonImageLoader.get(context)) {
            this.httpHeaders(builtHeaders)
            builder() // if passed
            if (hasFallback) {
                listener(
                    onError = { _, _ ->
                        this@loadImageInternal.load(rawUrl, SingletonImageLoader.get(context)) {
                            this.httpHeaders(builtHeaders)
                            builder()
                        }
                    }
                )
            }
        }
    }

    private fun hasPotentialBrokenHardware(): Boolean {
        val hardware = Build.HARDWARE?.lowercase() ?: ""
        val board = Build.BOARD?.lowercase() ?: ""
        val model = Build.MODEL?.lowercase() ?: ""
        val manufacturer = Build.MANUFACTURER?.lowercase() ?: ""
        val allwinnerPatterns = listOf("sun50iw9", "h713", "allwinner", "sunxi")
        val problematicModels =
            listOf("hy320", "hy300", "a10plus", "magcubic", "sinoy", "android tv box")
        return allwinnerPatterns.any { it in hardware || it in board || it in manufacturer } ||
                problematicModels.any { it in model }
    }

    /** TYPE_SAFE_LOADERS **/
    fun ImageView.loadImage(
        imageData: UiImage?,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = when (imageData) {
        is UiImage.Image -> loadImageInternal(
            imageData = imageData.url,
            headers = imageData.headers,
            builder = builder
        )

        is UiImage.Bitmap -> loadImageInternal(imageData = imageData.bitmap, builder = builder)
        is UiImage.Drawable -> loadImageInternal(imageData = imageData.resId, builder = builder)
        null -> loadImageInternal(null, builder = builder)
    }

    fun ImageView.loadImage(
        imageData: String?,
        headers: Map<String, String>? = null,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, headers = headers, builder = builder)

    fun ImageView.loadImage(
        imageData: Uri?,
        headers: Map<String, String>? = null,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, headers = headers, builder = builder)

    fun ImageView.loadImage(
        imageData: File?,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, builder = builder)

    fun ImageView.loadImage(
        @DrawableRes imageData: Int?,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, builder = builder)

    fun ImageView.loadImage(
        imageData: Drawable?,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, builder = builder)

    fun ImageView.loadImage(
        imageData: Bitmap?,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, builder = builder)

    fun ImageView.loadImage(
        imageData: ByteArray?,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, builder = builder)

    fun ImageView.loadImage(
        imageData: ByteBuffer?,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, builder = builder)
}
