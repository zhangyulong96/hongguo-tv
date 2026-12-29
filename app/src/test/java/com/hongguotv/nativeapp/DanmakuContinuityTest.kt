// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 弹幕跨集接续判据回归：保留在屏弹道、重置新集时钟、行占用不依赖时间基。 */
class DanmakuContinuityTest {
    private fun shot(row: Int, x: Float, textWidth: Float = 200f) =
        DanmakuContinuity.Shot("弹幕", textWidth, x, row)

    @Test fun bridgeResetsClocksOnly() {
        val c = DanmakuContinuity.bridgeClock()
        assertEquals(0L, c.playheadMs)
        assertEquals(0L, c.nextLoopEmitMs)
        assertEquals(0L, c.lastPlayheadMs)
    }

    @Test fun dtDoesNotJumpOnEpisodeClockDrop() {
        assertEquals(0L, DanmakuContinuity.dtOf(head = 0L, prevHead = 62_000L, wallDt = 16L, videoClock = true))
        assertEquals(0L, DanmakuContinuity.dtOf(head = 60_500L, prevHead = 62_000L, wallDt = 16L, videoClock = true))
        assertEquals(16L, DanmakuContinuity.dtOf(head = 1_016L, prevHead = 1_000L, wallDt = 16L, videoClock = true))
        assertEquals(300L, DanmakuContinuity.dtOf(head = 5_000L, prevHead = 1_000L, wallDt = 16L, videoClock = true))
        assertEquals(16L, DanmakuContinuity.dtOf(head = 0L, prevHead = 62_000L, wallDt = 16L, videoClock = false))
    }

    @Test fun rowOccupiedUsesCurrentXAcrossEpisodeBoundary() {
        val shots = listOf(shot(row = 0, x = 900f, textWidth = 200f), shot(row = 1, x = -250f, textWidth = 200f))
        // 第 0 行新弹幕尾部仍在右缘内，间距 30f 未留足
        assertTrue(DanmakuContinuity.rowOccupied(shots, 0, 1080f, 30f))
        // 第 1 行已完全离开右缘，新弹幕可进入
        assertFalse(DanmakuContinuity.rowOccupied(shots, 1, 1080f, 30f))
        assertFalse(DanmakuContinuity.rowOccupied(shots, 0, 1200f, 30f))
    }
}
