// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.graphics.Color
import java.time.LocalDate
import java.time.ZoneId
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/** 视觉主题：日间亮白、经典深色、夜间护眼、青灰夜读，及按日出日落自动切换。 */
internal enum class TvTheme(val key: String, val label: String) {
    AUTO("auto", "自动（日出日落）"),
    LIGHT("light", "日间亮白"),
    DARK("dark", "经典深色"),
    EYE("eye", "夜间护眼"),
    TEAL("teal", "青灰夜读");

    fun effective(now: Long = System.currentTimeMillis()): TvTheme =
        if (this == AUTO) if (Daylight.isDay(now)) LIGHT else EYE else this

    companion object {
        fun fromKey(key: String?) = entries.firstOrNull { it.key == key } ?: DARK
    }
}

/** 近似日出日落（NOAA 简化模型）；默认按东八区/华东纬度估算，无需定位权限。 */
internal object Daylight {
    private const val LATITUDE = 31.23
    private const val ZENITH = 90.833

    private fun solarMinutes(day: LocalDate): Pair<Double, Double> {
        val zone = ZoneId.systemDefault()
        val offsetHours = zone.rules.getOffset(day.atStartOfDay()).totalSeconds / 3600.0
        val lon = offsetHours * 15.0
        val n = day.dayOfYear.toDouble()
        val gamma = 2 * PI / 365 * (n - 1)
        val eqtime = 229.18 * (0.000075 + 0.001868 * cos(gamma) - 0.032077 * sin(gamma)
                - 0.014615 * cos(2 * gamma) - 0.040849 * sin(2 * gamma))
        val decl = 0.006918 - 0.399912 * cos(gamma) + 0.070257 * sin(gamma)
                - 0.006758 * cos(2 * gamma) + 0.000907 * sin(2 * gamma)
                - 0.002697 * cos(3 * gamma) + 0.00148 * sin(3 * gamma)
        val lat = LATITUDE * PI / 180
        val cosH = cos(ZENITH * PI / 180) / (cos(lat) * cos(decl)) - tan(lat) * tan(decl)
        val ha = if (cosH < -1) 180.0 else if (cosH > 1) 0.0 else acos(cosH) * 180 / PI
        val localOffset = offsetHours * 60
        return (720 - 4 * (lon + ha) - eqtime + localOffset) to (720 - 4 * (lon - ha) - eqtime + localOffset)
    }

    private fun localDayStartUtc(day: LocalDate): Long =
        day.atStartOfDay(ZoneId.of("UTC")).toInstant().toEpochMilli()

    fun isDay(now: Long = System.currentTimeMillis()): Boolean {
        val day = LocalDate.now(ZoneId.systemDefault())
        val (rise, set) = solarMinutes(day)
        val base = localDayStartUtc(day)
        return now >= base + rise * 60000 && now < base + set * 60000
    }

    fun label(now: Long = System.currentTimeMillis()): String {
        val day = LocalDate.now(ZoneId.systemDefault())
        val (rise, set) = solarMinutes(day)
        val calendar = Calendar.getInstance().apply {
            timeInMillis = localDayStartUtc(day)
            add(Calendar.MINUTE, rise.toInt())
        }
        val hh = "%02d:%02d".format(calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.MINUTE))
        val end = Calendar.getInstance().apply {
            timeInMillis = localDayStartUtc(day)
            add(Calendar.MINUTE, set.toInt())
        }
        val ss = "%02d:%02d".format(end.get(Calendar.HOUR_OF_DAY), end.get(Calendar.MINUTE))
        return "日出 $hh / 日落 $ss"
    }
}

/** 应用到全局配色；所有读取 TvStyle.* 的控件在重建页面后自动取新色。 */
internal object TvThemeApplier {
    var activeMode: TvTheme = TvTheme.DARK
        private set
    var activeEffective: TvTheme = TvTheme.DARK
        private set

    fun apply(mode: TvTheme) {
        val effective = mode.effective()
        activeMode = mode
        activeEffective = effective
        TvStyle.background = when (effective) {
            TvTheme.LIGHT -> Color.rgb(245, 247, 250)
            TvTheme.EYE -> Color.rgb(26, 20, 12)
            TvTheme.TEAL -> Color.rgb(16, 32, 30)
            else -> Color.rgb(11, 15, 21)
        }
        TvStyle.surface = when (effective) {
            TvTheme.LIGHT -> Color.rgb(255, 255, 255)
            TvTheme.EYE -> Color.rgb(37, 29, 18)
            TvTheme.TEAL -> Color.rgb(24, 48, 44)
            else -> Color.rgb(23, 30, 40)
        }
        TvStyle.raised = when (effective) {
            TvTheme.LIGHT -> Color.rgb(232, 237, 244)
            TvTheme.EYE -> Color.rgb(51, 39, 25)
            TvTheme.TEAL -> Color.rgb(34, 64, 58)
            else -> Color.rgb(32, 42, 54)
        }
        TvStyle.accent = when (effective) {
            TvTheme.LIGHT -> Color.rgb(200, 75, 36)
            TvTheme.EYE -> Color.rgb(224, 164, 88)
            TvTheme.TEAL -> Color.rgb(127, 212, 176)
            else -> Color.rgb(255, 137, 100)
        }
        TvStyle.text = when (effective) {
            TvTheme.LIGHT -> Color.rgb(23, 28, 36)
            TvTheme.EYE -> Color.rgb(240, 226, 200)
            TvTheme.TEAL -> Color.rgb(230, 242, 236)
            else -> Color.rgb(243, 244, 246)
        }
        TvStyle.muted = when (effective) {
            TvTheme.LIGHT -> Color.rgb(74, 86, 104)
            TvTheme.EYE -> Color.rgb(180, 157, 122)
            TvTheme.TEAL -> Color.rgb(154, 187, 176)
            else -> Color.rgb(147, 160, 178)
        }
        TvStyle.outline = when (effective) {
            TvTheme.LIGHT -> Color.rgb(210, 218, 229)
            TvTheme.EYE -> Color.rgb(64, 49, 32)
            TvTheme.TEAL -> Color.rgb(45, 79, 72)
            else -> Color.rgb(43, 55, 70)
        }
        TvStyle.focus = when (effective) {
            TvTheme.LIGHT -> TvStyle.accent
            TvTheme.EYE -> TvStyle.accent
            TvTheme.TEAL -> TvStyle.accent
            else -> Color.WHITE
        }
    }
}
