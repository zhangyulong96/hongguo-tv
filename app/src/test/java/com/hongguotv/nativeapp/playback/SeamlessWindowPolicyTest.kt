// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.hongguotv.nativeapp.playback.SeamlessWindowPolicy.State

/** 无缝连播滚动窗口判据的回归测试：参数来自电视（OBE_C5Ultra）1.1.7 实测定版。 */
class SeamlessWindowPolicyTest {
    private val p = SeamlessWindowPolicy
    private val lim = SeamlessWindowPolicy.Limits

    private fun canAppendBase(
        windowSize: Int = 2,
        appendedKey: String = "old:1080",
        key: String = "next:1080",
        state: SeamlessWindowPolicy.State = State.READY,
        currentMediaId: String? = "101",
        expectedMediaId: String = "101",
        updating: Boolean = false,
    ) = p.canAppend(windowSize, appendedKey, key, state, currentMediaId, expectedMediaId, updating)

    @Test fun appendAcceptsOnlyReadyMatchingWindow() {
        assertTrue(canAppendBase())
        assertTrue(canAppendBase(windowSize = 1))
        assertEquals(2, lim.MAX_WINDOW_SIZE)
    }

    @Test fun appendRejectsDuplicateKeyUpdatingOverflowAndWrongMedia() {
        assertFalse(canAppendBase(appendedKey = "next:1080"))
        assertFalse(canAppendBase(updating = true))
        assertFalse(canAppendBase(windowSize = 3))
        assertFalse(canAppendBase(state = State.BUFFERING))
        assertFalse(canAppendBase(state = State.OTHER))
        assertFalse(canAppendBase(currentMediaId = null))
        assertFalse(canAppendBase(currentMediaId = "100"))
    }

    @Test fun appendBlockerReportsWhyTrimRaceRejectedAppend() {
        assertEquals("updating", p.appendBlocker(1, "", "next:1080", State.READY, "101", "101", true))
        assertEquals("windowSize=3", p.appendBlocker(3, "", "next:1080", State.READY, "101", "101"))
        assertEquals("duplicateKey=next:1080", p.appendBlocker(1, "next:1080", "next:1080", State.READY, "101", "101"))
        assertEquals("state=BUFFERING", p.appendBlocker(1, "", "next:1080", State.BUFFERING, "101", "101"))
        assertEquals("mediaId=100 expected=101", p.appendBlocker(1, "", "next:1080", State.READY, "100", "101"))
        assertEquals(null, p.appendBlocker(1, "", "next:1080", State.READY, "101", "101"))
    }

    private fun canTrimBase(
        updating: Boolean = false,
        playbackReady: Boolean = true,
        playError: Boolean = false,
        state: SeamlessWindowPolicy.State = State.READY,
        windowSize: Int = 2,
        currentIndex: Int = 1,
        positionMs: Long = 3_000L,
    ) = p.canTrim(updating, playbackReady, playError, state, windowSize, currentIndex, positionMs)

    @Test fun trimRequiresStableThreeSecondsAfterCrossing() {
        assertTrue(canTrimBase())
        assertTrue(canTrimBase(positionMs = lim.TRIM_DELAY_MS))
        assertEquals(3_000L, lim.TRIM_DELAY_MS)
    }

    @Test fun trimRejectsEarlyOrUnsafeStates() {
        assertFalse(canTrimBase(updating = true))
        assertFalse(canTrimBase(playbackReady = false))
        assertFalse(canTrimBase(playError = true))
        assertFalse(canTrimBase(state = State.BUFFERING))
        assertFalse(canTrimBase(state = State.OTHER))
        assertFalse(canTrimBase(windowSize = 1))
        assertFalse(canTrimBase(currentIndex = 0))
        assertFalse(canTrimBase(positionMs = 2_999L))
    }

    @Test fun stallSignalCoversReadyFrozenAndBufferingWithoutData() {
        assertTrue(p.isFrozen(State.READY, 10_000L, 10_000L))
        assertTrue(p.isFrozen(State.READY, 10_000L, 10_005L))
        assertFalse(p.isFrozen(State.READY, 10_000L, 10_006L))
        assertFalse(p.isFrozen(State.BUFFERING, 10_000L, 10_000L))

        assertTrue(p.isNoBuffer(State.BUFFERING, 10_000L, 11_000L))
        assertFalse(p.isNoBuffer(State.BUFFERING, 10_000L, 11_001L))
        assertFalse(p.isNoBuffer(State.READY, 10_000L, 10_000L))

        assertTrue(p.stallSignal(true, false, true, 2, State.READY, 10_000L, 10_000L, 10_000L))
        assertTrue(p.stallSignal(true, false, true, 2, State.BUFFERING, 10_000L, 10_500L, -1L))
        assertFalse(p.stallSignal(true, false, false, 2, State.READY, 10_000L, 10_000L, 10_000L))
        assertFalse(p.stallSignal(true, true, true, 2, State.READY, 10_000L, 10_000L, 10_000L))
        assertFalse(p.stallSignal(true, false, true, 1, State.READY, 10_000L, 10_000L, 10_000L))
        assertEquals(3, lim.STALL_TICKS_TO_REBUILD)
    }

