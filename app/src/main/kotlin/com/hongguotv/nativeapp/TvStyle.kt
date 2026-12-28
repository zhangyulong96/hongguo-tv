// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable

/** Shared native colors and shapes; no blur, bitmap backgrounds or focus animation. */
object TvStyle {
    var background=Color.rgb(11,15,21)
    var surface=Color.rgb(23,30,40)
    var raised=Color.rgb(32,42,54)
    var accent=Color.rgb(255,137,100)
    var text=Color.rgb(243,244,246)
    var muted=Color.rgb(147,160,178)
    var outline=Color.rgb(43,55,70)
    var focus=Color.WHITE
    const val POSTER_ASPECT=.7f
    fun shape(context: Context,color: Int,border: Int=Color.TRANSPARENT,radius: Int=10)=GradientDrawable().apply {
        setColor(color); cornerRadius=radius*context.resources.displayMetrics.density
        setStroke((2*context.resources.displayMetrics.density).toInt(),border)
    }
    fun card(context: Context,focused: Boolean)=shape(context,if(focused) raised else surface,if(focused) focus else Color.TRANSPARENT)
}
