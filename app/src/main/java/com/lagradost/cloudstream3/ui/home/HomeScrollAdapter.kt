package com.lagradost.cloudstream3.ui.home

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isGone
import androidx.core.view.isVisible
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.databinding.HomeScrollViewBinding
import com.lagradost.cloudstream3.databinding.HomeScrollViewTvBinding
import com.lagradost.cloudstream3.ui.BaseDiffCallback
import com.lagradost.cloudstream3.ui.NoStateAdapter
import com.lagradost.cloudstream3.ui.ViewHolderState
import com.lagradost.cloudstream3.ui.result.ResultFragment.bindLogo
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.AppContextUtils.html
import com.lagradost.cloudstream3.utils.ImageLoader.loadImage

class HomeScrollAdapter(
    val callback: ((View, Int, LoadResponse) -> Unit)
) : NoStateAdapter<LoadResponse>(diffCallback = BaseDiffCallback(itemSame = { a, b ->
    a.uniqueUrl == b.uniqueUrl && a.name == b.name
})) {
    var hasMoreItems: Boolean = false

    override fun onCreateContent(parent: ViewGroup): ViewHolderState<Any> {
        val inflater = LayoutInflater.from(parent.context)
        val binding = if (isLayout(TV or EMULATOR)) {
            HomeScrollViewTvBinding.inflate(inflater, parent, false)
        } else {
            HomeScrollViewBinding.inflate(inflater, parent, false)
        }

        return ViewHolderState(binding)
    }

    override fun onClearView(holder: ViewHolderState<Any>) {
        when (val binding = holder.view) {
            is HomeScrollViewBinding -> {
                clearImage(binding.homeScrollPreview)
            }

            is HomeScrollViewTvBinding -> {
                clearImage(binding.homeScrollPreview)
            }
        }
    }

    override fun onBindContent(
        holder: ViewHolderState<Any>,
        item: LoadResponse,
        position: Int,
    ) {
        val binding = holder.view

        val posterUrl = item.backgroundPosterUrl ?: item.posterUrl

        when (binding) {
            is HomeScrollViewBinding -> {
                binding.homeScrollPreview.loadImage(posterUrl, item.posterHeaders)
                binding.homeScrollPreview.setOnClickListener { view ->
                    callback.invoke(view ?: return@setOnClickListener, position, item)
                }

                val ctx = binding.root.context
                val typeLabel = item.type.name.replace(Regex("([a-z])([A-Z])"), "$1 $2").uppercase()
                binding.homeScrollPreviewBadge.text =
                    ctx.getString(R.string.home_hero_featured_badge, typeLabel)

                binding.homeScrollPreviewTitle.text = item.name.html()

                val metaParts = buildList {
                    item.score?.toStringNull(0.1, 10, 1, false)?.let { add("★ $it") }
                    item.year?.takeIf { it > 1880 }?.let { add(it.toString()) }
                    item.duration?.takeIf { it > 0 }?.let { mins ->
                        val hrs = mins / 60
                        val rem = mins % 60
                        add(if (hrs > 0) "${hrs}h ${rem}m" else "${mins}m")
                    }
                    if (item.apiName.isNotBlank()) add(item.apiName)
                }
                binding.homeScrollPreviewMeta.apply {
                    isVisible = metaParts.isNotEmpty()
                    text = metaParts.joinToString("  •  ")
                }

                val cleanTags = item.tags?.map { it.trim() }?.filter { it.isNotEmpty() }?.take(4).orEmpty()
                binding.homeScrollPreviewTags.apply {
                    text = cleanTags.joinToString("  •  ")
                    isGone = cleanTags.isEmpty()
                    maxLines = 1
                }

                val plotText = item.plot?.trim()?.takeIf { it.isNotEmpty() }
                binding.homeScrollPreviewPlot.apply {
                    isVisible = plotText != null
                    text = plotText?.html() ?: ""
                }

                bindLogo(
                    url = item.logoUrl,
                    headers = item.posterHeaders,
                    titleView = binding.homeScrollPreviewTitle,
                    logoView = binding.homePreviewLogo
                )
            }

            is HomeScrollViewTvBinding -> {
                binding.homeScrollPreview.isFocusable = false
                binding.homeScrollPreview.setOnClickListener { view ->
                    callback.invoke(view ?: return@setOnClickListener, position, item)
                }
                binding.homeScrollPreview.loadImage(posterUrl, item.posterHeaders)
            }
        }
    }
}
