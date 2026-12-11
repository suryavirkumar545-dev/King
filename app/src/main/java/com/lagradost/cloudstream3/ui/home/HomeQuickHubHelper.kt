package com.lagradost.cloudstream3.ui.home

import android.content.ClipboardManager
import android.content.Context
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.FragmentActivity
import com.google.android.material.button.MaterialButton
import com.lagradost.cloudstream3.APIHolder.apis
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getActivity
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.player.BasicLink
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.LinkGenerator
import com.lagradost.cloudstream3.utils.AppContextUtils.loadResult
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream3.utils.UIHelper.toPx
import java.net.URI

/**
 * Provides high-utility Home Quick Hub features for MOVIE ADDA:
 * - Direct Stream URL Player with Clipboard auto-detect & Recent Played History
 * - Mood & Vibe Picker ("What to Watch?") that matches real built-in/custom sources or picks a surprise title
 */
object HomeQuickHubHelper {
    private const val STREAM_HISTORY_FOLDER = "direct_stream_history"
    private const val STREAM_HISTORY_KEY = "recent_urls"
    private const val MAX_STREAM_HISTORY = 10

    data class DirectStreamItem(
        val url: String = "",
        val title: String = "",
        val referer: String = "",
        val lastPlayedAt: Long = System.currentTimeMillis(),
    )

    private data class WatchMood(
        @StringRes val labelRes: Int,
        val keywords: List<String>,
        val preferredTypes: Set<TvType>,
        val isSurprise: Boolean = false,
    )

