package com.lagradost.cloudstream3.ui.result

import android.app.Activity
import android.app.Dialog
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.graphics.Typeface
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.sortUrls
import com.lagradost.cloudstream3.ui.player.LOADTYPE_ALL
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.cloudstream3.ui.settings.Globals
import com.lagradost.cloudstream3.utils.AppContextUtils.setDefaultFocus
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.UIHelper.clipboardHelper
import com.lagradost.cloudstream3.utils.UIHelper.dismissSafe
import com.lagradost.cloudstream3.utils.UIHelper.toPx
import com.lagradost.cloudstream3.utils.txt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

data class BatchExtractionTargets(
    val showTitle: String,
    val currentSeasonNumber: Int?,
    val currentSeasonEpisodes: List<ResultEpisode>,
    val allSeasonsEpisodes: List<ResultEpisode>,
    val seasonGroups: List<Pair<Int, List<ResultEpisode>>>
)

data class ExtractedEpisodeLinks(
    val episode: ResultEpisode,
    val links: List<ExtractorLink>
) {
    val bestLink: ExtractorLink? get() = links.firstOrNull()
}

/**
 * Handles one-click extraction of streaming links for an entire season or all episodes
 * of a series/anime, with bounded concurrency (safe for 1-1.5 GB Fire TV Sticks),
 * live cancellable progress, clipboard export (URLs only or with titles), M3U playlist
 * export, and per-episode mirror picking.
 */
class BatchLinkExtractorSession {
    private var activeJob: Job? = null
    private var activeDialog: Dialog? = null

    fun cancelAndDismiss(activity: Activity? = null) {
        activeJob?.cancel()
        activeJob = null
        activeDialog?.dismissSafe(activity)
        activeDialog = null
    }

    fun startFlow(
        activity: Activity,
        scope: CoroutineScope,
        targets: BatchExtractionTargets
    ) {
        cancelAndDismiss(activity)

        val seasonGroups = targets.seasonGroups
        val hasMultipleSeasons = seasonGroups.size > 1 &&
            targets.allSeasonsEpisodes.size > targets.currentSeasonEpisodes.size

        if (!hasMultipleSeasons) {
            runExtraction(
                activity = activity,
                scope = scope,
                showTitle = targets.showTitle,
                label = if (targets.currentSeasonNumber != null && targets.currentSeasonNumber > 0) {
                    "S${targets.currentSeasonNumber}"
                } else {
                    "All"
                },
                episodes = targets.allSeasonsEpisodes
            )
            return
        }

        val options = mutableListOf<Pair<String, Pair<String, List<ResultEpisode>>>>()
        val currentSeason = targets.currentSeasonNumber
        if (currentSeason != null && targets.currentSeasonEpisodes.isNotEmpty()) {
            options.add(
                activity.getString(
                    R.string.extract_scope_current_season,
                    currentSeason,
                    targets.currentSeasonEpisodes.size
                ) to ("S$currentSeason" to targets.currentSeasonEpisodes)
            )
        }

        options.add(
            activity.getString(
                R.string.extract_scope_all_seasons,
                targets.allSeasonsEpisodes.size
            ) to ("All_Seasons" to targets.allSeasonsEpisodes)
        )

        seasonGroups.forEach { (seasonNum, eps) ->
            if (seasonNum != currentSeason && eps.isNotEmpty()) {
                options.add(
                    activity.getString(
                        R.string.extract_scope_season_item,
                        seasonNum,
                        eps.size
                    ) to ("S$seasonNum" to eps)
                )
            }
        }

        val labels = options.map { it.first }.toTypedArray()
        val dialog = AlertDialog.Builder(activity, R.style.AlertDialogCustom)
            .setTitle(R.string.extract_all_links_title)
            .setItems(labels) { dlg, which ->
                dlg.dismiss()
                val (_, choice) = options.getOrNull(which) ?: return@setItems
                runExtraction(
                    activity = activity,
                    scope = scope,
                    showTitle = targets.showTitle,
                    label = choice.first,
                    episodes = choice.second
                )
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        activeDialog = dialog
        dialog.show()
        dialog.setDefaultFocus()
    }

    private fun runExtraction(
        activity: Activity,
        scope: CoroutineScope,
        showTitle: String,
        label: String,
        episodes: List<ResultEpisode>
    ) {
        if (episodes.isEmpty()) {
            showToast(R.string.extract_no_episodes_available, Toast.LENGTH_SHORT)
            return
        }

        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = episodes.size
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 10.toPx
            }
        }

