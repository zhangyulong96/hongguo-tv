// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import kotlin.random.Random

/** 随心看推荐流抽批：优先抽上次未出现过的剧，池子用尽后重置；纯逻辑便于单元测试。 */
class RandomFeed(private val generator: () -> Random = { Random(System.nanoTime()) }) {
    private val shown = mutableSetOf<String>()
    var batch: Int = 0
        private set

    fun pick(pool: List<Series>, limit: Int = 48, minFresh: Int = 24): List<Series> {
        val unique = pool.distinctBy { it.id }
        if (unique.isEmpty()) return emptyList()
        var fresh = unique.filterNot { it.id in shown }
        if (fresh.size < minFresh) {
            shown.clear()
            fresh = unique
        }
        val picked = fresh.shuffled(generator()).take(minOf(limit, fresh.size))
        shown += picked.map { it.id }
        batch++
        return picked
    }

    fun reset() {
        shown.clear()
    }
}