    private val moods = listOf(
        WatchMood(
            labelRes = R.string.home_mood_bollywood_classic,
            keywords = listOf("indian", "bollywood", "cinema", "archive", "classic"),
            preferredTypes = setOf(TvType.Movie),
        ),
        WatchMood(
            labelRes = R.string.home_mood_anime_toons,
            keywords = listOf("anime", "toon", "cartoon", "retro"),
            preferredTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.Cartoon),
        ),
        WatchMood(
            labelRes = R.string.home_mood_live_sports,
            keywords = listOf("live", "sport", "tv", "m3u"),
            preferredTypes = setOf(TvType.Live),
        ),
        WatchMood(
            labelRes = R.string.home_mood_space_docs,
            keywords = listOf("nasa", "wiki", "doc", "science", "space"),
            preferredTypes = setOf(TvType.Documentary, TvType.Others),
        ),
        WatchMood(
            labelRes = R.string.home_mood_indie_trending,
            keywords = listOf("dailymotion", "odysee", "peertube", "series"),
            preferredTypes = setOf(TvType.TvSeries, TvType.Others),
        ),
        WatchMood(
            labelRes = R.string.home_mood_surprise,
            keywords = emptyList(),
            preferredTypes = emptySet(),
            isSurprise = true,
        ),
    )

    fun showDirectStreamDialog(context: Context) {
        val history = loadStreamHistory()

        val urlInput = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            hint = context.getString(R.string.direct_stream_url_hint)
            maxLines = 3
        }
        val titleInput = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            hint = context.getString(R.string.direct_stream_title_hint)
            maxLines = 1
        }
        val refererInput = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            hint = context.getString(R.string.direct_stream_referer_hint)
            maxLines = 1
        }

        // Auto-fill if clipboard already has a valid URL
        readClipboardUrl(context)?.let { clipUrl ->
            urlInput.setText(clipUrl)
            urlInput.setSelection(clipUrl.length)
        }

        val pasteBtn = MaterialButton(
            context,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            text = context.getString(R.string.direct_stream_paste)
            minHeight = 48.toPx
            setOnClickListener {
                val clip = readClipboardUrl(context)
                if (clip != null) {
                    urlInput.setText(clip)
                    urlInput.setSelection(clip.length)
                    showToast(R.string.direct_stream_pasted_toast, Toast.LENGTH_SHORT)
                } else {
                    showToast(R.string.direct_stream_clipboard_empty, Toast.LENGTH_SHORT)
                }
            }
        }

        var dialogRef: AlertDialog? = null

        val contentLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20.toPx, 12.toPx, 20.toPx, 8.toPx)
            addView(urlInput)
            addView(pasteBtn)
            addView(titleInput)
            addView(refererInput)
        }

        if (history.isNotEmpty()) {
            val header = TextView(context).apply {
                text = context.getString(R.string.direct_stream_recent_header)
                textSize = 13f
                setPadding(0, 14.toPx, 0, 6.toPx)
            }
            contentLayout.addView(header)

            history.take(5).forEach { item ->
                val rowBtn = MaterialButton(
                    context,
                    null,
                    com.google.android.material.R.attr.materialButtonOutlinedStyle
                ).apply {
                    text = item.title.ifBlank { deriveTitleFromUrl(item.url) }
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    minHeight = 48.toPx
                    setOnClickListener {
                        dialogRef?.dismiss()
                        launchStreamInPlayer(context, item.url, item.title, item.referer)
                    }
                }
                contentLayout.addView(rowBtn)
            }
        }

        val scrollContainer = ScrollView(context).apply {
            addView(contentLayout)
        }

        val builder = AlertDialog.Builder(context, R.style.AlertDialogCustom)
            .setTitle(R.string.direct_stream_dialog_title)
            .setView(scrollContainer)
            .setPositiveButton(R.string.direct_stream_play) { _, _ ->
                val rawUrl = urlInput.text?.toString()?.trim().orEmpty()
                if (!isValidStreamUrl(rawUrl)) {
                    showToast(R.string.error_invalid_url, Toast.LENGTH_SHORT)
                    return@setPositiveButton
                }
                val title = titleInput.text?.toString()?.trim().orEmpty()
                    .ifBlank { deriveTitleFromUrl(rawUrl) }
                val referer = refererInput.text?.toString()?.trim().orEmpty()
                launchStreamInPlayer(context, rawUrl, title, referer)
            }
            .setNegativeButton(android.R.string.cancel, null)

        if (history.isNotEmpty()) {
            builder.setNeutralButton(R.string.direct_stream_clear_history) { _, _ ->
                saveStreamHistory(emptyList())
                showToast(R.string.direct_stream_history_cleared, Toast.LENGTH_SHORT)
            }
        }

        val dialog = builder.create()
        dialogRef = dialog
        dialog.show()
    }

    fun showMoodPickerDialog(context: Context, viewModel: HomeViewModel) {
        val labels = moods.map { context.getString(it.labelRes) }.toTypedArray()

        AlertDialog.Builder(context, R.style.AlertDialogCustom)
            .setTitle(R.string.home_mood_picker_title)
            .setItems(labels) { _, which ->
                val mood = moods.getOrNull(which) ?: return@setItems
                applyMoodSelection(context, viewModel, mood)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun applyMoodSelection(
        context: Context,
        viewModel: HomeViewModel,
        mood: WatchMood,
    ) {
        if (mood.isSurprise) {
            val loadedItems = (viewModel.page.value as? Resource.Success)
                ?.value
                ?.values
                ?.flatMap { it.list.list }
                ?.filter { it.url.isNotBlank() }
                .orEmpty()

            if (loadedItems.isNotEmpty()) {
                val pick = loadedItems.random()
                showToast(
                    context.getString(R.string.home_mood_surprise_toast, pick.name),
                    Toast.LENGTH_SHORT
                )
                (context.getActivity() as? FragmentActivity)?.loadResult(pick.url, pick.apiName, pick.name)
                return
            }
        }

        val availableProviders: List<MainAPI> = apis.withLock {
            apis.filter { it.hasMainPage }
        }
        if (availableProviders.isEmpty()) {
            showToast(R.string.home_mood_no_sources, Toast.LENGTH_SHORT)
            return
        }

        val matchedProvider = if (mood.isSurprise) {
            availableProviders.random()
        } else {
            val byKeyword = availableProviders.filter { api ->
                val haystack = "${api.name} ${api.mainUrl}".lowercase()
                mood.keywords.any { kw -> haystack.contains(kw) }
            }
            val byType = availableProviders.filter { api ->
                api.supportedTypes.any { it in mood.preferredTypes }
            }
            val currentName = viewModel.apiName.value
            val candidates = (byKeyword.ifEmpty { byType }).ifEmpty { availableProviders }
            candidates.filter { it.name != currentName }.randomOrNull() ?: candidates.random()
        }

        viewModel.loadAndCancel(matchedProvider.name, forceReload = true, fromUI = true)
        showToast(
            context.getString(R.string.home_mood_switched_toast, matchedProvider.name),
            Toast.LENGTH_SHORT
        )
    }

    private fun launchStreamInPlayer(
        context: Context,
        url: String,
        title: String,
        referer: String,
    ) {
        val activity = context.getActivity() ?: return
        addToStreamHistory(
            DirectStreamItem(
                url = url,
                title = title.ifBlank { deriveTitleFromUrl(url) },
                referer = referer,
                lastPlayedAt = System.currentTimeMillis(),
            )
        )
        activity.navigate(
            R.id.global_to_navigation_player,
            GeneratorPlayer.newInstance(
                LinkGenerator(
                    listOf(BasicLink(url, title.ifBlank { deriveTitleFromUrl(url) })),
                    extract = true,
                    refererUrl = referer.ifBlank { null },
                    id = url.hashCode(),
                ),
                0
            )
        )
    }

    private fun readClipboardUrl(context: Context): String? {
        return try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val text = cm?.primaryClip?.getItemAt(0)?.text?.toString()?.trim() ?: return null
            if (isValidStreamUrl(text)) text else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun isValidStreamUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("rtmp://") || lower.startsWith("rtsp://")
    }

    private fun deriveTitleFromUrl(url: String): String {
        return try {
            val uri = URI(url)
            val segment = uri.path?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            segment ?: uri.host ?: url.take(40)
        } catch (_: Throwable) {
            url.take(40)
        }
    }

    private fun loadStreamHistory(): MutableList<DirectStreamItem> {
        return try {
            getKey<Array<DirectStreamItem>>(STREAM_HISTORY_FOLDER, STREAM_HISTORY_KEY)
                ?.sortedByDescending { it.lastPlayedAt }
                ?.toMutableList()
                ?: mutableListOf()
        } catch (_: Throwable) {
            mutableListOf()
        }
    }

    private fun saveStreamHistory(items: List<DirectStreamItem>) {
        try {
            setKey(
                STREAM_HISTORY_FOLDER,
                STREAM_HISTORY_KEY,
                items.take(MAX_STREAM_HISTORY).toTypedArray()
            )
        } catch (t: Throwable) {
            logError(t)
        }
    }

    private fun addToStreamHistory(item: DirectStreamItem) {
        val list = loadStreamHistory()
        list.removeAll { it.url == item.url }
        list.add(0, item)
        saveStreamHistory(list)
    }
}
