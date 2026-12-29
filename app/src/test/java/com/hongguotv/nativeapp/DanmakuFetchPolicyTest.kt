// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 弹幕空页/片长策略回归：等真实片长、空页不推游标原地重试、真实片长到位重拉。 */
class DanmakuFetchPolicyTest {
    @Test fun waitsForRealDurationBeforeFallback() {
        val first = DanmakuFetchPolicy.next(0L, DanmakuFetchPolicy.State())
        assertTrue(first is DanmakuFetchPolicy.Action.Wait)
        assertEquals(DanmakuFetchPolicy.WAIT_STEP_MS, (first as DanmakuFetchPolicy.Action.Wait).ms)
        val fallback = DanmakuFetchPolicy.next(0L, DanmakuFetchPolicy.State(waitedMs = DanmakuFetchPolicy.MAX_WAIT_MS))
        assertEquals(DanmakuFetchPolicy.Action.Fetch(DanmakuFetchPolicy.FALLBACK_DURATION_MS, 0L), fallback)
    }

    @Test fun fetchesWithRealDurationAndSteadyCursor() {
        assertEquals(
            DanmakuFetchPolicy.Action.Fetch(64100L, 0L),
            DanmakuFetchPolicy.next(64100L, DanmakuFetchPolicy.State()))
        assertEquals(
            DanmakuFetchPolicy.Action.Fetch(64100L, 64000L),
            DanmakuFetchPolicy.next(64100L, DanmakuFetchPolicy.State(cursor = 64000L, requestedDurationMs = 64100L)))
    }

    @Test fun realDurationAfterFallbackRestartsFromZero() {
        val state = DanmakuFetchPolicy.State(
            cursor = 128000L,
            requestedDurationMs = DanmakuFetchPolicy.FALLBACK_DURATION_MS,
            waitedMs = DanmakuFetchPolicy.MAX_WAIT_MS)
        assertEquals(DanmakuFetchPolicy.Action.Fetch(64100L, 0L), DanmakuFetchPolicy.next(64100L, state))
    }

    @Test fun emptyPageRetriesSameCursorThenGivesUp() {
        var state = DanmakuFetchPolicy.State(cursor = 0L, requestedDurationMs = 64100L)
        for (i in 1..DanmakuFetchPolicy.MAX_EMPTY_RETRIES) {
            assertEquals(DanmakuFetchPolicy.Action.Fetch(64100L, 0L), DanmakuFetchPolicy.next(64100L, state))
            state = state.copy(emptyRetries = i)
        }
        assertEquals(DanmakuFetchPolicy.GiveUp, DanmakuFetchPolicy.next(64100L, state))
    }

    @Test fun durationChangeRestartsEvenAfterEmptyRetries() {
        val state = DanmakuFetchPolicy.State(
            cursor = 64000L,
            requestedDurationMs = DanmakuFetchPolicy.FALLBACK_DURATION_MS,
            emptyRetries = DanmakuFetchPolicy.MAX_EMPTY_RETRIES)
        assertEquals(DanmakuFetchPolicy.Action.Fetch(64100L, 0L), DanmakuFetchPolicy.next(64100L, state))
    }
}
