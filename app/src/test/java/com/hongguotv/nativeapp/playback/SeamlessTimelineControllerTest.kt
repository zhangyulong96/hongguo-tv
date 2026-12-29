// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.playback

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.source.MediaSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/** 用轻量动态代理驱动 ExoPlayer 接口，验证滚动窗口控制器与业务等价的时序行为。 */
class SeamlessTimelineControllerTest {
    private fun defaultValue(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        else -> null
    }

    private fun fakePlayer(
        state: Int = Player.STATE_READY,
        playWhenReady: Boolean = true,
        position: Long = 0L,
        buffered: Long = 0L,
        mediaId: String? = "101",
        index: Int = 0,
    ): Player = Proxy.newProxyInstance(
        Player::class.java.classLoader, arrayOf<Class<*>>(Player::class.java),
    ) { proxy, method, args ->
        when (method.name) {
            "getPlaybackState" -> state
            "getPlayWhenReady" -> playWhenReady
            "getCurrentPosition" -> position
            "getBufferedPosition" -> buffered
            "getCurrentMediaItem" -> mediaId?.let { MediaItem.Builder().setMediaId(it).build() }
            "getCurrentMediaItemIndex" -> index
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.get(0)
            "toString" -> "FakePlayer"
            else -> defaultValue(method.returnType)
        }
    } as Player

    private fun fakeSource(): MediaSource = Proxy.newProxyInstance(
        MediaSource::class.java.classLoader, arrayOf<Class<*>>(MediaSource::class.java),
    ) { _, method, _ -> defaultValue(method.returnType) }
        as MediaSource

    private fun controllerWith(
        windowSize: Int = 1,
        post: (Runnable) -> Unit = { it.run() },
    ): SeamlessTimelineController {
        val c = SeamlessTimelineController(post)
        c.reset().apply { repeat(windowSize) { addMediaSource(fakeSource()) } }
        return c
    }

    @Test fun tryAppendOnlyWhenReadyAndMediaMatches() {
        val c = controllerWith()
        val p = fakePlayer()
        var factoryCalls = 0
        val factory = { factoryCalls++; fakeSource() }
        assertTrue(c.tryAppend(p, "k1", "101", "102", factory))
        assertEquals(2, c.size)
        assertEquals("k1", c.appendKey)
        assertEquals(1, factoryCalls)

        assertFalse(c.tryAppend(p, "k1", "101", "102", factory))
        assertFalse(c.tryAppend(p, "k2", "100", "102", factory))
        assertFalse(c.tryAppend(fakePlayer(state = Player.STATE_BUFFERING), "k2", "101", "102", factory))
        assertFalse(c.tryAppend(p, "k2", "101", "102") { null })
        assertEquals(1, factoryCalls)
        assertEquals("k1", c.appendKey)
    }

    @Test fun tryAppendRetrySucceedsAfterTrimLockAndLogsSkipOnce() {
        val queued = ArrayList<Runnable>()
        val logs = ArrayList<String>()
        val c = SeamlessTimelineController({ queued.add(it) }) { logs.add(it) }
        c.reset().apply { repeat(2) { addMediaSource(fakeSource()) } }
        assertTrue(c.trimIfStable(fakePlayer(position = 3_000L, index = 1), true, false, {}))
        assertEquals("", c.appendKey)
        var factoryCalls = 0
        val factory = { factoryCalls++; fakeSource() }
        assertFalse(c.tryAppend(fakePlayer(), "k1", "101", "102", factory))
        assertFalse(c.tryAppend(fakePlayer(), "k1", "101", "102", factory))
        assertEquals(2, logs.size)
        assertEquals("Next episode append skipped reason=updating", logs.last())
        queued.removeAt(0).run()
        assertTrue(c.tryAppend(fakePlayer(), "k1", "101", "102", factory))
        assertEquals(2, c.size)
        assertEquals(1, factoryCalls)
        assertEquals("Next episode appended to timeline size=2 episode=102", logs.last())
    }

    @Test fun trimWaitsForThreeSecondsAndReleasesLockOnPost() {
        val queued = ArrayList<Runnable>()
        val c = controllerWith(windowSize = 2, post = { queued.add(it) })
        var trimmed = false
        val onTrimmed = { trimmed = true }
        assertEquals(2, c.size)

        assertFalse(c.trimIfStable(fakePlayer(position = 2_999L, index = 1), true, false, onTrimmed))
        assertEquals(2, c.size)
        assertTrue(c.trimIfStable(fakePlayer(position = 3_000L, index = 1), true, false, onTrimmed))
        assertEquals(1, c.size)
        assertEquals("", c.appendKey)
        // 窗口锁未释放时不能再 trim
        assertFalse(c.trimIfStable(fakePlayer(position = 6_000L, index = 0), true, false, onTrimmed))
        assertEquals(1, queued.size)
        assertFalse(trimmed)
        queued.removeAt(0).run()
        assertTrue(trimmed)
    }

    @Test fun recordStallTriggersOnlyAfterThreeConsecutiveStalledTicks() {
        val c = controllerWith(windowSize = 2)
        val p = fakePlayer(position = 10_000L, buffered = 10_000L)
        // 每组第 1 个 tick 只记录 lastStallPos 基准（初始 -1L），随后连续 3 个冻结 tick 触发重建
        assertFalse(c.recordStall(p, true, false))
        assertFalse(c.recordStall(p, true, false))
        assertFalse(c.recordStall(p, true, false))
        assertTrue(c.recordStall(p, true, false))
        // 触发后计数与基准均归零，重新累计
        assertFalse(c.recordStall(p, true, false))
        assertFalse(c.recordStall(p, true, false))
        assertFalse(c.recordStall(p, true, false))
        assertTrue(c.recordStall(p, true, false))

        // 有明显推进时重置计数，回到基准后再累计 3 次
        assertFalse(c.recordStall(fakePlayer(position = 10_010L, buffered = 10_010L), true, false))
        assertFalse(c.recordStall(p, true, false))
        assertFalse(c.recordStall(p, true, false))
        assertFalse(c.recordStall(p, true, false))
        assertTrue(c.recordStall(p, true, false))
        // playError 打断停滞计数并清空基准
        assertFalse(c.recordStall(p, true, true))
        assertFalse(c.recordStall(p, true, false))
        assertFalse(c.recordStall(p, true, false))
        assertFalse(c.recordStall(p, true, false))
        assertTrue(c.recordStall(p, true, false))
    }

    @Test fun recordStallCatchesBufferingWithNoBufferedAhead() {
        val c = controllerWith(windowSize = 2)
        val p = fakePlayer(state = Player.STATE_BUFFERING, position = 10_000L, buffered = 11_000L)
        assertFalse(c.recordStall(p, true, false))
        assertFalse(c.recordStall(p, true, false))
        assertTrue(c.recordStall(p, true, false))

        val healthy = fakePlayer(state = Player.STATE_BUFFERING, position = 10_000L, buffered = 11_001L)
        assertFalse(c.recordStall(healthy, true, false))
        assertFalse(c.recordStall(healthy, true, false))
        assertFalse(c.recordStall(healthy, true, false))
    }

    @Test fun singleItemWindowNeverTriggersRebuild() {
        val c = controllerWith(windowSize = 1)
        val p = fakePlayer(position = 10_000L, buffered = 10_000L)
        repeat(5) { assertFalse(c.recordStall(p, true, false)) }
    }
}
