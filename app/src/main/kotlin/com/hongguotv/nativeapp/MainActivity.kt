// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.LayerDrawable
import android.view.*
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.widget.*
import android.text.TextUtils
import androidx.media3.common.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import com.hongguotv.core.*
import com.hongguotv.nativeapp.playback.SeamlessTimelineController
import com.hongguotv.nativeapp.playback.SeasonContinuation
import com.hongguotv.nativeapp.playback.createReusablePlayerView
import java.util.concurrent.Executors

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MainActivity: Activity() {
    private val bg get()=TvStyle.background; private val surface get()=TvStyle.surface
    private val accent get()=TvStyle.accent; private val white get()=TvStyle.text; private val muted get()=TvStyle.muted
    private val main=Handler(Looper.getMainLooper())
    private val io=Executors.newFixedThreadPool(3)
    private val repository=ContentRepository()
    private val networkCleanup=Executors.newSingleThreadExecutor()
    private val prefetchWorker=Executors.newSingleThreadExecutor()
    private var prefetchHttp: okhttp3.OkHttpClient?=null
    private var playbackHttp: okhttp3.OkHttpClient?=null
    private val preparedNext=PreparedSlot<RemoteVideo>({ android.os.SystemClock.elapsedRealtime() })
    /** 上一集预取槽：按 ↑ 回退到未看过的集时也直接复用，不再重新取流。 */
    private val preparedPrev=PreparedSlot<RemoteVideo>({ android.os.SystemClock.elapsedRealtime() })
    private var prevPrefetchJob: java.util.concurrent.Future<*>?=null
    private var prevPrefetchScope: RequestScope?=null
    private var prevPrefetchHttp: okhttp3.OkHttpClient?=null
    /** 刚播过的集短缓存：按 ↑ 回到刚看过的集直接命中已预热的流。 */
    private val recentStreams=PreparedSlots<RemoteVideo>({ android.os.SystemClock.elapsedRealtime() },max=4,ttl=90_000)
    /** 已挂进 timeline 第二段的预取流：手动切到下一集时认领复用，避免重复取流。 */
    private data class TimelineNext(val key: String,val video: RemoteVideo)
    private var timelineNextVideo: TimelineNext?=null
    private inner class PreparedStream(val video: RemoteVideo,val http: okhttp3.OkHttpClient): java.io.Closeable {
        override fun close() { video.close(); closeTransport(http) }
    }
    /** 随心看相邻剧的首集流缓存（LRU，切剧命中即用，不等取流）。 */
    private val freeLookStreams=PreparedSlots<PreparedStream>({ android.os.SystemClock.elapsedRealtime() })
    private var freeLookPrefetchJob: java.util.concurrent.Future<*>?=null
    private var prefetchJob: java.util.concurrent.Future<*>?=null
    private var prefetchScope: RequestScope?=null
    private var prefetchedFor=""
    private val timeline=SeamlessTimelineController({ main.post(it) }) { android.util.Log.i("HongguoTV",it) }
    private var pendingNextVideo: RemoteVideo?=null
    private var pendingNextHttp: okhttp3.OkHttpClient?=null
    private var readySince=0L
    /** 幂等标记：STATE_ENDED 的连播处理可能由 listener 或 tick 看门狗先触发。 */
    private var endedHandled=false
    // Verified-downgrade state (upstream 2026-11-14 capability port): the picked tier,
    // its real coded size from the MP4 header, and the full ladder of this episode.
    private var autoDowngrades=0
    private var attemptedQuality=0
    private var currentTrack: VideoTracks.Track?=null
    private var currentTier: StreamInfo?=null
    private var currentTiers: List<StreamInfo> = emptyList()
    private lateinit var artwork: ArtworkLoader
    private data class DeferredUi(val apply: ()->Unit,val discard: ()->Unit={})
    private var deferredWork: DeferredUi?=null
    private var initialCatalogPending=true
    private var restoreStoppedPage=false
    private var pendingDetail: Series?=null
    private var detailAutoplay=true
    private var libraryLoadError: Throwable?=null
    private var workScope: RequestScope?=null
    private var workJob: java.util.concurrent.Future<*>?=null
    private var playerListener: Player.Listener?=null
    private lateinit var playbackTitle: TextView
    private var directPlayback=false
    private var collection: String?=null
    private var collectionReturn: CatalogState?=null
    private var collectionFocus=""
    private var collectionBack: View?=null
    private var homeGridFocus=false
    private var homeResetDone=false
    /** True while a tab switch was triggered by focus landing on another nav button. */
    private var navSwitchFocus=false
    /** Guards against overlapping infinite-scroll page fetches. */
    private var loadingMore=false
    /**
     * True while an in-place grid rebuild (infinite scroll append) is swapping views.
     * Removing the focused card makes Android hand focus to the top nav bar, whose
     * focus-to-switch listener would then jump the app to the 首页 tab. This flag
     * suppresses that auto-switch until the rebuild restores focus on the grid.
     */
    private var rebuildingGrid=false
    private var buildingNav=false
    /** Refresh button + status line for the global short/comic drama tabs. */
    private var tabRefresh: View?=null
    private var tabSubtitle: TextView?=null
    /** Reservation tab (9) status line: re-rendered in place when the refresh lands. */
    private var tabStatus: TextView?=null
    /** 我的预约子 tab：0=已上线，1=待上线；焦点落上即切换，无需按 OK。 */
    private var reservationSection=0
    private val reservationSectionButtons=mutableListOf<TextView>()
    private var reservationFocusSection: Int?=null
    /** Theme sub-category bar for the short/comic tabs: "" = 全部 (default feed). */
    private var themeSlug=""
    private val themeButtons=mutableMapOf<String,View>()
    /** Set by switchTheme: after the new theme loads, focus stays on that theme button. */
    private var themeFocusSlug: String?=null
    /** Theme list per content type (session cache; fetched once, follows site changes). */
    private val themesByType=mutableMapOf<ContentType,List<Theme>>()
    /** Theme selection per tab (1=短剧, 2=漫剧): "" = 全部. */
    private val tabTheme=mutableMapOf<Int,String>()
    /** Horizontally scrolling theme bar container, tracked to keep it scrolled to the focused button. */
    private var themeScroll: HorizontalScrollView?=null
    /** Home shelves show every content type at once; each tab keeps its own catalog. */
    private var homeShort=emptyList<Series>()
    private var homeComic=emptyList<Series>()
    private var homeAi=emptyList<Series>()
    private fun tabContentType(): ContentType = when(tab) { 1 -> ContentType.SHORT; 2 -> ContentType.COMIC; 3 -> ContentType.AI; else -> library.contentType }
    private val pageSize=20
    private var catalogScroll: ScrollView?=null
    private var settingsScroll: ScrollView?=null
    private var catalogBody: LinearLayout?=null
    private var homePosition: HomeScreen.Position?=null
    /** goBack's home reset clears homePosition on purpose; releaseCatalogViews must not
     *  re-capture the live HomeScreen's position over it (the reset would be undone and
     *  the page would stay scrolled to the comic/AI shelf instead of the initial top). */
    private var discardHomePosition=false
    private var catalogPageKey=""
    private val scrollPositions=mutableMapOf<String,Int>()
    private val catalogCards=linkedMapOf<String,View>()
    private val cardImages=linkedMapOf<String,Pair<ImageView,String>>()
    /** Incremental append state: the grid's row container, card row list, focus map and
     *  geometry, kept so loadMore can append new rows without rebuilding the grid. */
    private var gridList: LinearLayout?=null
    private var gridScroll: ScrollView?=null
    private var gridCards=mutableListOf<View>()
    private var gridFlatIndex=mutableMapOf<View,Int>()
    private var gridCount=6
    private var gridWidth=0
    private var gridLoadingRow: TextView?=null
    private var prefetchAttemptAt=0L
    private var prefetchAttempts=0
    private var prevPrefetchAttemptAt=0L
    private var prevPrefetchAttempts=0
    private var homeScreen: HomeScreen?=null
    private var selectionPreview: SeriesPreview?=null
    private var homeFromCache=false
    private var homeUpdateCount=0
    private var launchStarted=android.os.SystemClock.elapsedRealtime()
    private val activityStarted=launchStarted
    private var homeContentLogged=false
    private lateinit var library: Library
    private lateinit var tvTools: TvTools
    private lateinit var updater: AppUpdater
    private lateinit var cloudAccount: AccountController
    private lateinit var mediaSession: TvMediaSession
    private val sleepTimer=SleepTimer { android.os.SystemClock.elapsedRealtime() }
    private var sleepStopped=false
    private var playerView: PlayerView?=null
    private var danmakuOverlay: DanmakuOverlay?=null
    private var danmakuJob: java.util.concurrent.Future<*>?=null
    private var danmakuDuration=0L
    private lateinit var favoriteMonitor: FavoriteMonitor
    private val favoriteBadges=mutableMapOf<String,TextView>()
    private var favoriteStatus: TextView?=null
    private var favoriteCheck: TextView?=null
    private var episodePanel: EpisodePanel?=null
    private val recovery=RecoveryBudget()
    private var retryPending=false
    private var autoRecovery=false
    private var startPosition=0L
    private var retryPosition=0L
    private var requestedAutoplay=true
    private var retryAutoplay=true
    private var foreground=false
    private lateinit var connectivity: ConnectivityManager
    private var networkRegistered=false
    private val networkCallback=object: ConnectivityManager.NetworkCallback() {
        private fun changed() { main.post { if(connectivity.isActiveNetworkMetered || !networkAvailable()) cancelPrefetch(); if(foreground && screen=="player" && playError && autoRecovery) scheduleRecovery() } }
        override fun onAvailable(network: Network) { changed() }
        override fun onLost(network: Network) { changed() }
        override fun onCapabilitiesChanged(network: Network,capabilities: NetworkCapabilities) { changed() }
        override fun onBlockedStatusChanged(network: Network,blocked: Boolean) { changed() }
    }
    private val retryRunnable=Runnable {
        retryPending=false
        if(foreground && screen=="player" && playError && autoRecovery) {
            if(!networkAvailable()) scheduleRecovery()
            else if(recovery.consume()) {
                android.util.Log.i("HongguoTV","Automatic playback recovery ${recovery.attempts}/3 at ${retryPosition}ms")
                playEpisode(episodeIndex,retryPosition,retryAutoplay,recovering=true)
            }
        }
    }
    private lateinit var root: FrameLayout
    private var generation=0
    private var screen="catalog"
    private var tab=0
    private var page=1
    private var query=""
    private var catalog=emptyList<Series>()
    private var hasMore=false
    private var catalogFocus=""
    private data class CatalogState(val page: Int,val items: List<Series>,val hasMore: Boolean,val ranking: ComicRanking?)
    private var ranking: ComicRanking?=null
    private var rankRefresh: View?=null
    private var rankSubtitle: TextView?=null
    private val tabState=mutableMapOf<Int,CatalogState>()
    private val tabFocus=mutableMapOf<Int,String>()
    // 随心看：从本机缓存的各类型推荐池随机抽一批，换一批优先抽上次没出现的剧。
    private val randomFeed=RandomFeed()
    private var randomItems=emptyList<Series>()
    private var randomLoading=false
    private var randomFocusRefresh=false
    // 随心看播放窗口：单窗口播放流，左右换剧、自动连播
    private var freeLookActive=false
    private var freeLookView: FreeLookScreen?=null
    private var freeLookIndex=0
    private var freeLookCategory: ContentType?=null
    private var freeLookTicket=0
    /** 已识别为竖屏播放源、在「不推荐竖屏源」模式下跳过的剧集 id（会话内记忆）。 */
    private val portraitSkipped=mutableSetOf<String>()
    /** 自动主题每 10 分钟复核一次日出日落，跨过日出/日落即时换肤。 */
    private val themeCheck=object: Runnable {
        override fun run() {
            if(!foreground) return
            refreshVisualTheme()
        }
    }
    /** ThemeApplier 只持有弱引用，Activity 必须强引用订阅体，避免 GC 后自动换肤失效。 */
    private val themeListener=ThemeApplier.Listener { refreshVisualTheme(force=true) }
    /** 合并同一轮主题变化触发的多次页面重建（apply 广播 + 选择器回调）。 */
    private var themeRebuildPending=false
    private val nav=mutableListOf<View>()
    /** 全局导航与「启动默认页」共用的唯一 tab 列表；顺序即 tab 下标。 */
    private val tabLabels=listOf("首页","短剧","漫剧","AI剧","搜索","随心看","排行榜","收藏","最近观看","我的预约","设置")
    private val rankButtons=mutableMapOf<RankBoard,View>()
    private var rankTitle: TextView?=null
    private var historyManage: View?=null
    // TV letter keyboard search state (phone-version TelevisionSearchDialog port).
    private val tvKeys=listOf("A","B","C","D","E","F","G","H","I","J","K","L","M","N","O","P","Q","R","S","T","U","V","W","X","Y","Z","1","2","3","4","5","6","7","8","9","0")
    private var tvQuery=""
    private var tvSuggests=emptyList<String>()
    private var tvSuggestList: LinearLayout?=null
    private var tvSuggestTitle: TextView?=null
    private var tvQueryView: EditText?=null
    private var tvSearchButton: TextView?=null
    private var tvBackspace: TextView?=null
    private var tvClear: TextView?=null
    private var tvSuggestJob: java.util.concurrent.Future<*>?=null
    private var tvSuggestTicket=0
    private val tvSuggestDebounce=Runnable { fetchTvSuggests() }
    private var tvFirstKey: View?=null
    private var tvMiddleColumn: LinearLayout?=null
    private var tvRightColumn: LinearLayout?=null
    private var tvHistoryFlow: FlowLayout?=null
    private var tvHistoryTitle: TextView?=null
    private var tvResultPanel: LinearLayout?=null
    private var tvResultTitle: TextView?=null
    private var tvResultList: LinearLayout?=null
    private var tvResultQuery=""
    /** Search-page scroll containers, tracked so the back key can snap them to the top. */
    private var tvSuggestScroll: ScrollView?=null
    private var tvHistoryScroll: ScrollView?=null
    private var tvResultScroll: ScrollView?=null
    /** 手机输入 button and the clear-history icon: focus-chain anchors on the search page. */
    private var tvPhoneButton: TextView?=null
    private var tvClearHistory: View?=null
    /** Set by switchRankBoard: after the new board loads, focus stays on that board's button. */
    private var rankFocusBoard: RankBoard?=null
    /** Session-level fetch cache (TTL 10 min): switching tabs/boards re-renders the cached
     *  list instead of re-fetching; the manual refresh buttons clear the entry first. */
    private val catalogCache=linkedMapOf<String,Pair<Long,CatalogState>>()
    private var homeFetchedAt=0L
    private val catalogTtlMs=10*60*1000L
    private fun cacheKeyFor(requestTab: Int,board: RankBoard?=null): String?=when {
        requestTab==1 -> if(themeSlug.isBlank()) "short" else "theme:short:${themeSlug}"
        requestTab==2 -> if(themeSlug.isBlank()) "comic" else "theme:comic:${themeSlug}"
        requestTab==3 -> if(themeSlug.isBlank()) "ai" else "theme:ai:${themeSlug}"
        requestTab==6 -> "rank:${(board ?: library.rankBoard).storedValue}"
        else -> null
    }
    private fun catalogCacheKey(): String?=if(collection!=null) null else cacheKeyFor(tab)
    private fun invalidateCatalogCache() { catalogCacheKey()?.let { catalogCache.remove(it) }; homeFetchedAt=0 }
    private var detail: Detail?=null
    private var episodeIndex=0
    private var group=0
    private var synopsisExpanded=false
    /** Related-seasons row for the detail page: loaded async after the detail itself. */
    private var relatedRow: LinearLayout?=null
    private var relatedScroll: HorizontalScrollView?=null
    private var relatedCards=mutableListOf<View>()
    private var player: ExoPlayer?=null
    private var video: RemoteVideo?=null
    private var playbackReady=false
    private var pausedForLifecycle=false
    private lateinit var hud: LinearLayout
    private lateinit var playbackText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var controls: LinearLayout
    private var panel=false
    private var backFromSettings=false
    private var transportPlay: TextView?=null
    private var sleepButton: TextView?=null
    private var speedDialog: AlertDialog?=null
    private var pendingSeek: Long?=null
    private var playError=false
    private var lastSaved=0L
    private var quality=""
    private val tick=object: Runnable {
        override fun run() {
            if(!foreground || isDestroyed) return
            if(screen=="player") {
                if(sleepTimer.poll()) stopForSleep()
                if(::hud.isInitialized && hud.visibility==View.VISIBLE) updatePlaybackText()
                syncTimelineEpisode()
                maybeAdvanceTimelineWindow()
                retryPrefetchedAppend()
                // listener 漏回调 STATE_ENDED 时由 tick 兜底，避免停在片尾。
                player?.let { if(it.playbackState==Player.STATE_ENDED) onEpisodeEnded(it) }
                maybePrefetch()
                // 电视固件在 ConcatenatingMediaSource 滚动窗口追加后偶发停在 READY 或 BUFFERING
                // 且缓冲为 0、既不报错也不推进；连续 3 秒检测到该状态就重建播放器恢复连播。
                val p=player
                if(p!=null && timeline.recordStall(p,playbackReady,playError)) {
                    android.util.Log.i("HongguoTV","Stalled after timeline transition, rebuilding episode=${episodeIndex+1} state=${p.playbackState}")
                    playEpisode(episodeIndex,0,true)
                }
                danmakuOverlay?.let { overlay ->
                    val p=player
                    if(p!=null && playbackReady && !playError) overlay.update(p.currentPosition,p.playbackParameters.speed,p.isPlaying && p.playbackState==Player.STATE_READY)
                }
                val now=android.os.SystemClock.elapsedRealtime()
                if(player?.isPlaying==true && now-lastSaved>5000) { saveProgress(); lastSaved=now }
            }
            main.postDelayed(this,1000)
        }
    }
    private val hideHud=Runnable { if(screen=="player" && !panel && player?.isPlaying==true && !playError) hidePlaybackOverlay() }
    private val seekRunnable=Runnable { pendingSeek?.let { player?.seekTo(it) }; pendingSeek=null }
    private fun dp(value: Number)=(value.toFloat()*resources.displayMetrics.density).toInt()
    private fun widthDp()=resources.displayMetrics.widthPixels/resources.displayMetrics.density
    private fun lp(w: Int=LinearLayout.LayoutParams.MATCH_PARENT,h: Int=LinearLayout.LayoutParams.WRAP_CONTENT)=LinearLayout.LayoutParams(w,h)
    private fun rounded(color: Int,border: Int=Color.TRANSPARENT)=TvStyle.shape(this,color,border)
    private fun text(value: String,size: Float=16f,color: Int=white)=TextView(this).apply { text=value; textSize=size; setTextColor(color); includeFontPadding=false }
    private fun column()=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
    private fun row()=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL }
    private fun focusStyle(view: View,selected: Boolean=false) {
        view.id=View.generateViewId(); view.isFocusable=true; view.isFocusableInTouchMode=true
        // 焦点框在深色主题为白、浅色主题为深色，保证各主题下可见。
        fun paint(focused: Boolean) { view.background=rounded(if(focused) TvStyle.raised else if(selected) TvStyle.raised else surface,if(focused) TvStyle.focus else Color.TRANSPARENT) }
        // Any button taking focus means no card is focused: collapse the title preview
        // row. Deterministic — does not depend on the card's focus-loss event firing.
        paint(false); view.setOnFocusChangeListener { _,focused -> paint(focused); if(focused) selectionPreview?.blank() }
    }
    private fun button(label: String,selected: Boolean=false,onClick: ()->Unit): TextView = text(label,15f).apply {
        gravity=Gravity.CENTER; setPadding(dp(14),dp(10),dp(14),dp(10)); minHeight=dp(42); focusStyle(this,selected); setOnClickListener { onClick() }
    }
    private fun addButton(parent: LinearLayout,label: String,selected: Boolean=false,onClick: ()->Unit): TextView {
        val view=button(label,selected,onClick); parent.addView(view,lp().apply { width=LinearLayout.LayoutParams.WRAP_CONTENT; rightMargin=dp(8) }); return view
    }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val createT0=android.os.SystemClock.elapsedRealtime()
        fun stamp(step: String)=android.util.Log.i("HongguoTV","onCreate $step ${android.os.SystemClock.elapsedRealtime()-createT0}ms")
        // 播放形态记忆（上游 41ba81c）：恢复上次成功的「路径 × 签名」组合，成功后写回。
        // 平台 2026-11 在 GET/POST × v5/Argus 六种形态间反复切，跨重启记住能省掉
        // 每次冷启动从头试错的那几次空响应（配额敏感时表现为「换集卡住」）。
        initPlaybackShape()
        // 播放接口热更新（2026-11-24）：画像 / 路径 / medusa 常量都能远端下发，
        // 平台再换参数时不必重新发版（详见 core/PlaybackConfig.kt）。
        initPlaybackConfig(); stamp("playbackConfig")
        window.decorView.systemUiVisibility=View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        library=Library(this); ThemeApplier.apply(library.visualTheme,library.dayTheme,library.nightTheme)
        ThemeApplier.addListener(themeListener)
        artwork=ArtworkLoader(this); tvTools=TvTools(this); root=FrameLayout(this).apply { setBackgroundColor(bg) }; setContentView(root)
        window.decorView.setBackgroundColor(bg)
        tab=tabLabels.indexOf(library.startTabLabel).coerceAtLeast(0)
        // Decoder capability probe + learned runtime failures (upstream 2026-11-14 port).
        // TV boxes over-report AVC sizes; the log line makes a TV screenshot diagnostic.
        // 解码能力日志要枚举 MediaCodecList，约 370ms，移到后台线程避免拖慢首屏。
        CodecCapabilities.init(this); io.execute { CodecCapabilities.logDeviceCapabilities() }; stamp("codec")
        cloudAccount=AccountController(this,library) { remote ->
            // Cloud resume: mirror the account checkpoint into local progress, then the
            // detail page's resume path picks it up (episode + position) automatically.
            library.save(WatchProgress(remote.series,remote.episodeId,remote.episodeIndex,remote.position,remote.duration,false,remote.updatedAt))
            openDetail(remote.series,resume=true)
        }
        // Two-way sync: cloud-side changes (phone watch/favorite) must re-render the
        // local shelves; TV-side favorite toggles mirror to the account immediately.
        cloudAccount.onHistoryChanged={ refreshLibraryCards("",false); notifyNewlyOnline() }
        // Update I/O yields to playback/loading only; searching, browsing and detail pages
        // keep downloading. playEpisode() interrupts the active download immediately.
        updater=AppUpdater(this) { foreground && library.isLoaded && screen!="player" && !freeLookActive && player==null && !tvTools.showing && !cloudAccount.showing }
        connectivity=getSystemService(ConnectivityManager::class.java)
        runCatching { connectivity.registerDefaultNetworkCallback(networkCallback); networkRegistered=true }
        favoriteMonitor=FavoriteMonitor(library,repository) { refreshFavoriteLabels() }
        mediaSession=TvMediaSession(this,{ if(foreground && screen=="player") requestPlayback(true) },{ if(foreground && screen=="player") requestPlayback(false) },{ position -> if(foreground && screen=="player") seekTo(position) },{ direction -> skipEpisode(direction) },{ if(foreground && screen=="player") returnToDetail() })
        stamp("components")
        message(base(),"正在读取本机记录…")
        loadLibrary(); stamp("loadLibraryPosted")
    }
    /** 播放形态记忆（上游 41ba81c）：恢复上次成功的一条，并把它写回偏好。 */
    private fun initPlaybackShape() {        val prefs=getSharedPreferences("native-playback-v1", MODE_PRIVATE)
        com.hongguotv.core.PlaybackShapeMemory.restore(
            com.hongguotv.core.PlaybackShape.parse(prefs.getString("playback-shape", null)))
        com.hongguotv.core.PlaybackShapeMemory.onChange={ shape ->
            prefs.edit().apply {
                if(shape==null) remove("playback-shape") else putString("playback-shape", shape.label)
            }.apply()
        }
    }
    /**
     * 播放接口配置热更新（2026-11-24）。
     *
     * 顺序：内置基线 → 本地缓存文件 → 启动后台拉远端（24h 节流）。
     * 远端配置里的画像 / 路径 / medusa 常量变了，下次启动即生效；播放空响应时
     * core 还会后台强制拉一次（5 分钟节流），所以平台换参数不用等发版。
     */
    private fun initPlaybackConfig() {
        val store=com.hongguotv.core.PlaybackConfigStore
        val code=runCatching {
            val info=packageManager.getPackageInfo(packageName,0)
            if(android.os.Build.VERSION.SDK_INT>=28) info.longVersionCode.toInt() else @Suppress("DEPRECATION") info.versionCode
        }.getOrDefault(0)
        store.setAppVersion(code)
        store.bindCache(java.io.File(filesDir,"playback-config.json"))
        store.remoteEnabled=true
        // 自检：远端配置必须先真打一次接口通过才上线，避免推错配置把所有人打死
        store.useBuiltInSelfCheck(okhttp3.OkHttpClient())
        io.submit { runCatching { store.refresh(okhttp3.OkHttpClient()) } }
    }
    private fun showLibraryError(problem: Throwable) {        val body=base(); error(body,problem) { message(base(),"正在读取本机记录…"); loadLibrary() }
    }
    private fun loadLibrary() {
        libraryLoadError=null
        library.        loadAsync(onFailure={ problem ->
            if(!isDestroyed) { libraryLoadError=problem; if(foreground) showLibraryError(problem) }
        }) {
            // App start: the first screen is the home tab with focus on the top nav "首页".
            if(!isDestroyed && foreground) { showCatalog(load=true,focusNav=true); favoriteMonitor.check() }
        }
    }
    private fun base(title: String?=null): LinearLayout {
        root.removeAllViews(); root.setBackgroundColor(bg)
        val container=column(); val horizontal=dp(widthDp()*.05f); val vertical=(resources.displayMetrics.heightPixels*.05f).toInt()
        container.setPadding(horizontal,vertical,horizontal,vertical); root.addView(container,FrameLayout.LayoutParams(-1,-1))
        if(title!=null) { val heading=row(); addButton(heading,"‹ 返回") { goBack() }; heading.addView(text(title,22f).apply { setTypeface(null,Typeface.BOLD); gravity=Gravity.CENTER_VERTICAL },lp(0,dp(44)).apply { weight=1f }); container.addView(heading) }
        return container
    }
    private fun loadCover(view: ImageView,url: String) {
        var ancestor: View?=view
        var focused=false
        while(ancestor!=null && ancestor!==root) {
            if(ancestor.isFocused) { focused=true; break }
            ancestor=ancestor.parent as? View
        }
        artwork.load(view,url,if(focused) ArtworkLoader.PRIORITY_FOCUSED else ArtworkLoader.PRIORITY_VISIBLE)
    }
    private fun cancelWork() {
        deferredWork?.discard?.invoke(); deferredWork=null
        workScope?.cancel(); workScope=null
        workJob?.cancel(true); workJob=null
        (io as? java.util.concurrent.ThreadPoolExecutor)?.purge()
    }
    private fun invalidatePage() {
        generation++; cancelWork(); artwork.cancelPage(); loadingMore=false
    }
    private fun releaseCatalogViews(keepNav: Boolean=false) {
        if(discardHomePosition) discardHomePosition=false
        else homeScreen?.let { homePosition=it.capturePosition() }
        catalogScroll?.let { scrollPositions[catalogPageKey]=it.scrollY }
        catalogBody=null; gridList=null; gridScroll=null; gridCards.clear(); gridFlatIndex.clear(); gridLoadingRow=null
        homeScreen=null; selectionPreview=null; catalogScroll=null; settingsScroll=null
        if(!keepNav) nav.clear()
        rankButtons.clear(); rankTitle=null
        historyManage=null; rankRefresh=null; rankSubtitle=null; collectionBack=null; favoriteBadges.clear()
        favoriteStatus=null; favoriteCheck=null; tabRefresh=null; tabSubtitle=null; tabStatus=null
        themeButtons.clear(); themeScroll=null
        catalogCards.clear(); cardImages.clear()
        tvSuggestList=null; tvSuggestTitle=null; tvQueryView=null; tvSearchButton=null; tvBackspace=null; tvClear=null; tvFirstKey=null
        tvSuggestScroll=null; tvHistoryScroll=null; tvResultScroll=null; tvPhoneButton=null; tvClearHistory=null
        tvMiddleColumn=null; tvRightColumn=null; tvHistoryFlow=null; tvHistoryTitle=null; tvResultPanel=null; tvResultTitle=null; tvResultList=null
        main.removeCallbacks(tvSuggestDebounce); tvSuggestJob?.cancel(true); tvSuggestJob=null; tvSuggestTicket++
    }
    private fun <T> work(action: ()->T,done: (T)->Unit,failed: (Throwable)->Unit) {
        cancelWork()
        val ticket=generation; val scope=RequestScope(); workScope=scope
        workJob=io.submit {
            try {
                val result=scope.run(action)
                main.post {
                    val discard={ if(result is RemoteVideo) result.close(); Unit }
                    if(isDestroyed || generation!=ticket) discard()
                    else if(foreground) done(result)
                    else { deferredWork?.discard?.invoke(); deferredWork=DeferredUi({ done(result) },discard) }
                }
            } catch(e: Exception) {
                main.post {
                    if(!isDestroyed && generation==ticket) {
                        if(foreground) failed(e) else deferredWork=DeferredUi({ failed(e) })
                    }
                }
            }
        }
    }
    private fun message(parent: LinearLayout,label: String) { parent.addView(text(label,17f,muted).apply { setPadding(0,dp(28),0,dp(18)) }) }
    private fun error(parent: LinearLayout,problem: Throwable,retry: ()->Unit) {
        message(parent,"暂时无法加载，请检查网络后重试。")
        val detail=if(problem is java.net.UnknownHostException) "无法连接内容网站" else if(problem is java.net.SocketTimeoutException) "连接超时" else problem.message.orEmpty().replace(Regex("https?://\\S+"),"[地址]").take(160)
        parent.addView(text(detail,13f,muted)); addButton(parent,"重试",onClick=retry).requestFocus()
    }
    /** Theme list for the current content type: session cache first, then repository. */
    private fun themesFor(type: ContentType): List<Theme> {
        themesByType[type]?.let { return it }
        val themes=runCatching { repository.themes(type) }.getOrDefault(emptyList())
        if(themes.isNotEmpty()) themesByType[type]=themes
        return themes
    }
    private fun switchTheme(slug: String) {
        if(themeSlug==slug || (tab!=1 && tab!=2 && tab!=3)) return
        // Focus-landing switch: defer the rebuild one frame so the focus transfer to the
        // new theme button settles first (same as switchRankBoard's direct-switch path);
        // rebuilding synchronously inside onFocusChange would detach the just-focused
        // button before the focus move commits, and Android hands focus back to the nav.
        // themeFocusSlug restores focus onto that button after the rebuild.
        if(!rebuildingGrid && themeButtons[slug]?.hasFocus()==true) {
            themeSlug=slug
            themeFocusSlug=slug
            tabState.remove(tab); tabFocus.remove(tab)
            page=1; catalog=emptyList(); hasMore=false; ranking=null; catalogFocus=""
            main.post { if((tab==1 || tab==2 || tab==3) && themeSlug==slug && screen=="catalog") showCatalog(load=true) }
            return
        }
        themeSlug=slug
        themeFocusSlug=slug
        tabState.remove(tab); tabFocus.remove(tab)
        rebuildingGrid=true
        try {
            releaseCatalogViews()
            page=1; catalog=emptyList(); hasMore=false; ranking=null; catalogFocus=""
            showCatalog(load=true)
        } finally { rebuildingGrid=false }
    }
    private fun switchRankBoard(board: RankBoard) {
        // Focus-landing switch: defer the rebuild one frame so the focus transfer to the
        // new board button settles first; the rebuild then restores focus onto that
        // button via rankFocusBoard. No visible flicker back to the old board.
        // showCatalog's session cache decides whether the board re-fetches (TTL 10 min)
        // or re-renders instantly from the cached list.
        if(!rebuildingGrid && rankButtons[board]?.hasFocus()==true) {
            library.rankBoard=board
            rankFocusBoard=board
            tabState.remove(6); tabFocus.remove(6)
            page=1; catalog=emptyList(); hasMore=false; ranking=null; catalogFocus=""
            main.post { if(tab==6 && library.rankBoard==board && screen=="catalog") showCatalog(load=true,focusType=true) }
            return
        }
        library.rankBoard=board
        rankFocusBoard=board
        tabState.remove(6); tabFocus.remove(6)
        rebuildingGrid=true
        try {
            releaseCatalogViews()
            page=1; catalog=emptyList(); hasMore=false; ranking=null; catalogFocus=""
            showCatalog(load=true)
        } finally { rebuildingGrid=false }
    }
    private fun switchReservationSection(section: Int) {
        if(section==reservationSection || tab!=9) return
        // Same deferred rebuild as the rank board bar: let focus land on the new
        // sub-tab button first, then restore focus there via reservationFocusSection.
        if(!rebuildingGrid && reservationSectionButtons.getOrNull(section)?.hasFocus()==true) {
            reservationSection=section; reservationFocusSection=section; catalogFocus=""
            main.post { if(tab==9 && reservationSection==section && screen=="catalog") showCatalog() }
            return
        }
        reservationSection=section; reservationFocusSection=section; catalogFocus=""
        rebuildingGrid=true
        try { releaseCatalogViews(); showCatalog() } finally { rebuildingGrid=false }
    }
    private fun switchTab(next: Int) {
        android.util.Log.i("HongguoTV","switchTab from=$tab to=$next navSwitchFocus=$navSwitchFocus buildingNav=$buildingNav")
        if(next==tab) return
        closeFreeLook()
        leaveCollection(); homeResetDone=false; discardHomePosition=false
        tabState[tab]=CatalogState(page,catalog,hasMore,ranking); tabFocus[tab]=catalogFocus
        // Theme selection is per-tab: remember the leaving tab's theme, restore the entering one.
        if(tab==1 || tab==2 || tab==3) tabTheme[tab]=themeSlug
        tab=next; val saved=tabState[next]; page=saved?.page ?: 1; catalog=saved?.items ?: emptyList(); hasMore=saved?.hasMore ?: false; ranking=saved?.ranking; catalogFocus=tabFocus[next].orEmpty()
        if(next==1 || next==2 || next==3) themeSlug=tabTheme[next].orEmpty()
        // Entering the search tab always starts fresh: keep history, drop query and results.
        if(next==4) { tvQuery=""; tvSuggests=emptyList(); tvResultQuery=""; catalog=emptyList(); hasMore=false; query="" }
        if(next==5) { page=1; catalog=emptyList(); hasMore=false; randomItems=emptyList(); catalogFocus="" }
        // Focus arrived on another nav button (D-pad left/right): the page switches under
        // it, focus stays on that nav button. focusNav keeps the grid from stealing focus.
        if(navSwitchFocus) { navSwitchFocus=false; showCatalog(load=(next!=4 && catalog.isEmpty() && !localCatalog()),focusNav=true) }
        else showCatalog(load=(next!=4 && next<=3 && catalog.isEmpty()))
    }
    private fun leaveCollection() {
        if(collection==null) return
        collection=null
        collectionReturn?.let { page=it.page; catalog=it.items; hasMore=it.hasMore; ranking=it.ranking }
        catalogFocus=collectionFocus; collectionReturn=null
    }
    private fun showCollection(kind: String) {
        collectionReturn=CatalogState(page,catalog,hasMore,ranking); collectionFocus=catalogFocus
        collection=kind; page=1; catalogFocus=""; showCatalog()
    }
    private fun localCatalog()=tab==7 || tab==8 || tab==9 || collection!=null
    private fun randomPool(type: ContentType?=freeLookCategory): List<Series> {
        if(!library.isLoaded) return emptyList()
        val hidden=library.hidden()
        val pool=mutableListOf<Series>()
        val types=if(type==null) ContentType.entries else listOf(type)
        types.forEach { t -> library.cachedHome(t)?.items?.let { pool+=it } }
        if(type==null || type==ContentType.SHORT) tabState[1]?.items?.let { pool+=it }
        if(type==null || type==ContentType.COMIC) tabState[2]?.items?.let { pool+=it }
        if(type==null || type==ContentType.AI) tabState[3]?.items?.let { pool+=it }
        return pool.filter { it.id !in hidden }.distinctBy { it.id }
    }
    private fun ensureRandomPool() {
        if(randomLoading || randomPool().isNotEmpty()) return
        randomLoading=true
        val type=freeLookCategory ?: ContentType.SHORT
        work({ repository.home(1,type) }, { result ->
            randomLoading=false
            library.cacheHome(type,result.items,result.hasMore)
            if(tab==5 && freeLookActive) { randomItems=randomFeed.pick(randomPool()); showCatalog() }
        }, { randomLoading=false })
    }
    private fun refreshRandomBatch() {
        val pool=randomPool()
        if(pool.isEmpty()) { ensureRandomPool(); return }
        randomItems=randomFeed.pick(pool)
        catalog=randomItems; hasMore=false; ranking=null; catalogFocus=""
    }
    private fun freeLookQueue(): List<Series> {
        val hidden=library.hidden()
        return randomItems.filter { it.id !in hidden && !it.id.startsWith("reservation:") && (library.recommendPortrait || it.id !in portraitSkipped) }
    }
    /** 随心看作为 tab 5 的页面内容：保留顶部导航栏，播放窗口在 tab 页内，左右换剧、自动连播。 */
    private fun showFreeLook(container: LinearLayout?=null, focusNav: Boolean=false) {
        // 不在这里调 releaseCatalogViews()：showCatalog 已重建了顶部导航栏，
        // 重复调用会清空 nav 列表，导致随心看焦点无法落到 nav[5] 或 stage。
        freeLookTicket++; invalidatePage(); freeLookActive=true; screen="catalog"
        if(randomItems.isEmpty()) refreshRandomBatch()
        if(freeLookView==null) {
            val view=FreeLookScreen(this,::loadCover,
                onCategory={ type ->
                    if(freeLookCategory!=type) {
                        freeLookCategory=type; freeLookIndex=0; randomItems=emptyList(); refreshRandomBatch(); showCatalog()
                    }
                },
                onRefresh={ randomItems=emptyList(); refreshRandomBatch(); freeLookIndex=0; showCatalog() },
                onOpenFull={ detail?.series?.let { closeFreeLook(); openDetail(it,resume=false) } },
                onFavorite={ detail?.series?.let { library.toggle(it); freeLookView?.updateFavorite(library.favorite(it.id)) } },
            )
            freeLookView=view
        }
        val host=container ?: run { showCatalog(); return }
        (freeLookView?.parent as? android.view.ViewGroup)?.removeView(freeLookView)
        host.addView(freeLookView,LinearLayout.LayoutParams(-1,0).apply { weight=1f })
        freeLookView?.setNavUpId(nav.getOrNull(tab)?.id ?: View.NO_ID)
        freeLookView?.setCategory(freeLookCategory)
        val items=freeLookQueue()
        if(items.isEmpty()) {
            freeLookView?.describe(null,0,0,0,false,library.randomAutoplay,"正在准备随心看…")
            ensureRandomPool()
            return
        }
        freeLookIndex=freeLookIndex.coerceIn(0,items.lastIndex)
        val series=items[freeLookIndex]
        if(detail?.series?.id==series.id && player!=null && playbackReady) {
            freeLookView?.describe(series,detail?.episodes?.size ?: 0,freeLookIndex,items.size,library.favorite(series.id),library.randomAutoplay)
            prefetchFreeLookNeighbors(freeLookIndex)
        } else startFreeLook(series)
        // 进入随心看时焦点停在顶部「随心看」按钮，按「下键」才进入下方播放窗口，
        // 这样左右仍可继续切换其他 tab，不会一进来就被播放窗口吃掉方向键。
    }
    private fun startFreeLook(series: Series,autoplay: Boolean=library.randomAutoplay) {
        if(series.id.startsWith("reservation:")) return
        freeLookTicket++
        val ticket=freeLookTicket
        freeLookView?.setStatus("正在准备《${series.title}》…")
        work({ repository.detail(series.id,freeLookCategory ?: ContentType.SHORT) }, { result ->
            if(!freeLookActive || ticket!=freeLookTicket) return@work
            detail=result
            library.observeFavorite(series.id,result.episodes.size,System.currentTimeMillis(),acknowledge=true)
            val progress=library.progress(series.id)
            val target=ResumePlayback.target(result.episodes,progress?.episodeId,progress?.position ?: 0,progress?.completed==true)
            episodeIndex=target.index; group=episodeIndex/20
            val external=if(target.position==0L) freeLookStreams.take("${series.id}|${library.maxQuality}") else null
            playEpisode(target.index,target.position,autoplay=autoplay,externalStream=external)
            freeLookView?.describe(series,result.episodes.size,freeLookIndex,freeLookQueue().size,library.favorite(series.id),library.randomAutoplay)
            prefetchFreeLookNeighbors(freeLookIndex)
        }, { _ ->
            if(!freeLookActive || ticket!=freeLookTicket) return@work
            freeLookView?.setStatus("加载失败，可左右换剧或重试")
        })
    }
    /** 左右切换随心看队列：以当前剧为起点，跨过失效/预约占位，自动播放新剧。 */
    private fun moveFreeLook(delta: Int,autoplay: Boolean=library.randomAutoplay) {
        val items=freeLookQueue()
        if(items.isEmpty()) { ensureRandomPool(); return }
        val next=(freeLookIndex+delta).coerceIn(0,items.lastIndex)
        if(next==freeLookIndex) return
        freeLookIndex=next
        startFreeLook(items[next],autoplay)
    }
    /** 后台预热随心看相邻剧的详情与首集流，左右切换命中缓存不等待。 */
    private fun prefetchFreeLookNeighbors(center: Int) {
        if(!foreground || !networkAvailable() || connectivity.isActiveNetworkMetered) return
        val items=freeLookQueue(); val type=freeLookCategory ?: ContentType.SHORT; val quality=library.maxQuality
        val targets=listOf(center+1,center-1,center+2,center-2).mapNotNull { i ->
            if(i !in items.indices) return@mapNotNull null
            val s=items[i]; val key="${s.id}|$quality"
            if(freeLookStreams.has(key)) return@mapNotNull null
            Triple(s,key,library.progress(s.id))
        }
        if(targets.isEmpty()) return
        freeLookPrefetchJob?.cancel(true)
        freeLookPrefetchJob=io.submit {
            for((series,key,progress) in targets) {
                if(!foreground) return@submit
                val result=runCatching { repository.detail(series.id,type) }.getOrNull() ?: continue
                if(result.episodes.isEmpty()) continue
                val idx=ResumePlayback.target(result.episodes,progress?.episodeId,progress?.position ?: 0,progress?.completed==true).index
                val http=okhttp3.OkHttpClient.Builder().connectTimeout(4,java.util.concurrent.TimeUnit.SECONDS).readTimeout(4,java.util.concurrent.TimeUnit.SECONDS).callTimeout(8,java.util.concurrent.TimeUnit.SECONDS).build()
                try {
                    val ahead=result.episodes.drop(idx+2).take(2)
                    val remote=RemoteVideo(http,ContentRepository(http).stream(result.episodes[idx].toString(),quality,result.contentType,ahead,speculative=true)).also { it.warm() }
                    freeLookStreams.put(key,PreparedStream(remote,http))
                } catch(e: Exception) { closeTransport(http) }
            }
        }
    }
    private fun closeFreeLook() {
        if(!freeLookActive && freeLookView==null) return
        freeLookActive=false; freeLookView=null; freeLookTicket++; freeLookStreams.clear(); freeLookPrefetchJob?.cancel(true)
        saveProgress(); library.flush(); invalidatePage(); releasePlayer()
    }
    private fun exitFreeLook() {
        closeFreeLook(); resetHomeState(); switchTab(0)
    }
    /** Reservation tab (8) status line: both category counts plus sync state.
     *  Re-rendered in place when a refresh lands. */
    private fun reservationStatusLine(): String = cloudAccount.reservationsSummary()
    /** 预约剧上线后进入「我的预约」时提示一次，不影响正在播放或浏览其他页。 */
    private fun notifyNewlyOnline() {
        if(tab!=9 || screen!="catalog") return
        val count=cloudAccount.consumeNewlyOnlineCount()
        if(count>0) android.widget.Toast.makeText(this,"有 $count 部预约已上线，可在「已上线」分区观看",android.widget.Toast.LENGTH_LONG).show()
    }
    private fun localItems(): List<Series> = when(collection) {
        "later" -> library.later()
        "updates" -> library.favorites().filter { (library.favoriteUpdate(it.id)?.added ?: 0)>0 }
        "resume" -> library.history().filterNot { library.watched(it.series.id) }.map { it.series }
        else -> if(tab==7) library.favorites() else if(tab==9) cloudAccount.reservationsAllSeries() else library.history().map { it.series }
    }
    private fun showCatalog(load: Boolean=false,focusNav: Boolean=false,focusType: Boolean=false) {
        val catT0=android.os.SystemClock.elapsedRealtime()
        notifyNewlyOnline()
        initialCatalogPending=false; restoreStoppedPage=false; pendingDetail=null
        var fetch=load
        // Session cache (10 min TTL): a fresh cached list renders directly without
        // re-fetching — tab/board switching feels instant. Manual refresh clears it.
        if(fetch && page==1 && collection==null) {
            val key=cacheKeyFor(tab)
            val cached=key?.let { catalogCache[it] }
            if(cached!=null && System.currentTimeMillis()-cached.first<catalogTtlMs) {
                page=cached.second.page; catalog=cached.second.items; hasMore=cached.second.hasMore; ranking=cached.second.ranking
                fetch=false
            } else if(tab==0 && homeFetchedAt>0 && System.currentTimeMillis()-homeFetchedAt<catalogTtlMs && (homeShort.isNotEmpty() || homeComic.isNotEmpty() || homeAi.isNotEmpty())) {
                // Home tab: the session fetch is still fresh — render the shelves from
                // the in-memory lists (homeShort/homeComic) without a background refresh.
                fetch=false
            }
        }
        // Never cache a new page number with the previous page's results while a request is pending.
        if(fetch) {
            // Theme mode: the persistent home cache holds the 全部 feed, not the theme's
            // list — showing it while loading would look like the filter is not applied.
            // The theme's own persistent snapshot (7-day TTL) is fine to show, though:
            // switching themes renders it instantly while the refresh runs, same as 全部.
            val cached=if(page==1 && themeSlug.isNotBlank()) library.cachedTheme(tabContentType(),themeSlug)
                else if((tab==0 || tab==1 || tab==2 || tab==3) && page==1 && themeSlug.isBlank()) library.cachedHome(tabContentType()) else null
            catalog=cached?.items ?: emptyList(); hasMore=cached?.hasMore ?: false; ranking=null; homeFromCache=cached!=null
            // Theme mode: the in-memory session cache (10 min) already rendered the list
            // without fetching; only a real background fetch shows the loading grid.
            if(cached!=null && page==1 && themeSlug.isNotBlank()) homeFromCache=true
            // Home shelves need every content type; seed them from the per-type caches.
            if(tab==0 && page==1) {
                homeShort=library.cachedHome(ContentType.SHORT)?.items ?: emptyList()
                homeComic=library.cachedHome(ContentType.COMIC)?.items ?: emptyList()
                homeAi=library.cachedHome(ContentType.AI)?.items ?: emptyList()
            }
        }
        invalidatePage(); screen="catalog"; releaseCatalogViews(); buildingNav=true; val outer=base()
        val leftNav=library.navPosition=="left"
        val container: LinearLayout
        val top: LinearLayout
        if(leftNav) {
            val body=row().apply { gravity=Gravity.TOP }
            outer.addView(body,lp(-1,-1))
            val rail=column().apply { setPadding(dp(6),dp(8),dp(6),dp(8)); background=rounded(surface) }
            body.addView(rail,lp(dp(140),-1).apply { rightMargin=dp(8) })
            top=rail
            container=column().apply { setPadding(dp(8),0,0,0) }
            body.addView(container,lp(0,-1).apply { weight=1f })
        } else { container=outer; top=row().apply { setPadding(0,0,0,dp(8)) } }
        // Entering the reservation tab pulls the phone's reservation list (throttled
        // inside); entering either local shelf (favorites/history/reservations) re-syncs
        // the account when the last pull is stale: phone-side favorites/watch progress
        // made after login arrive here, keeping the shelves genuinely two-way.
        if(tab==9) cloudAccount.refreshReservationsUpcoming()
        if(tab==7 || tab==8 || tab==9) cloudAccount.syncIfStale()
        if(foreground && library.isLoaded && !favoriteMonitor.running) main.post { if(foreground && screen=="catalog") favoriteMonitor.check() }
        val brand=row()
        brand.addView(ImageView(this).apply { setImageResource(com.hongguotv.nativeapp.R.drawable.app_logo_transparent) },lp(dp(28),dp(28)).apply { rightMargin=dp(9) })
        brand.addView(text("红果",22f).apply { typeface=Typeface.create("sans-serif-medium",Typeface.NORMAL) })
        top.addView(brand,lp(dp(120),dp(44)))
        tabLabels.forEachIndexed { index,label ->
            val item=addButton(top,label,index==tab) { switchTab(index) }
            if(leftNav) (item.layoutParams as? LinearLayout.LayoutParams)?.apply { width=-1; bottomMargin=dp(6) }
            fun paint(focused: Boolean) {
                item.setTextColor(if(focused || index==tab) white else muted)
                item.background=rounded(if(focused || index==tab) TvStyle.raised else Color.TRANSPARENT,if(focused) TvStyle.focus else Color.TRANSPARENT)
                item.setTypeface(null,if(focused || index==tab) Typeface.BOLD else Typeface.NORMAL)
            }
            paint(false); item.setOnFocusChangeListener { _,focused ->
                paint(focused)
                // Focus on the nav bar (D-pad up from the cards / back key): collapse
                // the title preview row.
                if(focused) selectionPreview?.blank()
                // D-pad left/right across the global nav switches the page immediately,
                // no OK press needed. The focused nav button keeps focus (no jump).
                // Suppressed during in-place grid rebuilds (infinite scroll): focus is
                // only passing through the nav bar while the grid swaps its views.
                if(focused && index!=tab && !rebuildingGrid && !buildingNav) { navSwitchFocus=true; switchTab(index); navSwitchFocus=false }
                if(focused && index==0 && tab!=0) android.util.Log.i("HongguoTV","nav0 autoFocus tab=$tab buildingNav=$buildingNav navSwitchFocus=$navSwitchFocus")
            }; nav+=item
        }
        if(!leftNav) {
            container.addView(top)
            container.addView(View(this).apply { setBackgroundColor(TvStyle.outline) },lp(-1,dp(1)).apply { bottomMargin=dp(6) })
        }
        buildingNav=false
        android.util.Log.i("HongguoTV","showCatalog navBuilt tab=$tab ${android.os.SystemClock.elapsedRealtime()-catT0}ms")
        // Attach 时系统会把焦点自动给第一个 nav 按钮（首页），非首页 tab 上
        // 这会立刻触发 switchTab(0) 跳回首页；清掉误得的焦点，由各分支重新定位。
        if(tab!=0 && nav.getOrNull(0)?.isFocused==true) nav[0].clearFocus()
        if(tab==5) {
            showFreeLook(container,focusNav)
            android.util.Log.i("HongguoTV","showCatalog tab5 navCount=${nav.size} focusNav=$focusNav")
            // 焦点默认停在顶部「随心看」按钮：左右继续切 tab，按「下键」进入播放窗口，
            // 不默认进入播放窗口，避免一进来方向键就被换剧/切集吃掉。
            nav.getOrNull(tab)?.apply {
                if(!leftNav) nextFocusDownId=freeLookView?.stage?.id ?: View.NO_ID
                else freeLookView?.stage?.nextFocusLeftId=id
                post {
                    val ok=requestFocus()
                    android.util.Log.i("HongguoTV","FreeLook navFocus ok=$ok attached=$isAttachedToWindow rootFocus=${root.hasFocus()}")
                }
            }
            return
        }
        if(tab==10) {
            // The settings scroll is tracked so the back key can snap it to the top.
            val scroll=ScrollView(this); settingsScroll=scroll; val body=column(); scroll.addView(body); container.addView(scroll,lp(-1,0).apply { weight=1f })
            settings(body); if(focusNav) nav[tab].requestFocus(); return
        }
        if(tab==1 || tab==2 || tab==3) {
            // Global short-drama / comic-drama tab: a plain card grid of that content type.
            // Theme bar right below the nav: 全部 (default feed) + the site's theme list.
            val themes=themesFor(tabContentType())
            if(themes.isNotEmpty()) {
                val bar=row().apply { setPadding(0,dp(8),0,dp(6)); gravity=Gravity.LEFT }
                val scroll=HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled=false; isFillViewport=false }
                val strip=row().apply { gravity=Gravity.LEFT }
                scroll.addView(strip)
                themeScroll=scroll
                val current=themeSlug
                themeButtons[""]=addButton(strip,"全部",current.isBlank()) { switchTheme("") }
                    .apply {
                        isSelected=current.isBlank(); nextFocusUpId=nav[tab].id
                        fun paint(focused: Boolean) { background=rounded(if(focused) TvStyle.raised else if(isSelected) TvStyle.raised else surface,if(focused) TvStyle.focus else Color.TRANSPARENT) }
                        paint(false)
                        setOnFocusChangeListener { _,focused ->
                            paint(focused)
                            // Focus landing on a theme button switches immediately (same
                            // direct-switch feel as the rank board bar); suppressed while
                            // the grid rebuilds in place.
                            if(focused && themeSlug!="" && !rebuildingGrid) switchTheme("")
                            // Focus back on the theme bar: collapse the title preview row.
                            if(focused) selectionPreview?.blank()
                            // Wrap-around landed on 全部: scroll the strip back to its start.
                            if(focused) scroll.post { scroll.smoothScrollTo(0,0) }
                        }
                    }
                themes.forEach { theme ->
                    themeButtons[theme.slug]=addButton(strip,theme.label,current==theme.slug) { switchTheme(theme.slug) }
                        .apply {
                            isSelected=current==theme.slug; nextFocusUpId=nav[tab].id
                            fun paint(focused: Boolean) { background=rounded(if(focused) TvStyle.raised else if(isSelected) TvStyle.raised else surface,if(focused) TvStyle.focus else Color.TRANSPARENT) }
                            paint(false)
                            setOnFocusChangeListener { _,focused ->
                                paint(focused)
                                if(focused && themeSlug!=theme.slug && !rebuildingGrid) switchTheme(theme.slug)
                                // Focus back on the theme bar: collapse the title preview row.
                                if(focused) selectionPreview?.blank()
                                // Keep the focused button inside the visible strip as
                                // focus moves right beyond the screen edge.
                                if(focused) scroll.post { scroll.smoothScrollTo((left-scroll.width+width+dp(12)).coerceAtLeast(0),0) }
                            }
                        }
                }
                // Explicit left/right chain, wrap-around: pressing right past the last
                // theme jumps to the first (and vice versa). The explicit IDs keep
                // Android's geometric search out of the loop entirely — it never
                // escapes upward to the nav bar on a short strip.
                val ordered=themeButtons.values.toList()
                ordered.forEachIndexed { index,view ->
                    view.nextFocusLeftId=if(index==0) ordered.last().id else ordered[index-1].id
                    view.nextFocusRightId=if(index==ordered.lastIndex) ordered.first().id else ordered[index+1].id
                }
                bar.addView(scroll,lp(0,dp(46)).apply { weight=1f })
                container.addView(bar)
                nav.forEach { it.nextFocusDownId=themeButtons[current]?.id ?: themeButtons[""]!!.id }
            } else nav.forEach { it.nextFocusDownId=View.NO_ID }
        }
        if(tab==4) {
            // Global search: full-width three-column keyboard layout, no content-type filter.
            // Left ~30%: query box + search/clear + phone-input/delete + A-Z grid.
            // Middle ~30%: live suggestions. Right ~40%: history, or result cards after a search.
            container.addView(buildTvSearchScreen())
            nav.forEach { it.nextFocusDownId=tvQueryView?.id ?: nav[tab].id }
            // Returning from a detail page lands on the top nav "搜索" tab in the fresh three-column layout.
            if(focusNav) nav[tab].requestFocus()
            return
        } else if(tab==6) {
            val boards=row().apply { setPadding(0,dp(8),0,dp(6)) }
            boards.addView(text("片库",12f,muted),lp(dp(42),-2))
            val current=library.rankBoard
            RankBoard.entries.forEach { board ->
                rankButtons[board]=addButton(boards,board.label,current==board) { switchRankBoard(board) }
                    .apply {
                        isSelected=current==board; nextFocusUpId=nav[tab].id
                        // Focus landing on a board button switches the board immediately,
                        // no OK press needed — same direct-switch feel as the top nav.
                        // The paint (white focus ring) from focusStyle must be re-applied
                        // here: setting a new focus listener replaces the old one.
                        fun paint(focused: Boolean) { background=rounded(if(focused) TvStyle.raised else if(isSelected) TvStyle.raised else surface,if(focused) TvStyle.focus else Color.TRANSPARENT) }
                        paint(false)
                        setOnFocusChangeListener { _,focused ->
                            paint(focused)
                            // Focus landing on a board button switches the board immediately,
                            // no OK press needed — same direct-switch feel as the top nav.
                            // Focus back on the board bar: collapse the title preview row.
                            if(focused) selectionPreview?.blank()
                            if(focused && board!=library.rankBoard && !rebuildingGrid) switchRankBoard(board)
                        }
                    }
            }
            container.addView(boards)
            val heading=row().apply { setPadding(0,dp(8),0,dp(6)) }
            rankTitle=text(library.rankBoard.label,25f).apply { setTypeface(null,Typeface.BOLD) }
            heading.addView(rankTitle,lp(0,-2).apply { weight=1f })
            rankRefresh=addButton(heading,"刷新榜单") { page=1; catalogFocus=""; invalidateCatalogCache(); rankFocusBoard=library.rankBoard; showCatalog(true,focusType=true) }.apply { nextFocusUpId=rankButtons[current]?.id ?: nav[tab].id }
            container.addView(heading)
            rankSubtitle=text(if(fetch) "正在读取最新榜单…" else ranking?.updatedText?.ifBlank { "来源：红果${library.rankBoard.label}" } ?: "来源：红果${library.rankBoard.label}",13f,muted)
                .apply { setPadding(0,0,0,dp(8)) }
            container.addView(rankSubtitle)
            nav.forEach { it.nextFocusDownId=rankButtons[current]?.id ?: rankRefresh!!.id }
            rankButtons.values.forEach { it.nextFocusDownId=rankRefresh!!.id }
        } else if(tab==5 || tab>6) {
            val heading=row().apply { setPadding(0,dp(14),0,dp(6)) }
            heading.addView(text(when(tab) { 7 -> "我的收藏"; 8 -> "接着上次看"; 9 -> "我的预约"; 5 -> "随心看"; else -> "接着上次看" },25f).apply { setTypeface(null,Typeface.BOLD) },lp(0,-2).apply { weight=1f })
            if(tab==7) {
                favoriteCheck=addButton(heading,"检查更新") { favoriteMonitor.check(force=true) }.apply { nextFocusUpId=nav[tab].id }
                if(library.favorites().isNotEmpty()) {
                    historyManage=addButton(heading,"管理收藏") {
                        val rows=library.favorites()
                        tvTools.choose("选择要管理的收藏",rows.map { it.title },historyManage,{ index -> manageFavorite(rows[index],historyManage) },"清空收藏") {
                            tvTools.confirm("清空收藏","将删除本机全部收藏，观看记录会保留。",historyManage) {
                                library.clearFavorites(); cloudAccount.onLocalFavoritesCleared(); catalogFocus=""; showCatalog()
                            }
                        }
                    }.apply { nextFocusUpId=nav[tab].id }
                }
            }
            if(tab==8 && library.history().isNotEmpty()) {
                historyManage=addButton(heading,"管理记录") {
                    val rows=library.history()
                    tvTools.choose("选择要管理的观看记录",rows.map { it.series.title },historyManage,{ index -> manageHistory(rows[index].series,historyManage) },"清空记录") {
                        tvTools.confirm("清空观看记录","将删除本机所有观看进度，收藏会保留。",historyManage) {
                            val ids=library.history().map { it.series.id }.toSet()
                            library.clearHistory(); cloudAccount.onLocalHistoryRemoved(ids); catalogFocus=""; showCatalog()
                        }
                    }
                }.apply { nextFocusUpId=nav[tab].id }
            }
            if(tab==9) {
                // Refresh only re-pulls the phone's list; the async result arrives through
                // onHistoryChanged → refreshLibraryCards, which rebuilds the grid in place.
                // A full showCatalog() here would destroy this focused button mid-click,
                // focus would flash onto the nav bar, and the nav listener would
                // switchTab(0) — the reported "refresh kicks me back to the home page".
                tabRefresh=addButton(heading,"刷新预约") {
                    if(!cloudAccount.signedIn) { tvTools.info("未登录","登录红果账号后，这里会显示手机端的预约。",tabRefresh); return@addButton }
                    cloudAccount.refreshReservationsNow()
                }.apply { nextFocusUpId=nav[tab].id }
            }
            if(tab==5) {
                tabRefresh=addButton(heading,"换一批") {
                    randomFocusRefresh=true; refreshRandomBatch(); showCatalog()
                }.apply { nextFocusUpId=nav[tab].id }
            }
            container.addView(heading)
            if(tab==7) {
                favoriteStatus=text(favoriteMonitor.status,13f,muted).apply { setPadding(0,0,0,dp(6)) }; container.addView(favoriteStatus)
            }
            if(tab==9) {
                val sectionBar=row().apply { setPadding(0,dp(2),0,dp(2)) }
                reservationSectionButtons.clear()
                val labels=listOf("已上线 (${cloudAccount.reservationsOnlineSeries().size})","待上线 (${cloudAccount.reservationsUpcomingSeries().size})")
                labels.forEachIndexed { idx,label ->
                    val btn=addButton(sectionBar,label,reservationSection==idx) { switchReservationSection(idx) }.apply {
                        isSelected=reservationSection==idx; nextFocusUpId=nav[tab].id
                        fun paint(focused: Boolean) { background=rounded(if(focused) TvStyle.raised else if(isSelected) TvStyle.raised else surface,if(focused) TvStyle.focus else Color.TRANSPARENT) }
                        paint(false)
                        setOnFocusChangeListener { _,focused ->
                            paint(focused)
                            if(focused) {
                                selectionPreview?.blank()
                                if(reservationSection!=idx && !rebuildingGrid) switchReservationSection(idx)
                            }
                        }
                    }
                    reservationSectionButtons.add(btn)
                }
                reservationSectionButtons[0].nextFocusLeftId=reservationSectionButtons[1].id
                reservationSectionButtons[0].nextFocusRightId=reservationSectionButtons[1].id
                reservationSectionButtons[1].nextFocusLeftId=reservationSectionButtons[0].id
                reservationSectionButtons[1].nextFocusRightId=reservationSectionButtons[0].id
                container.addView(sectionBar)
                tabStatus=text(reservationStatusLine(),13f,muted).apply { setPadding(0,0,0,dp(6)) }; container.addView(tabStatus)
            }
        }
        val body=column(); catalogBody=body; container.addView(body,lp(-1,0).apply { weight=1f })
        if(localCatalog()) {
            // Local lists (favorites / history / collections) render as one infinite
            // grid, same as the drama tabs: no paging row, focus past the last row
            // appends the next local page. The current page window survives tab
            // switches (tabState restores page before this reloads the list).
            catalog=localItems(); ranking=null
            page=page.coerceIn(1,maxOf(1,(catalog.size+pageSize-1)/pageSize))
            hasMore=catalog.size>page*pageSize
        }
        if(fetch) {
            if(tab==0 || tab==1 || tab==2 || tab==3) catalogGrid(body,focusNav,focusType,loading=true)
            else {
                message(body,"正在加载…")
                // Board switch: focus the freshly selected board button while loading.
                if(focusType) rankButtons[rankFocusBoard ?: library.rankBoard]?.requestFocus() ?: nav[tab].requestFocus()
                else nav[tab].requestFocus()
            }
            val requestTab=tab; val requestPage=page; val requestQuery=query; val requestType=tabContentType(); val requestBoard=library.rankBoard
            val requestTheme=themeSlug; val requestThemeObj=if(requestTheme.isBlank()) null else themesByType[requestType]?.firstOrNull { it.slug==requestTheme }
            work({
                // The home tab fetches every content type at once so its shelves
                // (热门发现·短剧 / 漫剧 / AI剧) refresh together.
                when(requestTab) {
                    0 -> Triple(repository.home(requestPage,ContentType.SHORT), repository.home(requestPage,ContentType.COMIC), repository.home(requestPage,ContentType.AI))
                    1 -> if(requestThemeObj!=null) Triple(repository.themeCatalog(ContentType.SHORT,requestThemeObj,requestPage), CatalogPage(emptyList(),false), CatalogPage(emptyList(),false))
                        else Triple(repository.home(requestPage,ContentType.SHORT), CatalogPage(emptyList(),false), CatalogPage(emptyList(),false))
                    // The triple is (shortResult, comicResult, aiResult); tabs 2/3 read
                    // their own slot: a comic/AI theme's list must go there, not the first.
                    2 -> if(requestThemeObj!=null) Triple(CatalogPage(emptyList(),false), repository.themeCatalog(ContentType.COMIC,requestThemeObj,requestPage), CatalogPage(emptyList(),false))
                        else Triple(CatalogPage(emptyList(),false), repository.home(requestPage,ContentType.COMIC), CatalogPage(emptyList(),false))
                    3 -> if(requestThemeObj!=null) Triple(CatalogPage(emptyList(),false), CatalogPage(emptyList(),false), repository.themeCatalog(ContentType.AI,requestThemeObj,requestPage))
                        else Triple(CatalogPage(emptyList(),false), CatalogPage(emptyList(),false), repository.home(requestPage,ContentType.AI))
                    6 -> Triple(CatalogPage(emptyList(),false), CatalogPage(emptyList(),false), repository.ranking(requestBoard,requestPage))
                    else -> Triple(repository.search(requestQuery,requestPage,requestType), CatalogPage(emptyList(),false), CatalogPage(emptyList(),false))
                }
            }, { (shortResult,comicResult,aiResult) ->
                if(requestPage==1) {
                    // Session cache: remember the fetched page so tab/board switches within
                    // the TTL re-render instead of re-fetching.
                    val cacheKey=when {
                        requestTab==1 && requestThemeObj!=null -> "theme:short:${requestTheme}"
                        requestTab==2 && requestThemeObj!=null -> "theme:comic:${requestTheme}"
                        requestTab==3 && requestThemeObj!=null -> "theme:ai:${requestTheme}"
                        else -> null
                    }
                    if(cacheKey!=null) {
                        val themeResult=if(requestTab==1) shortResult else if(requestTab==2) comicResult else aiResult
                        catalogCache[cacheKey]=System.currentTimeMillis() to CatalogState(requestPage,themeResult.items,themeResult.hasMore,null)
                        // Persistent theme snapshot (7-day TTL): next app start / theme
                        // switch renders it instantly while the refresh runs in background.
                        library.cacheTheme(requestType,requestTheme,themeResult.items,themeResult.hasMore)
                    }
                    when(requestTab) {
                        1 -> if(requestThemeObj==null) catalogCache["short"]=System.currentTimeMillis() to CatalogState(requestPage,shortResult.items,shortResult.hasMore,shortResult.ranking)
                        2 -> if(requestThemeObj==null) catalogCache["comic"]=System.currentTimeMillis() to CatalogState(requestPage,comicResult.items,comicResult.hasMore,comicResult.ranking)
                        3 -> if(requestThemeObj==null) catalogCache["ai"]=System.currentTimeMillis() to CatalogState(requestPage,aiResult.items,aiResult.hasMore,aiResult.ranking)
                        6 -> catalogCache["rank:${requestBoard.storedValue}"]=System.currentTimeMillis() to CatalogState(requestPage,aiResult.items,aiResult.hasMore,aiResult.ranking)
                    }
                    if(requestTab==0) homeFetchedAt=System.currentTimeMillis()
                    when(requestTab) {
                        0 -> { library.cacheHome(ContentType.SHORT,shortResult.items,shortResult.hasMore); library.cacheHome(ContentType.COMIC,comicResult.items,comicResult.hasMore); library.cacheHome(ContentType.AI,aiResult.items,aiResult.hasMore) }
                        1 -> if(requestThemeObj==null) library.cacheHome(ContentType.SHORT,shortResult.items,shortResult.hasMore)
                        2 -> if(requestThemeObj==null) library.cacheHome(ContentType.COMIC,comicResult.items,comicResult.hasMore)
                        3 -> if(requestThemeObj==null) library.cacheHome(ContentType.AI,aiResult.items,aiResult.hasMore)
                    }
                }
                if(requestTab==0 && requestPage==1) {
                    homeShort=shortResult.items; homeComic=comicResult.items; homeAi=aiResult.items
                    catalog=shortResult.items+comicResult.items+aiResult.items; hasMore=shortResult.hasMore || comicResult.hasMore || aiResult.hasMore; ranking=shortResult.ranking
                    if(homeFromCache || tvTools.showing || updater.showing) {
                        homeScreen?.refresh?.text="热门已更新 · 按确认查看"
                        homeScreen?.refresh?.setOnClickListener { showCatalog() }
                    } else showCatalog()
                } else {
                    val result=if(requestTab==1) shortResult else if(requestTab==2) comicResult else if(requestTab==3) aiResult else if(requestTab==6) aiResult else shortResult
                    catalog=result.items; hasMore=result.hasMore; ranking=result.ranking
                    val keepNav=nav.any { it.hasFocus() }; val keepType=rankButtons.values.any { it.hasFocus() } || rankFocusBoard!=null
                    // Theme switch: focus is sitting on a theme button (the bar lives above
                    // the body, so it survives this rebuild) — keep it there, never push
                    // focus to the nav.
                    val keepTheme=themeFocusSlug!=null || themeButtons.values.any { it.hasFocus() }
                    rankTitle?.text=library.rankBoard.label
                    rankSubtitle?.text=ranking?.updatedText?.ifBlank { "来源：红果${library.rankBoard.label}" } ?: "来源：红果${library.rankBoard.label}"
                    tabSubtitle?.text="来源：红果${tabContentType().label}"
                    body.removeAllViews(); catalogGrid(body,keepNav || focusNav,keepType || focusType || keepTheme)
                }
            }, { problem ->
                if(requestTab==0 && requestPage==1) {
                    homeScreen?.refresh?.text=if(homeShort.isNotEmpty() || homeComic.isNotEmpty() || homeAi.isNotEmpty()) "当前显示上次内容 · 联网后按确认刷新" else "热门暂时无法加载 · 按确认重试"
                    homeScreen?.refresh?.setOnClickListener { showCatalog(true) }
                    return@work
                }
                catalog=emptyList(); hasMore=false; ranking=null
                if(requestTab==6) rankSubtitle?.text="榜单加载失败" else tabSubtitle?.text="内容加载失败"
                if(problem is SearchSessionExpiredException) {
                    page=1; catalogFocus=""
                    Toast.makeText(this,"搜索结果已过期，已回到第 1 页刷新",Toast.LENGTH_LONG).show()
                    showCatalog(true)
                } else {
                    body.removeAllViews()
                    error(body,problem) { showCatalog(true) }
                }
            })
        } else catalogGrid(body,focusNav,focusType)
    }
    private fun catalogGrid(body: LinearLayout,focusNav: Boolean,focusType: Boolean=false,loading: Boolean=false) {
        if(tab==0 && page==1 && collection==null) { renderHome(body,focusNav,focusType,loading); return }
        catalogCards.clear(); cardImages.clear(); collectionBack=null
        if(collection!=null) {
            val heading=row()
            collectionBack=addButton(heading,"‹ 返回首页") { leaveCollection(); showCatalog() }.apply {
                nextFocusUpId=nav[tab].id
                nextFocusDownId=id
            }
            heading.addView(text(when(collection) { "later" -> "稍后看"; "updates" -> "收藏有更新"; else -> "接着看" },22f))
            body.addView(heading)
        }
        if(tab==9 && collection==null) {
            reservationGrid(body,focusNav,focusType,loading)
            return
        }
        // Infinite grids append pages in place, so their scroll key ignores the page number.
        catalogPageKey=if(tab==5) "$tab:${randomFeed.batch}" else if(tab==1 || tab==2 || tab==3 || tab==6 || localCatalog()) "$tab:${collection.orEmpty()}:$themeSlug:$query" else "$tab:${collection.orEmpty()}:$page:$query"
        val preview=SeriesPreview(this); selectionPreview=preview; body.addView(preview)
        // Collapsible preview everywhere (theme tabs, ranking, favorites, history):
        // the whole bar hides until a card actually takes focus and shows its title.
        preview.collapsible=true; if(catalogFocus.isBlank()) preview.blank()
        val scroll=ScrollView(this).apply { isFillViewport=false; isVerticalScrollBarEnabled=false; clipToPadding=false }; catalogScroll=scroll
        val list=column(); scroll.addView(list); body.addView(scroll,lp(-1,0).apply { weight=1f })
        var restoringScroll=true
        val displayed=if(tab==5) catalog.filterNot { it.id in library.hidden() } else if(localCatalog()) catalog.take(page*pageSize) else if(tab==1 || tab==2 || tab==3 || tab==6) catalog else if(tab==0) catalog.filterNot { it.id in library.hidden() } else catalog.take(30)
        if(displayed.isEmpty()) {
            message(list,if(loading) "正在加载推荐…" else when(tab) { 4 -> if(query.isBlank()) "输入关键词，用遥控器确认搜索" else "没有找到相关${library.contentType.label}，换个关键词试试"; 7 -> "在剧集详情中选择收藏，喜欢的剧就会出现在这里"; 8 -> "播放过的剧集会自动保存在这里"; 9 -> if(cloudAccount.signedIn) "手机端暂无预约，在手机红果 App 里预约的剧会出现在这里" else "登录红果账号后，这里会显示手机端的预约"; else -> "本页没有更多内容" })
            if(tab==5) ensureRandomPool()
            if(tab==0 && page>1) addButton(list,"上一页") { page--; showCatalog(!localCatalog()) }
            if(tab==0 && hasMore) addButton(list,"下一页") { page++; showCatalog(!localCatalog()) }
            if(themeFocusSlug!=null) { val slug=themeFocusSlug; themeFocusSlug=null; themeButtons[slug]?.requestFocus() ?: nav[tab].requestFocus() }
            // Focus already sits on a theme button (empty theme result): leave it there.
            else if((tab==1 || tab==2 || tab==3) && themeButtons.values.any { it.hasFocus() }) Unit
            else if(focusType) rankButtons[rankFocusBoard ?: library.rankBoard]?.requestFocus() ?: nav[tab].requestFocus() else if(collectionBack!=null && !focusNav) collectionBack?.requestFocus() else nav[tab].requestFocus()
            return
        }
        val cards=mutableListOf<View>(); val count=6; val gap=dp(14); val width=((resources.displayMetrics.widthPixels*.9f-gap*(count-1))/count).toInt()
        // Infinite grids (short/comic/ai/ranking tabs + local lists) append pages as focus reaches the last row.
        val infiniteScroll=tab==1 || tab==2 || tab==3 || tab==6 || tab==5 || localCatalog()
        val flatIndex=mutableMapOf<View,Int>()
        // Register the grid geometry so loadMore can append rows incrementally (no rebuild).
        if(infiniteScroll) {
            gridList=list; gridScroll=scroll; gridCards=cards; gridFlatIndex=flatIndex
            gridCount=count; gridWidth=width; gridLoadingRow=null
        }
        // Reservation strip moved to its own tab (8); tab 7 renders only the
        // watched-history grid.
        displayed.chunked(count).forEach { items -> list.addView(buildCardRow(items,cards,flatIndex,count,width,gap,scroll,list,preview,infiniteScroll,{ restoringScroll }),lp(-1,-2).apply { bottomMargin=dp(10) }) }
        if(infiniteScroll) {
            // No paging row below: every card leads to the row under it, and the last
            // row keeps focus on DOWN; the next page loads before focus reaches it.
            cards.forEachIndexed { index,card -> card.nextFocusDownId=if(index+count<cards.size) cards[index+count].id else card.id }
            if(hasMore) {
                // Loading indicator at the bottom of an infinite grid; removed once the next
                // page arrives (the grid appends the new rows in place).
                gridLoadingRow=text("正在加载更多…",17f,muted).apply { setPadding(0,dp(28),0,dp(18)) }
                list.addView(gridLoadingRow)
            }
        } else {
            val paging=row(); paging.gravity=Gravity.CENTER
            if((tab<=4 || tab==6) || localCatalog()) {
                val prev=addButton(paging,"上一页") { if(page>1) { page--; catalogFocus=""; showCatalog(!localCatalog()) } }.apply { isEnabled=page>1; isFocusable=page>1; alpha=if(page>1) 1f else .4f }
                paging.addView(text(if(localCatalog()) "第 $page / ${maxOf(1,(catalog.size+pageSize-1)/pageSize)} 页" else if(tab==6 && ranking!=null) "第 $page / ${ranking!!.totalPages} 页" else "第 $page 页",14f,muted).apply { gravity=Gravity.CENTER },lp(dp(if(tab==6) 135 else 95),dp(44)))
                val next=addButton(paging,"下一页") { if(hasMore) { page++; catalogFocus=""; showCatalog(!localCatalog()) } }.apply { isEnabled=hasMore; isFocusable=hasMore; alpha=if(hasMore) 1f else .4f }
                list.addView(paging,lp(-1,dp(50)))
                cards.forEachIndexed { index,card ->
                    card.nextFocusDownId=if(index+count<cards.size) cards[index+count].id else if(index/count<cards.lastIndex/count) cards.last().id else next?.takeIf { it.isFocusable }?.id ?: prev?.takeIf { it.isFocusable }?.id ?: card.id
                }
            }
        }
        cards.forEachIndexed { index,card ->
            card.nextFocusLeftId=if(index%count==0) card.id else cards[index-1].id
            card.nextFocusRightId=if(index%count==count-1 || index==cards.lastIndex) card.id else cards[index+1].id
            card.nextFocusUpId=if(index<count) (collectionBack?.id ?: themeButtons[themeSlug]?.id ?: tabRefresh?.id ?: rankRefresh?.id ?: favoriteCheck?.id ?: historyManage?.id ?: nav[tab].id) else cards[index-count].id
        }
        nav.forEach { it.nextFocusDownId=if(infiniteScroll && tab!=6) (themeButtons[themeSlug]?.id ?: cards.first().id) else tabRefresh?.id ?: rankButtons[library.rankBoard]?.id ?: rankRefresh?.id ?: favoriteCheck?.id ?: historyManage?.id ?: cards.first().id }
        themeButtons.values.forEach { it.nextFocusDownId=cards.first().id }
        rankButtons.values.forEach { it.nextFocusDownId=rankRefresh?.id ?: cards.first().id }
        rankRefresh?.nextFocusDownId=cards.first().id
        tabRefresh?.nextFocusDownId=cards.first().id
        historyManage?.nextFocusDownId=cards.first().id
        favoriteCheck?.nextFocusDownId=cards.first().id
        collectionBack?.nextFocusDownId=cards.first().id
        when {
            randomFocusRefresh -> { randomFocusRefresh=false; tabRefresh?.requestFocus() ?: nav[tab].requestFocus() }
            homeGridFocus -> { homeGridFocus=false; cards.first().requestFocus() }
            rankFocusBoard!=null -> { val board=rankFocusBoard; rankFocusBoard=null; rankButtons[board]?.requestFocus() ?: nav[tab].requestFocus() }
            themeFocusSlug!=null -> { val slug=themeFocusSlug; themeFocusSlug=null; themeButtons[slug]?.requestFocus() ?: nav[tab].requestFocus() }
            // Focus already sits on a theme button (data arrived after a theme switch):
            // leave it alone — do not hand focus to the nav.
            (tab==1 || tab==2 || tab==3) && themeButtons.values.any { it.hasFocus() } -> Unit
            // In-place rebuild (refreshLibraryCards): focus sits on a control that lives
            // outside catalogBody and survived the rebuild — a nav bar button (e.g. focus
            // resting on 我的预约 while its async data lands) or a heading button
            // (刷新预约/管理记录/检查更新). Keep it there; an async data landing must
            // never move the user's focus.
            nav.any { it.hasFocus() } || tabRefresh?.hasFocus()==true || historyManage?.hasFocus()==true || favoriteCheck?.hasFocus()==true || reservationSectionButtons.any { it.hasFocus() } -> Unit
            focusNav -> nav[tab].requestFocus()
            (tab==1 || tab==2 || tab==3) && catalogFocus.isBlank() -> nav[tab].requestFocus()
            else -> cards[displayed.indexOfFirst { it.id==catalogFocus }.coerceAtLeast(0)].requestFocus()
        }
        val savedScroll=scrollPositions[catalogPageKey]
        scroll.post {
            if(catalogScroll!==scroll) return@post
            cards.forEach { view ->
                val card=view as LinearLayout
                val image=card.getChildAt(0)
                val textHeight=card.paddingTop+card.paddingBottom+(1 until card.childCount).sumOf { card.getChildAt(it).measuredHeight }
                val target=minOf(((width-dp(8))/TvStyle.POSTER_ASPECT).toInt(),(scroll.height-textHeight-dp(4)).coerceAtLeast(dp(48)))
                if(image.layoutParams.height!=target) image.layoutParams=image.layoutParams.apply { height=target }
            }
            scroll.post settle@{
                if(catalogScroll!==scroll) return@settle
                savedScroll?.let { scroll.scrollTo(0,it) }
                (cards.firstOrNull { it.hasFocus() }?.parent as? View)?.let { line ->
                    val y=when {
                        line.top<scroll.scrollY -> line.top
                        line.bottom>scroll.scrollY+scroll.height -> if(line.height>=scroll.height) line.top else line.bottom-scroll.height
                        else -> scroll.scrollY
                    }
                    scroll.scrollTo(0,y.coerceAtLeast(0))
                }
                restoringScroll=false
            }
        }
    }
    /** 我的预约：按子 tab 只展示「已上线」或「待上线」一个分区，独立滚动与焦点导航。 */
    private fun reservationGrid(body: LinearLayout,focusNav: Boolean,focusType: Boolean,loading: Boolean) {
        catalogPageKey="9:$reservationSection"
        val preview=SeriesPreview(this); selectionPreview=preview; body.addView(preview)
        preview.collapsible=true; if(catalogFocus.isBlank()) preview.blank()
        val scroll=ScrollView(this).apply { isFillViewport=false; isVerticalScrollBarEnabled=false; clipToPadding=false }; catalogScroll=scroll
        val list=column(); scroll.addView(list); body.addView(scroll,lp(-1,0).apply { weight=1f })
        var restoringScroll=true
        val cards=mutableListOf<View>(); val flatIndex=mutableMapOf<View,Int>(); val rows=mutableListOf<List<View>>()
        val count=6; val gap=dp(14); val width=((resources.displayMetrics.widthPixels*.9f-gap*(count-1))/count).toInt()
        gridList=list; gridScroll=scroll; gridCards=cards; gridFlatIndex=flatIndex
        gridCount=count; gridWidth=width; gridLoadingRow=null
        val items=if(reservationSection==0) cloudAccount.reservationsOnlineSeries() else cloudAccount.reservationsUpcomingSeries()
        if(items.isEmpty()) {
            message(list,if(loading) "正在读取预约…" else if(!cloudAccount.signedIn) "登录红果账号后，这里会显示手机端的预约"
            else if(reservationSection==0) "暂无已上线的预约，手机端预约的剧上线后会出现在这里"
            else "暂无待上线的预约")
        } else items.chunked(count).forEach { rowItems ->
            val before=cards.size
            val line=buildCardRow(rowItems,cards,flatIndex,count,width,gap,scroll,list,preview,false,{ restoringScroll })
            list.addView(line,lp(-1,-2).apply { bottomMargin=dp(10) })
            rows+=cards.drop(before)
        }
        rows.forEachIndexed { r,rowCards ->
            rowCards.forEachIndexed { c,card ->
                card.nextFocusLeftId=if(c==0) card.id else rowCards[c-1].id
                card.nextFocusRightId=if(c==rowCards.lastIndex) card.id else rowCards[c+1].id
                card.nextFocusUpId=if(r>0) rows[r-1].getOrNull(c)?.id ?: rows[r-1].first().id
                    else tabRefresh?.id ?: reservationSectionButtons.getOrNull(reservationSection)?.id ?: nav[tab].id
                card.nextFocusDownId=if(r<rows.lastIndex) rows[r+1].getOrNull(c)?.id ?: rows[r+1].first().id else card.id
            }
        }
        nav.forEach { it.nextFocusDownId=reservationSectionButtons.getOrNull(reservationSection)?.id ?: tabRefresh?.id ?: nav[tab].id }
        reservationSectionButtons.forEach { it.nextFocusDownId=tabRefresh?.id ?: rows.firstOrNull()?.first()?.id ?: nav[tab].id }
        tabRefresh?.nextFocusDownId=rows.firstOrNull()?.first()?.id ?: reservationSectionButtons.getOrNull(reservationSection)?.id ?: nav[tab].id
        when {
            reservationFocusSection!=null -> {
                val section=reservationFocusSection!!; reservationFocusSection=null
                reservationSectionButtons.getOrNull(section)?.requestFocus() ?: nav[tab].requestFocus()
            }
            nav.any { it.hasFocus() } || tabRefresh?.hasFocus()==true || reservationSectionButtons.any { it.hasFocus() } -> Unit
            focusNav -> nav[tab].requestFocus()
            else -> {
                val target=cards.firstOrNull { (it as? LinearLayout)?.tag==catalogFocus } ?: rows.firstOrNull()?.firstOrNull()
                if(target!=null) target.requestFocus() else nav[tab].requestFocus()
            }
        }
        val savedScroll=scrollPositions[catalogPageKey]
        scroll.post {
            if(catalogScroll!==scroll) return@post
            cards.forEach { view ->
                val card=view as LinearLayout
                val image=card.getChildAt(0)
                val textHeight=card.paddingTop+card.paddingBottom+(1 until card.childCount).sumOf { card.getChildAt(it).measuredHeight }
                val target=minOf(((width-dp(8))/TvStyle.POSTER_ASPECT).toInt(),(scroll.height-textHeight-dp(4)).coerceAtLeast(dp(48)))
                if(image.layoutParams.height!=target) image.layoutParams=image.layoutParams.apply { height=target }
            }
            scroll.post settle@{
                if(catalogScroll!==scroll) return@settle
                savedScroll?.let { scroll.scrollTo(0,it) }
                (cards.firstOrNull { it.hasFocus() }?.parent as? View)?.let { line ->
                    val y=when {
                        line.top<scroll.scrollY -> line.top
                        line.bottom>scroll.scrollY+scroll.height -> if(line.height>=scroll.height) line.top else line.bottom-scroll.height
                        else -> scroll.scrollY
                    }
                    scroll.scrollTo(0,y.coerceAtLeast(0))
                }
                restoringScroll=false
            }
        }
    }
    private fun selectionStatus(series: Series): String {
        val progress=library.progress(series.id)
        return listOf(if(library.favorite(series.id)) "已收藏" else "",if(library.queued(series.id)) "稍后看" else "",
            if(library.watched(series.id)) "整剧已看完" else progress?.let { "上次第 ${it.episodeIndex+1} 集 · ${formatTime(it.position)}" }.orEmpty()).filter { it.isNotBlank() }.joinToString(" · ")
    }
    /** One catalog card. Extracted from the row builder so appendRows can drop new cards
     *  into a trailing partial row's empty slots: pages arrive in any size (the feed
     *  returns 5, 14, 23… rows; the local 穿越 filter thins it further), and per-page
     *  chunking would litter the grid with 1-5 card rows. The card registers itself in
     *  cards/flatIndex; the caller places it in a row.
     *  restoring is a supplier: catalogGrid flips it to false once the initial scroll
     *  settles, and the closures must observe that change (a Boolean parameter would
     *  freeze the build-time value forever). */
    private fun buildCard(item: Series,line: LinearLayout,cards: MutableList<View>,flatIndex: MutableMap<View,Int>,count: Int,width: Int,scroll: ScrollView,list: LinearLayout,preview: SeriesPreview,infiniteScroll: Boolean,restoring: () -> Boolean): View {
        val card=column(); card.setPadding(dp(4),dp(4),dp(4),dp(9)); focusStyle(card); card.contentDescription=item.title; card.tag=item.id; catalogCards[item.id]=card
        // Ranking (tab 5) and comic (tab 2) pages carry heat metadata in
        // ranking.positions; no rank badge is drawn on the artwork.
        val position=if(tab==6 || tab==2) ranking?.positions?.get(item.id) else null
        val artwork=FrameLayout(this); card.addView(artwork,lp(-1,((width-dp(8))/TvStyle.POSTER_ASPECT).toInt()))
        val image=ImageView(this).apply { scaleType=ImageView.ScaleType.FIT_CENTER; importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }; artwork.addView(image,FrameLayout.LayoutParams(-1,-1)); loadCover(image,item.cover); cardImages[item.id]=image to item.cover
        card.addView(text(item.title,14f).apply { maxLines=2; minLines=2; ellipsize=TextUtils.TruncateAt.END; setPadding(dp(3),dp(7),dp(3),0) },lp(-1,-2).apply { weight=1f })
        val progress=if(tab==8 || collection=="resume") library.progress(item.id) else null
        // Unified card badge: episode count followed by heat when available
        // (e.g. "全40集   100万热度" / "更新至80集   100万热度" / "第1集·00:10   100万热度").
        val heat=if(tab==6 || tab==2) position?.heat else null
        val episodeText=if(tab==7) library.favoriteLabel(item.id) else if(progress!=null) if(library.watched(item.id)) "整剧已看完" else "第${progress.episodeIndex+1}集·${formatTime(progress.position)}" else item.badge
        val badgeText=if(heat.isNullOrBlank()) episodeText else listOf(episodeText,heat).filter { it.isNotBlank() }.joinToString("   ")
        val badge=text(badgeText,12f,if(tab==6 || tab==7) accent else muted).apply { maxLines=1; minLines=1; minHeight=dp(19); ellipsize=TextUtils.TruncateAt.END; setPadding(dp(3),0,0,0) }
        card.addView(badge,lp(-1,-2)); if(tab==7) favoriteBadges[item.id]=badge
        card.setOnClickListener {
            catalogFocus=item.id
            val auto=tab==5 && library.randomAutoplay
            openDetail(item,auto || tab==8 || collection=="resume" || collection=="updates")
        }
        card.setOnLongClickListener { catalogFocus=item.id; quickActions(item,card); true }
        card.setOnKeyListener { _,key,event -> if(key==KeyEvent.KEYCODE_MENU) { if(event.action==KeyEvent.ACTION_UP) { catalogFocus=item.id; quickActions(item,card) }; true } else false }
        card.setOnFocusChangeListener { _,focused -> card.background=TvStyle.card(this,focused)
            if(focused) { catalogFocus=item.id; loadCover(image,item.cover); preview.show(item,selectionStatus(item));
                // Prefetch trigger: fire one row early (when focus enters the second-to-last
                // row), so the next page is usually in hand before focus reaches the bottom.
                if(infiniteScroll && hasMore && (flatIndex[card] ?: 0)+count*2>=cards.size) loadMore()
                // Row-aligned scrolling: the focused row lands at the top of the viewport
                // (same view as the first row on entry), so the previous row never peeks
                // partially under the preview bar. Rows already fully visible stay put.
                if(!restoring()) scroll.post { scroll.smoothScrollTo(0,when {
                    line.top<scroll.scrollY -> line.top
                    line.bottom>scroll.scrollY+scroll.height -> line.top.coerceAtMost((list.height-scroll.height).coerceAtLeast(0))
                    else -> scroll.scrollY }) } }
            // Focus left the cards (paging row / refresh button / nav bar): collapse
            // the title preview row again. Deferred one message: a card→card move
            // fires the old card's loss before the new card's gain.
            else if(preview.collapsible) main.post { if(!cards.any { it.hasFocus() }) preview.blank() }
        }
        cards+=card; flatIndex[card]=cards.size-1
        return card
    }
    /** One row of catalog cards, each stretched to the row's measured height so badges
     *  stay aligned. Extracted from catalogGrid so loadMore can append new rows
     *  incrementally instead of rebuilding the whole grid. */
    private fun buildCardRow(items: List<Series>,cards: MutableList<View>,flatIndex: MutableMap<View,Int>,count: Int,width: Int,gap: Int,scroll: ScrollView,list: LinearLayout,preview: SeriesPreview,infiniteScroll: Boolean,restoring: () -> Boolean): View {
        val line=row(); line.gravity=Gravity.TOP
        items.forEachIndexed { columnIndex,item ->
            line.addView(buildCard(item,line,cards,flatIndex,count,width,scroll,list,preview,infiniteScroll,restoring),lp(width,-1).apply { if(columnIndex<count-1) rightMargin=gap })
        }
        return line
    }
    /** Focus navigation for an infinite grid's cards: left/right within the row, up to
     *  the row above (or the header bar), down to the row below (self-loop on the last
     *  row — no paging row exists below an infinite grid). Runs after every append. */
    private fun patchCardNavigation(cards: List<View>,count: Int) {
        cards.forEachIndexed { index,card ->
            card.nextFocusLeftId=if(index%count==0) card.id else cards[index-1].id
            card.nextFocusRightId=if(index%count==count-1 || index==cards.lastIndex) card.id else cards[index+1].id
            card.nextFocusUpId=if(index<count) (collectionBack?.id ?: themeButtons[themeSlug]?.id ?: tabRefresh?.id ?: rankRefresh?.id ?: favoriteCheck?.id ?: historyManage?.id ?: nav[tab].id) else cards[index-count].id
            card.nextFocusDownId=if(index+count<cards.size) cards[index+count].id else card.id
        }
    }
    /** Infinite grids (short/comic/ranking tabs + local lists): fetch the next page and
     *  append it in place. The grid is not rebuilt — focus and scroll stay exactly where they are. */
    private fun loadMore() {
        if(!hasMore || loadingMore) return
        if(localCatalog()) {
            // Local list: page through the in-memory catalog on the UI thread, no network.
            page+=1; hasMore=catalog.size>page*pageSize
            appendRows(catalog.drop((page-1)*pageSize).take(pageSize))
            return
        }
        loadingMore=true
        val requestTab=tab; val requestBoard=library.rankBoard; val nextPage=page+1
        val requestType=tabContentType(); val requestTheme=themeSlug
        val requestThemeObj=if(requestTheme.isBlank() || (requestTab!=1 && requestTab!=2 && requestTab!=3)) null else themesByType[requestType]?.firstOrNull { it.slug==requestTheme }
        work({
            when(requestTab) {
                1 -> if(requestThemeObj!=null) repository.themeCatalog(ContentType.SHORT,requestThemeObj,nextPage) else repository.home(nextPage,ContentType.SHORT)
                2 -> if(requestThemeObj!=null) repository.themeCatalog(ContentType.COMIC,requestThemeObj,nextPage) else repository.home(nextPage,ContentType.COMIC)
                3 -> if(requestThemeObj!=null) repository.themeCatalog(ContentType.AI,requestThemeObj,nextPage) else repository.home(nextPage,ContentType.AI)
                6 -> repository.ranking(requestBoard,nextPage)
                else -> CatalogPage(emptyList(),false)
            }
        }, { result ->
            loadingMore=false
            if(requestTab!=tab || screen!="catalog") return@work
            // Board/theme switched while the request was in flight: drop the stale result.
            if(requestTab==6 && requestBoard!=library.rankBoard) return@work
            if((requestTab==1 || requestTab==2 || requestTab==3) && requestTheme!=themeSlug) return@work
            // Deduplicate against what is already on screen, then append.
            val known=catalog.map { it.id }.toHashSet()
            val fresh=result.items.filterNot { it.id in known }
            // A page that adds nothing new must end the scroll: appending nothing re-triggers
            // focus-driven loading and the grid jitters forever.
            catalog=catalog+fresh; hasMore=result.hasMore && fresh.isNotEmpty(); page=nextPage
            appendRows(fresh)
        }, { _ ->
            loadingMore=false
        })
    }
    /** Append one page of items to the infinite grid in place. New cards first fill the
     *  trailing partial row's empty slots (the feed returns any number of items per
     *  page — 5, 14, 23… — and the local 穿越 filter thins it further, so per-page
     *  chunking would litter the grid with 1-5 card rows), then new rows are appended
     *  below. No view is destroyed, so the focused card keeps focus, the scroll
     *  position never jumps, and in-flight cover downloads for existing cards are not
     *  cancelled. New covers start loading the moment the page arrives. */
    private fun appendRows(items: List<Series>) {
        val list=gridList ?: return
        val scroll=gridScroll ?: return
        val cards=gridCards
        val flatIndex=gridFlatIndex
        val count=gridCount; val width=gridWidth; val gap=dp(14)
        val preview=selectionPreview ?: return
        gridLoadingRow?.let { loading -> list.removeView(loading) }; gridLoadingRow=null
        val oldSize=cards.size
        // Fill the trailing partial row first: its empty slots take as many new cards
        // as they hold, added straight into the existing row view (no view moves).
        var pending=items
        val lastRow=list.getChildAt(list.childCount-1) as? LinearLayout
        if(lastRow!=null && lastRow.childCount<count && pending.isNotEmpty()) {
            // The card that used to end the row has no right gap; restore it now that
            // siblings follow it.
            (lastRow.getChildAt(lastRow.childCount-1).layoutParams as? LinearLayout.LayoutParams)?.rightMargin=gap
            val slot=count-lastRow.childCount
            pending.take(slot).forEach { item ->
                val card=buildCard(item,lastRow,cards,flatIndex,count,width,scroll,list,preview,true,{ false })
                // The row stretches siblings to a common height: the newcomer joins as
                // a stretched sibling (MATCH_PARENT height), with the standard gap.
                lastRow.addView(card,lp(width,-1).apply { rightMargin=gap })
            }
            pending=pending.drop(slot)
        }
        // Remaining cards form new rows below (the last one may be partial — the next
        // page will fill it the same way).
        pending.chunked(count).forEach { chunk ->
            val line=buildCardRow(chunk,cards,flatIndex,count,width,gap,scroll,list,preview,true,{ false })
            list.addView(line,lp(-1,-2).apply { bottomMargin=dp(10) })
        }
        // Patch focus navigation for every card: rows above the new last row lead down,
        // the last row keeps focus on DOWN (no paging row exists below an infinite grid).
        patchCardNavigation(cards,count)
        if(hasMore) {
            gridLoadingRow=text("正在加载更多…",17f,muted).apply { setPadding(0,dp(28),0,dp(18)) }
            list.addView(gridLoadingRow)
        }
        // New rows need the same poster-height pass the first rows got (the scroll view
        // measures them lazily; do it once here so the first frame after append is final).
        scroll.post {
            if(catalogScroll!==scroll) return@post
            cards.drop(oldSize).forEach { view ->
                val card=view as LinearLayout
                val image=card.getChildAt(0)
                val textHeight=card.paddingTop+card.paddingBottom+(1 until card.childCount).sumOf { card.getChildAt(it).measuredHeight }
                val target=minOf(((width-dp(8))/TvStyle.POSTER_ASPECT).toInt(),(scroll.height-textHeight-dp(4)).coerceAtLeast(dp(48)))
                if(image.layoutParams.height!=target) image.layoutParams=image.layoutParams.apply { height=target }
            }
        }
    }
    private fun renderHome(body: LinearLayout,focusNav: Boolean,focusType: Boolean,loading: Boolean) {
        homeUpdateCount=library.updatedFavorites()
        val preview=SeriesPreview(this); selectionPreview=preview; body.addView(preview)
        // Same collapsible preview as the other pages: hidden until a shelf card takes focus.
        preview.collapsible=true; if(catalogFocus.isBlank()) preview.blank()
        val top=nav[0]
        val home=HomeScreen(this,top,::loadCover,{ item,label -> preview.show(item,if(label.startsWith("第 ")) selectionStatus(item) else listOf(label,selectionStatus(item)).filter { it.isNotBlank() }.joinToString(" · ")) },
            { item,resume -> openDetail(item,resume) },::quickActions,{ catalogFocus=it },
            // Focus left every shelf card (nav bar / refresh / more): collapse the row.
            { preview.blank() })
        homeScreen=home; body.addView(home,lp(-1,0).apply { weight=1f })
        val shelves=homeShelves()
        val renderT0=android.os.SystemClock.elapsedRealtime()
        home.render(shelves,catalogFocus,!focusNav && !focusType,null,homePosition)
        android.util.Log.i("HongguoTV","Home render shelves=${shelves.size} ${android.os.SystemClock.elapsedRealtime()-renderT0}ms")
        home.refresh.text=if(loading) if(homeFromCache) "已显示上次内容 · 正在更新热门…" else "正在更新热门…" else "刷新热门"
        home.refresh.setOnClickListener { invalidateCatalogCache(); showCatalog(true) }
        nav.forEach { it.nextFocusDownId=home.firstId() }
        if(focusNav) nav[0].requestFocus()
        if((homeShort.isNotEmpty() || homeComic.isNotEmpty() || homeAi.isNotEmpty()) && !homeContentLogged) {
            homeContentLogged=true
            body.post { android.util.Log.i("HongguoTV","Home content ready cached=$homeFromCache elapsedMs=${android.os.SystemClock.elapsedRealtime()-activityStarted}") }
        }
        if(launchStarted>0) {
            val started=launchStarted; launchStarted=0
            body.post { android.util.Log.i("HongguoTV","Home displayed cached=$homeFromCache elapsedMs=${android.os.SystemClock.elapsedRealtime()-started}") }
        }
    }
    private fun homeShelves(): List<HomeScreen.Shelf> {
        val recent=library.history().filterNot { library.watched(it.series.id) }
        val hidden=library.hidden()
        val short=homeShort.filterNot { it.id in hidden }
        val comic=homeComic.filterNot { it.id in hidden }
        val ai=homeAi.filterNot { it.id in hidden }
        return listOf(
            HomeScreen.Shelf("resume","接着看",recent.take(8).map { p -> HomeScreen.Entry(p.series,
                "第 ${p.episodeIndex+1} 集 · ${if(p.completed) "接着看下一集" else formatTime(p.position)}",true,
                if(p.duration>0) (p.position*100/p.duration).toInt().coerceIn(0,100) else null) },
                if(recent.size>8) { { showCollection("resume") } } else null),
            HomeScreen.Shelf("short","热门发现 · 短剧",short.take(10).map { HomeScreen.Entry(it,it.badge.ifBlank { "查看剧集" }) },
                if(short.size>10) { { switchTab(1) } } else null),
            HomeScreen.Shelf("comic","热门发现 · 漫剧",comic.take(10).map { HomeScreen.Entry(it,it.badge.ifBlank { "查看剧集" }) },
                if(comic.size>10) { { switchTab(2) } } else null),
            HomeScreen.Shelf("ai","热门发现 · AI剧",ai.take(10).map { HomeScreen.Entry(it,it.badge.ifBlank { "查看剧集" }) },
                if(ai.size>10) { { switchTab(3) } } else null))
    }
    private fun refreshLibraryCards(changedId: String,removed: Boolean=false) {
        // Account callbacks can arrive before the local library finishes loading;
        // touching Library.state() here crashes startup (1.2.5). The loadLibrary()
        // ready callback re-renders the catalog once the index is available.
        if(!library.isLoaded) return
        if(screen!="catalog") return
        val home=homeScreen
        if(home!=null) { home.updateShelves(homeShelves(),requestFocus=true); home.refreshSelection(); return }
        if(removed && (localCatalog() || tab==0)) {
            val oldIds=catalogCards.keys.toList(); val index=oldIds.indexOf(changedId).coerceAtLeast(0)
            if(localCatalog()) {
                // Local lists are one infinite grid now: reload the in-memory list and
                // keep the current window (page*pageSize) without re-paging.
                catalog=localItems(); page=page.coerceIn(1,maxOf(1,(catalog.size+pageSize-1)/pageSize)); hasMore=catalog.size>page*pageSize
            }
            val remaining=if(localCatalog()) catalog.take(page*pageSize) else catalog.filterNot { it.id in library.hidden() }
            catalogFocus=remaining.getOrNull(index.coerceAtMost((remaining.size-1).coerceAtLeast(0)))?.id.orEmpty()
            val y=catalogScroll?.scrollY ?: 0; scrollPositions[catalogPageKey]=y
            artwork.cancelPage(); favoriteBadges.clear()
            catalogBody?.let { body -> body.removeAllViews(); catalogGrid(body,false) }
        } else if(changedId.isBlank() && localCatalog()) {
            // Cloud sync landed (onHistoryChanged with no specific card): history merge
            // or favorite sync changed the local shelf — rebuild the visible local grid
            // (tab 6/7/8/collections) so phone-side rows appear immediately. Keep focus on
            // the same card id and the scroll position. The reservation tab's status line
            // lives above the grid and survives this rebuild — update it in place too.
            catalog=localItems(); page=page.coerceIn(1,maxOf(1,(catalog.size+pageSize-1)/pageSize)); hasMore=catalog.size>page*pageSize
            val focusedId=changedId.ifBlank { catalogCards.keys.firstOrNull { catalogCards[it]?.hasFocus()==true } ?: catalogFocus }
            val remaining=catalog.take(page*pageSize)
            catalogFocus=remaining.firstOrNull { it.id==focusedId }?.id ?: remaining.firstOrNull()?.id.orEmpty().ifBlank { catalogFocus }
            val y=catalogScroll?.scrollY ?: 0; scrollPositions[catalogPageKey]=y
            artwork.cancelPage(); favoriteBadges.clear()
            tabStatus?.text=reservationStatusLine()
            catalogBody?.let { body -> body.removeAllViews(); catalogGrid(body,false) }
        } else {
            // Only re-show the title row while its card actually holds focus; otherwise
            // the collapsed bar would re-expand behind a dialog/nav-bar focus.
            catalog.firstOrNull { it.id==changedId }?.takeIf { catalogCards[it.id]?.hasFocus()==true }?.let { selectionPreview?.show(it,selectionStatus(it)) }
            favoriteBadges[changedId]?.text=library.favoriteLabel(changedId)
        }
    }
    private fun quickActions(series: Series,anchor: View) {
        val labels=mutableListOf(if(library.progress(series.id)!=null) "继续观看" else "直接播放",
            if(library.favorite(series.id)) "取消收藏" else "收藏这部剧",
            if(library.queued(series.id)) "移出稍后看" else "加入稍后看","查看剧集详情")
        if(tab==0 || tab==1 || tab==2 || tab==3) labels+="不在热门推荐中显示"
        if(tab==8) labels+="管理观看记录"
        tvTools.choose(series.title,labels,anchor,{ choice ->
            when(choice) {
                0 -> openDetail(series,true)
                1 -> { val added=library.toggle(series); cloudAccount.pushFavorite(series,added); Toast.makeText(this,if(added) "已收藏" else "已取消收藏",Toast.LENGTH_SHORT).show(); refreshLibraryCards(series.id,!added && (tab==7 || collection=="updates")); if(added) favoriteMonitor.check() }
                2 -> { val added=library.toggleLater(series); Toast.makeText(this,if(added) "已加入稍后看" else "已移出稍后看",Toast.LENGTH_SHORT).show(); refreshLibraryCards(series.id,!added && collection=="later") }
                3 -> openDetail(series)
                4 -> if(tab==8) manageHistory(series,anchor) else { library.hide(series.id); Toast.makeText(this,"已隐藏热门推荐，可在设置中恢复",Toast.LENGTH_SHORT).show(); refreshLibraryCards(series.id,true) }
            }
        })
    }
    private fun refreshFavoriteLabels() {
        if(screen!="catalog" || !library.isLoaded) return
        favoriteBadges.forEach { (id,label) -> val value=library.favoriteLabel(id); if(label.text.toString()!=value) label.text=value }
        favoriteStatus?.text=favoriteMonitor.status
        favoriteCheck?.text=if(favoriteMonitor.running) "正在检查…" else "检查更新"
        val home=homeScreen
        if(screen=="catalog" && tab==0 && page==1 && collection==null && home!=null && library.updatedFavorites()!=homeUpdateCount) {
            // A stable resume key can be restored without moving the user's selection.
            if(!tvTools.showing && !updater.showing && currentFocus?.tag?.toString()?.startsWith("resume:")==true) {
                homeUpdateCount=library.updatedFavorites(); home.updateShelves(homeShelves())
            } else {
                home.refresh.text="收藏更新 ${library.updatedFavorites()} 部 · 按确认查看"
                home.refresh.setOnClickListener { showCatalog() }
            }
        }
    }
    private var settingsCategory=0
    private fun settings(parent: LinearLayout) {
        parent.addView(text("按你的习惯播放",25f).apply { typeface=Typeface.create("sans-serif-medium",Typeface.NORMAL); setPadding(0,dp(15),0,dp(7)) })
        parent.addView(text("偏好自动保存，下一部剧继续使用。",13f,muted).apply { setPadding(0,0,0,dp(18)) })
        val tree=row().apply { gravity=Gravity.TOP }
        val categoriesCol=column().apply { setPadding(dp(12),dp(12),dp(12),dp(12)); background=rounded(surface) }
        val detail=column().apply { setPadding(dp(16),dp(16),dp(16),dp(16)); background=rounded(surface) }
        tree.addView(categoriesCol,lp(dp(300),-2).apply { rightMargin=dp(16) })
        tree.addView(detail,lp(0,-2).apply { weight=1f })
        parent.addView(tree)
        fun setting(label: String,action: ()->Unit): TextView {
            val view=button(label,onClick=action).apply {
                gravity=Gravity.CENTER_VERTICAL; setPadding(dp(13),dp(11),dp(13),dp(11))
                background=rounded(bg)
                setOnFocusChangeListener { _,focused ->
                    background=rounded(if(focused) TvStyle.raised else bg,if(focused) TvStyle.focus else Color.TRANSPARENT)
                }
            }
            detail.addView(view,lp(-1,-2).apply { bottomMargin=dp(8) })
            return view
        }
        val groups: List<Pair<String,() -> List<TextView>>> = listOf(
            "播放" to {
                lateinit var qualityButton: TextView
                qualityButton=setting("默认清晰度  ·  ${library.maxQuality}P") { showQualityPicker(qualityButton,false) }
                lateinit var defaultSpeed: TextView
                defaultSpeed=setting("默认倍速  ·  ${PlaybackSpeed.label(library.playbackSpeed)}") { showSpeedPicker(defaultSpeed,false) }
                lateinit var frame: TextView
                frame=setting("画面模式  ·  ${library.frameMode.label}") { showFramePicker(frame,false) }
                lateinit var decoderModeButton: TextView
                decoderModeButton=setting("解码方式  ·  ${DecoderMode.fromKey(library.decoderMode).label}") { showDecoderModePicker(decoderModeButton,false) }.apply { tag="decoder-mode" }
                lateinit var autoNextButton: TextView
                autoNextButton=setting("自动连播  ·  ${if(library.autoNext) "开启" else "关闭"}") {
                    library.autoNext=!library.autoNext
                    autoNextButton.text="自动连播  ·  ${if(library.autoNext) "开启" else "关闭"}"
                }
                lateinit var autoNextSeasonButton: TextView
                autoNextSeasonButton=setting("自动播放下一季  ·  ${if(library.autoNextSeason) "开启" else "关闭"}") {
                    library.autoNextSeason=!library.autoNextSeason
                    autoNextSeasonButton.text="自动播放下一季  ·  ${if(library.autoNextSeason) "开启" else "关闭"}"
                }
                listOf(qualityButton,defaultSpeed,frame,decoderModeButton,autoNextButton,autoNextSeasonButton)
            },
            "随心看" to {
                lateinit var randomAutoplayButton: TextView
                randomAutoplayButton=setting("随心看自动播  ·  ${if(library.randomAutoplay) "开启" else "关闭"}") {
                    library.randomAutoplay=!library.randomAutoplay
                    randomAutoplayButton.text="随心看自动播  ·  ${if(library.randomAutoplay) "开启" else "关闭"}"
                }
                lateinit var recommendPortraitButton: TextView
                recommendPortraitButton=setting("推荐竖屏播放的源  ·  ${if(library.recommendPortrait) "开启" else "关闭"}") {
                    library.recommendPortrait=!library.recommendPortrait
                    if(library.recommendPortrait) portraitSkipped.clear()
                    recommendPortraitButton.text="推荐竖屏播放的源  ·  ${if(library.recommendPortrait) "开启" else "关闭"}"
                }
                listOf(randomAutoplayButton,recommendPortraitButton)
            },
            "弹幕" to {
                lateinit var danmakuButton: TextView
                danmakuButton=setting("弹幕  ·  ${if(library.danmaku) "开启" else "关闭"}") {
                    library.danmaku=!library.danmaku
                    danmakuButton.text="弹幕  ·  ${if(library.danmaku) "开启" else "关闭"}"
                }
                lateinit var danmakuStyleButton: TextView
                danmakuStyleButton=setting("弹幕样式  ·  ${danmakuStyleSummary()}") { showDanmakuStylePicker(danmakuStyleButton,false) }
                listOf(danmakuButton,danmakuStyleButton)
            },
            "外观与导航" to {
                lateinit var visualThemeButton: TextView
                visualThemeButton=setting("外观主题  ·  ${visualThemeSummary()}") { showThemePicker(visualThemeButton) }.apply { tag="visual-theme" }
                val autoThemeItems=if(library.visualTheme==ThemeCatalog.AUTO_KEY) {
                    lateinit var dayButton: TextView
                    dayButton=setting("白天主题  ·  ${ThemeCatalog.dayFromKey(library.dayTheme).label}") {
                        showAutoSlotThemePicker("白天主题",dayButton,isDay=true)
                    }.apply { tag="auto-day-theme" }
                    lateinit var nightButton: TextView
                    nightButton=setting("夜间主题  ·  ${ThemeCatalog.nightFromKey(library.nightTheme).label}") {
                        showAutoSlotThemePicker("夜间主题",nightButton,isDay=false)
                    }.apply { tag="auto-night-theme" }
                    listOf(dayButton,nightButton)
                } else emptyList()
                lateinit var startTab: TextView
                startTab=setting("启动默认页  ·  ${library.startTabLabel}") {
                    tvTools.choose("启动默认页",tabLabels,startTab,{ index ->
                        library.startTabLabel=tabLabels[index]
                        startTab.text="启动默认页  ·  ${tabLabels[index]}"
                    })
                }
                lateinit var navPositionButton: TextView
                navPositionButton=setting("导航栏位置  ·  ${if(library.navPosition=="left") "左侧" else "上侧"}") {
                    tvTools.choose("导航栏位置",listOf("上侧","左侧"),navPositionButton,{ index ->
                        library.navPosition=if(index==0) "top" else "left"
                        navPositionButton.text="导航栏位置  ·  ${if(index==0) "上侧" else "左侧"}"
                        showCatalog()
                    })
                }
                listOf(visualThemeButton) + autoThemeItems + listOf(startTab,navPositionButton)
            },
            "账号与数据" to {
                val account=setting("红果账号  ·  ${cloudAccount.accountLabel}") { cloudAccount.show() }
                lateinit var backup: TextView
                backup=setting("手机备份与恢复") {
                    runCatching { LibraryBackup.encode(library.snapshot()) }.onSuccess { encoded ->
                        tvTools.libraryTransfer(encoded,backup) { data,restoreSettings ->
                            favoriteMonitor.stop(); library.restore(data,restoreSettings)
                            tabState.clear(); tabFocus.clear(); catalogFocus=""; page=1
                            showCatalog(); favoriteMonitor.check()
                            Toast.makeText(this,"记录已合并恢复",Toast.LENGTH_LONG).show()
                        }
                    }.onFailure { tvTools.info("无法生成备份","本机记录暂时无法导出，请重试。",backup) }
                }
                lateinit var hidden: TextView
                hidden=setting("恢复隐藏推荐  ·  ${library.hidden().size} 部") {
                    library.unhideAll(); hidden.text="恢复隐藏推荐  ·  0 部"; Toast.makeText(this,"热门推荐已恢复",Toast.LENGTH_SHORT).show()
                }
                listOf(account,backup,hidden)
            },
            "关于" to {
                lateinit var updates: TextView
                updates=setting("版本与更新  ·  ${BuildConfig.VERSION_NAME}") { updater.show(updates) }
                val license=setting("开源许可") {
                    AlertDialog.Builder(this).setTitle("开源许可").setMessage("红果TV以 GPL-3.0 发布。\n派生自 N3urda/hongguoTV（GPL-3.0），接口链路参考 HongguoTV-Phone-TV-NoAds（Kotlin 重写），内容协议与加密处理移植自 drpys（22261ad）。\nAndroidX Media3 / OkHttp：Apache-2.0\nKotlin：Apache-2.0\nBouncy Castle：MIT\n完整源码和许可证见本仓库。").setPositiveButton("关闭",null).show()
                }
                listOf(updates,license)
            }
        )
        settingsCategory=settingsCategory.coerceIn(0,groups.lastIndex)
        lateinit var categoryViews: List<TextView>
        lateinit var detailItems: List<TextView>
        fun renderCategory() {
            categoryViews.forEachIndexed { i,v ->
                v.text="${if(i==settingsCategory) "▾" else "▸"} ${groups[i].first}"
                v.isSelected=(i==settingsCategory)
                v.background=rounded(if(v.isFocused || i==settingsCategory) TvStyle.raised else bg,if(v.isFocused || i==settingsCategory) TvStyle.focus else Color.TRANSPARENT)
            }
            detail.removeAllViews()
            detail.addView(text(groups[settingsCategory].first,18f).apply { setTypeface(null,Typeface.BOLD); setPadding(0,0,0,dp(12)) })
            detailItems=groups[settingsCategory].second()
            categoryViews.forEachIndexed { i,v ->
                v.nextFocusUpId=categoryViews.getOrNull(i-1)?.id ?: nav[tab].id
                v.nextFocusDownId=categoryViews.getOrNull(i+1)?.id ?: v.id
                v.nextFocusLeftId=v.id
                v.nextFocusRightId=detailItems.firstOrNull()?.id ?: v.id
            }
            detailItems.forEachIndexed { i,v ->
                v.nextFocusUpId=detailItems.getOrNull(i-1)?.id ?: categoryViews[settingsCategory].id
                v.nextFocusDownId=detailItems.getOrNull(i+1)?.id ?: v.id
                v.nextFocusLeftId=categoryViews[settingsCategory].id
                v.nextFocusRightId=v.id
            }
            nav.forEach { it.nextFocusDownId=categoryViews[settingsCategory].id }
        }
        categoryViews=groups.mapIndexed { index,(title,_) ->
            button("${if(index==settingsCategory) "▾" else "▸"} $title",selected=(index==settingsCategory)) {
                if(settingsCategory!=index) { settingsCategory=index; renderCategory() }
            }.apply {
                gravity=Gravity.CENTER_VERTICAL; setPadding(dp(13),dp(11),dp(13),dp(11))
                fun paint(focused: Boolean) {
                    background=rounded(if(focused || index==settingsCategory) TvStyle.raised else bg,if(focused || index==settingsCategory) TvStyle.focus else Color.TRANSPARENT)
                }
                paint(false)
                setOnFocusChangeListener { _,focused ->
                    paint(focused); selectionPreview?.blank()
                    if(focused && settingsCategory!=index) { settingsCategory=index; renderCategory() }
                }
            }.also { categoriesCol.addView(it,lp(-1,-2).apply { bottomMargin=dp(8) }) }
        }
        renderCategory()
        parent.addView(text("红果TV v${BuildConfig.VERSION_NAME} by Dong    ·    收藏与进度保存在本机",12f,muted).apply { setPadding(dp(2),dp(18),0,dp(10)) })
        val initial=categoryViews[settingsCategory]
        initial.post { initial.requestFocus() }
    }

    private fun visualThemeSummary(): String {
        return if(library.visualTheme==ThemeCatalog.AUTO_KEY)
            AutoTheme.label
        else ThemeCatalog.fromKey(library.visualTheme).label
    }

    private fun showThemePicker(anchor: View) {
        val options=ThemeCatalog.options.map { it.label }
        tvTools.choose("外观主题",options,anchor,{ index ->
            val chosen=ThemeCatalog.options[index]
            library.visualTheme=chosen.key
            refreshVisualTheme(force=true)
            root.findViewWithTag<View>("visual-theme")?.let { v -> v.post { v.requestFocus() } }
        })
    }

    private fun showAutoSlotThemePicker(title: String, anchor: View, isDay: Boolean) {
        val themes=ThemeCatalog.themes
        val tag=if(isDay) "auto-day-theme" else "auto-night-theme"
        tvTools.choose(title,themes.map { it.label },anchor,{ index ->
            val chosen=themes[index]
            if(isDay) library.dayTheme=chosen.key else library.nightTheme=chosen.key
            refreshVisualTheme(force=true)
            root.findViewWithTag<View>(tag)?.let { v -> v.post { v.requestFocus() } }
        })
    }

    private fun showDecoderModePicker(anchor: View?, inPlayer: Boolean) {
        val options=DecoderMode.entries.map { it.label }
        tvTools.choose("解码方式",options,anchor,{ index ->
            val chosen=DecoderMode.entries[index]
            library.decoderMode=chosen.key
            if(inPlayer) {
                val pos=currentPosition()
                val wasPlaying=player?.playWhenReady==true
                saveProgress(); library.flushSync()
                releasePlayer()
                playEpisode(episodeIndex,pos,autoplay=wasPlaying)
                Toast.makeText(this,"已切换为${chosen.label}，当前集已重新加载",Toast.LENGTH_SHORT).show()
            } else anchor?.takeIf { it.isAttachedToWindow }?.let {
                (it as? TextView)?.text="解码方式  ·  ${chosen.label}"
            }
        })
    }

    /** 切换视觉主题并重建当前目录/设置页；播放中只更新窗口底色，不打断视频。
     *  ThemeApplier.apply 会先更新配色再广播订阅者，订阅者再次调用 apply 时 changed=false，
     *  因此订阅入口传 force=true 才能真正触发重绘。 */
    private fun refreshVisualTheme(force: Boolean=false): Boolean {
        val changed=ThemeApplier.apply(library.visualTheme,library.dayTheme,library.nightTheme) || force
        main.removeCallbacks(themeCheck)
        if(foreground && library.visualTheme==ThemeCatalog.AUTO_KEY) main.postDelayed(themeCheck,600_000L)
        if(!changed) return false
        ThemeApplier.applyToWindow(this)
        if(::root.isInitialized) root.setBackgroundColor(TvStyle.background)
        freeLookView?.refreshTheme()
        if(screen=="catalog" && ::root.isInitialized && !themeRebuildPending) {
            themeRebuildPending=true
            main.post {
                themeRebuildPending=false
                if(screen!="catalog" || !::root.isInitialized) return@post
                val focused=root.findFocus()
                val focusedTag=focused?.tag as? String
                val focusedId=focused?.id
                showCatalog(load=false,focusNav=false,focusType=false)
                if(focusedTag!=null) root.findViewWithTag<View>(focusedTag)?.requestFocus()
                else if(focusedId!=null && focusedId!=View.NO_ID) root.findViewById<View>(focusedId)?.requestFocus()
            }
        }
        return true
    }

    // ---------- TV letter keyboard search (phone-version TelevisionSearchDialog port) ----------

    /**
     * Full search screen: left keyboard column (~30%), middle live suggestions (~25%),
     * right history (~45%) with flow-wrapped entries. After a search is confirmed the
     * middle+right area becomes a single ~70% result-card column (4 cards per row).
     */
    private fun buildTvSearchScreen(): View {
        val screen=row().apply { setPadding(0,dp(14),0,0) }
        val total=resources.displayMetrics.widthPixels
        val gap=dp(16)
        val leftWidth=(total*.30f).toInt()
        // The query box aligns with the keyboard's right edge (F key), i.e. the column width
        // minus the key grid's trailing gap.
        val keyGap=dp(6)
        val queryWidth=leftWidth-keyGap
        // Left column: query box, action rows, A-Z grid.
        val left=column()
        // Editable query box: the system IME (soft/voice keyboard) can type into it directly,
        // while the on-screen A-Z grid writes through tvQuery as before.
        tvQueryView=EditText(this).apply {
            id=View.generateViewId(); setPadding(dp(12),dp(12),dp(12),dp(12))
            textSize=16f; setTextColor(white); setHintTextColor(muted)
            hint="拼音首字母搜索（如 BFLC）"
            background=rounded(surface,if(tvQuery.isEmpty()) Color.TRANSPARENT else accent)
            maxLines=1; ellipsize=TextUtils.TruncateAt.END
            isFocusable=true; isFocusableInTouchMode=true
            isCursorVisible=true; setTextIsSelectable(false)
            if(tvQuery.isNotEmpty()) setText(tvQuery)
            setSelection(tvQuery.length)
        }
        tvQueryView?.setOnFocusChangeListener { view,focused ->
            view.background=rounded(if(focused) TvStyle.raised else surface,if(focused) accent else if(tvQuery.isEmpty()) Color.TRANSPARENT else accent)
            // Touch focus opens the system IME; D-pad focus keeps it closed for remote-only use.
            if(focused && !view.isInTouchMode) runCatching { (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(view.windowToken,0) }
        }
        // Typing in the box mirrors into tvQuery + live suggestions.
        tvQueryView?.addTextChangedListener(object: android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?,start: Int,count: Int,after: Int) {}
            override fun onTextChanged(s: CharSequence?,start: Int,before: Int,count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val typed=s?.toString()?.trim().orEmpty()
                if(typed==tvQuery) return
                tvQuery=typed
                tvQueryView?.background=rounded(if(tvQueryView?.hasFocus()==true) TvStyle.raised else surface,if(typed.isEmpty()) Color.TRANSPARENT else accent)
                if(typed.isEmpty() && tvResultQuery.isNotBlank()) tvClearAll()
                else scheduleTvSuggests()
            }
        })
        // IME action = run the search directly.
        tvQueryView?.setOnEditorActionListener { _,actionId,event ->
            if(actionId==android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH || (event!=null && event.action==KeyEvent.ACTION_UP && (event.keyCode==KeyEvent.KEYCODE_ENTER || event.keyCode==KeyEvent.KEYCODE_DPAD_CENTER))) { tvSubmit(); true } else false
        }
        left.addView(tvQueryView,lp(queryWidth,dp(46)))
        val row1=row().apply { setPadding(0,dp(8),0,0) }
        tvSearchButton=button("搜索",selected=true) { tvSubmit() }.apply { gravity=Gravity.CENTER }
        tvClear=button("清空") { tvClearAll() }.apply { gravity=Gravity.CENTER }
        listOf(tvSearchButton!!,tvClear!!).forEach { row1.addView(it,lp(0,dp(44)).apply { weight=1f; rightMargin=dp(8) }) }
        left.addView(row1)
        val row2=row().apply { setPadding(0,dp(8),0,dp(10)) }
        lateinit var phone: TextView
        phone=button("手机输入") { tvTools.phoneInput(phone) { tvSubmitText(it) } }.apply { gravity=Gravity.CENTER }
        tvPhoneButton=phone
        tvBackspace=button("删除") { tvBackspace() }.apply { gravity=Gravity.CENTER }
        listOf(phone,tvBackspace!!).forEach { row2.addView(it,lp(0,dp(44)).apply { weight=1f; rightMargin=dp(8) }) }
        left.addView(row2)
        left.addView(buildTvKeyGrid())
        screen.addView(left,lp(leftWidth,android.view.ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin=gap })
        // Middle column: live suggestions (hidden once results are shown).
        tvMiddleColumn=column()
        // Both column titles sit in 34dp-high slots with center gravity so they share the
        // same baseline; the right column's clear-history icon (34dp) then centers against
        // its title too. A plain top-aligned title left the icon's glyph ~7dp too low.
        tvSuggestTitle=text("匹配结果",16f,accent).apply { setTypeface(null,Typeface.BOLD); gravity=Gravity.CENTER_VERTICAL }
        tvMiddleColumn?.addView(tvSuggestTitle,lp(-1,dp(34)))
        val suggestScroll=ScrollView(this).apply { isVerticalScrollBarEnabled=false; isFocusable=false }
        tvSuggestScroll=suggestScroll
        tvSuggestList=column(); suggestScroll.addView(tvSuggestList)
        // No top margin: both columns' first entries (42dp buttons) then start right below
        // their 34dp title slots, putting the two name baselines on the same line.
        tvMiddleColumn?.addView(suggestScroll,lp(-1,0).apply { weight=1f })
        screen.addView(tvMiddleColumn,lp((total*.20f).toInt(),android.view.ViewGroup.LayoutParams.MATCH_PARENT).apply { rightMargin=gap })
        // Right column: history with flow-wrapped entries (hidden once results are shown).
        tvRightColumn=column()
        // Title in the same 34dp center-gravity slot as 匹配结果; the 34dp clear icon
        // centers in the row, so title and icon end up on the same axis.
        val historyHeading=row()
        tvHistoryTitle=text("搜索历史",16f,accent).apply { setTypeface(null,Typeface.BOLD); gravity=Gravity.CENTER_VERTICAL }
        historyHeading.addView(tvHistoryTitle,lp(0,dp(34)).apply { weight=1f })
        lateinit var clearHistory: View
        clearHistory=ImageView(this).apply {
            id=View.generateViewId(); isFocusable=true; isFocusableInTouchMode=true
            setImageResource(com.hongguotv.nativeapp.R.drawable.ic_trash)
            contentDescription="清空搜索历史"
            scaleType=ImageView.ScaleType.FIT_CENTER
            setPadding(dp(7),dp(7),dp(7),dp(7))
            fun paint(focused: Boolean) { background=rounded(if(focused) TvStyle.raised else Color.TRANSPARENT,if(focused) TvStyle.focus else Color.TRANSPARENT) }
            paint(false); setOnFocusChangeListener { _,focused -> paint(focused) }
            setOnClickListener { tvTools.confirm("清空搜索历史","清除本机保存的搜索词？",clearHistory) { library.clearSearches(); renderTvHistory() } }
        }
        tvClearHistory=clearHistory
        // Down from the clear icon goes to the first history entry (rewired in
        // renderTvHistory once entries exist); up keeps the default nav-bar search.
        clearHistory.nextFocusDownId=tvHistoryFlow?.let { flow -> if(flow.childCount>0) flow.getChildAt(0).id else View.NO_ID } ?: View.NO_ID
        historyHeading.addView(clearHistory,lp(dp(34),dp(34)).apply { leftMargin=dp(8) })
        tvRightColumn?.addView(historyHeading)
        val historyScroll=ScrollView(this).apply { isVerticalScrollBarEnabled=false; isFocusable=false }
        tvHistoryScroll=historyScroll
        tvHistoryFlow=FlowLayout(this)
        historyScroll.addView(tvHistoryFlow)
        tvRightColumn?.addView(historyScroll,lp(-1,0).apply { weight=1f })
        screen.addView(tvRightColumn,lp(0,android.view.ViewGroup.LayoutParams.MATCH_PARENT).apply { weight=1f })
        // Result panel: spans the middle+right area (~70%) once a search is confirmed.
        tvResultPanel=column().apply { visibility=View.GONE }
        tvResultTitle=text("",16f,accent).apply { setTypeface(null,Typeface.BOLD); setPadding(0,0,0,dp(8))
            // Focusable parking spot for repeat phone searches: focus moves here before
            // the result list is rebuilt, so the disappearing cards can't push focus to
            // the nav bar (which would switch to 首页). Not touch-focusable, remote only.
            isFocusable=true }
        tvResultPanel?.addView(tvResultTitle)
        val resultScroll=ScrollView(this).apply { isVerticalScrollBarEnabled=false; isFocusable=false }
        tvResultScroll=resultScroll
        tvResultList=column(); resultScroll.addView(tvResultList)
        tvResultPanel?.addView(resultScroll,lp(-1,0).apply { weight=1f })
        screen.addView(tvResultPanel,lp(0,android.view.ViewGroup.LayoutParams.MATCH_PARENT).apply { weight=1f })
        renderTvSuggests(); renderTvHistory(); applyTvLayoutMode()
        return screen
    }

    /** Three-column mode vs result mode: results take over the middle+right area. */
    private fun applyTvLayoutMode() {
        val showingResults=tvResultQuery.isNotBlank()
        tvMiddleColumn?.visibility=if(showingResults) View.GONE else View.VISIBLE
        tvRightColumn?.visibility=if(showingResults) View.GONE else View.VISIBLE
        tvResultPanel?.visibility=if(showingResults) View.VISIBLE else View.GONE
    }

    private fun buildTvKeyGrid(): View {
        val grid=column(); val columns=6; val gap=dp(6)
        val keys=tvKeys.chunked(columns)
        val keyViews=mutableListOf<View>()
        keys.forEach { lineKeys ->
            val line=row()
            lineKeys.forEach { char ->
                val key=button(char) { tvPress(char) }.apply { gravity=Gravity.CENTER; textSize=18f }
                line.addView(key,lp(0,dp(46)).apply { weight=1f; rightMargin=gap })
                keyViews+=key
            }
            repeat(columns-lineKeys.size) { line.addView(Space(this),lp(0,dp(46)).apply { weight=1f; rightMargin=gap }) }
            grid.addView(line,lp(-1,dp(52)))
        }
        tvFirstKey=keyViews.first()
        // Focus wiring: top row goes up to the 手机输入/删除 action row (not the query
        // box — the box is reached from that row); right edge of the grid hands focus to
        // the middle suggestion column (filled by renderTvSuggests).
        keyViews.forEachIndexed { index,view ->
            view.nextFocusUpId=if(index<columns) tvPhoneButton?.id ?: view.id else keyViews[index-columns].id
            view.nextFocusDownId=if(index+columns<keyViews.size) keyViews[index+columns].id else view.id
            view.nextFocusLeftId=if(index%columns==0) view.id else keyViews[index-1].id
            view.nextFocusRightId=if(index%columns==columns-1) view.id else keyViews[index+1].id
        }
        return grid
    }

    private fun tvPress(char: String) {
        if(tvQuery.length>=80) return
        tvQuery+=char; updateTvQueryView(); scheduleTvSuggests()
    }

    private fun tvBackspace() {
        if(tvQuery.isEmpty()) return
        tvQuery=tvQuery.dropLast(1); updateTvQueryView()
        if(tvQuery.isEmpty()) { tvClearAll(); return }
        scheduleTvSuggests()
    }

    /** Left-column clear: wipes the query box AND the result cards, back to three columns. */
    private fun tvClearAll() {
        tvQuery=""; tvSuggests=emptyList(); tvResultQuery=""; catalog=emptyList(); hasMore=false
        updateTvQueryView(); main.removeCallbacks(tvSuggestDebounce)
        renderTvSuggests(); renderTvHistory(); applyTvLayoutMode()
        tvQueryView?.requestFocus()
    }

    private fun updateTvQueryView() {
        // EditText shows the placeholder via hint; only sync real text and keep the caret at the end.
        tvQueryView?.let { view ->
            if(view.text.toString()!=tvQuery) { view.setText(if(tvQuery.isEmpty()) "" else tvQuery); view.setSelection(tvQuery.length) }
        }
        tvQueryView?.background=rounded(if(tvQueryView?.hasFocus()==true) TvStyle.raised else surface,if(tvQuery.isEmpty()) Color.TRANSPARENT else accent)
    }

    /** 250ms debounce, mirrors the Flutter _onQueryChanged. */
    private fun scheduleTvSuggests() {
        main.removeCallbacks(tvSuggestDebounce)
        if(tvQuery.isBlank()) { tvSuggests=emptyList(); renderTvSuggests(); return }
        main.postDelayed(tvSuggestDebounce,250)
    }

    private fun fetchTvSuggests() {
        val keyword=tvQuery.trim(); if(keyword.isBlank()) return
        tvSuggestTicket++; val ticket=tvSuggestTicket
        tvSuggestJob?.cancel(true)
        tvSuggestJob=io.submit {
            val result=runCatching { repository.suggestions(keyword) }.getOrDefault(emptyList())
            main.post { if(ticket==tvSuggestTicket && screen=="catalog" && tab==4) { tvSuggests=result; renderTvSuggests() } }
        }
    }

    private fun renderTvSuggests() {
        val list=tvSuggestList ?: return
        list.removeAllViews()
        tvSuggestTitle?.text=if(tvQuery.isBlank()) "匹配结果" else "匹配结果（${tvSuggests.size}）"
        val items=mutableListOf<View>()
        if(tvQuery.isBlank()) {
            list.addView(text("输入拼音首字母后\n这里会实时显示联想",14f,muted).apply { setPadding(0,dp(10),0,dp(10)) })
        } else if(tvSuggests.isEmpty()) {
            list.addView(text("正在匹配…\n或按【搜索】直接查找 “$tvQuery”",14f,muted).apply { setPadding(0,dp(10),0,dp(10)) })
        } else {
            tvSuggests.forEach { name ->
                val item=button(name) { tvSubmitText(name) }.apply { gravity=Gravity.CENTER_VERTICAL or Gravity.START }
                list.addView(item,lp(-1,dp(42)).apply { bottomMargin=dp(5) }); items+=item
            }
        }
        // Focus chain: vertical navigation, up from first goes to the query box, left to the
        // keyboard, right edge hands focus to the history column (first entry or clear icon).
        items.forEachIndexed { index,view ->
            view.nextFocusUpId=if(index==0) tvQueryView?.id ?: view.id else items[index-1].id
            view.nextFocusDownId=if(index==items.lastIndex) view.id else items[index+1].id
            view.nextFocusLeftId=tvFirstKey?.id ?: view.id
            view.nextFocusRightId=tvHistoryEntryFocus() ?: view.id
        }
        // The keyboard's right edge hands focus to the first suggestion (or history when empty).
        val rightTarget=items.firstOrNull()?.id ?: tvHistoryEntryFocus() ?: View.NO_ID
        if(rightTarget!=View.NO_ID) wireKeyboardRightFocus(rightTarget)
    }

    /** Points the rightmost keyboard keys at [targetId] so → moves from the grid to the lists. */
    private fun wireKeyboardRightFocus(targetId: Int) {
        val first=tvFirstKey ?: return
        var view: View?=first
        val grid=(first.parent as? View)?.parent as? View
        // Walk all key rows: the last key of each row gets the right target.
        if(grid is LinearLayout) {
            for(rowIndex in 0 until grid.childCount) {
                val line=grid.getChildAt(rowIndex) as? LinearLayout ?: continue
                val last=line.getChildAt(line.childCount-1)
                if(last is TextView && last.isFocusable) last.nextFocusRightId=targetId
            }
        }
    }

    private fun renderTvHistory() {
        val flow=tvHistoryFlow ?: return
        flow.removeAllViews()
        val history=library.searches()
        if(history.isEmpty()) { flow.addView(text("暂无历史搜索\n用左侧键盘按首字母搜剧",14f,muted).apply { setPadding(0,dp(10),0,dp(10)) }); return }
        val items=mutableListOf<View>()
        history.forEach { entry ->
            val item=button(entry.query) { tvSubmitText(entry.query) }
            flow.addView(item,ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,ViewGroup.LayoutParams.WRAP_CONTENT)); items+=item
        }
        // Focus chain: reading order (left-to-right, top-to-bottom), left edge goes to the
        // keyboard, up from the first row goes to the clear-history icon (then the nav bar).
        items.forEachIndexed { index,view ->
            view.nextFocusLeftId=if(index==0) tvFirstKey?.id ?: view.id else items[index-1].id
            view.nextFocusRightId=if(index==items.lastIndex) view.id else items[index+1].id
            view.nextFocusUpId=tvClearHistory?.id ?: view.id
            view.nextFocusDownId=view.id
        }
        // Keep the clear icon's DOWN pointing at the (possibly rebuilt) first entry.
        tvClearHistory?.nextFocusDownId=items.firstOrNull()?.id ?: View.NO_ID
    }

    /** Right-hand target from the suggestion list: first history entry, or the clear icon
     *  when the history is empty (so → always lands somewhere meaningful). */
    private fun tvHistoryEntryFocus(): Int? {
        val flow=tvHistoryFlow ?: return null
        if(flow.childCount>0) return flow.getChildAt(0).id
        return tvClearHistory?.id
    }

    private fun renderTvResults() {
        val list=tvResultList ?: return
        if(tvResultQuery.isBlank()) { applyTvLayoutMode(); return }
        applyTvLayoutMode()
        if(catalog.isEmpty()) {
            tvResultTitle?.text="搜索结果 · $tvResultQuery"
            list.removeAllViews()
            list.addView(text("没有找到相关剧集，换个关键词试试",14f,muted).apply { setPadding(0,dp(14),0,dp(14)) })
            return
        }
        tvResultTitle?.text="搜索结果 · $tvResultQuery（${catalog.size}）"
        list.removeAllViews()
        val items=mutableListOf<View>()
        val count=4; val gap=dp(14)
        // Card width must match the result panel's REAL width: screen minus page padding (2*5%),
        // the left column (30%) and its trailing gap. Using screen*70% overflowed the panel and
        // clipped the 4th card, so measure the panel itself instead.
        val panelWidth=tvResultPanel?.width?.takeIf { it>0 } ?: ((resources.displayMetrics.widthPixels*.60f)-gap).toInt()
        val width=((panelWidth-gap*(count-1))/count).coerceAtLeast(dp(120))
        catalog.take(40).chunked(count).forEach { rowItems ->
            val line=row(); line.gravity=Gravity.TOP
            rowItems.forEachIndexed { columnIndex,series ->
                val card=column().apply { setPadding(dp(6),dp(6),dp(6),dp(8)); focusStyle(this); contentDescription=series.title }
                val artwork=FrameLayout(this)
                card.addView(artwork,lp(-1,dp(150)))
                val image=ImageView(this).apply { scaleType=ImageView.ScaleType.FIT_CENTER; importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }
                artwork.addView(image,FrameLayout.LayoutParams(-1,-1)); loadCover(image,series.cover)
                card.addView(text(series.title,13f).apply { gravity=Gravity.CENTER; maxLines=2; minLines=2; ellipsize=TextUtils.TruncateAt.END; setPadding(dp(2),dp(5),dp(2),0) })
                card.addView(text(series.badge.ifBlank { "查看剧集" },11f,muted).apply { gravity=Gravity.CENTER; maxLines=1; ellipsize=TextUtils.TruncateAt.END; setPadding(dp(2),0,dp(2),0) })
                card.setOnClickListener { openDetail(series) }
                card.setOnLongClickListener { quickActions(series,card); true }
                line.addView(card,lp(width,-1).apply { if(columnIndex<count-1) rightMargin=gap }); items+=card
            }
            list.addView(line,lp(-1,android.view.ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin=dp(12) })
        }
        // Focus chain: grid navigation, left edge goes back to the keyboard.
        items.forEachIndexed { index,view ->
            view.nextFocusLeftId=if(index%count==0) tvFirstKey?.id ?: view.id else items[index-1].id
            view.nextFocusRightId=if(index%count==count-1 || index==items.lastIndex) view.id else items[index+1].id
            view.nextFocusUpId=if(index<count) tvQueryView?.id ?: view.id else items[index-count].id
            view.nextFocusDownId=if(index+count<items.size) items[index+count].id else view.id
        }
        if(items.isNotEmpty()) items.first().requestFocus()
        // Result cards take over the middle+right area: point the keyboard's right edge here too.
        items.firstOrNull()?.let { wireKeyboardRightFocus(it.id) }
    }

    /** Mirrors the Flutter _submit: pure pinyin/letters take the first suggestion's full name. */
    private fun tvSubmit() {
        var target=tvQuery.trim()
        if(target.isEmpty()) return
        if(tvSuggests.isNotEmpty() && Regex("^[a-zA-Z0-9]+$").matches(target)) target=tvSuggests.first()
        tvSubmitText(target)
    }

    /** Runs the search and shows result cards in the middle+right area (two-column mode). */
    private fun tvSubmitText(value: String) {
        val clean=value.trim(); if(clean.isEmpty() || clean.length>80) return
        tvResultQuery=clean; library.rememberSearch(clean,library.contentType); query=clean; page=1
        tvResultTitle?.text="搜索结果 · $clean"
        // Park focus BEFORE clearing the list: on repeat searches focus sits on a result
        // card, and removing that card lets Android hand focus to the top nav (首页),
        // whose focus-to-switch listener leaves the search tab. The result title is
        // always attached, so it is the safe parking spot; rebuildingGrid suppresses
        // the nav listener while the layout swaps.
        rebuildingGrid=true
        try {
            tvResultTitle?.requestFocus()
            tvResultList?.removeAllViews()
            tvResultList?.addView(text("正在搜索…",14f,muted).apply { setPadding(0,dp(10),0,dp(10)) })
            applyTvLayoutMode()
        } finally { rebuildingGrid=false }
        // The panel just switched from GONE to VISIBLE, so its width is not measured yet.
        // Re-layout now so renderTvResults() can read the real panel width for card sizing.
        tvResultPanel?.requestLayout()
        work({ repository.searchEnhanced(clean) }, { result ->
            catalog=result.items; hasMore=result.hasMore
            if(result.warning.isNotBlank()) Toast.makeText(this,result.warning,Toast.LENGTH_LONG).show()
            renderTvResults()
        }, { problem ->
            tvResultList?.removeAllViews()
            tvResultList?.addView(text(if(problem is java.net.UnknownHostException) "无法连接内容网站" else if(problem is java.net.SocketTimeoutException) "连接超时，请重试" else "搜索失败，请重试",14f,muted).apply { setPadding(0,dp(10),0,dp(10)) })
            val retry=button("重试") { tvSubmitText(clean) }
            tvResultList?.addView(retry,lp(-1,dp(42))); retry.requestFocus()
        })
    }

    private fun manageHistory(series: Series,anchor: View?) {
        tvTools.choose(series.title,listOf("继续观看",if(library.watched(series.id)) "恢复未看状态" else "标记整剧已看","删除这条记录"),anchor,{ index ->
            when(index) {
                0 -> openDetail(series,true)
                1 -> { library.setWatched(series.id,!library.watched(series.id)); catalogFocus=series.id; showCatalog() }
                2 -> tvTools.confirm("删除观看记录","删除《${series.title}》的本机观看进度？收藏会保留。",anchor) { library.removeHistory(series.id); cloudAccount.onLocalHistoryRemoved(setOf(series.id)); showCatalog() }
            }
        })
    }
    /** Favorite-page row management, mirroring manageHistory: open the detail page or
     *  remove the favorite (watch progress is kept). Reached from 管理收藏 on tab 6. */
    private fun manageFavorite(series: Series,anchor: View?) {
        tvTools.choose(series.title,listOf("打开详情","取消收藏"),anchor,{ index ->
            when(index) {
                0 -> openDetail(series,false)
                1 -> tvTools.confirm("取消收藏","取消收藏《${series.title}》？观看记录会保留。",anchor) {
                    favoriteMonitor.stop()
                    library.toggle(series)
                    cloudAccount.pushFavorite(series,false)
                    catalogFocus=""; showCatalog()
                }
            }
        })
    }
    private fun openDetail(series: Series,resume: Boolean=false,autoplay: Boolean=true,fromStart: Boolean=false) {
        // Reservation placeholders (unpublished series, reservation:xxx ids) cannot be
        // resolved by the detail API — show the reservation info instead of a dead
        // "正在加载剧集…" page.
        if(series.id.startsWith("reservation:")) {
            val publish=cloudAccount.reservationPublishText(series.id)
            tvTools.info("预约待上线","《${series.title}》\n${if(publish.isNotBlank()) publish else "上线时间待定"}\n\n上线后可在手机红果 App 观看，届时这里会显示剧集详情。",catalogCards[series.id])
            return
        }
        pendingDetail=series; detailAutoplay=autoplay
        invalidatePage(); releaseCatalogViews(); screen="detail"; directPlayback=resume; detail=null; synopsisExpanded=false; relatedSeasons=null
        val body=base(series.title); message(body,"正在加载剧集…")
        work({ repository.detail(series.id,tabContentType()) }, { result ->
            detail=result; library.observeFavorite(series.id,result.episodes.size,System.currentTimeMillis(),acknowledge=true)
            val progress=library.progress(series.id)
            // fromStart：自动连播下一季从第 1 集开始，不沿用上一轮的续播进度
            val target=if(fromStart) ResumePlayback.target(result.episodes,null,0,false) else ResumePlayback.target(result.episodes,progress?.episodeId,progress?.position ?: 0,progress?.completed==true)
            episodeIndex=target.index; group=episodeIndex/20
            if(resume) playEpisode(target.index,target.position,autoplay=detailAutoplay) else showDetail(false)
            fetchRelatedSeries(result.series)
        }, { problem -> error(body,problem) { openDetail(series,resume,detailAutoplay,fromStart) } })
    }
    private fun showDetail(focusEpisode: Boolean,keepGroup: String?=null) {
        invalidatePage(); releaseCatalogViews(); screen="detail"; val data=detail ?: return showCatalog()
        val body=base("剧集详情")
        val scroll=ScrollView(this).apply { isVerticalScrollBarEnabled=false }; val content=column(); scroll.addView(content); body.addView(scroll,lp(-1,0).apply { weight=1f })
        val hero=row(); hero.gravity=Gravity.TOP; hero.setPadding(0,dp(12),0,dp(12))
        val image=ImageView(this).apply { scaleType=ImageView.ScaleType.FIT_CENTER }; hero.addView(image,lp(dp(123),dp(174)).apply { rightMargin=dp(24) }); loadCover(image,data.series.cover)
        val info=column(); hero.addView(info,lp(0,-2).apply { weight=1f })
        info.addView(text(data.series.title,26f).apply { setTypeface(null,Typeface.BOLD); maxLines=2; ellipsize=TextUtils.TruncateAt.END })
        info.addView(text("${data.episodes.size} 集  ·  ${data.series.tags}",13f,muted).apply { maxLines=1; setPadding(0,dp(8),0,dp(8)) })
        val description=data.series.description.ifBlank { "选择剧集开始观看" }
        val synopsis=text(description,15f,muted).apply { maxLines=if(synopsisExpanded) 20 else 2; ellipsize=TextUtils.TruncateAt.END }
        info.addView(synopsis)
        val actions=row(); actions.setPadding(0,dp(12),0,0); info.addView(actions)
        val progress=library.progress(data.series.id)
        val resumeIndex=progress?.let { data.episodes.indexOf(it.episodeId).takeIf { n -> n>=0 } } ?: 0
        val resumePosition=progress?.takeIf { !it.completed && resumeIndex==it.episodeIndex }?.position ?: 0
        val watched=library.watched(data.series.id)
        val play=addButton(actions,if(watched) "重新观看" else if(progress!=null && !progress.completed) "继续第 ${resumeIndex+1} 集" else "开始观看") { playEpisode(if(watched) 0 else if(progress?.completed==true) (resumeIndex+1).coerceAtMost(data.episodes.lastIndex) else resumeIndex,if(watched) 0 else resumePosition) }
        lateinit var favorite: TextView
        favorite=addButton(actions,if(library.favorite(data.series.id)) "已收藏" else "收藏") {
            favoriteMonitor.stop()
            val saved=library.toggle(data.series)
            cloudAccount.pushFavorite(data.series,saved)
            if(saved) library.observeFavorite(data.series.id,data.episodes.size,System.currentTimeMillis(),acknowledge=true)
            favorite.text=if(saved) "已收藏" else "收藏"
        }
        lateinit var synopsisButton: TextView
        synopsisButton=addButton(actions,if(synopsisExpanded) "收起简介" else "完整简介") {
            synopsisExpanded=!synopsisExpanded
            synopsis.maxLines=if(synopsisExpanded) 20 else 2
            synopsisButton.text=if(synopsisExpanded) "收起简介" else "完整简介"
            synopsisButton.post { synopsisButton.requestRectangleOnScreen(android.graphics.Rect(0,0,synopsisButton.width,synopsisButton.height),false) }
        }
        content.addView(hero)
        val groupRow=row(); groupRow.setPadding(0,dp(3),0,dp(5))
        val maxGroup=data.episodes.lastIndex/20; group=group.coerceIn(0,maxGroup)
        val previous=addButton(groupRow,"‹ 上一组") { if(group>0) { group--; showDetail(true,"previous") } }.apply { isEnabled=group>0; isFocusable=group>0; alpha=if(group>0) 1f else .4f }
        groupRow.addView(text("第 ${group*20+1}—${minOf((group+1)*20,data.episodes.size)} 集",16f).apply { gravity=Gravity.CENTER },lp(dp(190),dp(42)))
        val nextGroup=addButton(groupRow,"下一组 ›") { if(group<maxGroup) { group++; showDetail(true,"next") } }.apply { isEnabled=group<maxGroup; isFocusable=group<maxGroup; alpha=if(group<maxGroup) 1f else .4f }
        lateinit var jump: TextView
        jump=addButton(groupRow,"跳转集数") { tvTools.episodePicker(data.episodes.size,episodeIndex,jump) { target -> episodeIndex=target; group=target/20; showDetail(true) } }
        content.addView(groupRow)
        val episodes=mutableListOf<View>()
        (group*20 until minOf((group+1)*20,data.episodes.size)).toList().chunked(10).forEach { numbers ->
            val line=row()
            numbers.forEach { index -> val item=button("${index+1}",index==episodeIndex) { playEpisode(index,if(progress?.episodeId==data.episodes[index] && !progress.completed) progress.position else 0) }; item.contentDescription="第 ${index+1} 集"; line.addView(item,lp(0,dp(42)).apply { weight=1f; rightMargin=dp(6) }); episodes+=item }
            repeat(10-numbers.size) { line.addView(Space(this),lp(0,dp(42)).apply { weight=1f; rightMargin=dp(6) }) }
            content.addView(line,lp(-1,dp(49)))
        }
        episodes.forEachIndexed { i,v -> v.nextFocusLeftId=if(i%10==0) v.id else episodes[i-1].id; v.nextFocusRightId=if(i%10==9 || i==episodes.lastIndex) v.id else episodes[i+1].id; if(i>=10) v.nextFocusUpId=episodes[i-10].id; v.nextFocusDownId=if(i+10<episodes.size) episodes[i+10].id else v.id }
        // Group/jump rebuilds reuse the cached related-seasons row (no second search).
        relatedSeasons?.takeIf { it.isNotEmpty() }?.let { appendRelatedRow(it) }
        val kept=when(keepGroup) {
            "previous" -> previous.takeIf { it.isFocusable }
            "next" -> nextGroup.takeIf { it.isFocusable }
            else -> null
        }
        if(kept!=null && kept.requestFocus()) return
        if(focusEpisode) episodes.getOrNull((episodeIndex-group*20).coerceIn(0,episodes.lastIndex))?.requestFocus() else play.requestFocus()
    }
    /**
     * Related-seasons row at the bottom of the detail page. Loaded asynchronously so a
     * slow search never blocks the detail itself. Deliberately NOT routed through
     * work(): that helper is a single slot which cancels the previous job — calling it
     * from openDetail's done callback would kill the just-started playback prepare
     * (resume flow), and conversely the prepare would kill this fetch. Instead this
     * uses its own io submission with a generation ticket: the result is written to
     * relatedSeasons whenever it is still for the SAME series (regardless of screen —
     * the resume flow enters playback immediately and returns to the detail page
     * later, where showDetail() re-attaches the cached row).
     */
    private fun fetchRelatedSeries(series: Series) {
        relatedRow=null; relatedScroll=null; relatedCards.clear()
        relatedJob?.cancel(true); relatedJob=null
        val scope=RequestScope()
        relatedJob=io.submit {
            try {
                val seasons=scope.run { repository.relatedSeries(series.id,series.title) }
                main.post {
                    // Same-series check only (NOT generation: returning from playback to
                    // the detail page rebuilds it and bumps generation, but the fetch is
                    // still valid for this series — the cached row must survive that).
                    if(isDestroyed || detail?.series?.id!=series.id) return@post
                    relatedSeasons=seasons
                    if(screen=="detail" && seasons.isNotEmpty()) appendRelatedRow(seasons)
                }
            } catch(_: Exception) { /* related content is best-effort: silent on failure */ }
        }
    }
    private var relatedJob: java.util.concurrent.Future<*>?=null
    /** Cached related seasons: showDetail() rebuilds the page on group/jump/synopsis
     *  changes, and the row must survive those rebuilds without a second search. */
    private var relatedSeasons: List<Series>?=null
    private fun appendRelatedRow(seasons: List<Series>) {
        // The detail page lives in base("剧集详情")'s ScrollView: root → container →
        // [heading row, vertical ScrollView]; the scroll's only child is the content column.
        val container=root.getChildAt(0) as? LinearLayout ?: return
        val scroll=container.getChildAt(1) as? ScrollView ?: return
        val content=scroll.getChildAt(0) as? LinearLayout ?: return
        val data=detail ?: return
        val block=column()
        val heading=row(); heading.setPadding(dp(2),dp(16),dp(2),dp(2))
        heading.addView(View(this).apply { background=TvStyle.shape(this@MainActivity,TvStyle.accent,Color.TRANSPARENT,2) },lp(dp(3),dp(14)).apply { rightMargin=dp(8) })
        heading.addView(text("相关剧集",16f).apply { setTypeface(null,Typeface.BOLD) })
        heading.addView(text("左右选剧  ·  滚动循环",10f,muted),lp(-2,-2).apply { leftMargin=dp(16) })
        block.addView(heading)
        val horizontal=HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled=false; clipToPadding=false; setPadding(dp(2),dp(2),dp(2),dp(2)) }
        val line=row().apply { gravity=Gravity.TOP }
        horizontal.addView(line); block.addView(horizontal,lp(-1,-2).apply { topMargin=dp(14) })
        val width=((resources.displayMetrics.widthPixels*.9f-dp(70))/6).toInt().coerceAtLeast(dp(100))
        val cards=mutableListOf<View>()
        seasons.forEach { season ->
            val card=column().apply { setPadding(dp(4),dp(4),dp(4),dp(8)); focusStyle(this); contentDescription=season.title }
            val image=ImageView(this).apply { scaleType=ImageView.ScaleType.FIT_CENTER; importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            card.addView(image,lp(-1,((width-dp(8))/TvStyle.POSTER_ASPECT).toInt()).apply { bottomMargin=dp(6) }); loadCover(image,season.cover)
            card.addView(text(season.title,13f).apply { gravity=Gravity.CENTER; minLines=2; maxLines=2; ellipsize=TextUtils.TruncateAt.END; setPadding(dp(2),dp(3),dp(2),0) })
            card.addView(text(season.badge.ifBlank { "查看剧集" },11f,muted).apply { gravity=Gravity.CENTER; maxLines=1; ellipsize=TextUtils.TruncateAt.END; setPadding(dp(2),0,dp(2),0) })
            card.setOnClickListener { openDetail(season) }
            card.setOnLongClickListener { quickActions(season,card); true }
            line.addView(card,lp(width,-1).apply { rightMargin=dp(14) }); cards+=card
        }
        // Focus cycle: last→first and first→last, with the scroller following focus
        // so the wrapped card is revealed (post: the card widths need a layout pass).
        // The listener replaces focusStyle's default one, so it re-implements the
        // paint (raised background + white ring) plus the wrap-around scrolling.
        cards.forEachIndexed { i,card ->
            card.nextFocusLeftId=cards[(i-1).coerceAtLeast(0)].id
            card.nextFocusRightId=cards[(i+1).coerceAtMost(cards.lastIndex)].id
            card.setOnFocusChangeListener { _,focused ->
                card.background=rounded(if(focused) TvStyle.raised else surface,if(focused) TvStyle.focus else Color.TRANSPARENT)
                if(focused) horizontal.post {
                    val left=card.left-horizontal.scrollX; val right=card.right-horizontal.scrollX
                    if(left<0) horizontal.smoothScrollBy(left-dp(16),0)
                    else if(right>horizontal.width) horizontal.smoothScrollBy(right-horizontal.width+dp(16),0)
                }
            }
        }
        // First card's left wraps to the last, last card's right wraps to the first.
        cards.first().nextFocusLeftId=cards.last().id
        cards.last().nextFocusRightId=cards.first().id
        content.addView(block,lp(-1,-2).apply { topMargin=dp(6) })
        relatedRow=block; relatedScroll=horizontal; relatedCards.clear(); relatedCards+=cards
        // Episode buttons above the row: their down-focus currently stops at the last
        // episode line (self-id). Re-wire the LAST episode row's down-focus into the
        // related cards so pressing down from the episode grid enters the row.
        // (appendRelatedRow runs after showDetail built the episode buttons.)
        if(relatedCards.isNotEmpty()) {
            // The episode grid's last row buttons were assigned nextFocusDownId=self
            // in showDetail; find them by scanning the content column for the last
            // episode line and pointing its buttons down to the first related card.
            // Simplest reliable hook: the last episode button of the last line.
            val episodeButtons=mutableListOf<View>()
            for(i in 0 until content.childCount) {
                val child=content.getChildAt(i)
                if(child is LinearLayout && child.orientation==LinearLayout.HORIZONTAL && child.getChildAt(0) is TextView && (child.getChildAt(0) as TextView).text.toString().toIntOrNull()!=null)
                    for(j in 0 until child.childCount) { val b=child.getChildAt(j); if(b is TextView && b.text.toString().toIntOrNull()!=null) episodeButtons+=b }
            }
            if(episodeButtons.isNotEmpty()) {
                val firstCard=relatedCards.first()
                val lastLineStart=(episodeButtons.size-1)/10*10
                for(i in lastLineStart until episodeButtons.size) episodeButtons[i].nextFocusDownId=firstCard.id
                // Up-focus from the related row returns to the last episode line.
                relatedCards.forEach { it.nextFocusUpId=episodeButtons[lastLineStart].id }
            }
        }
    }
    private fun playEpisode(index: Int,position: Long=0,autoplay: Boolean=true,recovering: Boolean=false,autoDowngrade: Boolean=false,externalStream: PreparedStream?=null) {
        android.util.Log.i("HongguoTV","playEpisode start index=$index position=$position autoplay=$autoplay recovering=$recovering maxQuality=${library.maxQuality} contentType=${detail?.contentType}")
        updater.interrupt()
        autoSeasonPending=false; seasonSwitchJob?.cancel(true); seasonSwitchJob=null
        val data=detail ?: return
        val playbackStarted=android.os.SystemClock.elapsedRealtime()
        val reuse=(screen=="player" || freeLookActive) && player!=null && playerView!=null && !recovering && !playError
        library.setWatched(data.series.id,false)
        val selectedIndex=index.coerceIn(0,data.episodes.lastIndex)
        val nextKey="${data.episodes[selectedIndex]}:${library.maxQuality}"
        // 电视（OBE_C5Ultra）在动态 add/remove ConcatenatingMediaSource 后自动跨段会卡在
        // STATE_READY / buffered=0；改为每次重建时固定装入「当前集 + 预热下一集」两段，
        // 播完自动无缝跨段，不做任何运行时 timeline 修改。
        val timelineReady=false
        if(externalStream!=null && (position!=0L || recovering)) externalStream.close()
        var prefetched: RemoteVideo?=null
        var claimedHttp: okhttp3.OkHttpClient?=null
        // 命中预取/缓存时把对应连接的所有权转给本次播放，避免随后的 cancelPrefetch 关掉它。
        if(position==0L && !recovering) {
            val external=externalStream
            if(external!=null) { prefetched=external.video; claimedHttp=external.http }
            else {
                val nextSlot=preparedNext.take(nextKey)
                if(nextSlot!=null) { prefetched=nextSlot; claimedHttp=prefetchHttp.also { prefetchHttp=null } }
                else {
                    pendingNextVideo?.takeIf { timeline.appendKey==nextKey }?.let { prefetched=it; pendingNextVideo=null; claimedHttp=pendingNextHttp.also { pendingNextHttp=null } }
                        ?: timelineNextVideo?.takeIf { it.key==nextKey }?.let { prefetched=it.video; timelineNextVideo=null; claimedHttp=prefetchHttp.also { prefetchHttp=null } }
                        ?: recentStreams.take(nextKey)?.let { prefetched=it }
                        ?: preparedPrev.take(nextKey)?.let { prefetched=it; claimedHttp=prevPrefetchHttp.also { prevPrefetchHttp=null } }
                }
            }
        }
        saveProgress(); library.flush(); invalidatePage(); favoriteMonitor.stop(); releaseCatalogViews(keepNav=freeLookActive)
        if(reuse) {
            cancelRecovery(); cancelFirstFrameWatchdog(); cancelPrefetch(); tvTools.close()
            episodePanel?.dismiss(); episodePanel=null; speedDialog?.dismiss(); speedDialog=null
            playerListener?.let { player?.removeListener(it) }; playerListener=null
            // 不 stop/clearMediaItems：复用同一个 ExoPlayer + SurfaceView，
            // PlayerView.setKeepContentOnPlayerReset(true) 会保留上一帧直到新集首帧，
            // 既无黑屏也无同步抓帧造成的卡顿。
            val leftVideo=video; video=null
            if(leftVideo!=null) {
                val leftKey="${data.episodes[episodeIndex]}:${library.maxQuality}"
                if(position==0L && !recovering && !playError) recentStreams.put(leftKey,leftVideo) else leftVideo.close()
            }
            closeTransport(playbackHttp); playbackHttp=null
            main.removeCallbacks(hideHud); main.removeCallbacks(seekRunnable); pendingSeek=null
        } else releasePlayer()
        artwork.cancelPage(clearMemory=true)
        playbackHttp=claimedHttp; video=prefetched
        if(!timelineReady) {
            pendingNextVideo?.close(); pendingNextVideo=null
            closeTransport(pendingNextHttp); pendingNextHttp=null
        }
        var firstReady=true; var firstFrame=true
        if(!recovering) recovery.reset()
        autoRecovery=false; readySince=0; startPosition=position.coerceAtLeast(0); requestedAutoplay=autoplay
        endedHandled=false
        if(autoplay) sleepStopped=false
        if(!freeLookActive) screen="player"
        episodeIndex=selectedIndex; group=episodeIndex/20
        panel=false; playError=false; playbackReady=false; quality=""; pausedForLifecycle=!autoplay
        // A fresh episode resets the downgrade budget; an auto-downgrade retry keeps it.
        if(!autoDowngrade) autoDowngrades=0
        attemptedQuality=0; currentTrack=null; currentTier=null; currentTiers=emptyList()
        player?.playWhenReady=requestedAutoplay
        prefetchAttempts=0; prefetchAttemptAt=0; prevPrefetchAttempts=0; prevPrefetchAttemptAt=0
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if(!reuse) {
            val host=if(freeLookActive) freeLookView?.stage else null
            if(host==null) root.removeAllViews()
            root.setBackgroundColor(Color.BLACK)
            host?.let { h -> playerView?.let(h::removeView); danmakuOverlay?.let(h::removeView) }
            // 默认 SurfaceView：与系统视频输出走同一条通路，避免 TextureView 合成导致
            // 部分电视亮度偏暗；切集靠复用同一个 player 保留上一帧，无需抓帧。
            val view=createReusablePlayerView(this,frameResizeMode())
            playerView=view; (host ?: root).addView(view,FrameLayout.LayoutParams(-1,-1))
            if(library.danmaku) {
                danmakuOverlay=DanmakuOverlay(this).apply { restyle(currentDanmakuParams()); playheadProvider={ player?.currentPosition ?: 0L }; videoBoundsProvider={ danmakuVideoBounds() } }
                (host ?: root).addView(danmakuOverlay,FrameLayout.LayoutParams(-1,-1))
            }
            hud=column().apply { setPadding(dp(widthDp()*.05f),dp(20),dp(widthDp()*.05f),(resources.displayMetrics.heightPixels*.05f).toInt()); background=GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,intArrayOf(Color.TRANSPARENT,Color.argb(240,Color.red(bg),Color.green(bg),Color.blue(bg)))) }
            playbackTitle=text("",23f).apply { maxLines=1; ellipsize=TextUtils.TruncateAt.END; setTypeface(null,Typeface.BOLD) }; hud.addView(playbackTitle)
            playbackText=text("",15f,muted).apply { setPadding(0,dp(10),0,dp(9)) }; hud.addView(playbackText)
            progressBar=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply { max=1000; progressTintList=android.content.res.ColorStateList.valueOf(accent); progressBackgroundTintList=android.content.res.ColorStateList.valueOf(surface) }; hud.addView(progressBar,lp(-1,dp(4)))
            hud.addView(text("确认 暂停/播放    ↑↓ 上/下一集    "+(if(freeLookActive) "左右 换剧    " else "左右 快退/快进    ")+"菜单 设置    返回 收起 / 退出",13f,muted).apply { setPadding(0,dp(12),0,0) })
            controls=column().apply { setPadding(0,dp(12),0,0); visibility=View.GONE }; hud.addView(controls)
            root.addView(ScrollView(this).apply {
                isVerticalScrollBarEnabled=false
                visibility=if(freeLookActive) View.GONE else View.VISIBLE
                addView(hud)
            },FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
        }
        playbackTitle.text="${data.series.title}  ·  第 ${episodeIndex+1} 集"
        playbackText.text="正在获取播放地址…"; progressBar.progress=0; progressBar.visibility=View.VISIBLE; hidePlaybackOverlay()
        controls.removeAllViews(); controls.visibility=View.GONE; transportPlay=null; sleepButton=null
        syncMediaSession()
        // 弹幕：切集重置，清空 overlay 待发射队列（旧集残余），重新拉取本集弹幕
        stopDanmakuFetch(); danmakuDuration=0
        danmakuOverlay?.shutdown()
        if(library.danmaku && danmakuOverlay!=null) startDanmakuFetch()
        var requestedId=data.episodes[episodeIndex].toString(); val maxQuality=library.maxQuality; val ticket=generation
        // Batched playback read (2026-11-06 event): pass the next two episodes so one
        // POST covers them; switching then costs no fresh request (the server grants
        // each identity ~1 request per host path - request economy keeps playback alive).
        val ahead=data.episodes.drop(episodeIndex+1).take(2)
        // Capability-first selection (upstream 2026-11-14 port): ONE model request yields
        // every tier; each candidate's MP4 header is read and its coded size checked
        // against the device's real decoder capabilities BEFORE the player sees it.
        // This fixes "some episodes play only ~10 seconds": boxes advertise AVC sizes
        // (portrait 1080x1920 > the 1088 height cap) they cannot actually decode.
        work({
            prefetched?.let { OpenedStream(it,it.info,emptyList(),it.trackInfo()) }
                ?: openStream(repository.http,repository,requestedId,maxQuality,data.contentType,
                    supportsTier={ CodecCapabilities.supports(it) },
                    metadataAhead=ahead,
                    supportsTrack={ it==null || CodecCapabilities.supports(it) })
                ?: throw java.io.IOException("没有电视可播放的清晰度，请稍后再试或选择其他剧集")
        }, { opened ->
            // 默认不推荐竖屏播放的源：在拿到真实清晰度尺寸后识别，直接跳过并换下一部。
            if(freeLookActive && !library.recommendPortrait && opened.info.width>0 && opened.info.height>opened.info.width) {
                portraitSkipped.add(data.series.id)
                android.util.Log.i("HongguoTV","FreeLook skip portrait ${data.series.title} ${opened.info.width}x${opened.info.height}")
                runCatching { opened.video.close() }
                moveFreeLook(1)
                return@work
            }
            val remote=opened.video
            video=remote
            quality=if(opened.info.qualityValue>maxQuality) "${opened.info.quality}（兼容资源）" else opened.info.quality
            attemptedQuality=opened.info.qualityValue
            currentTrack=opened.track; currentTier=opened.info; currentTiers=opened.tiers
            val p=player ?: run {
                val load=DefaultLoadControl.Builder().setBufferDurationsMs(12000,30000,500,1000).setTargetBufferBytes(12*1024*1024).build()
                val renderers=playbackRenderers(this,DecoderMode.fromKey(library.decoderMode))
                ExoPlayer.Builder(this,renderers).setLoadControl(load).build().also {
                    player=it; playerView?.player=it
                    playerView?.videoSurfaceView?.addOnLayoutChangeListener { v,_,_,_,_,_,_,_,_ ->
                        android.util.Log.i("HongguoTV","Surface layout ${v.width}x${v.height} valid=${(v as? android.view.SurfaceView)?.holder?.surface?.isValid}")
                    }
                    it.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),true)
                    it.setHandleAudioBecomingNoisy(true)
                }
            }
            p.setPlaybackSpeed(library.playbackSpeed)
            val listener=object: Player.Listener {
                // 预置时间线自动跨段时 mediaId 会变，不能用 mediaId 过滤掉下一段的播放事件。
                // 播放器事件绑定到 p 实例本身，playEpisode 每次都会先 removeListener 再 addListener；
                // 自动跨段 syncTimelineEpisode 只取消预取、不递增 generation，避免事件被误作废。
                private fun active()=player===p && playerListener===this
                override fun onPlaybackStateChanged(state: Int) {
                    if(!active()) return
                    android.util.Log.i("HongguoTV","Player state=$state episode=${episodeIndex+1} playWhenReady=${p.playWhenReady} buffered=${p.bufferedPercentage}%")
                    if(state==Player.STATE_READY) {
                        if(!p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
                            playerFailure(PlaybackException("资源没有可解码的视频轨道",null,PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED))
                            return
                        }
                        playbackReady=true
                        if(p.duration>0) danmakuDuration=p.duration
                        if(firstReady) { firstReady=false; readySince=android.os.SystemClock.elapsedRealtime(); android.util.Log.i("HongguoTV","Playback ready episode=${episodeIndex+1} preloaded=${prefetched!=null} reused=$reuse elapsedMs=${readySince-playbackStarted}") }
                        if(hud.visibility==View.VISIBLE) updatePlaybackText()
                    }
                    syncMediaSession()
                    if(state==Player.STATE_ENDED) {
                        onEpisodeEnded(p)
                    }
                }
                override fun onRenderedFirstFrame() {
                    if(active() && firstFrame) {
                        firstFrame=false
                        // 首帧已渲染即视为可播可 seek，避免 STATE_READY 事件丢失时卡在「正在缓冲」。
                        playbackReady=true
                        if(p.duration>0) danmakuDuration=p.duration
                        if(firstReady) { firstReady=false; readySince=android.os.SystemClock.elapsedRealtime() }
                        if(hud.visibility==View.VISIBLE) updatePlaybackText()
                        maybePrefetch()
                        cancelFirstFrameWatchdog()
                        val sv=playerView?.videoSurfaceView
                        android.util.Log.i("HongguoTV","Playback first frame episode=${episodeIndex+1} preloaded=${prefetched!=null} reused=$reuse elapsedMs=${android.os.SystemClock.elapsedRealtime()-playbackStarted} surface=${sv?.width}x${sv?.height} valid=${(sv as? android.view.SurfaceView)?.holder?.surface?.isValid}")
                    }
                }
                override fun onVideoSizeChanged(size: VideoSize) {
                    if(active()) android.util.Log.i("HongguoTV","Video size episode=${episodeIndex+1} ${size.width}x${size.height} ratio=${size.pixelWidthHeightRatio} rotation=${size.unappliedRotationDegrees}")
                }
                override fun onIsPlayingChanged(playing: Boolean) { if(active()) { if(freeLookActive) freeLookView?.setPlaying(playing); if(hud.visibility==View.VISIBLE) showHud(); syncMediaSession() } }
                override fun onPlaybackParametersChanged(parameters: PlaybackParameters) { if(active()) syncMediaSession() }
                override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo,newPosition: Player.PositionInfo,reason: Int) {
                    if(!active()) return
                    syncTimelineEpisode()
                    syncMediaSession()
                }
                override fun onPlayerError(error: PlaybackException) {
                    android.util.Log.w("HongguoTV","Player error episode=${episodeIndex+1} code=${error.errorCode} msg=${error.message}", error)
                    if(active()) playerFailure(error)
                }
            }
            playerListener=listener; p.addListener(listener)
            val refreshUrl: ()->String? = {
                runCatching { ContentRepository().stream(data.episodes[selectedIndex].toString(),library.maxQuality,data.contentType,emptyList(),speculative=false).url }.getOrNull()
            }
            val source=ProgressiveMediaSource.Factory { VideoDataSource(remote,refreshUrl) }.createMediaSource(MediaItem.Builder().setMediaId(requestedId).setUri("hongguotv://episode/$requestedId").setMimeType(MimeTypes.VIDEO_MP4).build())
            if(timelineReady) {
                requestedId=data.episodes[selectedIndex].toString()
                if(p.currentMediaItemIndex==timeline.size-2) {
                    android.util.Log.i("HongguoTV","Seamless timeline switch episode=${episodeIndex+1}")
                    p.seekToNext()
                }
            } else {
                val concat=timeline.reset().apply { addMediaSource(source) }
                p.setMediaSource(concat)
                if(position>0) p.seekTo(position)
                p.prepare()
            }
            p.playWhenReady=foreground && requestedAutoplay && !pausedForLifecycle && episodePanel==null
            // 电视固件偶发 GRM 解码资源耗尽（AcquireDispBuf no disp buf resource can be used）
            // 时播放器会一直停在缓冲圈且不会触发 onPlayerError；首帧超时给出可操作提示。
            cancelFirstFrameWatchdog()
            val watchdog=Runnable {
                if(screen=="player" && !playError && player===p && generation==ticket && firstFrame) {
                    android.util.Log.w("HongguoTV","First frame timeout episode=${episodeIndex+1} elapsedMs=${android.os.SystemClock.elapsedRealtime()-playbackStarted}: decoder resource or stream stalled")
                    playbackText?.text="首帧超时，电视解码资源可能被占用；可重试或重启电视"
                    android.widget.Toast.makeText(this,"播放长时间无画面：可返回重进，或重启电视释放解码资源",android.widget.Toast.LENGTH_LONG).show()
                }
            }
            firstFrameWatchdog=watchdog; main.postDelayed(watchdog,12000)
        }, { problem -> playerFailure(problem) })
    }
    private var firstFrameWatchdog: Runnable?=null
    private fun cancelFirstFrameWatchdog() { firstFrameWatchdog?.let { main.removeCallbacks(it) }; firstFrameWatchdog=null }
    /** 自动连播到下一季（2026-12-15）：最后一集播完后找同系列下一季，有则直接开播。 */
    private var autoSeasonPending=false
    private var seasonSwitchJob: java.util.concurrent.Future<*>?=null
    private fun autoNextSeason(data: Detail) {
        if(autoSeasonPending) return
        if(!(tab==5 && library.randomAutoplay) &&
            !SeasonContinuation.shouldResolveNextSeason(library.autoNext,library.autoNextSeason)) {
            finishSeason()
            return
        }
        autoSeasonPending=true
        val series=data.series
        val cached=relatedSeasons
        fun proceed(seasons: List<Series>) {
            if(tab==5 && library.randomAutoplay) {
                val pool=randomPool(); val current=series.id
                val next=(randomItems+pool).filterNot { it.id==current || it.id in library.hidden() }
                    .distinctBy { it.id }.randomOrNull()
                if(next!=null) { autoSeasonPending=false; openDetail(next,resume=true,autoplay=true,fromStart=true); return }
            }
            if(!SeasonContinuation.shouldResolveNextSeason(library.autoNext,library.autoNextSeason)) {
                finishSeason()
                return
            }
            val next=com.hongguotv.core.NextSeason.resolve(series,seasons)
            if(next!=null) openDetail(next,resume=true,autoplay=true,fromStart=true) else finishSeason()
        }
        if(cached!=null) { proceed(cached); return }
        // 相关剧集还在异步加载（或失败了）：自己再拉一次，不阻塞播放结束状态。
        playbackText?.text="正在查找下一季…"
        val ticket=generation
        seasonSwitchJob?.cancel(true)
        seasonSwitchJob=io.submit {
            val seasons=runCatching { repository.relatedSeries(series.id,series.title) }.getOrDefault(emptyList())
            main.post {
                if(isDestroyed || generation!=ticket || detail?.series?.id!=series.id) { autoSeasonPending=false; return@post }
                if(seasons.isNotEmpty()) relatedSeasons=seasons
                proceed(seasons)
            }
        }
    }
    private fun finishSeason() {
        autoSeasonPending=false
        requestedAutoplay=false
        player?.pause()
        playbackText?.text="本集已结束"
        showPanel()
    }
    private fun closeTransport(http: okhttp3.OkHttpClient?) {
        if(http==null) return
        // Closing an idle TLS connection can write close_notify; keep it off the UI thread.
        networkCleanup.execute { http.dispatcher.cancelAll(); http.connectionPool.evictAll(); http.dispatcher.executorService.shutdown() }
    }
    private fun cancelPrefetch() {
        prefetchScope?.cancel(); prefetchScope=null
        preparedNext.clear(); prefetchJob?.cancel(true); prefetchJob=null
        timelineNextVideo=null
        closeTransport(prefetchHttp); prefetchHttp=null; prefetchedFor=""
        prevPrefetchScope?.cancel(); prevPrefetchScope=null
        preparedPrev.clear(); prevPrefetchJob?.cancel(true); prevPrefetchJob=null
        closeTransport(prevPrefetchHttp); prevPrefetchHttp=null
    }
    // 自动跨段后以当前 mediaItem 的集 ID 为准同步 episodeIndex 与界面集数，
    // 不依赖 discontinuity reason，防止集数滞后导致后续窗口追加被媒体 ID 校验拒绝而断链。
    private fun syncTimelineEpisode() {
        val p=player ?: return; val data=detail ?: return
        if(timeline.size<=1) return
        val mediaId=timeline.currentMediaId(p)?.toLongOrNull() ?: return
        val idx=data.episodes.indexOf(mediaId.toString())
        if(idx<0 || idx==episodeIndex) return
        episodeIndex=idx
        prefetchAttempts=0; prefetchAttemptAt=0; prevPrefetchAttempts=0; prevPrefetchAttemptAt=0
        // 跨段同步不能调用 invalidatePage()：递增 generation 会使当前 player 的 listener
        // 全部被 active() 丢弃，导致 HUD 卡在「缓冲中」且 playbackReady 无法更新、左右键失效。
        cancelPrefetch(); saveProgress(); library.flush()
        playbackReady=true
        if(readySince==0L) readySince=android.os.SystemClock.elapsedRealtime()
        if(::playbackTitle.isInitialized) playbackTitle.text="${data.series.title}  ·  第 ${episodeIndex+1} 集"
        if(::hud.isInitialized && hud.visibility==View.VISIBLE) updatePlaybackText()
        danmakuOverlay?.bridgeToNextEpisode(); startDanmakuFetch(); syncMediaSession()
        android.util.Log.i("HongguoTV","Timeline episode synced to ${episodeIndex+1} item=${p.currentMediaItemIndex}")
    }
    // 滚动窗口：只在自动跨段后稳定播放 3 秒才移除已播完的前置片段，
    // 判据与窗口锁由 SeamlessTimelineController 统一维护。
    private fun maybeAdvanceTimelineWindow() {
        val p=player ?: return
        if(player!==p) return
        timeline.trimIfStable(p,playbackReady,playError) { maybePrefetch() }
    }
    /** 预取完成后的单次追加若撞上 trim 时序会静默失败；每 tick 补试直到窗口补满或 slot 失效。 */
    private fun retryPrefetchedAppend() {
        val p=player ?: return; val data=detail ?: return
        if(player!==p || timeline.size>=2 || !playbackReady || playError) return
        val id=data.episodes.getOrNull(episodeIndex+1) ?: return
        val key="$id:${library.maxQuality}"
        if(preparedNext.isFresh(key)) appendPrefetchedToTimeline(key)
    }
    private fun onEpisodeEnded(p: Player) {
        if(endedHandled) return
        val data=detail ?: return
        endedHandled=true
        saveProgress(true)
        android.util.Log.i("HongguoTV","Episode ended autoNext: freeLook=$freeLookActive foreground=$foreground requested=$requestedAutoplay paused=$pausedForLifecycle autoNext=${library.autoNext} autoNextSeason=${library.autoNextSeason} tab=$tab randomAutoplay=${library.randomAutoplay} episode=${episodeIndex+1}/${data.episodes.size}")
        if(sleepTimer.episodeEnded()) stopForSleep()
        else if(freeLookActive && foreground && requestedAutoplay && !pausedForLifecycle) {
            if(episodeIndex<data.episodes.lastIndex) playEpisode(episodeIndex+1)
            else moveFreeLook(1)
        }
        else if(foreground && requestedAutoplay && !pausedForLifecycle && (library.autoNext || (tab==5 && library.randomAutoplay))) {
            if(episodeIndex<data.episodes.lastIndex) playEpisode(episodeIndex+1)
            else autoNextSeason(data)
        }
        else { requestedAutoplay=false; p.pause(); playbackText.text="本集已结束"; showPanel() }
    }
    private fun appendPrefetchedToTimeline(key:String) {
        val p=player ?: return; val data=detail ?: return
        if(player!==p) return
        val currentId=data.episodes.getOrNull(episodeIndex)?.toString() ?: return
        val id=data.episodes.getOrNull(episodeIndex+1)
        if(id==null) { preparedNext.clear(); return }
        val nextId=id.toString()
        val refreshUrl: ()->String? = {
            runCatching { ContentRepository().stream(nextId,library.maxQuality,data.contentType,emptyList(),speculative=false).url }.getOrNull()
        }
        timeline.tryAppend(p,key,currentId,nextId) {
            val detached=preparedNext.detach(key) ?: return@tryAppend null
            timelineNextVideo=TimelineNext(key,detached)
            ProgressiveMediaSource.Factory { VideoDataSource(detached,refreshUrl) }
                .createMediaSource(MediaItem.Builder().setMediaId(nextId).setUri("hongguotv://episode/$nextId").setMimeType(MimeTypes.VIDEO_MP4).build())
        }
    }
    private fun maybePrefetch() {
        val p=player ?: return; val data=detail ?: return
        if(!foreground || !p.isPlaying || playError || sleepStopped || episodeIndex>=data.episodes.lastIndex) { maybePrefetchPrev(); return }
        if(timeline.size>=2 && timeline.appendKey!="") { maybePrefetchPrev(); return }
        val id=data.episodes[episodeIndex+1]; val quality=library.maxQuality; val key="$id:$quality"; val type=data.contentType
        val ahead=data.episodes.drop(episodeIndex+2).take(2)
        if(preparedNext.isFresh(key) || prefetchJob?.isDone==false) { maybePrefetchPrev(); return }
        val now=android.os.SystemClock.elapsedRealtime()
        if(readySince==0L || now-readySince<800 || p.bufferedPosition-p.currentPosition<3000) { maybePrefetchPrev(); return }
        if(prefetchAttempts>=3 || (prefetchAttempts>0 && now-prefetchAttemptAt<15_000) || connectivity.isActiveNetworkMetered || !networkAvailable()) { maybePrefetchPrev(); return }
        cancelPrefetch(); prefetchedFor=key; prefetchAttemptAt=now; prefetchAttempts++
        val ticket=preparedNext.begin(key)
        // Tight speculative budget (upstream 0.1.26 caps background reads at 2s):
        // the prefetch must finish well before the episode ends or it is useless -
        // a slow-hanging request would still hold the prefetch slot when the
        // foreground switch needs it. 4s connect / 4s read / 8s total.
        val http=okhttp3.OkHttpClient.Builder().connectTimeout(4,java.util.concurrent.TimeUnit.SECONDS).readTimeout(4,java.util.concurrent.TimeUnit.SECONDS).callTimeout(8,java.util.concurrent.TimeUnit.SECONDS).build()
        val source=ContentRepository(http); prefetchHttp=http
        val scope=RequestScope(); prefetchScope=scope
        prefetchJob=prefetchWorker.submit {
            var remote: RemoteVideo?=null
            try {
                val prepared=scope.run {
                    // Speculative background read (upstream 0.1.26): one route only, no
                    // identity rotation, no POST fallback - a miss must not burn the
                    // quota the foreground switch will need. Hits ride the route the
                    // main playback just succeeded on (PlaybackRoutes.shared memory).
                    RemoteVideo(http,source.stream(id,quality,type,ahead,speculative=true)).also { remote=it; it.warm() }
                }
                if(preparedNext.complete(ticket,key,prepared)) {
                    android.util.Log.i("HongguoTV","Next episode ready for reuse")
                    main.post { appendPrefetchedToTimeline(key); maybePrefetchPrev() }
                } else android.util.Log.i("HongguoTV","Next episode prepared near end")
            } catch(e: Exception) { remote?.close(); android.util.Log.i("HongguoTV","Next episode prefetch failed ${e.javaClass.simpleName}") }
        }
    }
    private fun maybePrefetchPrev() {
        val p=player ?: return; val data=detail ?: return
        if(!foreground || !p.isPlaying || playError || sleepStopped || episodeIndex<=0) return
        if(prefetchJob?.isDone==false) return
        val id=data.episodes[episodeIndex-1]; val quality=library.maxQuality; val key="$id:$quality"; val type=data.contentType
        if(preparedPrev.isFresh(key) || recentStreams.has(key) || prevPrefetchJob?.isDone==false) return
        val now=android.os.SystemClock.elapsedRealtime()
        if(readySince==0L || now-readySince<800 || p.bufferedPosition-p.currentPosition<3000) return
        if(prevPrefetchAttempts>=3 || (prevPrefetchAttempts>0 && now-prevPrefetchAttemptAt<15_000) || connectivity.isActiveNetworkMetered || !networkAvailable()) return
        prevPrefetchAttemptAt=now; prevPrefetchAttempts++
        val ticket=preparedPrev.begin(key)
        val http=okhttp3.OkHttpClient.Builder().connectTimeout(4,java.util.concurrent.TimeUnit.SECONDS).readTimeout(4,java.util.concurrent.TimeUnit.SECONDS).callTimeout(8,java.util.concurrent.TimeUnit.SECONDS).build()
        val source=ContentRepository(http); prevPrefetchHttp=http
        val scope=RequestScope(); prevPrefetchScope=scope
        prevPrefetchJob=prefetchWorker.submit {
            var remote: RemoteVideo?=null
            try {
                val prepared=scope.run {
                    RemoteVideo(http,source.stream(id,quality,type,emptyList(),speculative=true)).also { remote=it; it.warm() }
                }
                if(preparedPrev.complete(ticket,key,prepared)) android.util.Log.i("HongguoTV","Previous episode ready for reuse")
                else android.util.Log.i("HongguoTV","Previous episode prepared near end")
            } catch(e: Exception) { remote?.close(); android.util.Log.i("HongguoTV","Previous episode prefetch failed ${e.javaClass.simpleName}") }
        }
    }
    private fun networkAvailable(): Boolean = connectivity.getNetworkCapabilities(connectivity.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)==true
    private fun currentPosition(): Long = pendingSeek ?: player?.currentPosition?.takeIf { playbackReady } ?: startPosition
    private fun cancelRecovery() { main.removeCallbacks(retryRunnable); retryPending=false; autoRecovery=false }
    private fun scheduleRecovery() {
        if(!foreground || !playError || !autoRecovery || retryPending) return
        if(!recovery.remaining) { autoRecovery=false; playbackText.text="已自动重试 3 次，仍无法播放。可手动重试或切换清晰度。"; return }
        if(!networkAvailable()) { playbackText.text="网络已断开，联网后自动续播 · 第 ${episodeIndex+1} 集 ${formatTime(retryPosition)}"; return }
        val delay=recovery.delayMillis ?: return
        playbackText.text="${if(retryAutoplay) "准备恢复播放" else "准备恢复暂停位置"} · ${delay/1000f} 秒后重试 ${recovery.attempts+1}/3 · ${formatTime(retryPosition)}"
        retryPending=true; main.postDelayed(retryRunnable,delay)
    }
    private fun playerFailure(problem: Throwable) {
        retryPosition=currentPosition().coerceAtLeast(0); retryAutoplay=requestedAutoplay && !sleepStopped
        saveProgress(); cancelRecovery(); cancelPrefetch()
        // Deterministic failure (no decodable tier on this box): retrying and
        // downgrading only reproduce it, so no auto-recovery budget / lower button.
        val noPlayableQuality=generateSequence(problem){ it.cause }.take(8).any { it is NoPlayableQualityException }
        // MediaCodecList over-reporting: the box claimed it could decode this codec/size
        // but the runtime failed. Learn the exact geometry (codec|width|height) and
        // retry one tier lower automatically instead of showing the error panel -
        // upstream 2026-11-14 capability port, fixes the ~10s-then-error episodes.
        if(!noPlayableQuality && problem is PlaybackException &&
            problem.errorCode in PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED) {
            val track=currentTrack; val tier=currentTier
            when {
                track!=null -> CodecCapabilities.learnFailure(track.fourcc,track.width,track.height)
                tier!=null -> CodecCapabilities.learnFailure(tier.codec,tier.width,tier.height)
            }
            if(shouldAutoDowngrade(autoDowngrades,2,currentTiers,attemptedQuality)) {
                autoDowngrades++
                android.util.Log.w("HongguoTV","Auto downgrading after decoder failure (attempt $autoDowngrades, was ${attemptedQuality}P)")
                playEpisode(episodeIndex,retryPosition,retryAutoplay,autoDowngrade=true)
                return
            }
        }
        playError=true; player?.pause(); progressBar.visibility=View.GONE; hud.visibility=View.VISIBLE; controls.removeAllViews(); controls.visibility=View.VISIBLE; panel=true
        val decoding=problem is PlaybackException && problem.errorCode in 3000..4999
        val retryable=if(problem is PlaybackException) problem.errorCode in 2000..2999 || problem.errorCode==PlaybackException.ERROR_CODE_TIMEOUT else problem is java.io.IOException
        playbackText.text=if(decoding) "电视无法解码当前视频，可尝试更低清晰度。" else "播放失败，可重试或切换清晰度。"
        // Structured diagnostic line (upstream 2026-11-01 design): model / Android /
        // app version / recovery count / error category. A screenshot of this line
        // pinpoints the failure stage - the generic message above folds everything.
        val category=when {
            problem is PlaybackException -> "exo=${problem.errorCodeName}"
            problem.message?.contains("空响应")==true -> "empty${problem.message?.substringAfter("（")?.substringBefore("）")?.let { " $it" } ?: ""}"
            problem.message?.contains("注册失败")==true -> "register"
            else -> problem.javaClass.simpleName
        }
        val diag="${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE} · v${BuildConfig.VERSION_NAME} · 恢复 ${recovery.attempts}/3 · $category"
        controls.addView(text(diag,12f,muted).apply { setPadding(0,dp(6),0,dp(2)) })
        android.util.Log.w("HongguoTV","Playback failure: ${problem.javaClass.simpleName}"+(if(problem is PlaybackException) " code=${problem.errorCodeName}" else "")+" [$diag]")
        val actions=row(); controls.addView(actions)
        addButton(actions,"立即重试") { playEpisode(episodeIndex,retryPosition,retryAutoplay) }.requestFocus()
        // The manual button names a REAL lower tier from this episode's ladder (upstream
        // nextLowerQuality). Fall back to 720P only when no ladder was captured (prefetch).
        val lowerTier=if(noPlayableQuality) null else nextLowerQuality(attemptedQuality,currentTiers)
        if(lowerTier!=null) addButton(actions,"尝试 ${lowerTier}P") { library.maxQuality=lowerTier; playEpisode(episodeIndex,retryPosition,retryAutoplay) }
        else if(!noPlayableQuality) addButton(actions,"尝试 720P") { library.maxQuality=720; playEpisode(episodeIndex,retryPosition,retryAutoplay) }
        addButton(actions,"返回选集") { returnToDetail() }
        if(retryable && !sleepStopped && !noPlayableQuality) {
            addButton(controls,"停止自动重试") { cancelRecovery(); playbackText.text="自动重试已停止，观看位置已保留。" }
            autoRecovery=true; scheduleRecovery()
        }
        android.util.Log.w("HongguoTV","Playback failure: ${problem.javaClass.simpleName}"+(if(problem is PlaybackException) " code=${problem.errorCodeName}" else ""))
    }
    private fun hidePlaybackOverlay() {
        if(!::hud.isInitialized) return
        main.removeCallbacks(hideHud)
        panel=false; controls.visibility=View.GONE; controls.clearFocus(); hud.visibility=View.GONE
    }
    private fun showHud() {
        if(screen!="player") return
        hud.visibility=View.VISIBLE; updatePlaybackText(); main.removeCallbacks(hideHud)
        if(!panel && player?.isPlaying==true) main.postDelayed(hideHud,4500)
    }
    private fun updatePlaybackText() {
        transportPlay?.text=if(player?.playWhenReady==true) "暂停" else "播放"
        sleepButton?.text="定时 ${sleepTimer.label()}"
        if(screen!="player" || playError) return
        if(sleepStopped) { playbackText.text="定时停止已生效 · 观看位置已保存 · 按播放可继续"; return }
        if(!playbackReady) { playbackText.text=(if(!requestedAutoplay) "准备后保持暂停 · " else "")+if(video==null) "正在获取播放地址…" else "正在缓冲…"; return }
        val p=player ?: return
        val duration=p.duration.coerceAtLeast(0); val position=pendingSeek ?: p.currentPosition
        // 有缓冲数据且画面在推进时的短暂 BUFFERING 不该显示「缓冲中」，
        // 只有播放被真正卡住（无可用缓冲）才提示缓冲。
        val buffering=p.playbackState==Player.STATE_BUFFERING && p.bufferedPosition<=p.currentPosition
        val label=when {
            p.playbackState==Player.STATE_ENDED -> "本集已结束"
            !p.playWhenReady -> "已暂停"
            buffering -> "缓冲中"
            else -> "正在播放"
        }
        playbackText.text="$label  ·  ${formatTime(position)} / ${formatTime(duration)}  ·  $quality  ·  ${PlaybackSpeed.label(p.playbackParameters.speed)}"+(if(sleepTimer.active) "  ·  定时 ${sleepTimer.label()}" else "")
        progressBar.progress=if(duration>0) (position*1000/duration).toInt().coerceIn(0,1000) else 0
    }
    private fun requestPlayback(play: Boolean) {
        requestedAutoplay=play; pausedForLifecycle=!play
        if(play) sleepStopped=false
        if(!play) { player?.pause(); retryAutoplay=false; saveProgress() }
        else if(playError) { playEpisode(episodeIndex,retryPosition,true); return }
        else if(episodePanel==null) { if(player?.playbackState==Player.STATE_ENDED) player?.seekTo(0); player?.play() }
        if(!play) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showHud(); updatePlaybackText(); syncMediaSession(); if(panel && episodePanel==null) showPanel()
    }
    private fun togglePlayback()=requestPlayback(!(if(playbackReady) player?.playWhenReady ?: requestedAutoplay else requestedAutoplay))
    private fun seekTo(position: Long) {
        val p=player ?: return; if(p.duration<=0) return
        main.removeCallbacks(seekRunnable); pendingSeek=null
        p.seekTo(position.coerceIn(0,(p.duration-500).coerceAtLeast(0))); updatePlaybackText(); syncMediaSession(); showHud()
    }
    private fun skipEpisode(direction: Int) {
        if(!foreground || screen!="player") return
        val count=detail?.episodes?.size ?: return
        val target=episodeIndex+direction
        if(target in 0 until count) playEpisode(target)
    }
    private fun syncMediaSession() {
        if(!foreground || screen!="player") { mediaSession.deactivate(); return }
        val data=detail ?: return; val p=player
        val state=when {
            playError -> android.media.session.PlaybackState.STATE_ERROR
            sleepStopped || !requestedAutoplay || (p!=null && !p.playWhenReady) -> android.media.session.PlaybackState.STATE_PAUSED
            p==null || !playbackReady || p.playbackState==Player.STATE_BUFFERING -> android.media.session.PlaybackState.STATE_BUFFERING
            p.playbackState==Player.STATE_ENDED -> android.media.session.PlaybackState.STATE_STOPPED
            p.isPlaying -> android.media.session.PlaybackState.STATE_PLAYING
            else -> android.media.session.PlaybackState.STATE_PAUSED
        }
        mediaSession.update(data.series.title,episodeIndex,p?.duration?.coerceAtLeast(0) ?: 0,currentPosition(),library.playbackSpeed,state,episodeIndex>0,episodeIndex<data.episodes.lastIndex)
    }
    private fun stopForSleep() {
        sleepStopped=true; requestedAutoplay=false; retryAutoplay=false; pausedForLifecycle=true
        cancelRecovery(); player?.pause(); saveProgress()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        playbackText.text="定时停止已生效 · 观看位置已保存 · 按播放可继续"
        showHud(); if(!playError && episodePanel==null) showPanel(); syncMediaSession()
        Toast.makeText(this,"定时停止已生效",Toast.LENGTH_LONG).show()
    }
    private fun showSleepPicker(anchor: TextView) {
        val labels=listOf("关闭定时停止","15 分钟后","30 分钟后","60 分钟后","90 分钟后","本集播完","再播完 3 集","再播完 5 集")
        tvTools.choose("定时停止 · ${sleepTimer.label()}",labels,anchor,{ choice ->
            when(choice) { 0 -> sleepTimer.cancel(); in 1..4 -> sleepTimer.afterMinutes(listOf(15,30,60,90)[choice-1]); else -> sleepTimer.afterEpisodes(listOf(1,3,5)[choice-5]) }
            if(anchor.tag!="playback-settings") anchor.text="定时 ${sleepTimer.label()}"; updatePlaybackText(); showHud()
        })
    }
    private fun frameResizeMode()=when(library.frameMode) {
        VideoFrameMode.FIT -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
        VideoFrameMode.ZOOM -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        VideoFrameMode.FILL -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL
    }
    private fun showFramePicker(anchor: TextView,inPlayer: Boolean) {
        tvTools.choose("全局画面模式",listOf("完整画面 · 保留比例与全部内容","等比铺满 · 会裁掉部分画面与字幕","拉伸铺满 · 画面比例会改变"),anchor,{ index ->
            library.frameMode=VideoFrameMode.entries[index]; playerView?.resizeMode=frameResizeMode()
            if(anchor.tag!="playback-settings") anchor.text=(if(inPlayer) "画面 " else "画面模式  ·  ")+library.frameMode.label
        })
    }
    private fun seek(direction: Int,repeat: Int) {
        val p=player ?: return
        val duration=p.duration; if(duration<=0) return
        val step=if(repeat>4) 30000 else 10000
        pendingSeek=((pendingSeek ?: p.currentPosition)+direction*step).coerceIn(0,(duration-500).coerceAtLeast(0))
        main.removeCallbacks(seekRunnable); main.postDelayed(seekRunnable,250); updatePlaybackText(); showHud()
    }
    private fun showPanel() {
        if(playError || freeLookActive) return
        panel=true; showHud(); controls.visibility=View.VISIBLE; controls.removeAllViews()
        val options=row(); controls.addView(options)
        val play=addButton(options,if(player?.playWhenReady==true) "暂停" else "播放") { togglePlayback() }.also { transportPlay=it }
        lateinit var speed: TextView
        speed=addButton(options,"倍速 ${PlaybackSpeed.label(library.playbackSpeed)}") { showSpeedPicker(speed) }
        lateinit var episodes: TextView
        episodes=addButton(options,"选集") { showEpisodePanel(episodes) }
        lateinit var more: TextView
        more=addButton(options,"播放设置") {
            tvTools.choose("播放设置",listOf("清晰度 ${library.maxQuality}P","画面 ${library.frameMode.label}","解码方式  ·  ${DecoderMode.fromKey(library.decoderMode).label}","定时 ${sleepTimer.label()}","从头播放","重置设备能力记录","播放诊断"),more,{ choice ->
                main.post {
                    if(screen=="player" && more.isAttachedToWindow) when(choice) {
                        0 -> showQualityPicker(more,true)
                        1 -> showFramePicker(more,true)
                        2 -> showDecoderModePicker(more,true)
                        3 -> showSleepPicker(more)
                        4 -> { seekTo(0); hidePanel() }
                        // Clears learned decoder failures (upstream 2026-11-14 port): after
                        // a firmware/decoder change the box re-probes its real capabilities.
                        5 -> {
                            val count=CodecCapabilities.learnedCount()
                            CodecCapabilities.resetLearned()
                            android.util.Log.i("HongguoTV","Decoder capability lessons reset ($count entries)")
                            playbackText.text=if(count>0) "已清除 $count 条设备能力记录，重新按解码器实际能力选流" else "暂无设备能力记录"
                        }
                        6 -> {
                            val fmt=player?.videoFormat
                            val diag=listOf(
                                "v${BuildConfig.VERSION_NAME} · ${android.os.Build.MODEL} / Android ${android.os.Build.VERSION.RELEASE}",
                                "清晰度 $quality（上限 ${library.maxQuality}P）· 缓冲 ${player?.bufferedPercentage ?: -1}%",
                                "片源轨道 ${currentTrack?.codecTag ?: "-"}/${currentTrack?.width ?: 0}x${currentTrack?.height ?: 0} · 等级改写 ${video?.levelPatched==true}",
                                "实际解码 ${fmt?.codecs ?: "未就绪"} · ${fmt?.sampleMimeType ?: "-"} ${fmt?.width ?: 0}x${fmt?.height ?: 0}",
                                "能力失败记录 ${CodecCapabilities.learnedCount()} 条",
                            ).joinToString("\n")
                            tvTools.info("播放诊断",diag,more)
                        }
                    }
                }
            })
        }.apply { tag="playback-settings" }
        lateinit var danmaku: TextView
        danmaku=addButton(options,if(library.danmaku) "弹幕 开" else "弹幕 关") {
            toggleDanmakuInPlayer()
            danmaku.text=if(library.danmaku) "弹幕 开" else "弹幕 关"
        }
        addButton(options,"弹幕设置") { showDanmakuStylePicker(danmaku,true) }
        play.requestFocus()
    }
    /** 弹幕开关（播放中即时生效：开=挂层+拉真实数据，关=卸层）。 */
    private fun toggleDanmakuInPlayer() {
        library.danmaku=!library.danmaku
        if(library.danmaku) {
            if(danmakuOverlay==null) {
                danmakuOverlay=DanmakuOverlay(this).apply { restyle(currentDanmakuParams()); playheadProvider={ player?.currentPosition ?: 0L }; videoBoundsProvider={ danmakuVideoBounds() } }
                root.addView(danmakuOverlay,root.indexOfChild(hud.parent as View).coerceAtLeast(1))
                startDanmakuFetch()
            }
            Toast.makeText(this,"弹幕已开启",Toast.LENGTH_SHORT).show()
        } else {
            stopDanmakuFetch()
            danmakuOverlay?.let { root.removeView(it) }
            danmakuOverlay=null
            Toast.makeText(this,"弹幕已关闭",Toast.LENGTH_SHORT).show()
        }
    }
    /** 后台持续拉取真实弹幕：跟随播放进度逐窗口推进直到片尾，网络失败重试不退出。
     *  旧实现一次性预取全部窗口后 break——短剧 7.5s 拉完就再无新弹幕（播到一半弹幕消失）、
     *  一页失败整个循环退出（有时没弹幕）、切集瞬间在途数据被丢（开局弹幕闪现即失）。 */
    private fun startDanmakuFetch() {
        val data=detail ?: return
        val videoId=data.episodes.getOrNull(episodeIndex) ?: return
        val seriesId=data.series.id
        val ticket=generation
        stopDanmakuFetch()
        danmakuJob=io.submit {
            // 游标与去重集为任务局部状态：被 cancel(true) 的旧任务若正阻塞在网络
            // 调用上（中断打不断），复活后写共享字段会污染新集的拉取进度
            var state=DanmakuFetchPolicy.State()
            val seen=mutableSetOf<String>()
            var failures=0
            try {
                while(!Thread.currentThread().isInterrupted) {
                    val decision=DanmakuFetchPolicy.next(danmakuDuration,state)
                    if(decision is DanmakuFetchPolicy.Action.Wait) {
                        Thread.sleep(decision.ms)
                        state=state.copy(waitedMs=state.waitedMs+decision.ms)
                        continue
                    }
                    if(decision===DanmakuFetchPolicy.GiveUp) break
                    val action=decision as DanmakuFetchPolicy.Action.Fetch
                    state=state.copy(requestedDurationMs=action.durationMs,cursor=action.cursor)
                    val page=try {
                        repository.danmakuPage(videoId,seriesId,state.cursor,action.durationMs)
                    } catch(e: Exception) {
                        failures++
                        if(failures>5) break  // 连续失败才放弃
                        Thread.sleep(3000L*failures)  // 退避重试
                        continue
                    }
                    failures=0
                    val fresh=page.items.filter { it.id !in seen }
                    fresh.forEach { seen.add(it.id) }
                    if(fresh.isNotEmpty()) main.post {
                        // 校验同集（generation）且层还在——跨集/切集后待发队列已重置，旧任务结果不污染新集
                        if(danmakuOverlay!=null && generation==ticket && (screen=="player" || freeLookActive)) danmakuOverlay?.append(fresh.map { it.timeMs to it.text })
                    }
                    if(page.items.isEmpty()) {
                        // 空页多为服务端限流/片长过滤：游标不动，原地低频重试，别把整集弹幕推没了
                        state=state.copy(emptyRetries=state.emptyRetries+1)
                        Thread.sleep(DanmakuFetchPolicy.EMPTY_RETRY_MS)
                        continue
                    }
                    state=state.copy(cursor=page.nextCursorMs,emptyRetries=0)
                    if(page.nextCursorMs<=action.cursor || page.nextCursorMs<0) {
                        // 游标到头：等播放推进或时长更新
                        Thread.sleep(2500)
                        // 已拉到真实片尾且播放也接近片尾：正常结束
                        if(danmakuDuration>0 && state.cursor>=danmakuDuration-1000) break
                    } else if(state.cursor>(player?.currentPosition ?: 0)+60000) {
                        // 追着播放位置拉：游标领先播放进度一个窗口即可，别一口气拉完全片
                        Thread.sleep(2500)
                    }
                }
            } catch(e: InterruptedException) {
                // 切集/退出：正常中断
            } finally {
                // 归池前清中断标志：cancel(true) 打在网络调用上时标志残留在线程上，
                // 复用该线程的下一个任务（含本循环的 isInterrupted 检查）会静默死亡
                Thread.interrupted()
            }
        }
    }
    private fun stopDanmakuFetch() {
        danmakuJob?.cancel(true); danmakuJob=null
    }
    /** 弹幕活动范围对齐视频实际画面（FIT 竖屏居中时只覆盖画面，不飘到两侧黑边）。 */
    private fun danmakuVideoBounds(): android.graphics.RectF? {
        val overlay=danmakuOverlay ?: return null
        val frame=playerView?.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame) ?: return null
        val videoRect=android.graphics.Rect()
        val overlayRect=android.graphics.Rect()
        if(!frame.getGlobalVisibleRect(videoRect) || !overlay.getGlobalVisibleRect(overlayRect)) return null
        if(videoRect.width()<=0 || videoRect.height()<=0) return null
        return android.graphics.RectF(
            (videoRect.left-overlayRect.left).toFloat(),
            (videoRect.top-overlayRect.top).toFloat(),
            (videoRect.right-overlayRect.left).toFloat(),
            (videoRect.bottom-overlayRect.top).toFloat())
    }
    /** 弹幕样式摘要（设置页与菜单共用）。 */
    private fun danmakuStyleSummary() =
        "${DanmakuPrefs.sizeLabel(library.danmakuSize)} · ${DanmakuPrefs.speedLabel(library.danmakuSpeed)} · ${DanmakuPrefs.rowsLabel(library.danmakuRows)} · ${DanmakuPrefs.alphaLabel(library.danmakuAlpha)}"
    private fun currentDanmakuParams() =
        DanmakuOverlay.Params(DanmakuPrefs.size(library.danmakuSize),DanmakuPrefs.travelSec(library.danmakuSpeed),DanmakuPrefs.rows(library.danmakuRows),library.danmakuAlpha)
    /** 弹幕样式一页式面板（设置页与播放菜单共用）：四项同屏，点档位即时生效，面板不关闭。 */
    private fun showDanmakuStylePicker(anchor: TextView,inPlayer: Boolean) {
        tvTools.close()
        val content=column().apply { setPadding(dp(6),dp(2),dp(6),dp(4)) }
        content.addView(text("选择后立即生效，按完成退出。",12f,muted).apply { setPadding(dp(2),0,0,dp(4)) })
        val titles=mutableListOf<TextView>()
        val lines=mutableListOf<LinearLayout>()
        fun addRow(title: String,count: Int,current: Int,label: (Int)->String,pick: (Int)->Unit): List<TextView> {
            val heading=text(title,14f,muted).apply { setPadding(0,dp(10),0,dp(6)) }
            titles+=heading; content.addView(heading)
            val line=row(); lines+=line; content.addView(line)
            var selected=current
            val views=mutableListOf<TextView>()
            fun repaint()=views.forEachIndexed { i,v ->
                val focused=v.isFocused
                v.background=rounded(if(focused) TvStyle.raised else if(i==selected) TvStyle.raised else surface,if(focused) TvStyle.focus else Color.TRANSPARENT)
            }
            // 行首占位（1 份）：与行尾对称保持整组居中；标题左缘对齐到它。
            line.addView(View(this),LinearLayout.LayoutParams(0,1,1f))
            for(index in 0 until count) {
                val view=text(label(index),14f).apply { gravity=Gravity.CENTER; setPadding(dp(12),dp(9),dp(12),dp(9)); minHeight=dp(40) }
                view.id=View.generateViewId(); view.isFocusable=true
                view.setOnFocusChangeListener { _,_ -> repaint() }
                view.setOnClickListener { if(selected!=index) { selected=index; pick(index); repaint() } }
                // 按钮间隔 12dp 固定边距；权重 6 维持收窄后的按钮宽度量级。
                line.addView(view,LinearLayout.LayoutParams(0,-2,6f).apply { if(index>0) leftMargin=dp(12) })
                views+=view
            }
            line.addView(View(this),LinearLayout.LayoutParams(0,1,1f))
            repaint()
            return views
        }
        fun addSliderRow(title: String,count: Int,current: Int,label: (Int)->String,pick: (Int)->Unit): SeekBar {
            val titleView=text(title,14f,muted).apply { setPadding(0,dp(10),0,dp(2)) }
            content.addView(titleView)
            val line=row()
            val valueText=text(label(current),14f).apply { minWidth=dp(68); setPadding(dp(2),0,dp(10),0) }
            line.addView(valueText)
            lateinit var seek: SeekBar
            // 焦点态统一由此入口刷新：轨道加粗描边、滑块放大加焦点环、标题与档位值提亮。
            fun repaint(focused: Boolean) {
                val light=ThemeApplier.isLight
                val h=dp(if(focused) 10 else 6)
                val radius=dp(if(focused) 5 else 3).toFloat()
                val trackBg=GradientDrawable().apply {
                    setColor(if(light) TvStyle.outline else Color.argb(56,255,255,255))
                    cornerRadius=radius; setSize(0,h)
                    if(focused) setStroke(dp(2),TvStyle.focus)
                }
                val trackFill=GradientDrawable().apply { setColor(accent); cornerRadius=radius }
                seek.progressDrawable=LayerDrawable(arrayOf(trackBg,ClipDrawable(trackFill,Gravity.START,ClipDrawable.HORIZONTAL)))
                val thumbSize=dp(if(focused) 24 else 16)
                seek.thumb=GradientDrawable().apply {
                    shape=GradientDrawable.OVAL; setSize(thumbSize,thumbSize); setColor(accent)
                    if(focused) setStroke(dp(3),TvStyle.focus)
                }
                seek.thumbOffset=thumbSize/2
                titleView.setTextColor(if(focused) white else muted)
                valueText.setTextColor(if(focused) accent else white)
                valueText.textSize=if(focused) 15f else 14f
            }
            seek=SeekBar(this).apply {
                max=count-1
                progress=current
                isFocusable=true
                setOnFocusChangeListener { _,focused -> repaint(focused) }
                setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar,p: Int,fromUser: Boolean) {
                        if(!fromUser) return
                        valueText.text=label(p)
                        pick(p)
                    }
                    override fun onStartTrackingTouch(s: SeekBar) {}
                    override fun onStopTrackingTouch(s: SeekBar) {}
                })
            }
            repaint(false)
            line.addView(seek,LinearLayout.LayoutParams(0,-2,1f))
            content.addView(line)
            return seek
        }
        val sizeSlider=addSliderRow("字号",DanmakuPrefs.textSizes.size,library.danmakuSize,{ DanmakuPrefs.sizeLabel(it) }) { library.danmakuSize=it; afterDanmakuStyleChange(anchor,inPlayer) }
        addSliderRow("速度",DanmakuPrefs.travelSecs.size,library.danmakuSpeed,{ DanmakuPrefs.speedLabel(it) }) { library.danmakuSpeed=it; afterDanmakuStyleChange(anchor,inPlayer) }
        addRow("行数",DanmakuPrefs.rowCounts.size,library.danmakuRows,{ DanmakuPrefs.rowsLabel(it) }) { library.danmakuRows=it; afterDanmakuStyleChange(anchor,inPlayer) }
        addRow("透明度",DanmakuPrefs.alphas.size,library.danmakuAlpha,{ DanmakuPrefs.alphaLabel(it) }) { library.danmakuAlpha=it; afterDanmakuStyleChange(anchor,inPlayer) }
        val dialog=AlertDialog.Builder(this).setTitle("弹幕样式")
            .setView(ScrollView(this).apply { isVerticalScrollBarEnabled=false; addView(content) })
            .setPositiveButton("完成",null).create()
        dialog.setOnDismissListener { if(anchor.isAttachedToWindow) { anchor.requestFocus(); if(inPlayer) showHud() } }
        dialog.show()
        // 标题与按钮组左缘对齐：测量行首占位实际宽度，统一设为标题左 padding。
        content.post {
            val lead=lines.firstOrNull()?.getChildAt(0)?.width ?: 0
            if(lead>0) titles.forEach { it.setPadding(lead,dp(10),0,dp(6)) }
        }
        sizeSlider.requestFocus()
    }
    /** 档位变化后：热更新渲染层 + 刷新设置页摘要。 */
    private fun afterDanmakuStyleChange(anchor: TextView,inPlayer: Boolean) {
        danmakuOverlay?.restyle(currentDanmakuParams())
        if(anchor.tag!="playback-settings" && anchor.isAttachedToWindow) anchor.text="弹幕样式  ·  ${danmakuStyleSummary()}"
        if(inPlayer) showHud()
    }
    private fun showSpeedPicker(anchor: TextView,inPlayer: Boolean=true) {        if(speedDialog!=null) return
        val speeds=PlaybackSpeed.options
        val selected=speeds.indexOf(library.playbackSpeed)
        val dialog=AlertDialog.Builder(this).setTitle(if(inPlayer) "倍速" else "全局默认倍速")
            .setSingleChoiceItems(speeds.map(PlaybackSpeed::label).toTypedArray(),selected) { popup,index ->
                library.playbackSpeed=speeds[index]
                if(inPlayer) player?.setPlaybackSpeed(library.playbackSpeed)
                if(anchor.tag!="playback-settings") anchor.text=(if(inPlayer) "倍速 " else "默认倍速  ·  ")+PlaybackSpeed.label(library.playbackSpeed)
                if(inPlayer) updatePlaybackText()
                popup.dismiss()
            }.setNegativeButton("取消",null).create()
        speedDialog=dialog
        dialog.setOnDismissListener {
            speedDialog=null
            if(anchor.isAttachedToWindow) { anchor.requestFocus(); if(inPlayer) showHud() }
        }
        dialog.show(); dialog.listView.setSelection(selected); dialog.listView.requestFocus()
    }
    private fun showQualityPicker(anchor: TextView,inPlayer: Boolean) {
        val options=PlaybackQuality.options
        val dialog=AlertDialog.Builder(this).setTitle("全局默认清晰度")
            .setSingleChoiceItems(options.map { "${it}P" }.toTypedArray(),options.indexOf(library.maxQuality)) { popup,index ->
                val target=options[index]; val changed=library.maxQuality!=target
                library.maxQuality=target; popup.dismiss()
                if(anchor.tag!="playback-settings") anchor.text=(if(inPlayer) "清晰度 " else "默认清晰度  ·  ")+"${target}P"
                if(inPlayer && changed) playEpisode(episodeIndex,currentPosition(),player?.playWhenReady ?: requestedAutoplay)
            }.setNegativeButton("取消",null).create()
        dialog.setOnDismissListener { if(anchor.isAttachedToWindow) anchor.requestFocus() }
        dialog.show()
    }
    private fun showEpisodePanel(anchor: View) {
        val data=detail ?: return
        if(episodePanel!=null) return
        val ticket=generation
        val overlayWasVisible=hud.visibility==View.VISIBLE
        requestedAutoplay=player?.playWhenReady ?: requestedAutoplay
        player?.pause(); saveProgress()
        var resumeOnClose=true
        val next=EpisodePanel(this,data.episodes.size,episodeIndex,
            { current,view,located -> tvTools.episodePicker(data.episodes.size,current,view,located) },
            { selected ->
                android.util.Log.i("HongguoTV","EpisodePanel select=$selected current=$episodeIndex")
                if(selected==episodeIndex) episodePanel?.dismiss()
                else { resumeOnClose=false; episodePanel?.dismiss(); playEpisode(selected) }
            },
            {
                episodePanel=null
                if(resumeOnClose && foreground && generation==ticket && screen=="player") {
                    if(requestedAutoplay && !sleepStopped && !pausedForLifecycle) player?.play()
                    if(anchor.isAttachedToWindow) anchor.requestFocus()
                    if(overlayWasVisible) showHud() else hidePlaybackOverlay()
                }
            })
        episodePanel=next; next.show()
    }
    private fun hidePanel() { if(playError) return; panel=false; controls.visibility=View.GONE; controls.clearFocus(); showHud() }
    private fun formatTime(millis: Long): String { val seconds=(millis.coerceAtLeast(0)/1000); return "%02d:%02d".format(seconds/60,seconds%60) }
    private fun saveProgress(completed: Boolean=false) {
        val p=player ?: return; val data=detail ?: return; if(!playbackReady || episodeIndex !in data.episodes.indices) return
        library.save(WatchProgress(data.series,data.episodes[episodeIndex],episodeIndex,p.currentPosition.coerceAtLeast(0),p.duration.coerceAtLeast(0),completed || p.playbackState==Player.STATE_ENDED,System.currentTimeMillis()))
        // Logged-in sessions mirror the same checkpoint to the account (upstream 0.1.26):
        // throttled to one upload per 30s while playing, forced on pause/exit/episode end.
        cloudAccount.upload(
            CloudProgress(data.series,data.episodes[episodeIndex],episodeIndex,p.currentPosition.coerceAtLeast(0),p.duration.coerceAtLeast(0),System.currentTimeMillis()),
            data.episodes.size,
            completed || !p.isPlaying || !foreground,
        )
    }
    private fun releasePlayer() {
        cancelRecovery(); cancelFirstFrameWatchdog(); cancelPrefetch(); mediaSession.deactivate(); tvTools.close()
        val wasForeground=foreground; foreground=false
        val oldPanel=episodePanel; episodePanel=null; oldPanel?.dismiss(); foreground=wasForeground
        speedDialog?.dismiss(); speedDialog=null
        main.removeCallbacks(hideHud); main.removeCallbacks(seekRunnable); pendingSeek=null
        playerListener?.let { player?.removeListener(it) }; playerListener=null
        (playerView?.parent as? android.view.ViewGroup)?.removeView(playerView)
        (danmakuOverlay?.parent as? android.view.ViewGroup)?.removeView(danmakuOverlay)
        video?.close(); video=null; playerView?.player=null; playerView=null; stopDanmakuFetch(); danmakuOverlay?.shutdown(); danmakuOverlay=null; player?.release(); player=null; playbackReady=false; transportPlay=null; sleepButton=null
        recentStreams.clear()
        endedHandled=false
        timeline.clear()
        pendingNextVideo?.close(); pendingNextVideo=null
        closeTransport(pendingNextHttp); pendingNextHttp=null
        closeTransport(playbackHttp); playbackHttp=null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        updater.wake()
    }
    private fun returnToDetail() {
        sleepTimer.cancel(); sleepStopped=false; saveProgress(); library.flush(); invalidatePage(); releasePlayer()
        // Back from playback always lands on the episode detail page first
        // (even when playback was entered directly via resume cards);
        // backing out of detail then returns to the originating page.
        directPlayback=false; showDetail(true)
    }
    /** Back-to-home always lands on the initial home state (page 1, no saved focus/scroll). */
    private fun resetHomeState() {
        tabState.remove(0); tabFocus.remove(0)
        homePosition=null; discardHomePosition=true; scrollPositions.clear()
    }
    private fun goBack() {
        if(!library.isLoaded) { finish(); return }
        when(screen) {
            "player" -> if(panel || tvTools.showing || speedDialog?.isShowing==true || episodePanel!=null) {
                // 播放页面的设置/弹窗打开时，返回只关设置，不收 HUD、不退出播放。
                tvTools.close(); speedDialog?.dismiss(); episodePanel?.dismiss(); hidePanel()
            } else if(freeLookActive) {
                if(::hud.isInitialized && hud.visibility==View.VISIBLE && !playError) hidePlaybackOverlay() else exitFreeLook()
            } else if(::hud.isInitialized && hud.visibility==View.VISIBLE && !playError) hidePlaybackOverlay() else returnToDetail()
            "detail" -> if(tab==4) {
                // Leaving a drama opened from search results: back to the fresh three-column
                // search layout, focus on the top nav "搜索" tab, query text dropped.
                tvResultQuery=""; catalog=emptyList(); hasMore=false; tvQuery=""; tvSuggests=emptyList()
                showCatalog(focusNav=true)
            } else showCatalog()
            else -> if(collection!=null) { leaveCollection(); showCatalog() }
            else if(tab==0 && page>1) {
                // Backing out of the home paged grid returns to page 1 (home shelves).
                page=1; catalogFocus=""; homePosition=null; discardHomePosition=true; showCatalog(focusNav=true)
            }
            else if(nav.any { it.hasFocus() }) {
                // Focus on the top nav of a non-home tab: back goes home (initial state).
                if(tab!=0) { resetHomeState(); switchTab(0); nav[0].requestFocus() } else finish()
            }
            else if(tab==4) {
                // Search page: one back press snaps all three scroll columns to the top
                // (suggestions / history / results, whichever is visible) and moves focus
                // up to the nav bar tab. The query and results stay as they were.
                tvSuggestScroll?.scrollTo(0,0); tvHistoryScroll?.scrollTo(0,0); tvResultScroll?.scrollTo(0,0)
                nav[tab].requestFocus()
            }
            else if(tab==1 || tab==2 || tab==3) {
                // Short/comic/AI theme pages: two-step chain — cards → theme bar → nav bar
                // (mirrors the ranking board chain). Focus on a card (or the list
                // scrolled): back snaps the list to the top and puts focus on the
                // current theme button; focus already on the theme bar: back moves
                // focus up to the nav bar tab.
                if(themeButtons[themeSlug]?.hasFocus()!=true) {
                    catalogScroll?.scrollTo(0,0)
                    scrollPositions.remove(catalogPageKey)
                    catalogFocus=catalog.firstOrNull()?.id.orEmpty()
                    themeButtons[themeSlug]?.requestFocus() ?: nav[tab].requestFocus()
                } else nav[tab].requestFocus()
            }
            else if(tab==7 || tab==8 || tab==9 || tab==5 || tab==10) {
                // Card/settings pages: one back press does both — snap the page back to
                // the top and move focus up to the nav bar tab. scrollTo (not smooth)
                // so long lists jump instantly; the saved scroll position is cleared so
                // a later grid rebuild (tab switch / loadMore) does not restore the
                // deep scroll offset again.
                catalogScroll?.scrollTo(0,0); settingsScroll?.scrollTo(0,0)
                scrollPositions.remove(catalogPageKey)
                catalogFocus=catalog.firstOrNull()?.id.orEmpty()
                nav[tab].requestFocus()
            }
            else if(tab==6) {
                // Ranking: three-step chain — cards → board bar → nav bar → home.
                // Focus on a card (or the list scrolled): back snaps the list to the
                // top and puts focus on the current board button; focus already on a
                // board button: back moves focus up to the nav bar tab.
                if(rankButtons[library.rankBoard]?.hasFocus()!=true) {
                    catalogScroll?.scrollTo(0,0)
                    scrollPositions.remove(catalogPageKey)
                    catalogFocus=catalog.firstOrNull()?.id.orEmpty()
                    rankButtons[library.rankBoard]?.requestFocus() ?: nav[tab].requestFocus()
                } else nav[tab].requestFocus()
            }
            else if(homeResetDone) {
                // The reset already ran (focus was moved back to the cards afterwards):
                // re-run the reset instead of exiting — exit only happens from the nav tab.
                if(tab!=0) { resetHomeState(); switchTab(0); nav[0].requestFocus() }
                else { homeResetDone=true; catalogFocus=""; homePosition=null; discardHomePosition=true; scrollPositions.clear(); showCatalog(focusNav=true) }
            }
            else if(tab!=0) { resetHomeState(); switchTab(0); nav[0].requestFocus() }
            else {
                // Focus on a home card: reset to the initial home state (shelves, scroll
                // reset) and move focus up to the nav bar — the same two-step chain as
                // every other page (cards → bar → nav → exit). Keeping focus on the
                // first card after the reset made the next back press (homeResetDone)
                // exit the app, which felt like a random exit.
                homeResetDone=true
                catalogFocus=""; homePosition=null; discardHomePosition=true; scrollPositions.clear(); showCatalog(focusNav=true)
            }
        }
    }
    @Deprecated("TV remote back is handled through the activity")
    override fun onBackPressed()=goBack()
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 随心看是 tab 5 内的播放页：焦点在播放窗口时由本页处理换剧/切集/暂停，
        // 上键回到主导航栏后可继续左右切到排行榜等其他 tab。
        if(freeLookActive && screen=="catalog") {
            if(event.keyCode==KeyEvent.KEYCODE_BACK) {
                if(event.action==KeyEvent.ACTION_UP) {
                    // 返回键第一步先回到顶部导航栏（可继续左右切 tab），再按一次才退出随心看。
                    if(nav.getOrNull(tab)?.isFocused==true) exitFreeLook()
                    else nav.getOrNull(tab)?.requestFocus()
                }
                return true
            }
            if(freeLookView?.stage?.hasFocus()==true && event.action==KeyEvent.ACTION_DOWN) when(event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { moveFreeLook(-1); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { moveFreeLook(1); return true }
                KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER -> if(event.repeatCount==0) { togglePlayback(); return true }
                // 上下键走系统焦点导航：播放窗口 → 分类栏 / 操作栏，分类栏上键 → 主导航栏。
            }
            return super.dispatchKeyEvent(event)
        }
        if(screen=="player") {
            val key=event.keyCode
            if(key==KeyEvent.KEYCODE_BACK) {
                if(event.action==KeyEvent.ACTION_DOWN) backFromSettings=panel || tvTools.showing || speedDialog?.isShowing==true || episodePanel!=null
                else if(event.action==KeyEvent.ACTION_UP) {
                    if(backFromSettings) { backFromSettings=false; tvTools.close(); speedDialog?.dismiss(); episodePanel?.dismiss(); hidePanel() }
                    else goBack()
                }
                return true
            }
            if(key in listOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,KeyEvent.KEYCODE_MEDIA_PLAY,KeyEvent.KEYCODE_MEDIA_PAUSE,KeyEvent.KEYCODE_MEDIA_NEXT,KeyEvent.KEYCODE_MEDIA_PREVIOUS,KeyEvent.KEYCODE_MEDIA_STOP,KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,KeyEvent.KEYCODE_MEDIA_REWIND)) {
                if(event.action==KeyEvent.ACTION_DOWN && event.repeatCount==0) when(key) {
                    KeyEvent.KEYCODE_MEDIA_PLAY -> requestPlayback(true)
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> requestPlayback(false)
                    KeyEvent.KEYCODE_MEDIA_NEXT -> skipEpisode(1)
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> skipEpisode(-1)
                    KeyEvent.KEYCODE_MEDIA_STOP -> returnToDetail()
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> seek(1,0)
                    KeyEvent.KEYCODE_MEDIA_REWIND -> seek(-1,0)
                    else -> togglePlayback()
                }
                return true
            }
            if(!panel) {
                val stageFocused=freeLookView?.stage?.hasFocus()==true
                if(key in listOf(KeyEvent.KEYCODE_DPAD_LEFT,KeyEvent.KEYCODE_DPAD_RIGHT,KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER,KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_DPAD_DOWN,KeyEvent.KEYCODE_MENU)) {
                    if(event.action==KeyEvent.ACTION_DOWN) when(key) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> if(freeLookActive) { if(stageFocused) moveFreeLook(-1) else return super.dispatchKeyEvent(event) } else seek(-1,event.repeatCount)
                        KeyEvent.KEYCODE_DPAD_RIGHT -> if(freeLookActive) { if(stageFocused) moveFreeLook(1) else return super.dispatchKeyEvent(event) } else seek(1,event.repeatCount)
                        KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER -> if(event.repeatCount==0) { if(freeLookActive && !stageFocused) return super.dispatchKeyEvent(event) else togglePlayback() }
                        KeyEvent.KEYCODE_DPAD_UP -> if(event.repeatCount==0) { if(freeLookActive && !stageFocused) return super.dispatchKeyEvent(event) else skipEpisode(-1) }
                        KeyEvent.KEYCODE_DPAD_DOWN -> if(event.repeatCount==0) { if(freeLookActive && !stageFocused) return super.dispatchKeyEvent(event) else skipEpisode(1) }
                        KeyEvent.KEYCODE_MENU -> if(event.repeatCount==0) showPanel()
                        else -> showHud()
                    }
                    return true
                }
            }
            // 播放面板的操作按钮是一行横向排列，上下键在面板内无需焦点导航；
            // 误按菜单后面板不会自动收起，此时按 ↑ 只移动焦点会表现为「没反应」，
            // 因此面板态（播放失败面板除外）上下键直接收起面板并切集。
            if(panel && !playError && !freeLookActive && event.action==KeyEvent.ACTION_DOWN && event.repeatCount==0 &&
                (key==KeyEvent.KEYCODE_DPAD_UP || key==KeyEvent.KEYCODE_DPAD_DOWN)) {
                hidePanel(); skipEpisode(if(key==KeyEvent.KEYCODE_DPAD_UP) -1 else 1); return true
            }
        }
        return super.dispatchKeyEvent(event)
    }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if(!library.isLoaded) return
        when(screen) {
            "player" -> { val position=currentPosition(); val autoplay=player?.playWhenReady==true && !pausedForLifecycle; playEpisode(episodeIndex,position,autoplay) }
            "detail" -> if(detail!=null) showDetail(false)
            else -> showCatalog()
        }
    }
    override fun onResume() {
        super.onResume(); foreground=true; main.removeCallbacks(tick); main.post(tick)
        updater.resume()
        refreshVisualTheme(); main.removeCallbacks(themeCheck)
        if(library.visualTheme==ThemeCatalog.AUTO_KEY) main.postDelayed(themeCheck,600_000L)
        if(library.isLoaded) {
            if(initialCatalogPending) showCatalog(load=true,focusNav=true)
            else if(restoreStoppedPage) {
                restoreStoppedPage=false
                when(screen) {
                    "player" -> playEpisode(episodeIndex,startPosition,autoplay=false)
                    "detail" -> if(detail!=null) showDetail(false) else pendingDetail?.let { openDetail(it,resume=false,autoplay=false) } ?: showCatalog()
                    else -> showCatalog(load=!localCatalog() && catalog.isEmpty() && (tab<=3 || tab==6))
                }
            } else {
                val waiting=deferredWork; deferredWork=null; waiting?.apply?.invoke()
            }
            if(screen=="catalog") favoriteMonitor.check()
            if(screen=="player") syncMediaSession()
        } else libraryLoadError?.let(::showLibraryError)
    }
    override fun onPause() {
        updater.pause()
        main.removeCallbacks(themeCheck)
        foreground=false; main.removeCallbacks(tick); cancelRecovery(); cancelPrefetch(); mediaSession.deactivate()
        sleepTimer.cancel(); favoriteMonitor.stop(); detailAutoplay=false; requestedAutoplay=false; pausedForLifecycle=true
        player?.pause(); saveProgress(); library.flushSync(); super.onPause()
    }
    override fun onStop() {
        restoreStoppedPage=true; generation++; cancelWork(); tvTools.close()
        if(screen=="player") { startPosition=currentPosition(); saveProgress(); releasePlayer() }
        artwork.cancelPage(clearMemory=true); library.flush(); super.onStop()
    }
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if(::artwork.isInitialized) artwork.trimMemory(level)
        if(level>=android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) cancelPrefetch()
    }
    override fun onDestroy() {
        generation++; cancelWork()
        if(networkRegistered) connectivity.unregisterNetworkCallback(networkCallback)
        favoriteMonitor.destroy(); tvTools.destroy(); updater.destroy(); saveProgress(); releasePlayer(); library.flushSync(); library.close()
        if(::cloudAccount.isInitialized) cloudAccount.destroy()
        artwork.close(); releaseCatalogViews(); mediaSession.release(); main.removeCallbacksAndMessages(null)
        io.shutdownNow(); prefetchWorker.shutdownNow(); networkCleanup.shutdown()
        Thread({ repository.http.dispatcher.cancelAll(); repository.http.connectionPool.evictAll(); repository.http.dispatcher.executorService.shutdown() },"hongguotv-network-cleanup").start()
        super.onDestroy()
    }
}

