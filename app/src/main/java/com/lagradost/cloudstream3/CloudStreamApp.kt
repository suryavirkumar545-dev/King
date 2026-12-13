package com.lagradost.cloudstream3

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import com.lagradost.api.setContext
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.mvvm.safeAsync
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.ui.clear
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.AppContextUtils.openBrowser
import com.lagradost.cloudstream3.utils.AppDebug
import com.lagradost.cloudstream3.utils.Coroutines.runOnMainThread
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.DataStore.getKeys
import com.lagradost.cloudstream3.utils.DataStore.removeKey
import com.lagradost.cloudstream3.utils.DataStore.removeKeys
import com.lagradost.cloudstream3.utils.DataStore.setKey
import com.lagradost.cloudstream3.utils.ImageLoader.buildImageLoader
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileNotFoundException
import java.io.PrintStream
import java.lang.ref.WeakReference
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.system.exitProcess

class ExceptionHandler(
    val errorFile: File,
    val onError: (() -> Unit)
) : Thread.UncaughtExceptionHandler {

    override fun uncaughtException(thread: Thread, error: Throwable) {
        val isMainThread = thread === android.os.Looper.getMainLooper().thread
        // Non-fatal background thread exceptions (e.g. from extensions/network workers) should not kill active TV playback
        if (!isMainThread && error !is Error) {
            android.util.Log.e("ExceptionHandler", "Suppressed non-fatal background crash on ${thread.name}", error)
            try {
                val bgFile = File(errorFile.parentFile, "last_bg_error")
                PrintStream(bgFile).use { ps ->
                    ps.println("Background exception on thread ${thread.name}")
                    error.printStackTrace(ps)
                }
            } catch (_: Throwable) {
            }
            return
        }

        try {
            val threadId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                thread.threadId()
            } else {
                @Suppress("DEPRECATION")
                thread.id
            }

            PrintStream(errorFile).use { ps ->
                ps.println("Currently loading extension: ${PluginManager.currentlyLoading ?: "none"}")
                ps.println("Fatal exception on thread ${thread.name} ($threadId)")
                error.printStackTrace(ps)
            }
        } catch (_: Throwable) {
        }
        try {
            onError()
        } catch (_: Throwable) {
        }
        exitProcess(1)
    }
}

class CloudStreamApp : Application(), SingletonImageLoader.Factory {

