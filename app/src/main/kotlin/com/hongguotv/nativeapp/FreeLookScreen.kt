// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.hongguotv.core.ContentType
import com.hongguotv.core.Series

/** 随心看播放窗口：顶部分类栏、视频舞台+信息栏、底部操作栏，左右换剧、自动连播。 */
internal class FreeLookScreen(
    context: Context,
    private val loadCover: (ImageView, String) -> Unit,
    private val onCategory: (ContentType?) -> Unit,
    private val onRefresh: () -> Unit,
    private val onOpenFull: () -> Unit,
    private val onFavorite: () -> Unit,
) : LinearLayout(context) {
    val stage = FrameLayout(context)
    private lateinit var hero: FrameLayout
    private val poster = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        setBackgroundColor(Color.BLACK)
    }
    private val tag = label("随心看", 12f, TvStyle.accent)
    private val title = label("正在发现好剧", 22f).apply { setTypeface(null, Typeface.BOLD); maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
    private val meta = label("", 13f, TvStyle.muted).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    private val intro = label("", 14f, TvStyle.muted).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.END }
    private val status = label("正在准备随心看…", 13f).apply {
        gravity = Gravity.CENTER
        setPadding(dp(8), dp(6), dp(8), dp(6))
        background = TvStyle.shape(context, TvStyle.surface, radius = 6)
    }
    private val positionLabel = label("", 12f, TvStyle.muted).apply { gravity = Gravity.CENTER }
    private val hint = label("← → 换剧    ↑ ↓ 切换控件    OK 暂停/继续", 12f, TvStyle.muted).apply { gravity = Gravity.CENTER }
    private val categoryButtons = mutableListOf<TextView>()
    private val actionButtons = mutableListOf<TextView>()
    private var describedId: String? = null
    private var currentFavorite = false
    private var slideDirection = 1

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun label(value: String, size: Float, color: Int = TvStyle.text) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        includeFontPadding = false
    }

    private fun lp(w: Int = -1, h: Int = -2) = LayoutParams(w, h)

    private fun button(value: String, onClick: () -> Unit) = label(value, 14f).apply {
        id = View.generateViewId()
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        minHeight = dp(42)
        setPadding(dp(10), dp(8), dp(10), dp(8))
        background = TvStyle.card(context, false)
        setOnFocusChangeListener { _, _ -> paint(this) }
        setOnClickListener { onClick() }
    }

    private fun paint(b: TextView) {
        b.background = if (b.isSelected) TvStyle.shape(context, TvStyle.raised, TvStyle.accent, radius = 10) else TvStyle.card(context, b.hasFocus())
        b.setTextColor(if (b.isSelected || b.hasFocus()) TvStyle.accent else TvStyle.text)
        b.setTypeface(null, if (b.isSelected) Typeface.BOLD else Typeface.NORMAL)
    }

    init {
        orientation = VERTICAL
        val topBar = LinearLayout(context).apply { setPadding(0, dp(10), 0, dp(6)) }
        val categories = listOf<Pair<String, ContentType?>>(
            "推荐" to null,
            "短剧" to ContentType.SHORT,
            "漫剧" to ContentType.COMIC,
            "AI剧" to ContentType.AI,
        )
        categories.forEachIndexed { i, (name, type) ->
            categoryButtons += button(name) { onCategory(type) }.apply {
                isSelected = type == null
            }
            topBar.addView(categoryButtons.last(), lp(0, dp(42)).apply { weight = 1f; rightMargin = dp(8) })
        }
        val refresh = button("换一批") { onRefresh() }
        categoryButtons += refresh
        topBar.addView(refresh, lp(0, dp(42)).apply { weight = 1f })
        categoryButtons.forEachIndexed { i, b ->
            b.nextFocusLeftId = categoryButtons.getOrNull(i - 1)?.id ?: b.id
            b.nextFocusRightId = categoryButtons.getOrNull(i + 1)?.id ?: b.id
            b.nextFocusUpId = b.id
            b.nextFocusDownId = stage.id
            paint(b)
        }
        addView(topBar, lp(-1, -2))

        hero = FrameLayout(context).apply {
            background = TvStyle.shape(context, TvStyle.surface, TvStyle.outline, radius = 10)
            clipToOutline = true
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        val content = LinearLayout(context)
        stage.id = View.generateViewId()
        stage.isFocusable = true
        stage.isFocusableInTouchMode = true
        stage.isClickable = true
        if (android.os.Build.VERSION.SDK_INT >= 26) stage.setDefaultFocusHighlightEnabled(false)
        stage.setBackgroundColor(Color.BLACK)
        stage.clipToOutline = true
        stage.contentDescription = "左右换剧，上下切换控件，确定暂停或继续"
        stage.addView(poster, FrameLayout.LayoutParams(-1, -1))
        content.addView(stage, lp(0, -1).apply { weight = 1f })

        val info = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        info.addView(tag.apply { setPadding(0, 0, 0, dp(8)) })
        info.addView(title)
        info.addView(meta.apply { setPadding(0, dp(6), 0, dp(8)) })
        info.addView(intro)
        info.addView(status, lp(-1, -2).apply { topMargin = dp(12) })
        content.addView(info, lp(dp(260), -1))
        hero.addView(content, FrameLayout.LayoutParams(-1, -1))
        addView(hero, lp(-1, 0).apply { weight = 1f; topMargin = dp(4); bottomMargin = dp(8) })
        stage.setOnFocusChangeListener { _, focused -> hero.background = TvStyle.card(context, focused) }

        val actions = LinearLayout(context)
        listOf(
            "播放全集" to onOpenFull,
            "收藏" to onFavorite,
        ).forEach { (text, action) ->
            actionButtons += button(text, action)
        }
        actionButtons.forEachIndexed { i, b ->
            actions.addView(b, lp(0, dp(44)).apply { weight = 1f; if (i < actionButtons.lastIndex) rightMargin = dp(10) })
            b.nextFocusLeftId = actionButtons.getOrNull(i - 1)?.id ?: b.id
            b.nextFocusRightId = actionButtons.getOrNull(i + 1)?.id ?: b.id
            b.nextFocusUpId = stage.id
            b.nextFocusDownId = b.id
        }
        actions.setPadding(0, dp(2), 0, dp(4))
        addView(actions, lp(-1, -2))
        addView(positionLabel, lp(-1, dp(22)))
        addView(hint, lp(-1, dp(24)))
        stage.nextFocusLeftId = stage.id
        stage.nextFocusRightId = stage.id
        stage.nextFocusUpId = categoryButtons.first().id
        stage.nextFocusDownId = actionButtons.first().id
    }

    fun focusStage(): Boolean {
        val ok = stage.requestFocus()
        android.util.Log.i("HongguoTV", "FreeLook focusStage ok=$ok attached=${stage.isAttachedToWindow} vis=${stage.visibility} focusable=${stage.isFocusable} touch=${stage.isFocusableInTouchMode} focused=${stage.isFocused}")
        return ok
    }
    fun focusActions() = actionButtons.first().requestFocus()
    fun focusTop() = categoryButtons.firstOrNull { it.isSelected }?.requestFocus() ?: categoryButtons.first().requestFocus()

    /** 分类栏上键回到主导航栏，播放窗口上键仍进分类栏（保证上下键可在页内控件间移动）。 */
    fun setNavUpId(id: Int) {
        categoryButtons.forEach { it.nextFocusUpId = id }
    }

    fun setCategory(type: ContentType?) {
        categoryButtons.forEachIndexed { i, b ->
            b.isSelected = i == (if (type == null) 0 else when (type) {
                ContentType.SHORT -> 1
                ContentType.COMIC -> 2
                ContentType.AI -> 3
            })
            paint(b)
        }
    }

    fun setStatus(value: String) {
        status.text = value
    }

    fun setPlaying(playing: Boolean) {
        if (describedId != null) setStatus(if (playing) "随心看 · 自动连播" else "播放已暂停")
    }

    fun describe(
        series: Series?,
        episodeCount: Int,
        index: Int,
        total: Int,
        favorite: Boolean,
        autoNext: Boolean,
        statusText: String? = null,
    ) {
        if (describedId != series?.id) {
            describedId = series?.id
            slideDirection = -slideDirection
            poster.setImageDrawable(null)
            poster.visibility = View.VISIBLE
            series?.cover?.takeIf(String::isNotBlank)?.let { loadCover(poster, it) }
            hero.animate().cancel()
            hero.alpha = .8f
            hero.translationX = dp(20).toFloat() * slideDirection
            hero.animate().alpha(1f).translationX(0f).setDuration(200).start()
        }
        currentFavorite = favorite
        title.text = series?.title ?: "正在发现好剧"
        meta.text = if (series == null) "随心看" else listOf(
            "共 $episodeCount 集",
            series.badge,
            series.tags,
        ).filter(String::isNotBlank).joinToString(" · ")
        intro.text = series?.description?.ifBlank { "当前作品自动连续播放，左右切换其他作品。" } ?: "左右切换作品，找到想追的剧。"
        positionLabel.text = if (series == null) "正在准备推荐流…" else "第 ${index + 1} / $total 部 · 左右换剧 · ${if (autoNext) "自动连播" else "手动播放"}"
        actionButtons[0].isEnabled = series != null
        actionButtons[1].apply { isEnabled = series != null; text = if (favorite) "已收藏" else "收藏" }
        actionButtons.forEach { it.alpha = if (it.isEnabled) 1f else .4f; it.isFocusable = it.isEnabled }
        setStatus(statusText ?: if (series == null) "正在准备随心看…" else "随心看 · 自动连播")
    }

    fun updateFavorite(favorite: Boolean) {
        if (currentFavorite == favorite) return
        currentFavorite = favorite
        actionButtons[1].text = if (favorite) "已收藏" else "收藏"
    }

    fun refreshTheme() {
        tag.setTextColor(TvStyle.accent)
        title.setTextColor(TvStyle.text)
        meta.setTextColor(TvStyle.muted)
        intro.setTextColor(TvStyle.muted)
        positionLabel.setTextColor(TvStyle.muted)
        hint.setTextColor(TvStyle.muted)
        status.setBackgroundColor(TvStyle.surface)
        categoryButtons.forEach(::paint)
        actionButtons.forEach(::paint)
        hero.background = TvStyle.card(context, stage.hasFocus())
    }
}
