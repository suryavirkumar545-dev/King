package com.lagradost.cloudstream3.ui.settings

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Environment
import android.view.View
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.navigation.fragment.findNavController
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.databinding.FragmentCustomWebBrowserBinding
import com.lagradost.cloudstream3.providers.CustomWebLinkResolver
import com.lagradost.cloudstream3.providers.CustomWebScraperHelper
import com.lagradost.cloudstream3.providers.CustomWebsiteManager
import com.lagradost.cloudstream3.providers.UrlValidationResult
import com.lagradost.cloudstream3.ui.BaseFragment
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.NoVideoGenerator
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLandscape
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.UIHelper.fixSystemBarsPadding
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.util.Collections
import java.util.Locale

/**
 * Smart ad-blocked in-app WebView browser & live Video Stream Sniffer for user-added custom websites.
 * Supports fullscreen HTML5 video playback, catches playable/downloadable video streams in real time
 * (via network intercept, JS DOM/fetch/XHR hooks, and DownloadListener), and launches captured streams
 * directly into the native MOVIE ADDA ExoPlayer or downloads them with exact Referer/Cookie headers.
 */
class CustomWebBrowserFragment : BaseFragment<FragmentCustomWebBrowserBinding>(
    BindingCreator.Inflate(FragmentCustomWebBrowserBinding::inflate)
) {
    private data class SniffedStream(
        val url: String,
        val title: String,
        val referer: String,
        val headers: Map<String, String>,
        val label: String
    )

    private class DirectHeadersLinkGenerator(
        private val stream: SniffedStream
    ) : NoVideoGenerator(stream.url.hashCode()) {
        override suspend fun generateLinks(
            clearCache: Boolean,
            sourceTypes: Set<ExtractorLinkType>,
            callback: (Pair<ExtractorLink?, ExtractorUri?>) -> Unit,
            subtitleCallback: (SubtitleData) -> Unit,
            offset: Int,
            isCasting: Boolean
        ): Boolean {
            val lower = stream.url.lowercase(Locale.ROOT)
            val linkType = when {
                lower.contains(".m3u8") || lower.contains("m3u8") || lower.contains("master.txt") || lower.contains("/hls/") ->
                    ExtractorLinkType.M3U8
                lower.contains(".mpd") -> ExtractorLinkType.DASH
                lower.contains(".mp4") || lower.contains(".mkv") || lower.contains(".webm") ||
                    lower.contains("googleusercontent.com") || lower.contains("/api/file/") ||
                    lower.contains("videoplayback") -> ExtractorLinkType.VIDEO
                else -> INFER_TYPE
            }
            val link = newExtractorLink(
                source = stream.title,
                name = "${stream.title} (${stream.label})",
                url = stream.url,
                type = linkType
            ) {
                this.referer = stream.referer
                this.headers = stream.headers
                this.quality = CustomWebScraperHelper.inferQualityInt(stream.label, stream.url)
            }
            callback(link to null)
            return true
        }
    }

    private var backCallback: OnBackPressedCallback? = null
    private var customFullscreenView: View? = null
    private var customFullscreenCallback: WebChromeClient.CustomViewCallback? = null
    private val capturedStreams = Collections.synchronizedList(ArrayList<SniffedStream>())
    private val capturedUrls = Collections.synchronizedSet(HashSet<String>())
    private var mediaTitle: String = ""

    override fun fixLayout(view: View) {
        fixSystemBarsPadding(
            view,
            padBottom = isLandscape(),
            padLeft = isLayout(TV or EMULATOR)
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onBindingCreated(binding: FragmentCustomWebBrowserBinding) {
        val rawTitle = arguments?.getString(ARG_TITLE).orEmpty().ifBlank { getString(R.string.custom_websites_title) }
        val rawUrl = arguments?.getString(ARG_URL).orEmpty()
        val showHint = arguments?.getBoolean(ARG_AUTO_HINT, false) ?: false
        mediaTitle = rawTitle

        val validated = CustomWebsiteManager.validateWebsiteUrl(rawUrl, blockPrivateNetwork = false)
        val safeStartUrl = when (validated) {
            is UrlValidationResult.Valid -> validated.normalizedUrl
            is UrlValidationResult.Invalid -> {
                showToast(validated.reason, Toast.LENGTH_SHORT)
                findNavController().popBackStack()
                return
            }
        }

        binding.browserTitle.text = rawTitle
        binding.browserUrl.text = safeStartUrl
        binding.browserHintBanner.isVisible = showHint

        val webView = binding.customWebView
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            userAgentString = USER_AGENT
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            setSupportMultipleWindows(false)
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        fun updateNavButtons() {
            val b = this.binding ?: return
            b.browserBackBtn.alpha = if (webView.canGoBack()) 1.0f else 0.35f
            b.browserForwardBtn.alpha = if (webView.canGoForward()) 1.0f else 0.35f
        }

        fun recordCapturedStream(url: String, referer: String, rawHeaders: Map<String, String>) {
            val clean = url.trim()
            if (!clean.startsWith("http://", true) && !clean.startsWith("https://", true)) return
            val lower = clean.lowercase(Locale.ROOT)
            if (lower.endsWith(".jpg") || lower.endsWith(".png") || lower.endsWith(".webp") ||
                lower.endsWith(".gif") || lower.endsWith(".css") || lower.endsWith(".js") ||
                CustomWebLinkResolver.AD_DOMAIN_HINTS.any { lower.contains(it) }
            ) return
            if (!capturedUrls.add(clean)) return

            val headers = LinkedHashMap<String, String>().apply {
                put("User-Agent", USER_AGENT)
                rawHeaders.forEach { (k, v) ->
                    if (!k.equals("Host", true) && !k.equals("Content-Length", true) && !k.equals("Range", true)) {
                        put(k, v)
                    }
                }
                val cookie = runCatching { CookieManager.getInstance().getCookie(clean) }.getOrNull()
                if (!cookie.isNullOrBlank()) put("Cookie", cookie)
            }

            val label = when {
                lower.contains(".m3u8") || lower.contains("m3u8") || lower.contains("/hls/") -> "HLS Stream"
                lower.contains(".mkv") -> "MKV Video"
                lower.contains(".mp4") -> "MP4 Video"
                lower.contains(".mpd") -> "DASH Stream"
                lower.contains("pixeldrain") -> "Pixeldrain Direct"
                else -> "Direct Video"
            }

            val item = SniffedStream(
                url = clean,
                title = mediaTitle.ifBlank { binding.browserTitle.text?.toString().orEmpty() }.ifBlank { "Video" },
                referer = referer.ifBlank { safeStartUrl },
                headers = headers,
                label = label
            )
            capturedStreams.add(0, item)

            activity?.runOnUiThread {
                val b = this@CustomWebBrowserFragment.binding ?: return@runOnUiThread
                val count = capturedStreams.size
                b.browserStreamBar.isVisible = true
                b.browserHintBanner.isVisible = false
                b.browserStreamStatus.text = getString(
                    R.string.custom_web_stream_found_fmt,
                    count,
                    item.label
                )
                b.browserStreamListBtn.isVisible = count > 1
            }
        }

        val domProbeJs = """
            (function() {
                try {
                    if (typeof nextHref === 'string' && nextHref.length > 4 && !window.__csAutoStepped) {
                        window.__csAutoStepped = true;
                        window.location.href = nextHref;
                        return '';
                    }
                    var v = document.querySelector('video[src], video source[src], source[src]');
                    if (v) {
                        var s = v.currentSrc || v.src || v.getAttribute('src');
                        if (s && s.indexOf('http') === 0) return s;
                    }
                } catch(e) {}
                return '';
            })();
        """.trimIndent()

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val targetUri = request?.url ?: return true
                val scheme = targetUri.scheme?.lowercase(Locale.ROOT)
                if (scheme != "http" && scheme != "https") return true
                val targetStr = targetUri.toString().lowercase(Locale.ROOT)
                // Block known ad/popup hijacks
                if (CustomWebLinkResolver.AD_DOMAIN_HINTS.any { targetStr.contains(it) }) return true
                // If clicking a direct media link, capture it immediately instead of leaving page
                if (CustomWebScraperHelper.DIRECT_STREAM_EXT_REGEX.containsMatchIn(targetStr)) {
                    recordCapturedStream(targetUri.toString(), view?.url ?: safeStartUrl, emptyMap())
                    return true
                }
                return false
            }

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                val reqUrl = request.url?.toString().orEmpty()
                val lower = reqUrl.lowercase(Locale.ROOT)
                if (CustomWebLinkResolver.AD_DOMAIN_HINTS.any { lower.contains(it) }) {
                    return WebResourceResponse("text/plain", "utf-8", null)
                }
                if (CustomWebScraperHelper.SNIFFER_MEDIA_REGEX.containsMatchIn(lower)) {
                    val hdrs = request.requestHeaders ?: emptyMap()
                    val ref = hdrs["Referer"] ?: hdrs["referer"] ?: safeStartUrl
                    recordCapturedStream(reqUrl, ref, hdrs)
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val b = this@CustomWebBrowserFragment.binding ?: return
                if (!url.isNullOrBlank()) b.browserUrl.text = url
                view?.title?.takeIf { it.isNotBlank() }?.let { b.browserTitle.text = it }
                updateNavButtons()

                view?.evaluateJavascript(domProbeJs) { raw ->
                    val cleaned = raw?.trim()?.trim('"')?.replace("\\/", "/").orEmpty()
                    if (cleaned.startsWith("http://", true) || cleaned.startsWith("https://", true)) {
                        recordCapturedStream(cleaned, url ?: safeStartUrl, emptyMap())
                    }
                }
            }

            @SuppressLint("WebViewClientOnReceivedSslError")
            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                handler?.proceed()
            }
        }

        // Catch any direct file download triggered inside the website (e.g. "Download 720p/1080p")
        webView.setDownloadListener { dlUrl, userAgent, _, _, _ ->
            if (!dlUrl.isNullOrBlank()) {
                val ref = webView.url ?: safeStartUrl
                recordCapturedStream(dlUrl, ref, mapOf("User-Agent" to (userAgent ?: USER_AGENT)))
                showToast(R.string.custom_web_download_captured_toast, Toast.LENGTH_SHORT)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                val b = this@CustomWebBrowserFragment.binding ?: return
                b.browserProgress.isVisible = newProgress in 1..99
                b.browserProgress.progress = newProgress
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                val b = this@CustomWebBrowserFragment.binding ?: return
                if (!title.isNullOrBlank()) b.browserTitle.text = title
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                val b = this@CustomWebBrowserFragment.binding ?: return
                if (customFullscreenView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customFullscreenView = view
                customFullscreenCallback = callback
                b.browserMainContainer.isVisible = false
                b.browserFullscreenContainer.isVisible = true
                b.browserFullscreenContainer.removeAllViews()
                if (view != null) b.browserFullscreenContainer.addView(view)
                activity?.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }

            override fun onHideCustomView() {
                exitFullscreenVideo()
            }
        }

        binding.browserPlayNativeBtn.setOnClickListener {
            val latest = capturedStreams.firstOrNull() ?: return@setOnClickListener
            launchInNativePlayer(latest)
        }

        binding.browserDownloadBtn.setOnClickListener {
            val latest = capturedStreams.firstOrNull() ?: return@setOnClickListener
            startDirectDownload(latest)
        }

        binding.browserStreamListBtn.setOnClickListener {
            showCapturedStreamsPicker()
        }

        binding.browserCloseBtn.setOnClickListener {
            findNavController().popBackStack()
        }
        binding.browserBackBtn.setOnClickListener {
            if (webView.canGoBack()) webView.goBack()
        }
        binding.browserForwardBtn.setOnClickListener {
            if (webView.canGoForward()) webView.goForward()
        }
        binding.browserReloadBtn.setOnClickListener {
            webView.reload()
        }
        binding.browserExternalBtn.setOnClickListener {
            val currentUrl = webView.url ?: safeStartUrl
            if (CustomWebsiteManager.validateWebsiteUrl(currentUrl, blockPrivateNetwork = false) is UrlValidationResult.Valid) {
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(currentUrl)))
                }.onFailure {
                    showToast(R.string.app_not_found_error, Toast.LENGTH_SHORT)
                }
            }
        }

        backCallback = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    customFullscreenView != null -> exitFullscreenVideo()
                    webView.canGoBack() -> webView.goBack()
                    else -> {
                        isEnabled = false
                        findNavController().popBackStack()
                    }
                }
            }
        }
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backCallback!!)

        updateNavButtons()
        webView.loadUrl(safeStartUrl)
    }

    private fun exitFullscreenVideo() {
        val b = binding ?: return
        b.browserFullscreenContainer.removeAllViews()
        b.browserFullscreenContainer.isVisible = false
        b.browserMainContainer.isVisible = true
        customFullscreenCallback?.onCustomViewHidden()
        customFullscreenView = null
        customFullscreenCallback = null
        activity?.window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun launchInNativePlayer(stream: SniffedStream) {
        val act = activity ?: return
        act.navigate(
            R.id.global_to_navigation_player,
            GeneratorPlayer.newInstance(
                DirectHeadersLinkGenerator(stream),
                0
            )
        )
    }

    private fun startDirectDownload(stream: SniffedStream) {
        val ctx = context ?: return
        val lower = stream.url.lowercase(Locale.ROOT)
        if (lower.contains(".m3u8") || lower.contains(".mpd")) {
            showToast(R.string.custom_web_hls_play_tip, Toast.LENGTH_LONG)
            launchInNativePlayer(stream)
            return
        }
        runCatching {
            val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val safeTitle = stream.title.replace(Regex("""[^A-Za-z0-9._ -]"""), "_").take(60).ifBlank { "movie" }
            val guessedExt = when {
                lower.contains(".mkv") -> ".mkv"
                lower.contains(".webm") -> ".webm"
                else -> ".mp4"
            }
            val fileName = URLUtil.guessFileName(stream.url, null, "video/mp4")
                .takeIf { it.endsWith(".mp4", true) || it.endsWith(".mkv", true) || it.endsWith(".webm", true) }
                ?: "$safeTitle$guessedExt"

            val req = DownloadManager.Request(Uri.parse(stream.url)).apply {
                setTitle(stream.title)
                setDescription(stream.label)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "MOVIE ADDA/$fileName")
                addRequestHeader("Referer", stream.referer)
                addRequestHeader("User-Agent", stream.headers["User-Agent"] ?: USER_AGENT)
                stream.headers["Cookie"]?.takeIf { it.isNotBlank() }?.let {
                    addRequestHeader("Cookie", it)
                }
            }
            dm.enqueue(req)
            showToast(getString(R.string.custom_web_download_started_fmt, fileName), Toast.LENGTH_SHORT)
        }.onFailure {
            showToast(R.string.error_invalid_url, Toast.LENGTH_SHORT)
        }
    }

    private fun showCapturedStreamsPicker() {
        val ctx = context ?: return
        val snapshot = synchronized(capturedStreams) { capturedStreams.toList() }
        if (snapshot.isEmpty()) return
        val labels = snapshot.mapIndexed { idx, s ->
            "${idx + 1}. ${s.label} — ${s.url.substringAfter("://").take(42)}"
        }.toTypedArray()

        AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
            .setTitle(R.string.custom_web_all_streams)
            .setItems(labels) { _, which ->
                val chosen = snapshot.getOrNull(which) ?: return@setItems
                AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
                    .setTitle(chosen.label)
                    .setMessage(chosen.url)
                    .setPositiveButton(R.string.custom_web_play_in_player) { _, _ ->
                        launchInNativePlayer(chosen)
                    }
                    .setNeutralButton(R.string.download) { _, _ ->
                        startDirectDownload(chosen)
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    override fun onDestroyView() {
        exitFullscreenVideo()
        binding?.customWebView?.apply {
            stopLoading()
            destroy()
        }
        backCallback = null
        super.onDestroyView()
    }

    companion object {
        private const val ARG_TITLE = "custom_browser_title"
        private const val ARG_URL = "custom_browser_url"
        private const val ARG_AUTO_HINT = "custom_browser_auto_hint"

        fun newInstance(title: String, url: String, autoHint: Boolean = false): Bundle = Bundle().apply {
            putString(ARG_TITLE, title)
            putString(ARG_URL, url)
            putBoolean(ARG_AUTO_HINT, autoHint)
        }
    }
}
