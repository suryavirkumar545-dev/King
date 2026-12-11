package com.lagradost.cloudstream3.ui.settings

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.view.isVisible
import androidx.navigation.fragment.findNavController
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.databinding.FragmentCustomWebBrowserBinding
import com.lagradost.cloudstream3.providers.CustomWebsiteManager
import com.lagradost.cloudstream3.providers.UrlValidationResult
import com.lagradost.cloudstream3.ui.BaseFragment
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLandscape
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.UIHelper.fixSystemBarsPadding
import java.util.Locale

/**
 * Hardened in-app WebView browser for user-added custom websites.
 * Strictly enforces http/https navigation, disables local file/content access,
 * and exposes zero JavaScript interfaces.
 */
class CustomWebBrowserFragment : BaseFragment<FragmentCustomWebBrowserBinding>(
    BindingCreator.Inflate(FragmentCustomWebBrowserBinding::inflate)
) {
    private var backCallback: OnBackPressedCallback? = null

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
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            // Strict file/content isolation for untrusted user websites
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
        }

        fun updateNavButtons() {
            val b = this.binding ?: return
            b.browserBackBtn.alpha = if (webView.canGoBack()) 1.0f else 0.35f
            b.browserForwardBtn.alpha = if (webView.canGoForward()) 1.0f else 0.35f
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val targetUri = request?.url ?: return true
                val scheme = targetUri.scheme?.lowercase(Locale.ROOT)
                // Only permit standard http/https navigation inside the sandboxed WebView
                return scheme != "http" && scheme != "https"
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val b = this@CustomWebBrowserFragment.binding ?: return
                if (!url.isNullOrBlank()) b.browserUrl.text = url
                view?.title?.takeIf { it.isNotBlank() }?.let { b.browserTitle.text = it }
                updateNavButtons()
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
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    findNavController().popBackStack()
                }
            }
        }
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backCallback!!)

        updateNavButtons()
        webView.loadUrl(safeStartUrl)
    }

    override fun onDestroyView() {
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

        fun newInstance(title: String, url: String): Bundle = Bundle().apply {
            putString(ARG_TITLE, title)
            putString(ARG_URL, url)
        }
    }
}
