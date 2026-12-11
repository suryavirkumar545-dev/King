package com.lagradost.cloudstream3.ui.home

import android.view.View
import androidx.viewpager2.widget.ViewPager2
import com.lagradost.cloudstream3.R
import kotlin.math.abs

/**
 * Smooth cinematic parallax + depth transition for the Home Hero Preview carousel.
 */
class HomeScrollTransformer : ViewPager2.PageTransformer {
    override fun transformPage(page: View, position: Float) {
        val absPos = abs(position)
        val poster = page.findViewById<View>(R.id.home_scroll_preview)
        if (poster != null) {
            poster.translationX = -position * (page.width * 0.35f)
            val scale = 1.0f + (0.04f * (1f - absPos.coerceAtMost(1f)))
            poster.scaleX = scale
            poster.scaleY = scale
        }
        page.alpha = (1f - (absPos * 0.25f)).coerceIn(0.65f, 1f)
    }
}