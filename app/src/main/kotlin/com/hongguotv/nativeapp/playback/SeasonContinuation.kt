// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.playback

/**
 * 自动连播下一季的开关判据，纯 Kotlin、无 Android/ExoPlayer 依赖。
 *
 * 「自动播放下一季」依附于「自动连播」总开关：总开关关闭时不会连播到当季之外；
 * 下一季开关关闭时停在当季最后一集。随心看推荐流由「随心看自动播」独立控制，
 * 不经过本判据。
 */
object SeasonContinuation {
    /** 默认开启，与加入设置前的自动连播下一季行为一致。 */
    const val DEFAULT_AUTO_NEXT_SEASON = true

    fun shouldResolveNextSeason(autoNext: Boolean, autoNextSeasonEnabled: Boolean): Boolean =
        autoNext && autoNextSeasonEnabled
}