    private fun gate(
        foreground: Boolean = true,
        playing: Boolean = true,
        playError: Boolean = false,
        sleepStopped: Boolean = false,
        hasNextEpisode: Boolean = true,
        windowSize: Int = 1,
        appendedKey: String = "",
        key: String = "102:1080",
        slotFresh: Boolean = false,
        prefetchInFlight: Boolean = false,
        nowMs: Long = 10_000L,
        readySinceMs: Long = 8_000L,
        positionMs: Long = 2_000L,
        bufferedPositionMs: Long = 10_000L,
        attempts: Int = 0,
        lastAttemptMs: Long = 0L,
        metered: Boolean = false,
        networkAvailable: Boolean = true,
    ) = SeamlessWindowPolicy.PrefetchGate(
        foreground, playing, playError, sleepStopped, hasNextEpisode,
        windowSize, appendedKey, key, slotFresh, prefetchInFlight,
        nowMs, readySinceMs, positionMs, bufferedPositionMs, attempts,
        lastAttemptMs, metered, networkAvailable,
    )

    @Test fun prefetchHappyPathAndBoundaries() {
        assertTrue(p.canPrefetch(gate()))
        assertTrue(p.canPrefetch(gate(nowMs = 8_000L + lim.READY_GRACE_MS)))
        assertTrue(p.canPrefetch(gate(bufferedPositionMs = 2_000L + lim.MIN_AHEAD_BUFFER_MS)))
        assertTrue(p.canPrefetch(gate(attempts = lim.MAX_PREFETCH_ATTEMPTS - 1, lastAttemptMs = 10_000L - lim.PREFETCH_RETRY_INTERVAL_MS)))
        assertTrue(p.canPrefetch(gate(attempts = 1, lastAttemptMs = 10_000L - lim.PREFETCH_RETRY_INTERVAL_MS)))
    }

    @Test fun prefetchRejectsAllGates() {
        assertFalse(p.canPrefetch(gate(foreground = false)))
        assertFalse(p.canPrefetch(gate(playing = false)))
        assertFalse(p.canPrefetch(gate(playError = true)))
        assertFalse(p.canPrefetch(gate(sleepStopped = true)))
        assertFalse(p.canPrefetch(gate(hasNextEpisode = false)))
        assertFalse(p.canPrefetch(gate(windowSize = 2, appendedKey = "102:1080")))
        // 滚动窗口已有两段且已追加过，任一轮预取都不重复发起
        assertFalse(p.canPrefetch(gate(windowSize = 2, appendedKey = "other:1080")))
        assertFalse(p.canPrefetch(gate(slotFresh = true)))
        assertFalse(p.canPrefetch(gate(prefetchInFlight = true)))
        assertFalse(p.canPrefetch(gate(readySinceMs = 0L)))
        assertFalse(p.canPrefetch(gate(nowMs = 8_000L + lim.READY_GRACE_MS - 1)))
        assertFalse(p.canPrefetch(gate(bufferedPositionMs = 2_000L + lim.MIN_AHEAD_BUFFER_MS - 1)))
        assertFalse(p.canPrefetch(gate(attempts = lim.MAX_PREFETCH_ATTEMPTS)))
        assertFalse(p.canPrefetch(gate(attempts = 1, lastAttemptMs = 10_000L - lim.PREFETCH_RETRY_INTERVAL_MS + 1)))
        assertFalse(p.canPrefetch(gate(metered = true)))
        assertFalse(p.canPrefetch(gate(networkAvailable = false)))
    }

    @Test fun controllerStateResetsCleanly() {
        val c = SeamlessTimelineController({ it.run() })
        assertEquals(0, c.size)
        assertEquals("", c.appendKey)
        assertNotNull(c.reset())
        assertEquals(0, c.size)
        assertEquals(0, c.size)
        assertEquals("", c.appendKey)
        c.clear()
        assertEquals(0, c.size)
        assertEquals("", c.appendKey)
        c.resetStall()
    }
}