    override fun onCreate() {
        super.onCreate()
        // If we want to initialize Coil as early as possible, maybe when
        // loading an image or GIF in a splash screen activity.
        // buildImageLoader(applicationContext)

        ExceptionHandler(filesDir.resolve("last_error")) {
            val ctx = context ?: this
            safe { com.lagradost.cloudstream3.services.PlayerKeepAliveService.stop(ctx) }
            val intent = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
            val component = intent?.component ?: return@ExceptionHandler
            startActivity(Intent.makeRestartActivityTask(component))
        }.also {
            exceptionHandler = it
            Thread.setDefaultUncaughtExceptionHandler(it)
        }

        AppDebug.isDebug = BuildConfig.DEBUG
    }

    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base)
        context = base
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        if (level >= TRIM_MEMORY_RUNNING_MODERATE) {
            trimRuntimeCaches(
                context = applicationContext,
                clearLinkCache = level >= TRIM_MEMORY_RUNNING_CRITICAL
            )
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        trimRuntimeCaches(context = applicationContext, clearLinkCache = true)
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        // Coil module will be initialized globally when first loadImage() is invoked.
        return buildImageLoader(applicationContext)
    }

    companion object {
        var exceptionHandler: ExceptionHandler? = null

        /**
         * Proactively releases non-essential in-memory UI caches (Coil bitmaps, RecyclerView
         * recycled ViewHolder pools, and optionally scraped link caches) to prevent Fire OS /
         * Android TV low-memory killer (lmkd) from terminating active video playback.
         */
        fun trimRuntimeCaches(
            context: Context?,
            clearLinkCache: Boolean = false,
            keepLinkCacheKey: Pair<String, Int>? = null
        ) {
            val appCtx = context?.applicationContext
            if (appCtx != null) {
                safe { SingletonImageLoader.get(appCtx).memoryCache?.clear() }
            }
            safe { com.lagradost.cloudstream3.utils.downloader.DownloadUtils.clearBitmapCache() }
            safe { com.lagradost.cloudstream3.ui.home.HomeChildItemAdapter.sharedPool.clear() }
            safe { com.lagradost.cloudstream3.ui.home.ParentItemAdapter.sharedPool.clear() }
            safe { com.lagradost.cloudstream3.ui.search.SearchAdapter.sharedPool.clear() }
            safe { com.lagradost.cloudstream3.ui.result.EpisodeAdapter.sharedPool.clear() }
            safe { com.lagradost.cloudstream3.ui.result.ActorAdaptor.sharedPool.clear() }
            safe { com.lagradost.cloudstream3.ui.result.ImageAdapter.sharedPool.clear() }
            safe { com.lagradost.cloudstream3.ui.settings.extensions.PluginAdapter.sharedPool.clear() }
            if (clearLinkCache) {
                safe {
                    synchronized(com.lagradost.cloudstream3.ui.player.RepoLinkGenerator.cache) {
                        if (keepLinkCacheKey != null) {
                            val kept = com.lagradost.cloudstream3.ui.player.RepoLinkGenerator.cache[keepLinkCacheKey]
                            com.lagradost.cloudstream3.ui.player.RepoLinkGenerator.cache.clear()
                            if (kept != null) {
                                com.lagradost.cloudstream3.ui.player.RepoLinkGenerator.cache[keepLinkCacheKey] = kept
                            }
                        } else {
                            com.lagradost.cloudstream3.ui.player.RepoLinkGenerator.cache.clear()
                        }
                    }
                }
            }
        }

        /** Use to get Activity from Context. */
        tailrec fun Context.getActivity(): Activity? {
            return when (this) {
                is Activity -> this
                is ContextWrapper -> baseContext.getActivity()
                else -> null
            }
        }

        private var _context: WeakReference<Context>? = null
        var context
            get() = _context?.get()
            private set(value) {
                _context = WeakReference(value)
                setContext(value)
            }

        fun <T : Any> getKeyClass(path: String, valueType: Class<T>): T? {
            return context?.getKey(path, valueType)
        }

        fun <T : Any> setKeyClass(path: String, value: T) {
            context?.setKey(path, value)
        }

        fun removeKeys(folder: String): Int? {
            return context?.removeKeys(folder)
        }

        fun <T> setKey(path: String, value: T) {
            context?.setKey(path, value)
        }

        fun <T> setKey(folder: String, path: String, value: T) {
            context?.setKey(folder, path, value)
        }

        inline fun <reified T : Any> getKey(path: String, defVal: T?): T? {
            return context?.getKey(path, defVal)
        }

        inline fun <reified T : Any> getKey(path: String): T? {
            return context?.getKey(path)
        }

        inline fun <reified T : Any> getKey(folder: String, path: String): T? {
            return context?.getKey(folder, path)
        }

        inline fun <reified T : Any> getKey(folder: String, path: String, defVal: T?): T? {
            return context?.getKey(folder, path, defVal)
        }

        fun getKeys(folder: String): List<String>? {
            return context?.getKeys(folder)
        }

        fun removeKey(folder: String, path: String) {
            context?.removeKey(folder, path)
        }

        fun removeKey(path: String) {
            context?.removeKey(path)
        }

        /** If fallbackWebView is true and a fragment is supplied then it will open a WebView with the URL if the browser fails. */
        fun openBrowser(url: String, fallbackWebView: Boolean = false, fragment: Fragment? = null) {
            context?.openBrowser(url, fallbackWebView, fragment)
        }

        /** Will fall back to WebView if in TV or emulator layout. */
        fun openBrowser(url: String, activity: FragmentActivity?) {
            openBrowser(
                url,
                isLayout(TV or EMULATOR),
                activity?.supportFragmentManager?.fragments?.lastOrNull()
            )
        }
    }
}