        val statusText = TextView(activity).apply {
            text = activity.getString(R.string.extract_progress_status, 0, episodes.size, 0)
            textSize = 15f
        }

        val currentEpText = TextView(activity).apply {
            text = ""
            textSize = 13f
            alpha = 0.8f
            setPadding(0, 6.toPx, 0, 0)
        }

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24.toPx, 16.toPx, 24.toPx, 8.toPx)
            addView(progressBar)
            addView(statusText)
            addView(currentEpText)
        }

        val resultsArray = arrayOfNulls<ExtractedEpisodeLinks>(episodes.size)
        var stoppedEarlyForDisplay = false

        val progressDialog = AlertDialog.Builder(activity, R.style.AlertDialogCustom)
            .setTitle(R.string.extract_progress_title)
            .setView(container)
            .setCancelable(false)
            .setPositiveButton(R.string.extract_stop_show_found) { _, _ ->
                stoppedEarlyForDisplay = true
                activeJob?.cancel()
                val partial = episodes.mapIndexed { idx, ep ->
                    resultsArray[idx] ?: ExtractedEpisodeLinks(ep, emptyList())
                }
                showResultsDialog(activity, showTitle, label, partial)
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                activeJob?.cancel()
            }
            .create()

        activeDialog = progressDialog
        progressDialog.show()
        progressDialog.setDefaultFocus()

        val maxParallel = if (Globals.isLowRamOrTv(activity)) 2 else 3
        val semaphore = Semaphore(maxParallel)
        val completedCount = AtomicInteger(0)
        val totalLinksFound = AtomicInteger(0)

        activeJob = scope.launch(Dispatchers.IO) {
            try {
                episodes.mapIndexed { idx, episode ->
                    async {
                        semaphore.withPermit {
                            if (!isActive) return@withPermit
                            val epLabel = formatEpisodeLabel(episode)
                            withContext(Dispatchers.Main) {
                                if (!activity.isFinishing && !activity.isDestroyed) {
                                    currentEpText.text = activity.getString(
                                        R.string.extract_progress_current_ep,
                                        epLabel
                                    )
                                }
                            }

                            val extracted = extractSingleEpisodeLinks(episode)
                            resultsArray[idx] = ExtractedEpisodeLinks(episode, extracted)

                            val done = completedCount.incrementAndGet()
                            val linksCount = totalLinksFound.addAndGet(extracted.size)
                            withContext(Dispatchers.Main) {
                                if (!activity.isFinishing && !activity.isDestroyed) {
                                    progressBar.progress = done
                                    statusText.text = activity.getString(
                                        R.string.extract_progress_status,
                                        done,
                                        episodes.size,
                                        linksCount
                                    )
                                }
                            }
                        }
                    }
                }.awaitAll()

                if (!stoppedEarlyForDisplay) {
                    val finalResults = episodes.mapIndexed { idx, ep ->
                        resultsArray[idx] ?: ExtractedEpisodeLinks(ep, emptyList())
                    }
                    withContext(Dispatchers.Main) {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            progressDialog.dismissSafe(activity)
                            showResultsDialog(activity, showTitle, label, finalResults)
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t !is kotlinx.coroutines.CancellationException) {
                    logError(t)
                    withContext(Dispatchers.Main) {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            progressDialog.dismissSafe(activity)
                            val partial = episodes.mapIndexed { idx, ep ->
                                resultsArray[idx] ?: ExtractedEpisodeLinks(ep, emptyList())
                            }
                            if (partial.any { it.bestLink != null }) {
                                showResultsDialog(activity, showTitle, label, partial)
                            } else {
                                showToast(R.string.extract_no_links_found, Toast.LENGTH_SHORT)
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun extractSingleEpisodeLinks(
        episode: ResultEpisode,
        sourceTypes: Set<ExtractorLinkType> = LOADTYPE_ALL
    ): List<ExtractorLink> {
        val collected = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        try {
            withTimeoutOrNull(25_000L) {
                val generator = RepoLinkGenerator(listOf(episode))
                generator.generateLinks(
                    clearCache = false,
                    sourceTypes = sourceTypes,
                    callback = { (link, _) ->
                        if (link != null && link.url.isNotBlank()) {
                            collected.add(link)
                        }
                    },
                    subtitleCallback = {},
                    isCasting = false,
                    offset = 0
                )
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            logError(t)
        }
        val snapshot = synchronized(collected) { collected.toList() }
        return sortUrls(snapshot.distinctBy { it.url }.toSet())
    }

    private fun showResultsDialog(
        activity: Activity,
        showTitle: String,
        label: String,
        results: List<ExtractedEpisodeLinks>
    ) {
        val resolvedEpisodes = results.filter { it.bestLink != null }
        val totalLinks = results.sumOf { it.links.size }

        if (resolvedEpisodes.isEmpty()) {
            showToast(R.string.extract_no_links_found, Toast.LENGTH_LONG)
            return
        }

        val titleView = TextView(activity).apply {
            text = activity.getString(R.string.extract_results_title, showTitle)
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(20.toPx, 16.toPx, 20.toPx, 2.toPx)
        }

        val summaryView = TextView(activity).apply {
            text = activity.getString(
                R.string.extract_results_summary,
                resolvedEpisodes.size,
                results.size,
                totalLinks
            )
            textSize = 14f
            alpha = 0.85f
            setPadding(20.toPx, 4.toPx, 20.toPx, 8.toPx)
        }

        val actionRow1 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(16.toPx, 4.toPx, 16.toPx, 4.toPx)
        }
        val actionRow2 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(16.toPx, 4.toPx, 16.toPx, 4.toPx)
        }
        val actionRow3 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(16.toPx, 4.toPx, 16.toPx, 8.toPx)
        }

        fun makeActionButton(textRes: Int, onClick: () -> Unit): MaterialButton {
            return MaterialButton(
                activity,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                setText(textRes)
                textSize = 12f
                minHeight = 48.toPx
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply {
                    marginStart = 4.toPx
                    marginEnd = 4.toPx
                }
                setOnClickListener { onClick() }
            }
        }

        actionRow1.addView(makeActionButton(R.string.extract_save_json) {
            val savedName = saveJsonExport(activity, showTitle, label, results)
            if (savedName != null) {
                showToast(
                    activity.getString(R.string.extract_saved_json_toast, savedName),
                    Toast.LENGTH_LONG
                )
            } else {
                showToast(R.string.extract_save_json_failed, Toast.LENGTH_SHORT)
            }
        })

        actionRow1.addView(makeActionButton(R.string.extract_save_m3u) {
            val savedName = saveM3uPlaylist(activity, showTitle, label, resolvedEpisodes)
            if (savedName != null) {
                showToast(
                    activity.getString(R.string.extract_saved_m3u_toast, savedName),
                    Toast.LENGTH_LONG
                )
            } else {
                showToast(R.string.extract_save_m3u_failed, Toast.LENGTH_SHORT)
            }
        })

        actionRow2.addView(makeActionButton(R.string.extract_copy_urls_only) {
            val urlsOnly = resolvedEpisodes.joinToString("\n") { it.bestLink!!.url }
            clipboardHelper(txt(showTitle), urlsOnly)
            showToast(
                activity.getString(R.string.extract_copied_urls_toast, resolvedEpisodes.size),
                Toast.LENGTH_SHORT
            )
        })

        actionRow2.addView(makeActionButton(R.string.extract_copy_with_titles) {
            val formatted = buildFormattedText(showTitle, resolvedEpisodes)
            clipboardHelper(txt(showTitle), formatted)
            showToast(
                activity.getString(R.string.extract_copied_urls_toast, resolvedEpisodes.size),
                Toast.LENGTH_SHORT
            )
        })

        actionRow3.addView(makeActionButton(R.string.extract_copy_json) {
            val jsonText = buildExportJson(showTitle, results)
            clipboardHelper(txt("$showTitle JSON"), jsonText)
            showToast(
                activity.getString(R.string.extract_copied_json_toast, results.size),
                Toast.LENGTH_SHORT
            )
        })

        actionRow3.addView(makeActionButton(R.string.extract_share_links) {
            val formatted = buildFormattedText(showTitle, resolvedEpisodes)
            try {
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "$showTitle ($label) Links")
                    putExtra(Intent.EXTRA_TEXT, formatted)
                }
                activity.startActivity(Intent.createChooser(sendIntent, showTitle))
            } catch (_: Throwable) {
                clipboardHelper(txt(showTitle), formatted)
                showToast(
                    activity.getString(R.string.extract_copied_urls_toast, resolvedEpisodes.size),
                    Toast.LENGTH_SHORT
                )
            }
        })

        val headerView = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleView)
            addView(summaryView)
            addView(actionRow1)
            addView(actionRow2)
            addView(actionRow3)
        }

        val itemLabels = results.map { entry ->
            val epLabel = formatEpisodeLabel(entry.episode)
            val best = entry.bestLink
            if (best == null) {
                "$epLabel\n${activity.getString(R.string.extract_episode_no_link)}"
            } else {
                val quality = Qualities.getStringByInt(best.quality).takeIf { it.isNotBlank() } ?: ""
                val mirrorCount = if (entry.links.size > 1) " (+${entry.links.size - 1})" else ""
                val qPart = if (quality.isNotEmpty()) " [$quality$mirrorCount]" else mirrorCount
                "$epLabel$qPart\n${best.url}"
            }
        }.toTypedArray()

        val dialog = AlertDialog.Builder(activity, R.style.AlertDialogCustom)
            .setCustomTitle(headerView)
            .setItems(itemLabels, null)
            .setPositiveButton(android.R.string.ok, null)
            .create()

        activeDialog = dialog
        dialog.show()
        dialog.listView?.setOnItemClickListener { _, _, which, _ ->
            val picked = results.getOrNull(which) ?: return@setOnItemClickListener
            if (picked.links.isEmpty()) {
                showToast(R.string.extract_episode_no_link, Toast.LENGTH_SHORT)
            } else if (picked.links.size == 1) {
                val epLabel = formatEpisodeLabel(picked.episode)
                clipboardHelper(txt(epLabel), picked.links.first().url)
                showToast(
                    activity.getString(R.string.extract_copied_single_toast, epLabel),
                    Toast.LENGTH_SHORT
                )
            } else {
                showEpisodeMirrorPicker(activity, picked)
            }
        }
        dialog.setDefaultFocus()
    }

    private fun showEpisodeMirrorPicker(
        activity: Activity,
        entry: ExtractedEpisodeLinks
    ) {
        val epLabel = formatEpisodeLabel(entry.episode)
        val mirrorLabels = entry.links.map { link ->
            val quality = Qualities.getStringByInt(link.quality).takeIf { it.isNotBlank() } ?: "Auto"
            "${link.name} [$quality]\n${link.url}"
        }.toTypedArray()

        AlertDialog.Builder(activity, R.style.AlertDialogCustom)
            .setTitle(activity.getString(R.string.extract_choose_mirror_title, epLabel))
            .setItems(mirrorLabels) { _, which ->
                val link = entry.links.getOrNull(which) ?: return@setItems
                clipboardHelper(txt(epLabel), link.url)
                showToast(
                    activity.getString(R.string.extract_copied_single_toast, epLabel),
                    Toast.LENGTH_SHORT
                )
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
            .setDefaultFocus()
    }

    private fun formatEpisodeLabel(episode: ResultEpisode): String {
        val seasonPart = episode.season?.takeIf { it > 0 }?.let { "S%02d".format(it) } ?: ""
        val epPart = "E%02d".format(episode.episode)
        val code = "$seasonPart$epPart"
        val cleanName = episode.name?.trim().orEmpty()
        return if (cleanName.isNotEmpty() && !cleanName.equals(code, ignoreCase = true)) {
            "$code • $cleanName"
        } else {
            code
        }
    }

    private fun buildFormattedText(
        showTitle: String,
        resolvedEpisodes: List<ExtractedEpisodeLinks>
    ): String {
        return buildString {
            append(showTitle).append('\n')
            append("=".repeat(showTitle.length.coerceIn(10, 40))).append("\n\n")
            resolvedEpisodes.forEach { entry ->
                val best = entry.bestLink ?: return@forEach
                val quality = Qualities.getStringByInt(best.quality).takeIf { it.isNotBlank() }
                append(formatEpisodeLabel(entry.episode))
                if (!quality.isNullOrBlank()) append(" [").append(quality).append(']')
                append('\n').append(best.url).append("\n\n")
            }
        }.trim()
    }

    private fun saveM3uPlaylist(
        context: Context,
        showTitle: String,
        label: String,
        resolvedEpisodes: List<ExtractedEpisodeLinks>
    ): String? {
        val safeTitle = showTitle.replace(Regex("[^A-Za-z0-9._ -]"), "_").trim().take(48)
        val safeLabel = label.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val fileName = "${safeTitle}_${safeLabel}.m3u"
        val m3uContent = buildString {
            append("#EXTM3U\n")
            resolvedEpisodes.forEach { entry ->
                val best = entry.bestLink ?: return@forEach
                val epLabel = formatEpisodeLabel(entry.episode).replace(",", " ")
                append("#EXTINF:-1,").append(showTitle.replace(",", " ")).append(" - ").append(epLabel).append('\n')
                if (best.referer.isNotBlank()) {
                    append("#EXTVLCOPT:http-referrer=").append(best.referer).append('\n')
                }
                append(best.url).append('\n')
            }
        }

        return saveTextToDownloads(
            context = context,
            fileName = fileName,
            mimeType = "audio/x-mpegurl",
            content = m3uContent
        )
    }

    private fun saveJsonExport(
        context: Context,
        showTitle: String,
        label: String,
        results: List<ExtractedEpisodeLinks>
    ): String? {
        val safeTitle = showTitle.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .replace(Regex("_+"), "_")
            .trim('_')
            .take(48)
            .ifEmpty { "export" }
        val safeLabel = label.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .replace(Regex("_+"), "_")
            .trim('_')
        val fileName = if (safeLabel.isNotEmpty() && !safeLabel.equals("All", ignoreCase = true)) {
            "${safeTitle}_${safeLabel}_export.json"
        } else {
            "${safeTitle}_export.json"
        }
        val jsonContent = buildExportJson(showTitle, results)
        return saveTextToDownloads(
            context = context,
            fileName = fileName,
            mimeType = "application/json",
            content = jsonContent
        )
    }

    private fun saveTextToDownloads(
        context: Context,
        fileName: String,
        mimeType: String,
        content: String
    ): String? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, mimeType)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/MOVIE ADDA")
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { out ->
                        out.write(content.toByteArray(Charsets.UTF_8))
                    }
                    "Downloads/MOVIE ADDA/$fileName"
                } else {
                    null
                }
            } else {
                val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "MOVIE ADDA")
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, fileName)
                file.writeText(content, Charsets.UTF_8)
                file.name
            }
        } catch (t: Throwable) {
            logError(t)
            null
        }
    }

    internal fun buildExportJson(
        showTitle: String,
        results: List<ExtractedEpisodeLinks>
    ): String {
        val groupedBySeason = results
            .groupBy { it.episode.season?.takeIf { s -> s > 0 } ?: 1 }
            .toSortedMap()

        val sb = StringBuilder()
        sb.append("{\n")
        sb.append("  \"title\": ").append(jsonString(showTitle)).append(",\n")
        sb.append("  \"seasons\": [\n")

        val seasonEntries = groupedBySeason.entries.toList()
        seasonEntries.forEachIndexed { seasonIdx, (seasonNumber, seasonResults) ->
            val seasonName = if (seasonEntries.size == 1) {
                showTitle
            } else {
                "$showTitle Season $seasonNumber"
            }
            val sortedEpisodes = seasonResults.sortedBy { it.episode.episode }

            sb.append("    {\n")
            sb.append("      \"name\": ").append(jsonString(seasonName)).append(",\n")
            sb.append("      \"seasonNumber\": ").append(seasonNumber).append(",\n")
            sb.append("      \"episodes\": [\n")

            sortedEpisodes.forEachIndexed { epIdx, entry ->
                val epNum = entry.episode.episode
                val epTitle = entry.episode.name?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "Episode $epNum"
                val buckets = classifyQualityLinks(entry.links)

                sb.append("        {\n")
                sb.append("          \"episodeNumber\": ").append(epNum).append(",\n")
                sb.append("          \"title\": ").append(jsonString(epTitle)).append(",\n")
                sb.append("          \"link\": ").append(jsonString(buckets.defaultLink)).append(",\n")
                if (buckets.p480.isNotEmpty()) {
                    sb.append("          \"link480\": ").append(jsonString(buckets.p480)).append(",\n")
                }
                if (buckets.p720.isNotEmpty()) {
                    sb.append("          \"link720\": ").append(jsonString(buckets.p720)).append(",\n")
                }
                if (buckets.p1080.isNotEmpty()) {
                    sb.append("          \"link1080\": ").append(jsonString(buckets.p1080)).append(",\n")
                }
                if (buckets.p4k.isNotEmpty()) {
                    sb.append("          \"link4k\": ").append(jsonString(buckets.p4k)).append(",\n")
                }
                sb.append("          \"qualityLinks\": {\n")
                sb.append("            \"default\": ").append(jsonString(buckets.defaultLink)).append(",\n")
                sb.append("            \"p480\": ").append(jsonString(buckets.p480)).append(",\n")
                sb.append("            \"p720\": ").append(jsonString(buckets.p720)).append(",\n")
                sb.append("            \"p1080\": ").append(jsonString(buckets.p1080)).append(",\n")
                sb.append("            \"p4k\": ").append(jsonString(buckets.p4k)).append("\n")
                sb.append("          }\n")
                sb.append("        }")
                if (epIdx < sortedEpisodes.lastIndex) sb.append(',')
                sb.append('\n')
            }

            sb.append("      ]\n")
            sb.append("    }")
            if (seasonIdx < seasonEntries.lastIndex) sb.append(',')
            sb.append('\n')
        }

        sb.append("  ]\n")
        sb.append("}\n")
        return sb.toString()
    }

    private data class QualityBuckets(
        val defaultLink: String,
        val p480: String,
        val p720: String,
        val p1080: String,
        val p4k: String
    )

    private fun classifyQualityLinks(links: List<ExtractorLink>): QualityBuckets {
        if (links.isEmpty()) {
            return QualityBuckets("", "", "", "", "")
        }

        var p480 = ""
        var p720 = ""
        var p1080 = ""
        var p4k = ""

        for (link in links) {
            val url = link.url.trim()
            if (url.isEmpty()) continue
            val q = link.quality
            val hint = "${link.name} $url"

            val is4k = (q != Qualities.Unknown.value && q >= 1800) ||
                REGEX_4K.containsMatchIn(hint)
            val is1080 = !is4k && ((q != Qualities.Unknown.value && q in 900..1500) ||
                REGEX_1080.containsMatchIn(hint))
            val is720 = !is4k && !is1080 && ((q != Qualities.Unknown.value && q in 541..899) ||
                REGEX_720.containsMatchIn(hint))
            val is480 = !is4k && !is1080 && !is720 && ((q != Qualities.Unknown.value && q in 420..540) ||
                REGEX_480.containsMatchIn(hint))

            when {
                is4k && p4k.isEmpty() -> p4k = url
                is1080 && p1080.isEmpty() -> p1080 = url
                is720 && p720.isEmpty() -> p720 = url
                is480 && p480.isEmpty() -> p480 = url
            }
        }

        val defaultLink = p720
            .ifEmpty { links.firstOrNull()?.url?.trim().orEmpty() }

        return QualityBuckets(
            defaultLink = defaultLink,
            p480 = p480,
            p720 = p720,
            p1080 = p1080,
            p4k = p4k
        )
    }

    private fun jsonString(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append(String.format("\\u%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    companion object {
        private val REGEX_480 = Regex("(?i)(?:\\b480p?\\b|/480/)")
        private val REGEX_720 = Regex("(?i)(?:\\b720p?\\b|/720/)")
        private val REGEX_1080 = Regex("(?i)(?:\\b1080p?\\b|/1080/)")
        private val REGEX_4K = Regex("(?i)(?:\\b(?:2160p?|4k|uhd)\\b|/2160/|/4k/)")
    }
}
