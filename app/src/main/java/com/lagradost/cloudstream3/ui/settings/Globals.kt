package com.lagradost.cloudstream3.ui.settings

import android.app.ActivityManager
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.R

object Globals {
    var beneneCount = 0

    const val PHONE : Int = 0b001
    const val TV : Int = 0b010
    const val EMULATOR : Int = 0b100
    private const val INVALID = -1
    private var layoutId = INVALID

    private const val VERY_LOW_RAM_BYTES = 2_200_000_000L // ~2.2 GB (common on Android TV sticks & budget TVs)
    private const val LOW_RAM_BYTES = 3_500_000_000L      // ~3.5 GB (common on mid-range Android TVs/boxes)

    @Volatile
    private var cachedTotalMemBytes: Long = -1L

    private fun Context.getTotalMemoryBytes(): Long {
        val cached = cachedTotalMemBytes
        if (cached > 0L) return cached
        return try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            memInfo.totalMem.also { if (it > 0L) cachedTotalMemBytes = it }
        } catch (_: Throwable) {
            0L
        }
    }

    private fun Context.getLayoutInt(): Int {
        val settingsManager = PreferenceManager.getDefaultSharedPreferences(this)
        return settingsManager.getInt(this.getString(R.string.app_layout_key), -1)
    }

    @Suppress("DEPRECATION")
    private fun Context.isAutoTv(): Boolean {
        val uiModeManager = getSystemService(Context.UI_MODE_SERVICE) as UiModeManager?
        val pm = packageManager
        val hasTvFeature = try {
            pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
                pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION)
        } catch (_: Throwable) {
            false
        }
        // AFT = Fire TV
        val model = Build.MODEL.lowercase()
        return hasTvFeature ||
            uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            Build.MODEL.contains("AFT") ||
            model.contains("firestick") ||
            model.contains("fire tv") ||
            model.contains("chromecast") ||
            model.contains("android tv") ||
            model.contains("smart tv") ||
            model.contains("mi box") ||
            model.contains("mitv")
    }

    /** True when running on TV hardware OR when TV layout is active. */
    fun isTvDevice(context: Context?): Boolean {
        if (isLayout(TV)) return true
        return context?.isAutoTv() == true
    }

    /** True on Android TV sticks/budget TVs with <= ~2.2 GB RAM or Android's isLowRamDevice flag. */
    fun isVeryLowRamDevice(context: Context?): Boolean {
        val ctx = context ?: return false
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        if (am?.isLowRamDevice == true) return true
        val total = ctx.getTotalMemoryBytes()
        return total in 1L..VERY_LOW_RAM_BYTES
    }

    /** True on any TV device or low-RAM device (<= ~3.5 GB RAM) where aggressive memory conservation is needed. */
    fun isLowRamOrTv(context: Context?): Boolean {
        if (isTvDevice(context)) return true
        val ctx = context ?: return false
        if (isVeryLowRamDevice(ctx)) return true
        val total = ctx.getTotalMemoryBytes()
        return total in 1L..LOW_RAM_BYTES
    }

    private fun Context.layoutIntCorrected(): Int {
        return when(getLayoutInt()) {
            -1 -> if (isAutoTv()) TV else PHONE
            0 -> PHONE
            1 -> TV
            2 -> EMULATOR
            else -> PHONE
        }
    }

    fun Context.updateTv() {
        layoutId = layoutIntCorrected()
    }

    /** Returns true if the current orientation is landscape. */
    fun isLandscape(): Boolean =
        isLayout(TV or EMULATOR) ||
            Resources.getSystem().configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    /** Returns true if the layout is any of the flags,
     * so isLayout(TV or EMULATOR) is a valid statement for checking if the layout is in the emulator
     * or tv. Auto will become the "TV" or the "PHONE" layout.
     *
     * Valid flags are: PHONE, TV, EMULATOR
     * */
    fun isLayout(flags: Int) : Boolean {
        return (layoutId and flags) != 0
    }
}
