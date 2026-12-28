// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

/** 视频解码方式：自动（硬件优先+兼容放宽+软解兜底）、硬解、软解优先、强制软解。 */
internal enum class DecoderMode(val key: String, val label: String) {
    AUTO("auto", "自动（推荐）"),
    HARDWARE("hardware", "硬解优先"),
    SOFTWARE_FIRST("software_first", "软解优先"),
    SOFTWARE("software", "强制软解");

    companion object {
        fun fromKey(key: String?) = entries.firstOrNull { it.key == key } ?: AUTO
    }
}
