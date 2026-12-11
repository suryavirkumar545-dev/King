package com.lagradost.cloudstream3.ui.player

import android.app.Dialog
import android.content.Context
import android.media.audiofx.LoudnessEnhancer
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.UIHelper.toPx
import java.util.Locale

/**
 * Encapsulates Sleep Timer, A-B Scene Loop, and Audio Loudness Boost controls for FullScreenPlayer.
 */
class PlayerExtrasHelper(
    private val playerProvider: () -> IPlayer,
    private val onDialogStateChanged: (Dialog?) -> Unit,
) {
    private var sleepTimer: CountDownTimer? = null
    private var stopAtEndOfVideo: Boolean = false
    private var warnedOneMinuteLeft: Boolean = false

    private var loopPointA: Long? = null
    private var loopPointB: Long? = null
    private val loopHandler = Handler(Looper.getMainLooper())
    private val loopCheckRunnable = object : Runnable {
        override fun run() {
            val a = loopPointA
            val b = loopPointB
            if (a != null && b != null) {
                val player = playerProvider()
                val pos = player.getPosition()
                if (pos != null && pos >= b) {
                    player.seekTo(a, PlayerEventSource.UI)
                }
                loopHandler.postDelayed(this, 250L)
            }
        }
    }

    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var attachedAudioSessionId: Int? = null
    private var boostPercent: Int = 0

    private var sleepButton: MaterialButton? = null
    private var abLoopButton: MaterialButton? = null
    private var boostButton: MaterialButton? = null

    fun attachButtons(
        sleepBtt: MaterialButton?,
        abLoopBtt: MaterialButton?,
        boostBtt: MaterialButton?,
    ) {
        sleepButton = sleepBtt
        abLoopButton = abLoopBtt
        boostButton = boostBtt
        refreshLabels()
    }

    fun showSleepTimerDialog(context: Context) {
        val options = arrayOf(
            context.getString(R.string.sleep_timer_off),
            context.getString(R.string.sleep_timer_minutes, 15),
            context.getString(R.string.sleep_timer_minutes, 30),
            context.getString(R.string.sleep_timer_minutes, 45),
            context.getString(R.string.sleep_timer_hour),
            context.getString(R.string.sleep_timer_end_of_episode),
            context.getString(R.string.sleep_timer_custom),
        )

        val dialog = AlertDialog.Builder(context, R.style.AlertDialogCustom)
            .setTitle(R.string.sleep_timer_title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> cancelSleepTimer(context, showFeedback = true)
                    1 -> startSleepTimer(context, 15)
                    2 -> startSleepTimer(context, 30)
                    3 -> startSleepTimer(context, 45)
                    4 -> startSleepTimer(context, 60)
                    5 -> enableEndOfVideoSleep(context)
                    6 -> showCustomSleepTimerDialog(context)
                }
            }
            .setOnDismissListener { onDialogStateChanged(null) }
            .create()
        onDialogStateChanged(dialog)
        dialog.show()
    }

    private fun showCustomSleepTimerDialog(context: Context) {
        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = context.getString(R.string.sleep_timer_custom_hint)
        }
        val container = FrameLayout(context).apply {
            setPadding(24.toPx, 12.toPx, 24.toPx, 4.toPx)
            addView(input)
        }
        val dialog = AlertDialog.Builder(context, R.style.AlertDialogCustom)
            .setTitle(R.string.sleep_timer_title)
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val minutes = input.text?.toString()?.trim()?.toIntOrNull()
                if (minutes != null && minutes in 1..360) {
                    startSleepTimer(context, minutes)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { onDialogStateChanged(null) }
            .create()
        onDialogStateChanged(dialog)
        dialog.show()
    }

    private fun startSleepTimer(context: Context, minutes: Int) {
        cancelSleepTimer(context, showFeedback = false)
        stopAtEndOfVideo = false
        warnedOneMinuteLeft = false
        val totalMs = minutes * 60_000L

        sleepTimer = object : CountDownTimer(totalMs, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                val secs = (millisUntilFinished + 999L) / 1000L
                val min = secs / 60L
                val sec = secs % 60L
                sleepButton?.text = String.format(Locale.US, "%d:%02d", min, sec)
                if (!warnedOneMinuteLeft && millisUntilFinished <= 60_000L && totalMs > 90_000L) {
                    warnedOneMinuteLeft = true
                    showToast(R.string.sleep_timer_one_minute_left, Toast.LENGTH_SHORT)
                }
            }

            override fun onFinish() {
                sleepTimer = null
                sleepButton?.setText(R.string.sleep_timer)
                playerProvider().handleEvent(CSPlayerEvent.Pause, PlayerEventSource.Player)
                showToast(R.string.sleep_timer_paused_toast, Toast.LENGTH_LONG)
            }
        }.start()

        showToast(context.getString(R.string.sleep_timer_set_toast, minutes), Toast.LENGTH_SHORT)
    }

    private fun enableEndOfVideoSleep(context: Context) {
        cancelSleepTimer(context, showFeedback = false)
        stopAtEndOfVideo = true
        sleepButton?.setText(R.string.sleep_timer_end_badge)
        showToast(R.string.sleep_timer_end_set_toast, Toast.LENGTH_SHORT)
    }

    fun cancelSleepTimer(context: Context? = null, showFeedback: Boolean = false) {
        val wasActive = sleepTimer != null || stopAtEndOfVideo
        sleepTimer?.cancel()
        sleepTimer = null
        stopAtEndOfVideo = false
        warnedOneMinuteLeft = false
        sleepButton?.setText(R.string.sleep_timer)
        if (showFeedback && wasActive && context != null) {
            showToast(R.string.sleep_timer_cancelled_toast, Toast.LENGTH_SHORT)
        }
    }

    fun consumeEndOfVideoSleep(): Boolean {
        if (!stopAtEndOfVideo) return false
        stopAtEndOfVideo = false
        sleepButton?.setText(R.string.sleep_timer)
        showToast(R.string.sleep_timer_paused_toast, Toast.LENGTH_LONG)
        return true
    }

    fun toggleAbLoop(context: Context) {
        val player = playerProvider()
        val pos = player.getPosition() ?: return
        val a = loopPointA
        val b = loopPointB
        when {
            a == null -> {
                loopPointA = pos
                loopPointB = null
                val formattedA = formatTimeMs(pos)
                abLoopButton?.text = "A $formattedA"
                showToast(context.getString(R.string.ab_loop_set_a, formattedA), Toast.LENGTH_SHORT)
            }
            b == null -> {
                if (pos <= a + 500L) {
                    showToast(R.string.ab_loop_invalid_range, Toast.LENGTH_SHORT)
                    return
                }
                loopPointB = pos
                abLoopButton?.text = "A–B"
                loopHandler.removeCallbacks(loopCheckRunnable)
                loopHandler.post(loopCheckRunnable)
                showToast(
                    context.getString(R.string.ab_loop_set_b, formatTimeMs(a), formatTimeMs(pos)),
                    Toast.LENGTH_SHORT
                )
            }
            else -> {
                clearAbLoop(showFeedback = true)
            }
        }
    }

    fun clearAbLoop(showFeedback: Boolean = false) {
        val wasActive = loopPointA != null || loopPointB != null
        loopPointA = null
        loopPointB = null
        loopHandler.removeCallbacks(loopCheckRunnable)
        abLoopButton?.setText(R.string.ab_loop)
        if (showFeedback && wasActive) {
            showToast(R.string.ab_loop_cleared, Toast.LENGTH_SHORT)
        }
    }

    fun showAudioBoostDialog(context: Context) {
        val levels = intArrayOf(0, 25, 50, 75, 100)
        val labels = levels.map { pct ->
            if (pct == 0) context.getString(R.string.audio_boost_off)
            else context.getString(R.string.audio_boost_level, pct)
        }.toTypedArray()
        val selectedIndex = levels.indexOf(boostPercent).coerceAtLeast(0)

        val dialog = AlertDialog.Builder(context, R.style.AlertDialogCustom)
            .setTitle(R.string.audio_boost_title)
            .setSingleChoiceItems(labels, selectedIndex) { dlg, which ->
                val targetPct = levels[which]
                applyAudioBoost(context, targetPct)
                dlg.dismiss()
            }
            .setOnDismissListener { onDialogStateChanged(null) }
            .create()
        onDialogStateChanged(dialog)
        dialog.show()
    }

    fun reapplyAudioBoostIfNeeded() {
        if (boostPercent > 0) {
            applyGainInternal(boostPercent, silent = true)
        }
    }

    private fun applyAudioBoost(context: Context, percent: Int) {
        val ok = applyGainInternal(percent, silent = false)
        if (ok) {
            boostPercent = percent
            refreshBoostLabel()
            if (percent == 0) {
                showToast(R.string.audio_boost_off, Toast.LENGTH_SHORT)
            } else {
                showToast(context.getString(R.string.audio_boost_applied, percent), Toast.LENGTH_SHORT)
            }
        } else {
            showToast(R.string.audio_boost_unsupported, Toast.LENGTH_SHORT)
        }
    }

    private fun applyGainInternal(percent: Int, silent: Boolean): Boolean {
        val sessionId = playerProvider().getAudioSessionId()
        if (sessionId == null || sessionId <= 0) {
            return percent == 0
        }
        return try {
            if (loudnessEnhancer == null || attachedAudioSessionId != sessionId) {
                releaseAudioBoost()
                loudnessEnhancer = LoudnessEnhancer(sessionId)
                attachedAudioSessionId = sessionId
            }
            val gainMb = percent * 15 // up to +1500 mB (+15 dB)
            loudnessEnhancer?.setTargetGain(gainMb)
            loudnessEnhancer?.enabled = percent > 0
            true
        } catch (t: Throwable) {
            if (!silent) logError(t)
            false
        }
    }

    private fun refreshLabels() {
        if (stopAtEndOfVideo) {
            sleepButton?.setText(R.string.sleep_timer_end_badge)
        } else if (sleepTimer == null) {
            sleepButton?.setText(R.string.sleep_timer)
        }
        when {
            loopPointA != null && loopPointB != null -> abLoopButton?.text = "A–B"
            loopPointA != null -> abLoopButton?.text = "A ${formatTimeMs(loopPointA!!)}"
            else -> abLoopButton?.setText(R.string.ab_loop)
        }
        refreshBoostLabel()
    }

    private fun refreshBoostLabel() {
        if (boostPercent > 0) {
            boostButton?.text = "+${boostPercent}%"
        } else {
            boostButton?.setText(R.string.audio_boost)
        }
    }

    fun resetForNewVideo() {
        clearAbLoop(showFeedback = false)
        reapplyAudioBoostIfNeeded()
    }

    private fun releaseAudioBoost() {
        try {
            loudnessEnhancer?.enabled = false
            loudnessEnhancer?.release()
        } catch (_: Throwable) {
        }
        loudnessEnhancer = null
        attachedAudioSessionId = null
    }

    fun release() {
        cancelSleepTimer(showFeedback = false)
        clearAbLoop(showFeedback = false)
        releaseAudioBoost()
        sleepButton = null
        abLoopButton = null
        boostButton = null
    }

    private fun formatTimeMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }
}
