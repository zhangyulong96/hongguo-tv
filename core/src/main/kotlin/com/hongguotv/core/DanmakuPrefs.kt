// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/** 弹幕视觉参数表（索引存储；字号/速度连续可调，档位值与文案集中在此，UI 与渲染层共用）。 */
object DanmakuPrefs {
    /** 字号 12–64sp，每 1sp 一档。 */
    val textSizes: List<Float> = (12..64).map { it.toFloat() }
    /** 全程滚动时长 3–30 秒，每 0.5 秒一档（数值越小越快）。 */
    val travelSecs: List<Float> = (6..60).map { it / 2f }
    /** 行数档。 */
    val rowCounts = listOf(1, 2, 4)
    /** 透明度 alpha 档：淡 / 适中 / 不透明。 */
    val alphas = listOf(150, 230, 255)

    /** 旧三档索引（0/1/2）在连续表中的等价位置，升级迁移用。 */
    val legacySizeIndex = listOf(4, 6, 8)      // 16 / 18 / 20 sp
    val legacySpeedIndex = listOf(10, 16, 22)  // 8 / 11 / 14 s
    fun migrateSize(index: Int) = if (index in 0..2) legacySizeIndex[index] else normalize(index, textSizes.size)
    fun migrateSpeed(index: Int) = if (index in 0..2) legacySpeedIndex[index] else normalize(index, travelSecs.size)
    /** 新装默认：18sp / 11s，与旧“标准”一致。 */
    const val DEFAULT_SIZE = 6
    const val DEFAULT_SPEED = 16

    private val alphaNames = listOf("淡", "适中", "不透明")

    fun normalize(index: Int, count: Int) = index.coerceIn(0, count - 1)
    fun size(index: Int) = textSizes[normalize(index, textSizes.size)]
    fun travelSec(index: Int) = travelSecs[normalize(index, travelSecs.size)]
    fun rows(index: Int) = rowCounts[normalize(index, rowCounts.size)]
    fun alpha(index: Int) = alphas[normalize(index, alphas.size)]
    fun sizeLabel(index: Int) = "${size(index).toInt()}sp"
    fun speedLabel(index: Int): String {
        val v = travelSec(index)
        return (if (v == v.toInt().toFloat()) v.toInt().toString() else v.toString()) + "s"
    }
    fun rowsLabel(index: Int) = "${rows(index)} 行"
    fun alphaLabel(index: Int) = alphaNames[normalize(index, alphas.size)]
}
