// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.StateListDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.ListView
import android.widget.TextView
import java.lang.ref.WeakReference
import java.time.LocalDate
import java.time.ZoneId
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan

/** 单套主题的完整配色，以 0xAARRGGBB 整数保存，JVM 单测可直接核算 WCAG 对比度。 */
internal data class TvPalette(
    val background: Int, val surface: Int, val raised: Int,
    val accent: Int, val text: Int, val muted: Int, val outline: Int, val focus: Int
) {
    val isLight: Boolean get() = contrast(background, WHITE) < contrast(background, BLACK)

    fun contrast(a: Int, b: Int): Double {
        fun luminance(c: Int): Double {
            val channels = listOf((c ushr 16) and 0xff, (c ushr 8) and 0xff, c and 0xff).map { v ->
                val s = v / 255.0
                if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
            }
            return 0.2126 * channels[0] + 0.7152 * channels[1] + 0.0722 * channels[2]
        }
        val x = luminance(a); val y = luminance(b)
        return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05)
    }

    companion object {
        const val WHITE = -1 // 0xFFFFFFFF
        const val BLACK = 0xFF000000.toInt()
        fun rgb(r: Int, g: Int, b: Int) = (0xFF000000.toInt() or (r shl 16) or (g shl 8) or b)
    }
}

/** 主题契约：每套主题是一个预先实例化的单例对象，由 ThemeCatalog 注册后供全局按 key 查用。 */
internal interface ThemeDefinition {
    val key: String
    val label: String
    val palette: TvPalette
}

private fun themePalette(
    background: Int, surface: Int, raised: Int,
    accent: Int, text: Int, muted: Int, outline: Int, focus: Int
) = TvPalette(background, surface, raised, accent, text, muted, outline, focus)

internal object LightTheme : ThemeDefinition {
    override val key = "light"
    override val label = "日间亮白"
    override val palette = themePalette(
        TvPalette.rgb(245, 247, 250), TvPalette.rgb(255, 255, 255), TvPalette.rgb(232, 237, 244),
        TvPalette.rgb(188, 66, 28), TvPalette.rgb(23, 28, 36), TvPalette.rgb(74, 86, 104),
        TvPalette.rgb(210, 218, 229), TvPalette.rgb(23, 28, 36))
}

internal object PaperTheme : ThemeDefinition {
    override val key = "paper"
    override val label = "暖纸书卷"
    override val palette = themePalette(
        TvPalette.rgb(244, 239, 229), TvPalette.rgb(255, 252, 246), TvPalette.rgb(232, 224, 209),
        TvPalette.rgb(160, 72, 33), TvPalette.rgb(44, 35, 26), TvPalette.rgb(98, 84, 68),
        TvPalette.rgb(210, 199, 181), TvPalette.rgb(44, 35, 26))
}

internal object DarkTheme : ThemeDefinition {
    override val key = "dark"
    override val label = "经典深色"
    override val palette = themePalette(
        TvPalette.rgb(11, 15, 21), TvPalette.rgb(23, 30, 40), TvPalette.rgb(32, 42, 54),
        TvPalette.rgb(255, 137, 100), TvPalette.rgb(243, 244, 246), TvPalette.rgb(147, 160, 178),
        TvPalette.rgb(43, 55, 70), TvPalette.WHITE)
}

internal object EyeTheme : ThemeDefinition {
    override val key = "eye"
    override val label = "夜间护眼"
    override val palette = themePalette(
        TvPalette.rgb(26, 20, 12), TvPalette.rgb(37, 29, 18), TvPalette.rgb(51, 39, 25),
        TvPalette.rgb(224, 164, 88), TvPalette.rgb(240, 226, 200), TvPalette.rgb(180, 157, 122),
        TvPalette.rgb(64, 49, 32), TvPalette.WHITE)
}

internal object TealTheme : ThemeDefinition {
    override val key = "teal"
    override val label = "青灰夜读"
    override val palette = themePalette(
        TvPalette.rgb(16, 32, 30), TvPalette.rgb(24, 48, 44), TvPalette.rgb(34, 64, 58),
        TvPalette.rgb(127, 212, 176), TvPalette.rgb(230, 242, 236), TvPalette.rgb(154, 187, 176),
        TvPalette.rgb(45, 79, 72), TvPalette.WHITE)
}

