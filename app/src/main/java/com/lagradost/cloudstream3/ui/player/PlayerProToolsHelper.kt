package com.lagradost.cloudstream3.ui.player

import android.app.Activity
import android.app.Dialog
import android.app.PictureInPictureParams
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.InputType
import android.util.Rational
import android.view.Gravity
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.media3.common.util.UnstableApi
import com.google.android.material.button.MaterialButton
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.player.PlayerPipHelper.isPIPPossible
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.runOnMainThread
import com.lagradost.cloudstream3.utils.UIHelper.toPx
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Advanced video player tools for MOVIE ADDA:
 * - Audio Equalizer & Bass Boost presets (android.media.audiofx.Equalizer + BassBoost)
 * - Video Display Filters (Cinema Warm, Night Dimmer, Blue Light, Cool Crisp) + Mirror Flip
 * - Per-video Scene Bookmarks (saved timestamps with custom labels)
 * - Real-time Stats for Nerds HUD (resolution, codec, speed, buffer, battery, clock)
 * - Video Frame Snapshot (saves PNG into Pictures/MOVIE ADDA via MediaStore)
 * - Quick Jump-to-Time dialog (manual mm:ss / hh:mm:ss + quick jump buttons)
 * - One-tap Picture-in-Picture launcher
 */
class PlayerProToolsHelper(
    private val playerProvider: () -> IPlayer,
    private val playerViewProvider: () -> androidx.media3.ui.PlayerView?,
    private val videoTitleProvider: () -> String?,
    private val onDialogStateChanged: (Dialog?) -> Unit,
) {
    data class SceneBookmark(
        val positionMs: Long = 0L,
        val label: String = "",
        val createdAt: Long = System.currentTimeMillis(),
    )

    enum class EqPreset(@StringRes val labelRes: Int, val bandRatios: FloatArray, val bassStrength: Short) {
        NORMAL(R.string.player_eq_normal, floatArrayOf(0f, 0f, 0f, 0f, 0f), 0),
        CINEMA(R.string.player_eq_cinema, floatArrayOf(0.45f, 0.25f, 0.1f, 0.3f, 0.4f), 350),
        DIALOGUE(R.string.player_eq_dialogue, floatArrayOf(-0.2f, 0.15f, 0.65f, 0.55f, 0.15f), 0),
        BASS_BOOST(R.string.player_eq_bass, floatArrayOf(0.85f, 0.5f, 0.05f, 0.1f, 0.2f), 750),
        NIGHT(R.string.player_eq_night, floatArrayOf(-0.45f, -0.1f, 0.45f, 0.25f, -0.2f), 0),
    }

    enum class VideoFilter(@StringRes val labelRes: Int, val overlayColor: Int) {
        NORMAL(R.string.player_filter_normal, Color.TRANSPARENT),
        CINEMA_WARM(R.string.player_filter_cinema_warm, Color.argb(38, 255, 168, 76)),
        NIGHT_DIMMER(R.string.player_filter_night_dimmer, Color.argb(128, 0, 0, 0)),
        BLUE_LIGHT(R.string.player_filter_blue_light, Color.argb(58, 255, 146, 36)),
        COOL_CRISP(R.string.player_filter_cool_crisp, Color.argb(28, 72, 164, 255)),
    }

    companion object {
        private const val BOOKMARKS_FOLDER = "player_scene_bookmarks"
        private const val MAX_BOOKMARKS_PER_VIDEO = 30
    }

    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var attachedAudioSessionId: Int? = null
    private var currentEqPreset: EqPreset = EqPreset.NORMAL

    private var currentFilter: VideoFilter = VideoFilter.NORMAL
    private var isMirrored: Boolean = false
    private var isStatsHudEnabled: Boolean = false

    private var colorFilterOverlay: View? = null
    private var statsHudView: TextView? = null
    private var eqButton: MaterialButton? = null
    private var filterButton: MaterialButton? = null
    private var bookmarkButton: MaterialButton? = null
    private var statsButton: MaterialButton? = null

    private val hudHandler = Handler(Looper.getMainLooper())
    private val hudUpdateRunnable = object : Runnable {
        override fun run() {
            if (!isStatsHudEnabled) return
            updateStatsHudText()
            hudHandler.postDelayed(this, 1000L)
        }
    }

    fun attachViews(
        filterOverlay: View?,
        statsHud: TextView?,
        eqBtt: MaterialButton?,
        filterBtt: MaterialButton?,
        bookmarkBtt: MaterialButton?,
        statsBtt: MaterialButton?,
    ) {
        colorFilterOverlay = filterOverlay
        statsHudView = statsHud
        eqButton = eqBtt
        filterButton = filterBtt
        bookmarkButton = bookmarkBtt
        statsButton = statsBtt
        applyCurrentFilterToOverlay()
        applyMirrorToSurface()
        refreshButtonLabels()
        if (isStatsHudEnabled) {
            startStatsHudLoop()
        } else {
            statsHudView?.isVisible = false
        }
    }

    // region Audio Equalizer & Bass Boost

    fun showEqualizerDialog(context: Context) {
        val presets = EqPreset.entries
        val labels = presets.map { context.getString(it.labelRes) }.toTypedArray()
        val selected = presets.indexOf(currentEqPreset).coerceAtLeast(0)

        val dialog = AlertDialog.Builder(context, R.style.AlertDialogCustom)
            .setTitle(R.string.player_eq_title)
            .setSingleChoiceItems(labels, selected) { dlg, which ->
                val target = presets[which]
                if (applyEqPresetInternal(target, silent = false)) {
                    currentEqPreset = target
                    refreshButtonLabels()
                    showToast(
                        context.getString(R.string.player_eq_applied, context.getString(target.labelRes)),
                        Toast.LENGTH_SHORT
                    )
                } else {
                    showToast(R.string.player_eq_unsupported, Toast.LENGTH_SHORT)
                }
                dlg.dismiss()
            }
            .setOnDismissListener { onDialogStateChanged(null) }
            .create()
        onDialogStateChanged(dialog)
        dialog.show()
    }

    fun reapplyAudioEffectsIfNeeded() {
        if (currentEqPreset != EqPreset.NORMAL) {
            applyEqPresetInternal(currentEqPreset, silent = true)
        }
        applyMirrorToSurface()
    }

    private fun applyEqPresetInternal(preset: EqPreset, silent: Boolean): Boolean {
        val sessionId = playerProvider().getAudioSessionId()
        if (sessionId == null || sessionId <= 0) {
            return preset == EqPreset.NORMAL
        }
        return try {
            if (equalizer == null || attachedAudioSessionId != sessionId) {
                releaseAudioEffects()
                equalizer = Equalizer(0, sessionId)
                bassBoost = try {
                    BassBoost(0, sessionId)
                } catch (_: Throwable) {
                    null
                }
                attachedAudioSessionId = sessionId
            }

            val eq = equalizer ?: return false
            val isActive = preset != EqPreset.NORMAL
            val numBands = eq.numberOfBands.toInt()
            val levelRange = eq.bandLevelRange
            val minLevel = levelRange.getOrNull(0)?.toInt() ?: -1500
            val maxLevel = levelRange.getOrNull(1)?.toInt() ?: 1500

            for (band in 0 until numBands) {
                val ratioIdx = ((band.toFloat() / numBands.coerceAtLeast(1)) * preset.bandRatios.size)
                    .toInt()
                    .coerceIn(0, preset.bandRatios.lastIndex)
                val ratio = preset.bandRatios[ratioIdx]
                val targetLevel = if (ratio >= 0f) {
                    (ratio * maxLevel).roundToInt()
                } else {
                    (-ratio * minLevel).roundToInt()
                }.coerceIn(minLevel, maxLevel).toShort()
                eq.setBandLevel(band.toShort(), targetLevel)
            }
            eq.enabled = isActive

            bassBoost?.let { bb ->
                if (bb.strengthSupported) {
                    bb.setStrength(preset.bassStrength)
                    bb.enabled = preset.bassStrength > 0
                }
            }
            true
        } catch (t: Throwable) {
            if (!silent) logError(t)
            false
        }
    }

    // endregion

    // region Video Filters & Mirror Flip

    fun showVideoFilterDialog(context: Context) {
        val filters = VideoFilter.entries
        val mirrorLabel = if (isMirrored) {
            context.getString(R.string.player_mirror_on)
        } else {
            context.getString(R.string.player_mirror_off)
        }
        val items = filters.map { filter ->
            val name = context.getString(filter.labelRes)
            if (filter == currentFilter) "✓ $name" else name
        } + listOf(mirrorLabel)

        val dialog = AlertDialog.Builder(context, R.style.AlertDialogCustom)
            .setTitle(R.string.player_filter_title)
            .setItems(items.toTypedArray()) { _, which ->
                if (which < filters.size) {
                    currentFilter = filters[which]
                    applyCurrentFilterToOverlay()
                    refreshButtonLabels()
                    showToast(
                        context.getString(R.string.player_filter_applied, context.getString(currentFilter.labelRes)),
                        Toast.LENGTH_SHORT
                    )
                } else {
                    isMirrored = !isMirrored
                    applyMirrorToSurface()
                    refreshButtonLabels()
                    showToast(
                        if (isMirrored) R.string.player_mirror_enabled_toast else R.string.player_mirror_disabled_toast,
                        Toast.LENGTH_SHORT
                    )
                }
            }
            .setOnDismissListener { onDialogStateChanged(null) }
            .create()
        onDialogStateChanged(dialog)
        dialog.show()
    }

    private fun applyCurrentFilterToOverlay() {
        val overlay = colorFilterOverlay ?: return
        if (currentFilter == VideoFilter.NORMAL) {
            overlay.isVisible = false
        } else {
            overlay.setBackgroundColor(currentFilter.overlayColor)
            overlay.isVisible = true
        }
    }

    @OptIn(UnstableApi::class)
    private fun applyMirrorToSurface() {
        val surface = playerViewProvider()?.videoSurfaceView ?: return
        surface.scaleX = if (isMirrored) -1f else 1f
    }

    // endregion

    // region Scene Bookmarks

    private fun currentVideoBookmarkKey(): String {
        val title = videoTitleProvider()?.trim()?.takeIf { it.isNotEmpty() } ?: "default_video"
        return title.hashCode().toString()
    }

    private fun loadBookmarks(): MutableList<SceneBookmark> {
        return try {
            getKey<Array<SceneBookmark>>(BOOKMARKS_FOLDER, currentVideoBookmarkKey())
                ?.sortedBy { it.positionMs }
                ?.toMutableList()
                ?: mutableListOf()
        } catch (_: Throwable) {
            mutableListOf()
        }
    }

    private fun saveBookmarks(list: List<SceneBookmark>) {
        try {
            setKey(
                BOOKMARKS_FOLDER,
                currentVideoBookmarkKey(),
                list.sortedBy { it.positionMs }.take(MAX_BOOKMARKS_PER_VIDEO).toTypedArray()
            )
        } catch (t: Throwable) {
            logError(t)
        }
    }

    fun showBookmarksDialog(context: Context) {
        val bookmarks = loadBookmarks()
        val currentPos = playerProvider().getPosition() ?: 0L
        val items = mutableListOf<String>()
        items.add(context.getString(R.string.player_bookmark_add_current, formatTimeMs(currentPos)))
        bookmarks.forEach { bm ->
            val labelPart = if (bm.label.isNotBlank()) " • ${bm.label}" else ""
            items.add("⏱ ${formatTimeMs(bm.positionMs)}$labelPart")
        }

        val builder = AlertDialog.Builder(context, R.style.AlertDialogCustom)
            .setTitle(R.string.player_bookmarks_title)
            .setItems(items.toTypedArray()) { _, which ->
                if (which == 0) {
                    showAddBookmarkLabelDialog(context, currentPos)
                } else {
                    val bm = bookmarks.getOrNull(which - 1) ?: return@setItems
                    playerProvider().seekTo(bm.positionMs, PlayerEventSource.UI)
                    showToast(
                        context.getString(R.string.player_bookmark_jumped, formatTimeMs(bm.positionMs)),
                        Toast.LENGTH_SHORT
                    )
                }
            }
            .setOnDismissListener { onDialogStateChanged(null) }

        if (bookmarks.isNotEmpty()) {
            builder.setNeutralButton(R.string.player_bookmarks_clear_all) { _, _ ->
                saveBookmarks(emptyList())
                refreshButtonLabels()
                showToast(R.string.player_bookmarks_cleared_toast, Toast.LENGTH_SHORT)
            }
        }

        val dialog = builder.create()
        onDialogStateChanged(dialog)
        dialog.show()
    }

    private fun showAddBookmarkLabelDialog(context: Context, positionMs: Long) {
        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            hint = context.getString(R.string.player_bookmark_label_hint)
        }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24.toPx, 12.toPx, 24.toPx, 4.toPx)
            addView(input)
        }

        val dialog = AlertDialog.Builder(context, R.style.AlertDialogCustom)
            .setTitle(context.getString(R.string.player_bookmark_save_title, formatTimeMs(positionMs)))
            .setView(container)
            .setPositiveButton(R.string.player_bookmark_save) { _, _ ->
                val label = input.text?.toString()?.trim().orEmpty()
                val list = loadBookmarks()
                list.add(SceneBookmark(positionMs = positionMs, label = label))
                saveBookmarks(list)
                refreshButtonLabels()
                showToast(
                    context.getString(R.string.player_bookmark_saved_toast, formatTimeMs(positionMs)),
                    Toast.LENGTH_SHORT
                )
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { onDialogStateChanged(null) }
            .create()
        onDialogStateChanged(dialog)
        dialog.show()
    }

    // endregion

    // region Real-Time Stats for Nerds HUD

    fun toggleStatsHud(context: Context) {
        isStatsHudEnabled = !isStatsHudEnabled
        if (isStatsHudEnabled) {
            startStatsHudLoop()
            showToast(R.string.player_stats_hud_on, Toast.LENGTH_SHORT)
        } else {
            hudHandler.removeCallbacks(hudUpdateRunnable)
            statsHudView?.isVisible = false
            showToast(R.string.player_stats_hud_off, Toast.LENGTH_SHORT)
        }
        refreshButtonLabels()
    }

    private fun startStatsHudLoop() {
        statsHudView?.isVisible = true
        hudHandler.removeCallbacks(hudUpdateRunnable)
        hudHandler.post(hudUpdateRunnable)
    }

    private fun updateStatsHudText() {
        val hud = statsHudView ?: return
        val ctx = hud.context ?: return
        val player = playerProvider()
        val tracks = try {
            player.getVideoTracks()
        } catch (_: Throwable) {
            null
        }
        val vTrack = tracks?.currentVideoTrack
        val aTrack = tracks?.currentAudioTrack

        val resStr = if (vTrack?.width != null && vTrack.height != null && vTrack.height > 0) {
            "${vTrack.width}x${vTrack.height}"
        } else {
            "--"
        }
        val vCodec = vTrack?.sampleMimeType?.substringAfter("/")?.uppercase(Locale.US) ?: "--"
        val aCodec = aTrack?.sampleMimeType?.substringAfter("/")?.uppercase(Locale.US) ?: "--"
        val channels = aTrack?.channelCount?.takeIf { it > 0 }?.let { "${it}ch" } ?: ""

        val pos = player.getPosition() ?: 0L
        val buffered = player.getBufferedPosition()
        val bufferAheadSec = if (buffered != null && buffered >= pos) {
            ((buffered - pos) / 1000L).coerceAtLeast(0L)
        } else {
            0L
        }
        val speed = String.format(Locale.US, "%.2fx", player.getPlaybackSpeed())
        val batteryPct = getBatteryPercentage(ctx)
        val clock = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())

        val extras = buildList {
            if (currentEqPreset != EqPreset.NORMAL) add("EQ:${ctx.getString(currentEqPreset.labelRes)}")
            if (currentFilter != VideoFilter.NORMAL) add(ctx.getString(currentFilter.labelRes))
            if (isMirrored) add("Flip")
        }.joinToString(" • ")

        val lines = buildString {
            append("VIDEO  ").append(resStr).append(" (").append(vCodec).append(")\n")
            append("AUDIO  ").append(aCodec).append(if (channels.isNotEmpty()) " $channels" else "").append("  •  SPD ").append(speed).append('\n')
            append("BUF    +").append(bufferAheadSec).append("s  •  BAT ").append(batteryPct).append("%  •  ").append(clock)
            if (extras.isNotEmpty()) {
                append("\nFX     ").append(extras)
            }
        }
        hud.text = lines
    }

    private fun getBatteryPercentage(context: Context): Int {
        return try {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) (level * 100 / scale) else 0
        } catch (_: Throwable) {
            0
        }
    }

    // endregion

    // region Video Frame Snapshot (Screenshot)

    @OptIn(UnstableApi::class)
    fun captureVideoSnapshot(context: Context) {
        val surface = playerViewProvider()?.videoSurfaceView
        if (surface == null) {
            showToast(R.string.player_snapshot_failed, Toast.LENGTH_SHORT)
            return
        }

        try {
            when (surface) {
                is TextureView -> {
                    val bitmap = surface.bitmap
                    if (bitmap != null) {
                        saveBitmapToGallery(context.applicationContext, bitmap)
                    } else {
                        showToast(R.string.player_snapshot_failed, Toast.LENGTH_SHORT)
                    }
                }
                is SurfaceView -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && surface.width > 0 && surface.height > 0) {
                        val bitmap = Bitmap.createBitmap(surface.width, surface.height, Bitmap.Config.ARGB_8888)
                        PixelCopy.request(
                            surface,
                            bitmap,
                            { result ->
                                if (result == PixelCopy.SUCCESS) {
                                    saveBitmapToGallery(context.applicationContext, bitmap)
                                } else {
                                    bitmap.recycle()
                                    runOnMainThread {
                                        showToast(R.string.player_snapshot_failed, Toast.LENGTH_SHORT)
                                    }
                                }
                            },
                            Handler(Looper.getMainLooper())
                        )
                    } else {
                        showToast(R.string.player_snapshot_failed, Toast.LENGTH_SHORT)
                    }
                }
                else -> showToast(R.string.player_snapshot_failed, Toast.LENGTH_SHORT)
            }
        } catch (t: Throwable) {
            logError(t)
            showToast(R.string.player_snapshot_failed, Toast.LENGTH_SHORT)
        }
    }

    private fun saveBitmapToGallery(appContext: Context, bitmap: Bitmap) {
        ioSafe {
            val saved = try {
                val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val fileName = "MOVIE_ADDA_$timestamp.png"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/MOVIE ADDA")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val resolver = appContext.contentResolver
                    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    if (uri != null) {
                        resolver.openOutputStream(uri)?.use { out ->
                            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                        }
                        values.clear()
                        values.put(MediaStore.Images.Media.IS_PENDING, 0)
                        resolver.update(uri, values, null, null)
                        true
                    } else false
                } else {
                    val dir = File(appContext.getExternalFilesDir(Environment.DIRECTORY_PICTURES), "MOVIE ADDA")
                    if (!dir.exists()) dir.mkdirs()
                    val file = File(dir, fileName)
                    FileOutputStream(file).use { out ->
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                    true
                }
            } catch (t: Throwable) {
                logError(t)
                false
            } finally {
                bitmap.recycle()
            }

            runOnMainThread {
                showToast(
                    if (saved) R.string.player_snapshot_saved else R.string.player_snapshot_failed,
                    Toast.LENGTH_SHORT
                )
            }
        }
    }

    // endregion

    // region Jump-to-Time Dialog

    fun showJumpToTimeDialog(context: Context) {
        val player = playerProvider()
        val currentPos = player.getPosition() ?: 0L
        val duration = player.getDuration() ?: 0L

        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = context.getString(R.string.player_jump_time_hint)
            setText(formatTimeMs(currentPos))
            setSelection(text.length)
        }

        var dialogRef: AlertDialog? = null

        val quickRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 8.toPx, 0, 8.toPx)
            val offsets = listOf(-60, -30, 30, 60, 90)
            offsets.forEach { deltaSec ->
                val btn = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = if (deltaSec > 0) "+${deltaSec}s" else "${deltaSec}s"
                    textSize = 12f
                    minWidth = 0
                    minimumWidth = 48.toPx
                    minHeight = 48.toPx
                    setPadding(8.toPx, 0, 8.toPx, 0)
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f
                    ).apply {
                        marginEnd = 4.toPx
                    }
                    setOnClickListener {
                        val pos = playerProvider().getPosition() ?: currentPos
                        val target = (pos + deltaSec * 1000L).let {
                            if (duration > 0L) it.coerceIn(0L, duration) else it.coerceAtLeast(0L)
                        }
                        playerProvider().seekTo(target, PlayerEventSource.UI)
                        dialogRef?.dismiss()
                    }
                }
                addView(btn)
            }
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20.toPx, 12.toPx, 20.toPx, 4.toPx)
            addView(input)
            addView(quickRow)
        }

        val dialog = AlertDialog.Builder(context, R.style.AlertDialogCustom)
            .setTitle(R.string.player_jump_time_title)
            .setView(container)
            .setPositiveButton(R.string.player_jump_go) { _, _ ->
                val parsedMs = parseTimestampToMs(input.text?.toString().orEmpty())
                if (parsedMs == null) {
                    showToast(R.string.player_jump_invalid_time, Toast.LENGTH_SHORT)
                } else {
                    val target = if (duration > 0L) parsedMs.coerceIn(0L, duration) else parsedMs.coerceAtLeast(0L)
                    player.seekTo(target, PlayerEventSource.UI)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { onDialogStateChanged(null) }
            .create()
        dialogRef = dialog
        onDialogStateChanged(dialog)
        dialog.show()
    }

    private fun parseTimestampToMs(raw: String): Long? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val parts = trimmed.split(":").mapNotNull { it.trim().toLongOrNull() }
        return when (parts.size) {
            1 -> parts[0] * 1000L
            2 -> (parts[0] * 60L + parts[1]) * 1000L
            3 -> (parts[0] * 3600L + parts[1] * 60L + parts[2]) * 1000L
            else -> null
        }
    }

    // endregion

    // region One-Tap PiP

    fun enterPipMode(activity: Activity?) {
        if (activity == null) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !activity.isPIPPossible()) {
            showToast(R.string.player_pip_unavailable, Toast.LENGTH_SHORT)
            return
        }
        try {
            val minRatio = 0.41841f
            val maxRatio = 2.39f
            val ratioAccuracy = 100000
            val fixedRational = playerProvider().getAspectRatio()
                ?.toFloat()
                ?.coerceIn(minRatio, maxRatio)
                ?.let { Rational((it * ratioAccuracy).roundToInt(), ratioAccuracy) }
                ?: Rational(16, 9)

            val params = PictureInPictureParams.Builder()
                .setAspectRatio(fixedRational)
                .build()
            activity.enterPictureInPictureMode(params)
        } catch (t: Throwable) {
            logError(t)
            showToast(R.string.player_pip_unavailable, Toast.LENGTH_SHORT)
        }
    }

    // endregion

    private fun refreshButtonLabels() {
        eqButton?.let { btn ->
            if (currentEqPreset == EqPreset.NORMAL) {
                btn.setText(R.string.player_eq_short)
            } else {
                btn.setText(currentEqPreset.labelRes)
            }
        }
        filterButton?.let { btn ->
            when {
                currentFilter != VideoFilter.NORMAL -> btn.setText(currentFilter.labelRes)
                isMirrored -> btn.setText(R.string.player_mirror_short)
                else -> btn.setText(R.string.player_filter_short)
            }
        }
        bookmarkButton?.let { btn ->
            val count = loadBookmarks().size
            if (count > 0) {
                btn.text = "${btn.context.getString(R.string.player_bookmark_short)} ($count)"
            } else {
                btn.setText(R.string.player_bookmark_short)
            }
        }
        statsButton?.let { btn ->
            btn.setText(if (isStatsHudEnabled) R.string.player_stats_on_short else R.string.player_stats_short)
        }
    }

    fun resetForNewVideo() {
        applyCurrentFilterToOverlay()
        applyMirrorToSurface()
        reapplyAudioEffectsIfNeeded()
        refreshButtonLabels()
    }

    private fun releaseAudioEffects() {
        try {
            equalizer?.enabled = false
            equalizer?.release()
        } catch (_: Throwable) {
        }
        try {
            bassBoost?.enabled = false
            bassBoost?.release()
        } catch (_: Throwable) {
        }
        equalizer = null
        bassBoost = null
        attachedAudioSessionId = null
    }

    fun release() {
        hudHandler.removeCallbacks(hudUpdateRunnable)
        isStatsHudEnabled = false
        statsHudView?.isVisible = false
        if (isMirrored) {
            isMirrored = false
            applyMirrorToSurface()
        }
        releaseAudioEffects()
        colorFilterOverlay = null
        statsHudView = null
        eqButton = null
        filterButton = null
        bookmarkButton = null
        statsButton = null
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
