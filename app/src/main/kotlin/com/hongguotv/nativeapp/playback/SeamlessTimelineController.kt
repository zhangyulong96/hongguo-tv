// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.playback

import androidx.media3.common.Player
import androidx.media3.exoplayer.source.ConcatenatingMediaSource
import androidx.media3.exoplayer.source.MediaSource

/**
 * ExoPlayer 滚动窗口控制器：把「当前集 + 下一集」的 timeline 增删、跨段同步与停滞自愈
 * 从业务 Activity 中隔离出来。只依赖 media3-exoplayer，跨项目复制本包改 package 即可用。
 *
 * 宿主职责：
 * 1. 用 [reset] 返回的 ConcatenatingMediaSource 调 player.setMediaSource(...) + prepare()；
 * 2. 后台预取完成后调 [tryAppend]，挂接自己的 DataSource 工厂；
 * 3. 在 onPositionDiscontinuity 和 tick 中调 [currentMediaId] 同步业务集数；
 * 4. tick 中调 [trimIfStable] 与 [recordStall]，recordStall 返回 true 时重建播放器。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class SeamlessTimelineController(
    private val post: (Runnable) -> Unit,
    private val log: (String) -> Unit = {},
) {
    private var concat: ConcatenatingMediaSource? = null
    private var appendedKey = ""
    private var updating = false
    private var stallTicks = 0
    private var lastStallPos = -1L
    private var lastAppendSkip = ""

    val size: Int get() = concat?.size ?: 0
    val appendKey: String get() = appendedKey

    /** 重新建立单段 timeline（播放器重建或切集时调用）。 */
    fun reset(): ConcatenatingMediaSource = ConcatenatingMediaSource().also {
        concat = it
        appendedKey = ""
        updating = false
        lastAppendSkip = ""
        resetStall()
    }

    fun clear() {
        concat = null
        appendedKey = ""
        updating = false
        lastAppendSkip = ""
        resetStall()
    }

    fun resetStall() {
        stallTicks = 0
        lastStallPos = -1L
    }

    /** 以当前 mediaItem 的 mediaId 为准，不依赖 discontinuity reason。 */
    fun currentMediaId(player: Player): String? = player.currentMediaItem?.mediaId

    /** 追加已预取的下一集；校验失败时不调用 sourceFactory，避免占用/关闭预取资源。 */
    fun tryAppend(
        player: Player,
        key: String,
        expectedMediaId: String,
        mediaId: String,
        sourceFactory: () -> MediaSource?,
    ): Boolean {
        val c = concat ?: return false
        val blocker = SeamlessWindowPolicy.appendBlocker(
                windowSize = c.size,
                appendedKey = appendedKey,
                key = key,
                state = stateOf(player.playbackState),
                currentMediaId = player.currentMediaItem?.mediaId,
                expectedMediaId = expectedMediaId,
                updating = updating,
            )
        if (blocker != null) {
            // 同一原因只打一次，避免 tick 重试期间刷屏；状态变化后再次打印。
            if (blocker != lastAppendSkip) log("Next episode append skipped reason=$blocker")
            lastAppendSkip = blocker
            return false
        }
        val source = sourceFactory() ?: run {
            if (lastAppendSkip != "detachFailed") log("Next episode append skipped reason=detachFailed")
            lastAppendSkip = "detachFailed"
            return false
        }
        lastAppendSkip = ""
        c.addMediaSource(source)
        appendedKey = key
        log("Next episode appended to timeline size=${c.size} episode=$mediaId")
        return true
    }

    /**
     * 跨段后稳定播放 [SeamlessWindowPolicy.Limits.TRIM_DELAY_MS] 再移除已播完的前段。
     * 返回 true 表示已发起移除；[onTrimmed] 在窗口锁释放后回调（宿主在此触发下一轮预取）。
     */
    fun trimIfStable(player: Player, playbackReady: Boolean, playError: Boolean, onTrimmed: () -> Unit): Boolean {
        val c = concat ?: return false
        if (!SeamlessWindowPolicy.canTrim(
                updating = updating,
                playbackReady = playbackReady,
                playError = playError,
                state = stateOf(player.playbackState),
                windowSize = c.size,
                currentIndex = player.currentMediaItemIndex,
                positionMs = player.currentPosition,
            )) return false
        updating = true
        c.removeMediaSource(0)
        appendedKey = ""
        log("Timeline window trimmed to ${c.size} currentIndex=${player.currentMediaItemIndex}")
        post {
            updating = false
            onTrimmed()
        }
        return true
    }

    /**
     * 每 tick 记录一次播放推进，连续 [SeamlessWindowPolicy.Limits.STALL_TICKS_TO_REBUILD]
     * 次停滞时返回 true，提示宿主重建播放器（电视固件偶发 MediaPeriod loading 停滞且无报错）。
     */
    fun recordStall(
        player: Player,
        playbackReady: Boolean,
        playError: Boolean,
    ): Boolean {
        val c = concat
        val state = stateOf(player.playbackState)
        val eligible = c != null && SeamlessWindowPolicy.stallEligible(
            playbackReady, playError, player.playWhenReady, c.size, state,
        )
        if (!eligible) {
            stallTicks = 0
            lastStallPos = -1L
            return false
        }
        val signal = SeamlessWindowPolicy.stallSignal(
            playbackReady = playbackReady,
            playError = playError,
            playWhenReady = player.playWhenReady,
            windowSize = c!!.size,
            state = state,
            positionMs = player.currentPosition,
            bufferedPositionMs = player.bufferedPosition,
            lastStallPosMs = lastStallPos,
        )
        stallTicks = if (signal) stallTicks + 1 else 0
        lastStallPos = player.currentPosition
        if (stallTicks < SeamlessWindowPolicy.Limits.STALL_TICKS_TO_REBUILD) return false
        stallTicks = 0
        lastStallPos = -1L
        return true
    }

    private fun stateOf(state: Int): SeamlessWindowPolicy.State = when (state) {
        Player.STATE_READY -> SeamlessWindowPolicy.State.READY
        Player.STATE_BUFFERING -> SeamlessWindowPolicy.State.BUFFERING
        else -> SeamlessWindowPolicy.State.OTHER
    }
}
