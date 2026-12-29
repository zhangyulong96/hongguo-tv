// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.playback

/**
 * 无缝连播滚动窗口的全部判据，纯 Kotlin、无 Android/ExoPlayer 依赖。
 *
 * 这是从电视实测中提炼出来的「经验参数」：滚动窗口恒为当前集 + 下一集两段；
 * 追加只在播放器 READY 且当前 mediaId 与业务集数一致时进行；
 * 移除已播完的前段必须延后到自动跨段后稳定播放 3 秒；
 * 动态修改 timeline 后若连续 3 个 tick 无推进/无缓冲，则必须重建播放器。
 *
 * 复用到其他视频软件时，只需把本包复制到目标工程的 app 模块（改 package），
 * 由 [SeamlessTimelineController] 适配 ExoPlayer，或直接用本对象驱动其他播放器。
 */
object SeamlessWindowPolicy {
    object Limits {
        const val MAX_WINDOW_SIZE = 2
        const val TRIM_DELAY_MS = 3_000L
        const val READY_GRACE_MS = 1_500L
        const val MIN_AHEAD_BUFFER_MS = 5_000L
        const val FROZEN_TOLERANCE_MS = 5L
        const val BUFFER_STALL_TOLERANCE_MS = 1_000L
        const val STALL_TICKS_TO_REBUILD = 3
        const val MAX_PREFETCH_ATTEMPTS = 3
        const val PREFETCH_RETRY_INTERVAL_MS = 15_000L
    }

    /** 只保留决定时序判据所需的三种状态，避免把 Media3 常量硬编码进纯逻辑层。 */
    enum class State { READY, BUFFERING, OTHER }

    /**
     * 追加下一集的前置校验。
     * currentMediaId == expectedMediaId 是防断链关键：跨段 reason 不固定，
     * 只靠 onPositionDiscontinuity 同步集数会滞后，导致追加被媒体 ID 校验拒绝。
     */
    fun canAppend(
        windowSize: Int,
        appendedKey: String,
        key: String,
        state: State,
        currentMediaId: String?,
        expectedMediaId: String,
        updating: Boolean = false,
        maxWindowSize: Int = Limits.MAX_WINDOW_SIZE,
    ): Boolean = appendBlocker(
        windowSize, appendedKey, key, state, currentMediaId, expectedMediaId, updating, maxWindowSize,
    ) == null

    /** 与 [canAppend] 等价，返回具体的拒绝原因供定位时序竞态。 */
    fun appendBlocker(
        windowSize: Int,
        appendedKey: String,
        key: String,
        state: State,
        currentMediaId: String?,
        expectedMediaId: String,
        updating: Boolean = false,
        maxWindowSize: Int = Limits.MAX_WINDOW_SIZE,
    ): String? = when {
        updating -> "updating"
        windowSize > maxWindowSize -> "windowSize=$windowSize"
        appendedKey == key -> "duplicateKey=$key"
        state != State.READY -> "state=$state"
        currentMediaId != expectedMediaId -> "mediaId=$currentMediaId expected=$expectedMediaId"
        else -> null
    }

    /**
     * 移除已播完的前一段。
     * 不能在 onPositionDiscontinuity 回调栈里立即 remove(0)：与 MediaPeriod 切换
     * 时序冲突会让电视固件卡在 READY/BUFFERING 且 buffered=0。
     */
    fun canTrim(
        updating: Boolean,
        playbackReady: Boolean,
        playError: Boolean,
        state: State,
        windowSize: Int,
        currentIndex: Int,
        positionMs: Long,
        trimDelayMs: Long = Limits.TRIM_DELAY_MS,
    ): Boolean = !updating &&
        playbackReady &&
        !playError &&
        state == State.READY &&
        windowSize > 1 &&
        currentIndex > 0 &&
        positionMs >= trimDelayMs

    fun isFrozen(state: State, positionMs: Long, lastStallPosMs: Long): Boolean =
        state == State.READY && kotlin.math.abs(positionMs - lastStallPosMs) <= Limits.FROZEN_TOLERANCE_MS

    fun isNoBuffer(state: State, positionMs: Long, bufferedPositionMs: Long): Boolean =
        state == State.BUFFERING && bufferedPositionMs <= positionMs + Limits.BUFFER_STALL_TOLERANCE_MS

    fun stallEligible(
        playbackReady: Boolean,
        playError: Boolean,
        playWhenReady: Boolean,
        windowSize: Int,
        state: State,
    ): Boolean = playbackReady &&
        !playError &&
        playWhenReady &&
        windowSize > 1 &&
        (state == State.READY || state == State.BUFFERING)

    /** 单个 tick 的停滞信号；由控制器累计 [Limits.STALL_TICKS_TO_REBUILD] 次后触发重建。 */
    fun stallSignal(
        playbackReady: Boolean,
        playError: Boolean,
        playWhenReady: Boolean,
        windowSize: Int,
        state: State,
        positionMs: Long,
        bufferedPositionMs: Long,
        lastStallPosMs: Long,
    ): Boolean = stallEligible(playbackReady, playError, playWhenReady, windowSize, state) &&
        (isFrozen(state, positionMs, lastStallPosMs) || isNoBuffer(state, positionMs, bufferedPositionMs))

    /** 后台预取下一集的触发条件（含重试预算与网络条件）。 */
    data class PrefetchGate(
        val foreground: Boolean,
        val playing: Boolean,
        val playError: Boolean,
        val sleepStopped: Boolean,
        val hasNextEpisode: Boolean,
        val windowSize: Int,
        val appendedKey: String,
        val key: String,
        val slotFresh: Boolean,
        val prefetchInFlight: Boolean,
        val nowMs: Long,
        val readySinceMs: Long,
        val positionMs: Long,
        val bufferedPositionMs: Long,
        val attempts: Int,
        val lastAttemptMs: Long,
        val metered: Boolean,
        val networkAvailable: Boolean,
    )

    fun canPrefetch(g: PrefetchGate): Boolean {
        if (!g.foreground || !g.playing || g.playError || g.sleepStopped || !g.hasNextEpisode) return false
        if (g.windowSize >= 2 && g.appendedKey.isNotEmpty()) return false
        if (g.slotFresh || g.prefetchInFlight) return false
        if (g.readySinceMs == 0L || g.nowMs - g.readySinceMs < Limits.READY_GRACE_MS) return false
        if (g.bufferedPositionMs - g.positionMs < Limits.MIN_AHEAD_BUFFER_MS) return false
        if (g.attempts >= Limits.MAX_PREFETCH_ATTEMPTS) return false
        if (g.attempts > 0 && g.nowMs - g.lastAttemptMs < Limits.PREFETCH_RETRY_INTERVAL_MS) return false
        return !g.metered && g.networkAvailable
    }
}
