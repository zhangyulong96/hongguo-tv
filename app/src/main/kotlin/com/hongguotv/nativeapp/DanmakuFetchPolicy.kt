// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

/** 弹幕分页拉取策略。
 *  弹幕接口按 business_param.playlet_item_duration 过滤，片长不符或服务端限流都会返回空页；
 *  空页不代表本集无弹幕，不能借 nextCursorMs 把游标推过片尾后直接结束整集拉取。 */
object DanmakuFetchPolicy {
    const val WAIT_STEP_MS = 400L
    const val MAX_WAIT_MS = 10_000L
    const val FALLBACK_DURATION_MS = 90_000L
    const val EMPTY_RETRY_MS = 5_000L
    const val MAX_EMPTY_RETRIES = 6

    data class State(
        val cursor: Long = 0L,
        val requestedDurationMs: Long = 0L,
        val waitedMs: Long = 0L,
        val emptyRetries: Int = 0,
    )

    sealed interface Action {
        data class Wait(val ms: Long) : Action
        data class Fetch(val durationMs: Long, val cursor: Long) : Action
    }

    object GiveUp : Action

    /** 决定本轮是等待真实片长、按哪个片长与游标发请求，还是放弃本集。 */
    fun next(realDurationMs: Long, state: State): Action {
        if (realDurationMs > 0 && realDurationMs != state.requestedDurationMs) {
            // 真实片长首次就绪或更正：从 0 重拉，避免此前兜底片长把本集过滤为空
            return Action.Fetch(realDurationMs, cursor = 0L)
        }
        if (realDurationMs <= 0) {
            if (state.waitedMs < MAX_WAIT_MS) return Action.Wait(WAIT_STEP_MS)
            if (state.requestedDurationMs != FALLBACK_DURATION_MS) {
                return Action.Fetch(FALLBACK_DURATION_MS, cursor = state.cursor)
            }
        }
        if (state.emptyRetries >= MAX_EMPTY_RETRIES) return GiveUp
        val duration = if (realDurationMs > 0) realDurationMs else FALLBACK_DURATION_MS
        return Action.Fetch(duration, cursor = state.cursor)
    }
}
