// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable

/** Shared native colors and shapes; no blur, bitmap backgrounds or focus animation. */
object TvStyle {
    private val bootPalette=ThemeCatalog.fromKey("dark").palette
    var background=bootPalette.background
    var surface=bootPalette.surface
    var raised=bootPalette.raised
    var accent=bootPalette.accent
    var text=bootPalette.text
    var muted=bootPalette.muted
    var outline=bootPalette.outline
    var focus=bootPalette.focus
    const val POSTER_ASPECT=.7f
    fun shape(context: Context,color: Int,border: Int=Color.TRANSPARENT,radius: Int=10)=GradientDrawable().apply {
        setColor(color); cornerRadius=radius*context.resources.displayMetrics.density
        setStroke((2*context.resources.displayMetrics.density).toInt(),border)
    }
    fun card(context: Context,focused: Boolean)=shape(context,if(focused) raised else surface,if(focused) focus else Color.TRANSPARENT)
}
