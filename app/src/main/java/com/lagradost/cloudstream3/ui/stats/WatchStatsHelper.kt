package com.lagradost.cloudstream3.ui.stats

import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKeys
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.UserPreferenceDelegate
import com.lagradost.cloudstream3.utils.VIDEO_POS_DUR

data class WatchStatsSnapshot(
    val totalWatchedMs: Long,
    val videosTracked: Int,
    val avgCompletionPercent: Int,
    val savedTitlesCount: Int,
    val resumeWatchingCount: Int,
    val favoritesCount: Int,
    val subscribedCount: Int,
    val watchTypeCounts: Map<WatchType, Int>,
    val tvTypeCounts: List<Pair<TvType, Int>>,
    val topProviders: List<Pair<String, Int>>,
    val goalHours: Int,
    val randomPickCandidates: List<SearchResponse>,
) {
    val isEmpty: Boolean
        get() = videosTracked == 0 && savedTitlesCount == 0 && favoritesCount == 0 && subscribedCount == 0
}

object WatchStatsHelper {
    var watchGoalHours: Int by UserPreferenceDelegate("watch_stats_goal_hours", 20)

    fun computeSnapshot(): WatchStatsSnapshot {
        val account = DataStoreHelper.currentAccount
        val posDurKeys = getKeys("$account/$VIDEO_POS_DUR") ?: emptyList()

        var totalWatchedMs = 0L
        var totalDurationMs = 0L
        var trackedCount = 0

        for (key in posDurKeys) {
            val posDur = getKey<DataStoreHelper.PosDur>(key) ?: continue
            if (posDur.duration > 0L && posDur.position >= 0L) {
                val clamped = posDur.position.coerceAtMost(posDur.duration)
                totalWatchedMs += clamped
                totalDurationMs += posDur.duration
                trackedCount++
            }
        }

        val avgCompletion = if (totalDurationMs > 0L) {
            ((totalWatchedMs * 100L) / totalDurationMs).toInt().coerceIn(0, 100)
        } else 0

        val bookmarks = DataStoreHelper.getAllBookmarkedData()
        val favorites = DataStoreHelper.getAllFavorites()
        val subscriptions = DataStoreHelper.getAllSubscriptions()
        val resumeIds = DataStoreHelper.getAllResumeStateIds()

        val watchTypeCounts = linkedMapOf(
            WatchType.WATCHING to 0,
            WatchType.COMPLETED to 0,
            WatchType.PLANTOWATCH to 0,
            WatchType.ONHOLD to 0,
            WatchType.DROPPED to 0,
        )

        val planToWatchItems = mutableListOf<SearchResponse>()
        for (item in bookmarks) {
            val id = item.id ?: continue
            val state = DataStoreHelper.getResultWatchState(id)
            if (watchTypeCounts.containsKey(state)) {
                watchTypeCounts[state] = (watchTypeCounts[state] ?: 0) + 1
            }
            if (state == WatchType.PLANTOWATCH) {
                planToWatchItems.add(item)
            }
        }

        // Deduplicate library titles across bookmarks, favorites, and subscriptions for content mix & sources
        val uniqueItems = linkedMapOf<String, DataStoreHelper.LibrarySearchResponse>()
        for (item in bookmarks) uniqueItems[item.url.ifBlank { item.name }] = item
        for (item in favorites) uniqueItems.putIfAbsent(item.url.ifBlank { item.name }, item)
        for (item in subscriptions) uniqueItems.putIfAbsent(item.url.ifBlank { item.name }, item)

        val tvTypeCounts = uniqueItems.values
            .mapNotNull { it.type }
            .groupingBy { it }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .map { it.key to it.value }

        val topProviders = uniqueItems.values
            .map { it.apiName }
            .filter { it.isNotBlank() }
            .groupingBy { it }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .take(6)
            .map { it.key to it.value }

        val candidates: List<SearchResponse> = when {
            planToWatchItems.isNotEmpty() -> planToWatchItems
            uniqueItems.isNotEmpty() -> uniqueItems.values.toList()
            else -> emptyList()
        }

        return WatchStatsSnapshot(
            totalWatchedMs = totalWatchedMs,
            videosTracked = trackedCount,
            avgCompletionPercent = avgCompletion,
            savedTitlesCount = uniqueItems.size,
            resumeWatchingCount = resumeIds?.size ?: 0,
            favoritesCount = favorites.size,
            subscribedCount = subscriptions.size,
            watchTypeCounts = watchTypeCounts,
            tvTypeCounts = tvTypeCounts,
            topProviders = topProviders,
            goalHours = watchGoalHours.coerceIn(1, 10000),
            randomPickCandidates = candidates,
        )
    }

    fun formatDuration(ms: Long): String {
        val totalMinutes = (ms / 60_000L).coerceAtLeast(0L)
        val hours = totalMinutes / 60L
        val mins = totalMinutes % 60L
        return when {
            hours >= 24L -> {
                val days = hours / 24L
                val remHours = hours % 24L
                "${days}d ${remHours}h ${mins}m"
            }
            hours > 0L -> "${hours}h ${mins}m"
            else -> "${mins}m"
        }
    }
}