internal object OceanTheme : ThemeDefinition {
    override val key = "ocean"
    override val label = "深海蓝调"
    override val palette = themePalette(
        TvPalette.rgb(10, 22, 38), TvPalette.rgb(18, 36, 58), TvPalette.rgb(28, 52, 80),
        TvPalette.rgb(92, 184, 240), TvPalette.rgb(232, 243, 255), TvPalette.rgb(154, 186, 216),
        TvPalette.rgb(43, 70, 100), TvPalette.WHITE)
}

internal object ForestTheme : ThemeDefinition {
    override val key = "forest"
    override val label = "松林墨绿"
    override val palette = themePalette(
        TvPalette.rgb(12, 28, 22), TvPalette.rgb(21, 43, 34), TvPalette.rgb(32, 60, 48),
        TvPalette.rgb(124, 208, 152), TvPalette.rgb(233, 245, 236), TvPalette.rgb(158, 192, 171),
        TvPalette.rgb(47, 80, 65), TvPalette.WHITE)
}

internal object PlumTheme : ThemeDefinition {
    override val key = "plum"
    override val label = "暮紫夜读"
    override val palette = themePalette(
        TvPalette.rgb(26, 17, 36), TvPalette.rgb(42, 28, 56), TvPalette.rgb(60, 41, 78),
        TvPalette.rgb(206, 148, 236), TvPalette.rgb(244, 234, 252), TvPalette.rgb(186, 166, 206),
        TvPalette.rgb(78, 57, 98), TvPalette.WHITE)
}

/** 自动模式项（仅用于选择列表，实际配色由 Daylight 映射到白天/夜间主题单例）。 */
internal object AutoTheme : ThemeDefinition {
    override val key get() = ThemeCatalog.AUTO_KEY
    override val label = "自动（日出日落）"
    override val palette get() = LightTheme.palette
}

/**
 * 主题注册表：所有主题单例在初始化时注册一次；调用方只按 key 查已注册实例，绝不在调用处构造。
 * 新增主题 = 定义一个 ThemeDefinition 单例 + 在 init 中 register 一次，
 * 选择列表、默认回退、对比度校验和全局换肤自动包含它。
 */
internal object ThemeCatalog {
    const val AUTO_KEY = "auto"
    private const val DEFAULT_KEY = "dark"
    private const val DAY_KEY = "light"
    private const val NIGHT_KEY = "eye"
    private val entries = LinkedHashMap<String, ThemeDefinition>()
    private var themeSnapshot: List<ThemeDefinition> = emptyList()
    private var optionSnapshot: List<ThemeDefinition> = listOf(AutoTheme)

    init {
        register(LightTheme); register(PaperTheme); register(DarkTheme); register(EyeTheme)
        register(TealTheme); register(OceanTheme); register(ForestTheme); register(PlumTheme)
    }

    fun register(definition: ThemeDefinition) {
        require(definition.key !in entries && definition.key != AUTO_KEY) { "重复或保留的主题 key: ${definition.key}" }
        entries[definition.key] = definition
        themeSnapshot = entries.values.toList()
        optionSnapshot = listOf(AutoTheme) + themeSnapshot
    }

    val themes: List<ThemeDefinition> get() = themeSnapshot
    val options: List<ThemeDefinition> get() = optionSnapshot

    fun fromKey(key: String?): ThemeDefinition = entries[key] ?: entries.getValue(DEFAULT_KEY)
    fun dayFromKey(key: String?): ThemeDefinition = entries[key] ?: entries.getValue(DAY_KEY)
    fun nightFromKey(key: String?): ThemeDefinition = entries[key] ?: entries.getValue(NIGHT_KEY)

    fun effective(modeKey: String?, dayKey: String?, nightKey: String?, now: Long = System.currentTimeMillis()): ThemeDefinition =
        if (modeKey == AUTO_KEY) if (Daylight.isDay(now)) dayFromKey(dayKey) else nightFromKey(nightKey)
        else fromKey(modeKey)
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

    /** solarMinutes 已含时区偏移，基准必须是当地 00:00，否则 UTC+8 会整体晚 8 小时。 */
    private fun localDayStart(day: LocalDate): Long =
        day.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    fun isDay(now: Long = System.currentTimeMillis()): Boolean {
        val day = LocalDate.now(ZoneId.systemDefault())
        val (rise, set) = solarMinutes(day)
        val base = localDayStart(day)
        return now >= base + rise * 60000 && now < base + set * 60000
    }