/** Simple left-to-right wrap layout: children keep their own width, wrapping to a new line when full. */
internal class FlowLayout(context: Context): ViewGroup(context) {
    private val horizontalGap=dp(6); private val verticalGap=dp(6)
    private fun dp(value: Int)=(value*resources.displayMetrics.density).toInt()
    override fun onMeasure(widthMeasureSpec: Int,heightMeasureSpec: Int) {
        val width=MeasureSpec.getSize(widthMeasureSpec)
        var x=paddingLeft; var y=paddingTop; var lineHeight=0
        for(i in 0 until childCount) {
            val child=getChildAt(i)
            if(child.visibility==View.GONE) continue
            measureChild(child,widthMeasureSpec,heightMeasureSpec)
            val cw=child.measuredWidth; val ch=child.measuredHeight
            if(x>paddingLeft && x+cw+paddingRight>width) { x=paddingLeft; y+=lineHeight+verticalGap; lineHeight=0 }
            child.tag=android.graphics.Point(x,y)
            x+=cw+horizontalGap; lineHeight=maxOf(lineHeight,ch)
        }
        val height=if(MeasureSpec.getMode(heightMeasureSpec)==MeasureSpec.EXACTLY) MeasureSpec.getSize(heightMeasureSpec)
            else y+lineHeight+paddingBottom
        setMeasuredDimension(width,resolveSize(height,heightMeasureSpec))
    }
    override fun onLayout(changed: Boolean,left: Int,top: Int,right: Int,bottom: Int) {
        for(i in 0 until childCount) {
            val child=getChildAt(i)
            if(child.visibility==View.GONE) continue
            val point=child.tag as? android.graphics.Point ?: continue
            child.layout(point.x,point.y,point.x+child.measuredWidth,point.y+child.measuredHeight)
        }
    }
}
