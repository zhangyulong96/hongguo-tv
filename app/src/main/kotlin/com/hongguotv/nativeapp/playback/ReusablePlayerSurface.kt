// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.playback

import android.content.Context
import android.graphics.Color
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

/**
 * 电视/播放器复用视图：ExoPlayer 与 SurfaceView 不随切集重建，
 * setKeepContentOnPlayerReset(true) 保留上一帧直到新集首帧，避免黑屏与同步抓帧卡顿；
 * 默认 SurfaceView 与系统视频输出同通路，避免 TextureView 合成导致部分电视偏暗。
 */
fun createReusablePlayerView(
    context: Context,
    resizeMode: Int = AspectRatioFrameLayout.RESIZE_MODE_FIT,
    shutterColor: Int = Color.BLACK,
): PlayerView = PlayerView(context).apply {
    useController = false
    this.resizeMode = resizeMode
    isFocusable = false
    setKeepContentOnPlayerReset(true)
    setShutterBackgroundColor(shutterColor)
    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
}
