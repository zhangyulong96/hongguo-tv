package com.hongguotv.core

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class RandomFeedTest {
    private fun pool(size: Int) = (1..size).map { Series(it.toString(), "剧$it", "https://example.com/$it.jpg") }

    @Test fun `换一批优先给出未出现过的剧`() {
        val feed = RandomFeed { Random(42) }
        val first = feed.pick(pool(60), limit = 24)
        val second = feed.pick(pool(60), limit = 24)
        assertEquals(24, first.size)
        assertEquals(24, second.size)
        assertEquals(emptySet<String>(), first.map { it.id }.toSet() intersect second.map { it.id }.toSet())
        assertEquals(2, feed.batch)
    }

    @Test fun `池子用尽后重置并可重复展示`() {
        val feed = RandomFeed { Random(7) }
        val small = pool(10)
        assertEquals(10, feed.pick(small, limit = 24, minFresh = 24).size)
        val again = feed.pick(small, limit = 24, minFresh = 24)
        assertEquals(10, again.size)
        assertEquals(small.map { it.id }.toSet(), again.map { it.id }.toSet())
        assertEquals(2, feed.batch)
    }

    @Test fun `空池与重复项安全处理`() {
        val feed = RandomFeed { Random(1) }
        assertTrue(feed.pick(emptyList()).isEmpty())
        val dupes = listOf("1", "1", "2").map { Series(it, "剧$it", "https://example.com/$it.jpg") }
        assertEquals(2, feed.pick(dupes).size)
        assertEquals(1, feed.batch)
        feed.reset()
        assertEquals(2, feed.pick(dupes).size)
        assertEquals(2, feed.batch)
    }
}
