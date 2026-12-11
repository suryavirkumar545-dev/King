package com.lagradost.cloudstream3.ui.stats

import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.databinding.FragmentWatchStatsBinding
import com.lagradost.cloudstream3.databinding.ItemStatBarBinding
import com.lagradost.cloudstream3.ui.BaseFragment
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLandscape
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.ui.settings.SettingsFragment.Companion.setUpToolbar
import com.lagradost.cloudstream3.utils.AppContextUtils.loadSearchResult
import com.lagradost.cloudstream3.utils.UIHelper.fixSystemBarsPadding
import com.lagradost.cloudstream3.utils.UIHelper.toPx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class WatchStatsFragment : BaseFragment<FragmentWatchStatsBinding>(
    BindingCreator.Inflate(FragmentWatchStatsBinding::inflate)
) {
    private var currentCandidates: List<SearchResponse> = emptyList()

    override fun fixLayout(view: View) {
        fixSystemBarsPadding(
            view,
            padBottom = isLandscape(),
            padLeft = isLayout(TV or EMULATOR)
        )
    }

    override fun onBindingCreated(binding: FragmentWatchStatsBinding) {
        setUpToolbar(R.string.watch_stats_title)

        binding.statsEditGoalBtn.setOnClickListener {
            showEditGoalDialog(binding)
        }

        binding.statsRandomPickBtn.setOnClickListener {
            val pick = currentCandidates.randomOrNull()
            if (pick != null) {
                activity?.loadSearchResult(pick)
            } else {
                showToast(R.string.watch_stats_no_pick_available, Toast.LENGTH_SHORT)
            }
        }

        loadStats(binding)
    }

    override fun onResume() {
        super.onResume()
        binding?.let { loadStats(it) }
    }

    private fun loadStats(binding: FragmentWatchStatsBinding) {
        viewLifecycleOwner.lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                WatchStatsHelper.computeSnapshot()
            }
            if (!isAdded) return@launch
            renderStats(binding, snapshot)
        }
    }

    private fun renderStats(binding: FragmentWatchStatsBinding, stats: WatchStatsSnapshot) {
        currentCandidates = stats.randomPickCandidates

        val formattedTime = WatchStatsHelper.formatDuration(stats.totalWatchedMs)
        binding.statsTotalTimeValue.text = formattedTime

        val goalMs = stats.goalHours * 3_600_000L
        val goalPct = if (goalMs > 0L) {
            ((stats.totalWatchedMs * 100L) / goalMs).toInt().coerceIn(0, 100)
        } else 0

        binding.statsGoalProgress.setProgressCompat(goalPct, true)
        binding.statsGoalSubtitle.text = getString(
            R.string.watch_stats_goal_progress,
            formattedTime,
            stats.goalHours,
            goalPct
        )

        binding.statsVideosTrackedValue.text = stats.videosTracked.toString()
        binding.statsSavedTitlesValue.text = stats.savedTitlesCount.toString()
        binding.statsCompletionValue.text = "${stats.avgCompletionPercent}%"
        binding.statsResumeValue.text = stats.resumeWatchingCount.toString()

        binding.statsEmptyHint.isVisible = stats.isEmpty

        // Library Breakdown
        val libRows = buildList {
            for (type in listOf(
                WatchType.WATCHING,
                WatchType.COMPLETED,
                WatchType.PLANTOWATCH,
                WatchType.ONHOLD,
                WatchType.DROPPED
            )) {
                val count = stats.watchTypeCounts[type] ?: 0
                if (count > 0) add(getString(type.stringRes) to count)
            }
            if (stats.favoritesCount > 0) add(getString(R.string.watch_stats_favorites) to stats.favoritesCount)
            if (stats.subscribedCount > 0) add(getString(R.string.watch_stats_subscribed) to stats.subscribedCount)
        }

        binding.statsLibraryCard.isVisible = libRows.isNotEmpty()
        populateBars(binding.statsLibraryBarsContainer, libRows)

        // Content Mix
        val mixRows = stats.tvTypeCounts.map { (tvType, count) ->
            val label = tvType.name.replace(Regex("([a-z])([A-Z])"), "$1 $2")
            label to count
        }
        binding.statsContentMixCard.isVisible = mixRows.isNotEmpty()
        populateBars(binding.statsContentMixContainer, mixRows)

        // Top Sources
        binding.statsProvidersCard.isVisible = stats.topProviders.isNotEmpty()
        populateBars(binding.statsProvidersContainer, stats.topProviders)
    }

    private fun populateBars(container: LinearLayout, rows: List<Pair<String, Int>>) {
        container.removeAllViews()
        val total = rows.sumOf { it.second }.coerceAtLeast(1)
        val inflater = LayoutInflater.from(container.context)

        for ((label, count) in rows) {
            val pct = (count * 100) / total
            val rowBinding = ItemStatBarBinding.inflate(inflater, container, false)
            rowBinding.statBarLabel.text = label
            rowBinding.statBarValue.text = "$count ($pct%)"
            rowBinding.statBarProgress.progress = pct
            container.addView(rowBinding.root)
        }
    }

    private fun showEditGoalDialog(binding: FragmentWatchStatsBinding) {
        val ctx = context ?: return
        val input = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = ctx.getString(R.string.watch_stats_goal_hint)
            setText(WatchStatsHelper.watchGoalHours.toString())
            setSelection(text.length)
        }
        val container = FrameLayout(ctx).apply {
            setPadding(24.toPx, 12.toPx, 24.toPx, 4.toPx)
            addView(input)
        }
        AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
            .setTitle(R.string.watch_stats_goal_dialog_title)
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val hours = input.text?.toString()?.trim()?.toIntOrNull()
                if (hours != null && hours in 1..10000) {
                    WatchStatsHelper.watchGoalHours = hours
                    loadStats(binding)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
