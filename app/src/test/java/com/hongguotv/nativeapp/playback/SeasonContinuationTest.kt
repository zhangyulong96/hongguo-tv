// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 「自动播放下一季」设置与自动连播总开关的组合判据回归测试。 */
class SeasonContinuationTest {
    @Test fun defaultMatchesPreviousAutoNextSeasonBehavior() {
        assertTrue(SeasonContinuation.DEFAULT_AUTO_NEXT_SEASON)
    }

    @Test fun nextSeasonRequiresBothAutoNextAndSettingEnabled() {
        assertTrue(SeasonContinuation.shouldResolveNextSeason(true, true))
        assertFalse(SeasonContinuation.shouldResolveNextSeason(true, false))
        assertFalse(SeasonContinuation.shouldResolveNextSeason(false, true))
        assertFalse(SeasonContinuation.shouldResolveNextSeason(false, false))
    }

    @Test fun settingIsStableAcrossReads() {
        val before = SeasonContinuation.shouldResolveNextSeason(true, SeasonContinuation.DEFAULT_AUTO_NEXT_SEASON)
        assertEquals(before, SeasonContinuation.shouldResolveNextSeason(true, SeasonContinuation.DEFAULT_AUTO_NEXT_SEASON))
    }
}