    fun label(now: Long = System.currentTimeMillis()): String {
        val day = LocalDate.now(ZoneId.systemDefault())
        val (rise, set) = solarMinutes(day)
        val calendar = Calendar.getInstance().apply { timeInMillis = localDayStart(day); add(Calendar.MINUTE, rise.toInt()) }
        val hh = "%02d:%02d".format(calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.MINUTE))
        val end = Calendar.getInstance().apply { timeInMillis = localDayStart(day); add(Calendar.MINUTE, set.toInt()) }
        val ss = "%02d:%02d".format(end.get(Calendar.HOUR_OF_DAY), end.get(Calendar.MINUTE))
        return "日出 $hh / 日落 $ss"
    }
}

/**
 * 主题切换唯一入口：一次替换 TvStyle 全部颜色，并重新着色当前已显示的弹窗；
 * 页面重建后所有控件自然读取新配色，无需逐控件修改。
 */
internal object ThemeApplier {
    var active: ThemeDefinition = ThemeCatalog.fromKey("dark")
        private set
    var activeModeKey: String = "dark"
        private set
    var activeDayKey: String = "light"
        private set
    var activeNightKey: String = "eye"
        private set
    val isLight: Boolean get() = active.palette.isLight

    /** 扩展点：任何模块只订阅变化，不必知道主题从哪来、有多少套。 */
    fun interface Listener { fun onThemeChanged(theme: ThemeDefinition) }
    private val listeners = mutableListOf<WeakReference<Listener>>()
    private var showingDialog: WeakReference<Dialog>? = null

    fun addListener(listener: Listener) {
        listeners.removeAll { it.get() == null || it.get() === listener }
        listeners.add(WeakReference(listener))
    }

    /** 一次替换全局配色、窗口底色与已显示弹窗，并广播给订阅者。 */
    fun apply(modeKey: String?, dayKey: String?, nightKey: String?, now: Long = System.currentTimeMillis()): Boolean {
        val mode = modeKey ?: "dark"
        val day = dayKey ?: "light"
        val night = nightKey ?: "eye"
        val theme = ThemeCatalog.effective(mode, day, night, now)
        val changed = activeModeKey != mode || activeDayKey != day || activeNightKey != night || active !== theme
        activeModeKey = mode; activeDayKey = day; activeNightKey = night; active = theme
        val p = theme.palette
        TvStyle.background = p.background
        TvStyle.surface = p.surface
        TvStyle.raised = p.raised
        TvStyle.accent = p.accent
        TvStyle.text = p.text
        TvStyle.muted = p.muted
        TvStyle.outline = p.outline
        TvStyle.focus = p.focus
        if (changed) {
            restyleShowingDialog()
            listeners.removeAll { it.get() == null }
            listeners.forEach { it.get()?.onThemeChanged(theme) }
        }
        return changed
    }

    fun applyToWindow(activity: Activity) {
        activity.window.decorView.setBackgroundColor(TvStyle.background)
        @Suppress("DEPRECATION")
        activity.window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            if (isLight) View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR else 0
    }

    /** 弹窗创建时登记并套用当前主题；主题切换时由 restyleShowingDialog 一次性换肤。 */
    fun styleDialog(dialog: Dialog) {
        showingDialog = WeakReference(dialog)
        val window = dialog.window ?: return
        val context = dialog.context
        window.setBackgroundDrawable(TvStyle.shape(context, TvStyle.surface, TvStyle.outline, 12))
        val res = context.resources
        val buttons = listOf("button1", "button2", "button3")
            .map { res.getIdentifier(it, "id", "android") }.filter { it != 0 }.toSet()
        val focusBg = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), TvStyle.shape(context, TvStyle.raised, TvStyle.focus, 6))
            addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
        }
        fun tint(view: View) {
            if (view is TextView) {
                if (view.id in buttons) { view.setTextColor(TvStyle.accent); view.background = focusBg }
                else view.setTextColor(TvStyle.text)
            }
            if (view is AbsListView) {
                view.selector = focusBg
                view.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
                    override fun onChildViewAdded(parent: View, child: View) = tint(child)
                    override fun onChildViewRemoved(parent: View, child: View) = Unit
                })
            }
            if (view is ListView) {
                view.divider = ColorDrawable(TvStyle.outline)
                view.dividerHeight = 1
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) tint(view.getChildAt(i))
        }
        tint(window.decorView)
    }

    fun restyleShowingDialog() {
        val dialog = showingDialog?.get()
        showingDialog = null
        if (dialog?.isShowing == true) styleDialog(dialog)
    }
}
