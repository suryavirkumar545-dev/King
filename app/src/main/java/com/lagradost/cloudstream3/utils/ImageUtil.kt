package com.lagradost.cloudstream3.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.TypedValue
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import coil3.Image
import coil3.asImage

/// Type safe any image, because THIS IS NOT PYTHON
sealed class UiImage {
    data class Image(
        val url: String,
        val headers: Map<String, String>? = null
    ) : UiImage()

    data class Drawable(@DrawableRes val resId: Int) : UiImage()
    data class Bitmap(val bitmap: android.graphics.Bitmap) : UiImage()
}

fun getImageFromDrawable(context: Context, drawableRes: Int): Image? {
    try {
        val tv = TypedValue()
        context.resources.getValue(drawableRes, tv, true)
        val path = tv.string?.toString()?.lowercase()
        val isRaster = path != null && (
            path.endsWith(".jpg") || path.endsWith(".jpeg") ||
                path.endsWith(".png") || path.endsWith(".webp")
            )
        if (isRaster) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeResource(context.resources, drawableRes, bounds)
            val metrics = context.resources.displayMetrics
            val maxTarget = maxOf(metrics.widthPixels, metrics.heightPixels).coerceIn(1080, 3840)
            var sampleSize = 1
            while ((bounds.outWidth / sampleSize) > maxTarget || (bounds.outHeight / sampleSize) > maxTarget) {
                sampleSize *= 2
            }
            if (sampleSize > 1) {
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeResource(context.resources, drawableRes, opts)?.let { bmp ->
                    return bmp.asImage()
                }
            }
        }
    } catch (_: Throwable) {
        // Fall through to standard ContextCompat.getDrawable
    }
    return ContextCompat.getDrawable(context, drawableRes)?.asImage()
}

fun drawableToBitmap(drawable: Drawable): Bitmap? {
    return when (drawable) {
        is BitmapDrawable -> drawable.bitmap
        else -> {
            val bitmap = createBitmap(drawable.intrinsicWidth, drawable.intrinsicHeight)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, canvas.width, canvas.height)
            drawable.draw(canvas)
            bitmap
        }
    }
}