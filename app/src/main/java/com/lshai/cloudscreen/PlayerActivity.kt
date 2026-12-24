package com.lshai.cloudscreen

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.analytics.PlaybackStatsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 原生播放页（Media3 / ExoPlayer）。
 *
 * 按键逻辑（电视遥控器）：
 *   · OK           暂停 / 播放
 *   · 上           打开倍速菜单
 *   · 左右         快退 / 快进（短按 10 秒，按住 15 秒连发）
 *   · 下 / 菜单键   呼出底部操作栏（下集/上集/刷新/重播/倍速/解码/比例）
 *   · 返回         退出播放
 *
 * 操作栏出现时，按键交给操作栏自己处理（左右移动、OK 执行），不再触发 seek。
 *
 * 片名默认隐藏，只在暂停、操作栏打开、或出错时出现。
 * 缓冲时在「缓冲中…」下面显示实时网速（按累计字节差分计算）。
 */
class PlayerActivity : EdgeSwipeBackActivity() {

    private val isTvDevice: Boolean by lazy {
        resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature("android.software.leanback")
    }

    private var coverUrl: String = ""

    companion object {
        const val EXTRA_URLS = "urls"
        const val EXTRA_INDEX = "index"
        const val EXTRA_TITLE = "title"
        const val EXTRA_COVER = "cover"
        // 选集回查用：只带一个播放地址（例如从历史进来）时，靠这几项恢复整季列表
        const val EXTRA_SERIES_NAME = "series_name"
        const val EXTRA_VOD_ID = "vod_id"
        const val EXTRA_SOURCE_URL = "source_url"
        const val EXTRA_SOURCE_NAME = "source_name"
        const val EXTRA_HISTORY_EPISODE_INDEX = "history_episode_index"
        const val EXTRA_FROM_HISTORY = "from_history"
        const val EXTRA_WORK_YEAR = "work_year"
        const val EXTRA_WORK_TYPE = "work_type"
        const val EXTRA_EPISODE_NUMBERS = "episode_numbers"
        const val EXTRA_CHILD_TIMER = "child_timer_minutes"
        const val CMD_TOGGLE = "toggle"
        const val CMD_STOP = "stop"

        /** 当前活着的播放页。通知上的按钮通过它控制播放器（不存在就忽略） */
        @Volatile
        private var live: PlayerActivity? = null

        private const val SAVE_INTERVAL_MS = 5_000L
        /** 进度真正落盘的最小间隔：轮询 5 秒一次，但写盘 30 秒一次就够 */
        private const val PERSIST_INTERVAL_MS = 30_000L
        /** 中央「缓冲中…」的延迟显示：短暂卡顿（换分片、网络抖动）不弹大字 */
        private const val BUFFERING_UI_DELAY_MS = 700L
        private const val NOTIFICATION_ID = 0x5EC0
        /** 外挂字幕文件选择（SAF） */
        private const val REQ_SUBTITLE = 0x5EC1

        /** 供 [PlaybackReceiver] 调用 */
        fun command(cmd: String) {
            val a = live ?: return
            a.runOnUiThread {
                when (cmd) {
                    CMD_TOGGLE -> {
                        val p = a.player ?: return@runOnUiThread
                        if (p.isPlaying) p.pause() else if (ChildrenQuota.canPlay(a, p)) p.play()
                        a.showPlaybackNotification()
                    }
                    CMD_STOP -> {
                        a.persistProgress()
                        a.finish()
                    }
                }
            }
        }
        private const val HIDE_UI_DELAY_MS = 4_000L
        private const val HIDE_ACTIONS_DELAY_MS = 6_000L
        /** 画面上下滑的两种目标：左半屏亮度、右半屏音量 */
        private const val SWIPE_BRIGHTNESS = 1
        private const val SWIPE_VOLUME = 2
        private const val SWIPE_SEEK = 3
        /** 长按多久开始临时加速 / 加速到几倍 */
        private const val LONG_PRESS_BOOST_MS = 480L
        private const val BOOST_SPEED = 2f
    }

    private var player: ExoPlayer? = null
    private var activityPlayerListener: Player.Listener? = null
    private var adoptedPlayer: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var titleText: TextView
    private lateinit var progressRow: LinearLayout
    private lateinit var playPauseIcon: ImageView
    private lateinit var seekBar: MarkedSeekBar
    private lateinit var elapsedText: TextView
    private lateinit var timeText: TextView
    private lateinit var bufferingText: TextView
    private lateinit var speedText: TextView
    private lateinit var actionBar: LinearLayout
    private lateinit var speedActionBtn: TextView
    /** 手机底部一级菜单里的倍速按钮（和遥控器操作栏那个共用一份标签） */
    private var speedBarBtn: TextView? = null
    private val introButtons = mutableListOf<TextView>()
    private val outroButtons = mutableListOf<TextView>()
    /** 暂停时浮在画面正中的播放按钮：点中间暂停之后，继续播就在原地 */
    private var centerPlay: ImageView? = null
    private lateinit var actionScroll: HorizontalScrollView
    private var tvMenuInfo: TextView? = null
    private lateinit var prefs: Prefs

    private var urls: List<String> = emptyList()
    private var episodeNumbers = IntArray(0)
    private var historyOnly = false
    private var workYear = ""
    private var workType = ""

    /**
     * 上一次 [buildMediaItems] 的结果：万集长剧重建一次要读几万次 SharedPreferences，
     * 列表没变就直接复用。
     */
    private var mediaItemsCache: Pair<List<String>, List<MediaItem>>? = null

    /** 这一集是否已经原地重试过一次：避免同一个坏源把重试变成死循环 */
    private var autoRetried = false
    private var autoBufferPolicy: AutoBufferPolicy? = null
    private var readySeen = false
    private var lastRememberedSourceKey = ""
    private var lastSafeUrl = ""
    private var lastSafePosition = 0L
    private var recoveryPoint: VodRecoveryPoint? = null
    private var awaitingNetwork = false
    private var lastNetworkPollAt = 0L
    private var metadataWarmAt = 0L
    private var memoryPressure = false
    private val playbackLowRam by lazy { (getSystemService(ACTIVITY_SERVICE) as? android.app.ActivityManager)?.isLowRamDevice == true }
    private var tvFirstFrameStart = -1L
    private var tvEpisodeFrameStart = -1L
    private var tvEpisodeFrameUrl = ""
    private var tvRecoveryStart = -1L
    private val retryPlayback = Runnable { retryCurrentPlayback() }
    private val sourceSwitchScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var sourceSwitchJob: Job? = null
    private var pendingIntroIndex: Int? = null
    private var startAfterIntroIndex: Int? = null
    private val longBufferActions = Runnable {
        if (sourceSwitchJob == null && player?.playbackState == Player.STATE_BUFFERING && player?.playWhenReady == true) {
            stalledSourceUrl = currentUrl()
            showPlaybackErrorActions("缓冲时间较长，可以重试或换源")
        }
    }
    private var currentIndex = 0
    private var seriesTitle = ""
    /** 干净剧名（不含「 · 第 x/y 集」），用于回查整季 */
    private var seriesName = ""
    private var vodId = ""
    private var sourceUrl = ""
    private var sourceName = ""
    private var tvDiagnosticToken = 0L
    /** 只有一个地址时的显示标题（历史记录里带集号的那句） */
    private var singleLabel = ""
    private var baseText = ""
    private var pendingSeek = -1L
    private val tvSeekBurst = TvSeekBurst()
    private var tvLastActionIndex = 0
    private var tvCapturedKey = KeyEvent.KEYCODE_UNKNOWN
    private val tvDirectKeys = mutableSetOf<Int>()
    private var tvLastInputAt = 0L
    private val flushTvSeek = Runnable { commitTvSeek() }
    private var hasError = false
    private var errorActions: View? = null
    /** 已经挂上的外挂字幕（每集一份，跟着播放地址存） */
    private var subtitleUri = ""
    private var subtitleMime = ""
    private var subtitleName = ""
    private var aspectMode = 0
    // Local TV preferences only; a source/VOD identity prevents same-title collisions.
    private var tvWorkKey: String? = null
    private var tvWorkSpeed = 1f
    private var tvWorkAspect = 0
    private var tvSubtitleChoice = TvSubtitleChoice()
    private var tvManuallySelectedTextUrl: String? = null
    private var tvSubtitleSize = 0
    private var tvSubtitleBackground = -1
    private var tvSubtitleOffset = 0
    private val tvPlayerPrefs by lazy { getSharedPreferences("tv_player_work_v1", MODE_PRIVATE) }
    /** 选集面板（同一时间只会有一个） */
    private var episodeDialog: Dialog? = null

    // 选集面板分页状态：一季动辄上千集，一次性铺满几千个 TextView 会明显卡顿，
    // 所以按页渲染（默认每页 120 集），只在翻页时才重建网格。
    private val epPageSize = 120
    private var epFocusColumn = 0
    private var epPage = 0
    private var epPageCount = 1
    private var tvPickerStates: List<TvEpisodeState> = emptyList()
    private var epColumns = 5
    private var epRowHeight = 0
    private var epGridBox: LinearLayout? = null
    private var epScroll: ScrollView? = null
    private var epPageLabel: TextView? = null
    private var epPrevBtn: TextView? = null
    private var epNextBtn: TextView? = null
    private var epContent: LinearLayout? = null
    private var epCurrentCell: TextView? = null

    // 自动连播提示：片尾 6 秒内浮出一行倒计时，按返回可取消（不退出去）。
    // 以前点了「自动连播」就只能眼看着它切走，想停一下回个消息都不行。
    private lateinit var rootBox: FrameLayout
    /** 底部整条控制条（按钮行 + 进度行），全屏纯净模式 / 锁屏时整体隐藏 */
    private lateinit var bottomChrome: LinearLayout
    private var nextHint: TextView? = null
    private var nextCancelledFor = -1
    private val tvNextCountdown = TvNextCountdown()
    private var tvCompletedItem: TvNextItem? = null
    private var tvNextPanel: LinearLayout? = null
    private var tvNextLabel: TextView? = null
    private var tvNextPlay: TextView? = null
    private var tvNextCancel: TextView? = null
    private var tvQuickDialog: Dialog? = null
    private var tvForeground = true
    /** 全屏纯净模式：画面之外什么都不显示（点屏幕才临时唤出控制条） */
    private var pureMode = false
    private var skipOutroForUrl: String? = null
    private var skipIntroOnTransitionTo: String? = null
    private var seasonTitleCache: Pair<String, String>? = null
    private var skipMarksCache: Pair<String, SkipMarks>? = null
    private data class SkipUndo(
        val key: String,
        val previous: SkipMarks,
        val isIntro: Boolean,
        val wasEnabled: Boolean,
        val manualOutro: Boolean,
        val url: String,
        val position: Long,
        val wasPlaying: Boolean,
        var advanced: Boolean = false,
    )
    private var skipUndo: SkipUndo? = null
    private var undoSkipButton: TextView? = null
    private var touchUndoSkipButton: TextView? = null
    private var stalledSourceUrl: String? = null

    // 手机左侧常驻锁按钮；锁定后透明覆盖层吃掉其余所有触摸。
    // 电视没有触屏，仍允许遥控器返回键解锁。
    private var locked = false
    private var lockOverlay: View? = null
    private var lockButton: View? = null
    private var backButton: TextView? = null
    private var topCastButton: ImageView? = null
    private var backGestureCallback: OnBackInvokedCallback? = null
    private var lastLockHintAt = 0L
    /** 「全屏 / 还原」的按钮，两处入口（触屏条 + 遥控操作栏）共用一份标签 */
    private val fullscreenButtons = ArrayList<TextView>()

    // 手指点击判定：按下到抬起的位移、耗时都在阈值内才算「轻点」，
    // 这样滑动（比如从画面上起手去拖进度条）不会被误判成一次点击。
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchDownAt = 0L
    /** 这一串手势已经变成上下滑（调亮度/音量），抬起来就不再算点击 */
    private var swipeMode = 0
    /** 上下滑开始时的基准值（0~1）：亮度或音量 */
    private var swipeBase = 0f
    /** 上一次轻点的时间/位置，用来识别「双击两侧 = 快进快退」 */
    private var lastTapAt = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    /** 滑动时浮出的百分比提示（亮度 / 音量共用一块） */
    private var gestureHud: TextView? = null
    private val hideGestureHud = Runnable { gestureHud?.visibility = View.GONE }

    /** 长按画面临时加速：按满这段时间就开始，松手恢复 */
    private var boosting = false
    private val startBoost = Runnable {
        if (locked || boosting) return@Runnable
        val p = player ?: return@Runnable
        if (!p.isPlaying) return@Runnable
        boosting = true
        p.setPlaybackSpeed(BOOST_SPEED)
        showGestureHud("${BOOST_SPEED.toInt()} 倍速播放中 · 松手恢复")
    }

    /** 正在用手指拖进度条：这期间不能被 500ms 的轮询把进度改回去 */
    private var seekingBar = false
    /** 上次把进度写进 SharedPreferences 的时间：每 5 秒重写整份历史 JSON 太浪费 */
    private var lastPersistAt = 0L
    /** 睡眠定时：到点的 uptimeMillis，0 = 没设 */
    private var sleepUntil: Long
        get() = BackgroundPlayback.sleepUntil
        set(value) { BackgroundPlayback.sleepUntil = value }
    /** 另一种语义：不按时间，播完当前这一集就停（不想让自动连播往下跑） */
    private var stopAtEpisodeEnd = false
    /** 方向锁：竖屏片源会自动转竖屏，但侧躺看的时候不希望它跟着转 */
    private var orientationLocked = false
    private var currentVideoWidth = 0
    private var currentVideoHeight = 0
    private var selectedQualityLabel: String? = null

    private val handler = Handler(Looper.getMainLooper())
    private val childTimerCheck = Runnable { checkSleepTimer() }

    /** 网速采样：用累计字节/累计耗时做差分 */
    private val statsListener = PlaybackStatsListener(false, null)
    private var lastBytes = 0L
    private var lastMs = 0L

    private val saveTick = object : Runnable {
        override fun run() {
            // 不是每 5 秒都落盘：upsertHistory 要把整份历史数组序列化后重写，
            // 长剧久播时会周期性 GC 抖动（进度条偶尔一顿）。改成最多 30 秒落一次，
            // 真正的收尾（onStop / 退出）仍然立即写。
            val now = SystemClock.uptimeMillis()
            if (now - lastPersistAt >= PERSIST_INTERVAL_MS) {
                lastPersistAt = now
                persistProgress()
            }
            handler.postDelayed(this, SAVE_INTERVAL_MS)
        }
    }

    private val uiTick = object : Runnable {
        override fun run() {
            updateProgress()
            handler.postDelayed(this, 500)
        }
    }

    private val speedTick = object : Runnable {
        override fun run() {
            if (!::speedText.isInitialized || speedText.visibility != View.VISIBLE) return
            val stats = statsListener.playbackStats
            val bytes = stats?.totalBandwidthBytes ?: 0L
            val ms = stats?.totalBandwidthTimeMs ?: 0L
            if (ms > lastMs && bytes >= lastBytes) {
                val db = bytes - lastBytes
                val dm = ms - lastMs
                if (dm > 0) speedText.text = "网速 " + formatSpeed(db * 8000L / dm)
            }
            lastBytes = bytes
            lastMs = ms
            handler.postDelayed(this, 500)
        }
    }

    private val clearPendingSeek = Runnable { pendingSeek = -1L }

    /**
     * 缓冲提示延迟显示：卡住超过 700ms 才把中央的「缓冲中…」放出来。
     * HLS 换分片经常卡几百毫秒，立即弹大字会闪个不停；到点时再核对一次状态，
     * 已经恢复播放就不显示了。
     */
    private val showBufferingUi = Runnable {
        if (player?.playbackState == Player.STATE_BUFFERING) {
            bufferingText.visibility = View.VISIBLE
            speedText.visibility = View.VISIBLE
            lastBytes = 0L
            lastMs = 0L
            handler.removeCallbacks(speedTick)
            handler.post(speedTick)
        }
    }

    /** 片尾倒计时：靠轮询播放位置实现，不依赖播放器自己的「播完」时机，切集不会重复触发 */
    private val nextTick = object : Runnable {
        override fun run() {
            monitorPlaybackRecovery()
            if (sourceSwitchJob == null && (!isTvDevice || !tvSeekBurst.isPending)) {
                updateNextHint()
                checkOutroSkip()
                checkStopAtEpisodeEnd()
            }
            checkSleepTimer()
            handler.postDelayed(this, 400)
        }
    }

    private val hideAfterBuffering = Runnable {
        val p = player
        val stillPlaying = p != null && p.isPlaying && p.playbackState == Player.STATE_READY
        if (!locked && stillPlaying && !isActionBarVisible() &&
            (!isTvDevice || SystemClock.uptimeMillis() - tvLastInputAt >= HIDE_UI_DELAY_MS)) {
            progressRow.visibility = View.GONE
            if (::bottomChrome.isInitialized) bottomChrome.visibility = View.GONE
            updateChrome()
        }
    }
    private val hideUi = Runnable {
        val p = player
        val paused = p != null && !p.playWhenReady && p.playbackState != Player.STATE_IDLE
        handler.removeCallbacks(uiTick)
        // 暂停时控制条常驻；操作栏打开时也不隐藏
        if (!paused && !isActionBarVisible()) {
            // 整条一起收：手机上按钮也不再常驻，点画面唤出 —— 跟主流播放器一致，
            // 「全屏只剩视频」这个诉求也顺带满足了
            if (isTvDevice) progressRow.visibility = View.GONE
            // 手机底部快捷栏常驻；只收起进度行。纯净全屏和锁屏仍会收起整条。
            if (isTvDevice && ::bottomChrome.isInitialized) bottomChrome.visibility = View.GONE
        }
        updateChrome()
    }

    private val hideActions = Runnable {
        if (isTvDevice && !hasWindowFocus()) return@Runnable
        closeActionBar()
    }

    private fun closeActionBar() {
        handler.removeCallbacks(hideActions)
        if (isActionBarVisible()) {
            setActionBarVisible(false)
            if (isTvDevice && !locked) showProgress()
        }
        updateChrome()
    }

    private fun extendActionTimeout() {
        handler.removeCallbacks(hideActions)
        if (isActionBarVisible() && hasWindowFocus()) {
            handler.postDelayed(hideActions, HIDE_ACTIONS_DELAY_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemUi()

        prefs = Prefs(this)
        // 告诉缓存层「有播放器活着」：此时清播放缓存会 release 分片缓存，播放器会崩
        PlaybackCache.playerOpened()
        if (BackgroundPlayback.detached) {
            if (intent.getStringExtra(BackgroundPlayback.SESSION_EXTRA) == BackgroundPlayback.token) {
                adoptedPlayer = BackgroundPlayback.player
                BackgroundPlayback.detached = false
                // Transfer the cache lease from the service to this Activity.
                PlaybackCache.playerClosed()
            } else {
                BackgroundPlayback.releaseDetached()
                stopService(Intent(this, PlaybackService::class.java))
            }
        }
        val childMinutes = intent.getIntExtra(EXTRA_CHILD_TIMER, 0).coerceIn(0, 90)
        if (childMinutes > 0 && sleepUntil == 0L) {
            sleepUntil = SystemClock.elapsedRealtime() + childMinutes * 60_000L
            handler.postDelayed(childTimerCheck, childMinutes * 60_000L)
        }
        urls = intent.getStringArrayListExtra(EXTRA_URLS)?.toList().orEmpty()
        if (adoptedPlayer != null) urls = BackgroundPlayback.urls
        episodeNumbers = intent.getIntArrayExtra(EXTRA_EPISODE_NUMBERS) ?: IntArray(0)
        historyOnly = intent.getBooleanExtra(EXTRA_FROM_HISTORY, false) && urls.size == 1
        workYear = intent.getStringExtra(EXTRA_WORK_YEAR).orEmpty()
        workType = intent.getStringExtra(EXTRA_WORK_TYPE).orEmpty()
        currentIndex = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, (urls.size - 1).coerceAtLeast(0))
        adoptedPlayer?.let { currentIndex = it.currentMediaItemIndex.coerceIn(0, (urls.size - 1).coerceAtLeast(0)) }
        singleLabel = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        seriesName = intent.getStringExtra(EXTRA_SERIES_NAME).orEmpty()
        vodId = intent.getStringExtra(EXTRA_VOD_ID).orEmpty()
        sourceUrl = intent.getStringExtra(EXTRA_SOURCE_URL).orEmpty()
        sourceName = intent.getStringExtra(EXTRA_SOURCE_NAME).orEmpty()
        seriesTitle = seriesName.ifEmpty { singleLabel }
        coverUrl = intent.getStringExtra(EXTRA_COVER).orEmpty()
        if (isTvDevice) loadTvPlayerSettings()
        loadSubtitleForCurrent()

        // 恢复上次调好的亮度：窗口级亮度只对当前窗口有效，不主动恢复就会退回系统亮度，
        // 那上一版加的「左半屏上下滑调亮度」每次进来都白调
        val savedBrightness = prefs.playerBrightness
        if (savedBrightness >= 0f) {
            val attrs = window.attributes
            attrs.screenBrightness = savedBrightness.coerceIn(0.02f, 1f)
            window.attributes = attrs
        }

        val root = FrameLayout(this)
        rootBox = root
        root.setBackgroundColor(android.graphics.Color.BLACK)
        playerView = PlayerView(this).apply {
            // 关掉 media3 自带的控制层：它跟我们的底部控制条会叠成两套，
            // 而且它那套样式和全站不一致。进度条的拖动改由下面的 seekBar 自己实现。
            useController = false
            if (isTvDevice) {
                isFocusable = true
                isFocusableInTouchMode = true
            }
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
        }
        root.addView(
            playerView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        if (isTvDevice) {
            applyAspect(tvWorkAspect)
            applyTvSubtitleStyle()
        }
        // 画面手势（手机）：
        //   · 轻点中间竖带 → 播放/暂停
        //   · 轻点左右 → 唤出/收起控制条
        //   · 双击左右 → 快退/快进 10 秒
        //   · 左右滑动 → 快退/快进 10 秒
        //   · 左半屏上下滑 → 亮度；右半屏上下滑 → 音量
        //   · 长按画面 → 临时 2 倍速，松手回到原速
        // 只认「按下→抬起」位移/耗时都在阈值内的轻点，滑动不会被误判成点击。
        playerView.setOnTouchListener { v, e ->
            if (locked) return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchDownX = e.x
                    touchDownY = e.y
                    touchDownAt = SystemClock.uptimeMillis()
                    swipeMode = 0
                    handler.removeCallbacks(startBoost)
                    handler.postDelayed(startBoost, LONG_PRESS_BOOST_MS)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.x - touchDownX
                    val dy = e.y - touchDownY
                    // 手指一动就取消「长按加速」，免得滑动调音量时突然变 2 倍速
                    if (kotlin.math.abs(dx) > dp(12) || kotlin.math.abs(dy) > dp(12)) {
                        handler.removeCallbacks(startBoost)
                        if (boosting) endBoost()
                    }
                    if (swipeMode == 0 && kotlin.math.abs(dx) > dp(36) && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.2f) {
                        swipeMode = SWIPE_SEEK
                        handler.removeCallbacks(hideUi)
                    } else if (swipeMode == 0 && kotlin.math.abs(dy) > dp(28) && kotlin.math.abs(dy) > kotlin.math.abs(dx) * 1.2f) {
                        // 第一次判定成上下滑：记下基准值，之后整串手势都按滑动处理
                        val leftHalf = touchDownX < v.width / 2f
                        swipeMode = if (leftHalf) SWIPE_BRIGHTNESS else SWIPE_VOLUME
                        swipeBase = if (leftHalf) currentBrightness() else (audioManager()?.let {
                            it.getStreamVolume(android.media.AudioManager.STREAM_MUSIC).toFloat() /
                                it.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                        } ?: 0f)
                        handler.removeCallbacks(hideUi)
                    }
                    if (swipeMode == SWIPE_BRIGHTNESS || swipeMode == SWIPE_VOLUME) {
                        // 屏幕高度的 60% 走完全程：行程太长手指要挪很远，太短又会误调
                        val span = (v.height * 0.6f).coerceAtLeast(1f)
                        val target = (swipeBase - dy / span).coerceIn(0f, 1f)
                        if (swipeMode == SWIPE_BRIGHTNESS) setBrightness(target) else setVolume(target)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(startBoost)
                    if (boosting) {
                        // 长按加速松手：恢复原速，这次不算点击
                        endBoost()
                    } else if (swipeMode != 0) {
                        if (swipeMode == SWIPE_SEEK) {
                            val dx = e.x - touchDownX
                            if (kotlin.math.abs(dx) >= dp(36)) {
                                val seconds = if (dx > 0) 10_000L else -10_000L
                                seekBy(seconds)
                                showGestureHud(if (dx > 0) "快进 10 秒" else "快退 10 秒")
                            }
                        }
                        // 滑动结束：不算点击，只把提示和自动隐藏的计时收尾
                        swipeMode = 0
                        handler.removeCallbacks(hideGestureHud)
                        handler.postDelayed(hideGestureHud, 600)
                        handler.removeCallbacks(hideUi)
                        handler.postDelayed(hideUi, HIDE_UI_DELAY_MS)
                    } else {
                        val dx = kotlin.math.abs(e.x - touchDownX)
                        val dy = kotlin.math.abs(e.y - touchDownY)
                        val held = SystemClock.uptimeMillis() - touchDownAt
                        if (dx < dp(24) && dy < dp(24) && held < 400) {
                            val w = v.width.coerceAtLeast(1)
                            val ratio = e.x / w
                            val now = SystemClock.uptimeMillis()
                            val doubleTap = now - lastTapAt < 280 &&
                                kotlin.math.abs(e.x - lastTapX) < dp(72) &&
                                kotlin.math.abs(e.y - lastTapY) < dp(72)
                            when {
                                doubleTap && ratio <= 0.3f -> {
                                    lastTapAt = 0L
                                    seekBy(-10_000L)
                                }
                                doubleTap && ratio >= 0.7f -> {
                                    lastTapAt = 0L
                                    seekBy(10_000L)
                                }
                                // 中间 40% 的竖带算「点中间」，两侧各 30% 用来叫出控制条
                                ratio > 0.3f && ratio < 0.7f -> {
                                    lastTapAt = now
                                    lastTapX = e.x
                                    lastTapY = e.y
                                    togglePlayPause()
                                }
                                else -> {
                                    lastTapAt = now
                                    lastTapX = e.x
                                    lastTapY = e.y
                                    toggleChrome()
                                }
                            }
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(startBoost)
                    if (boosting) endBoost()
                    swipeMode = 0
                }
            }
            true
        }

        // 暂停时画面正中的播放按钮。
        // 手机上「点中间暂停」之后，继续播的入口就在手指刚点的地方 —— 不用再低头去
        // 底部控制条里找那个 16dp 的小图标。播放中它一直是隐藏的，不挡画面。
        val center = ImageView(this).apply {
            setImageBitmap(drawPauseIcon(paused = false, sizePx = dp(32)))
            setPadding(dp(24), dp(24), dp(24), dp(24))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x66000000)
                setStroke(dp(1), 0x4DFFFFFF)
            }
            visibility = View.GONE
            isClickable = true
            setOnClickListener { togglePlayPause() }
        }
        root.addView(center, FrameLayout.LayoutParams(dp(84), dp(84), Gravity.CENTER))
        centerPlay = center

        // 片名：默认隐藏，暂停 / 操作栏 / 出错时才显示
        titleText = TextView(this).apply {
            baseText = labelFor(currentIndex)
            setText(baseText)
            setTextColor(android.graphics.Color.WHITE)
            setTextSize(if (isTvDevice) 22f else 15f)
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(dp(65), dp(20), dp(20), 0)
            if (isTvDevice) {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(48), dp(20), dp(48), dp(22))
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(0xD6121918.toInt(), 0x78121918, 0x00121918))
            }
            visibility = View.GONE
        }
        root.addView(
            titleText,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ),
        )
        if (!isTvDevice) {
            backButton = TextView(this).apply {
                text = "‹"
                setTextColor(android.graphics.Color.WHITE)
                setTextSize(34f)
                gravity = Gravity.CENTER
                visibility = View.GONE
                isClickable = true
                contentDescription = "返回本片来源"
                setOnClickListener { onBackPressed() }
            }.also {
                root.addView(it, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.TOP or Gravity.START)
                    .apply { leftMargin = dp(8); topMargin = dp(2) })
            }
            topCastButton = ImageView(this).apply {
                setImageResource(R.drawable.ic_cast)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(11), dp(11), dp(11), dp(11))
                background = GradientDrawable().apply {
                    setColor(0x99000000.toInt())
                    cornerRadius = dp(22).toFloat()
                    setStroke(dp(1), 0x66FFFFFF)
                }
                visibility = View.GONE
                isClickable = true
                contentDescription = "投屏到同一局域网的电视"
                setOnClickListener { openSystemCastSettings() }
            }.also {
                root.addView(it, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.END)
                    .apply { rightMargin = dp(14); topMargin = dp(8) })
            }
        }

        // 进度条：左播放/暂停图标 + 进度 + 时间 + 倍速标签（都不可聚焦）
        progressRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            if (isTvDevice) setPadding(dp(48), dp(9), dp(48), dp(14))
            else setPadding(dp(20), dp(8), dp(20), dp(3))
            visibility = View.GONE
        }
        playPauseIcon = ImageView(this).apply {
            setPadding(dp(6), dp(8), dp(8), dp(8))
            scaleType = ImageView.ScaleType.FIT_CENTER
            // 关掉 media3 控制层之后，手机上没有别的暂停入口了，这里必须可点
            isClickable = true
            setOnClickListener { togglePlayPause() }
        }
        seekBar = MarkedSeekBar(this).apply {
            max = 1000
            // 自绘：轨道、已播段、白色拖动点都在 onDraw 里画，不再用 progressDrawable
            // 高度给 16dp：进度条本身 3dp 居中，剩下的空间留给片头/片尾刻度线和手指落点
            layoutParams = LinearLayout.LayoutParams(0, dp(if (isTvDevice) 26 else 16), 1f)
            isClickable = true
            // 手指拖动定位：关掉 media3 控制层之后，这条就是手机上唯一的拖动入口
            setOnTouchListener { v, e ->
                val bar = v as MarkedSeekBar
                if (v.width <= 0) return@setOnTouchListener false
                val dur = player?.duration ?: 0L
                when (e.action) {
                    android.view.MotionEvent.ACTION_DOWN,
                    android.view.MotionEvent.ACTION_MOVE,
                    android.view.MotionEvent.ACTION_UP,
                    -> {
                        if (dur <= 0) return@setOnTouchListener false
                        (v.parent as? ViewGroup)?.requestDisallowInterceptTouchEvent(true)
                        val fraction = bar.fractionAt(e.x)
                        val target = (dur * fraction).toLong()
                        bar.progress = (fraction * 1000).toInt()
                        // 拖动过程中时间跟着走，松手才真正跳
                        elapsedText.text = formatTime(target)
                        timeText.text = formatTime(dur)
                        when (e.action) {
                            android.view.MotionEvent.ACTION_DOWN -> {
                                // 先掐住 500ms 的轮询，否则手指还在拖、进度条已经被
                                // updateProgress() 拉回播放位置，看起来就是「拖不动 / 来回弹」
                                seekingBar = true
                                handler.removeCallbacks(uiTick)
                                handler.removeCallbacks(hideUi)
                            }
                            android.view.MotionEvent.ACTION_UP -> {
                                seekingBar = false
                                // 记下目标位置：seek 落地前 currentPosition 还是旧值，
                                // 不记的话轮询会把进度条拽回去跳一下
                                pendingSeek = target
                                handler.removeCallbacks(clearPendingSeek)
                                handler.postDelayed(clearPendingSeek, 1_500)
                                player?.seekTo(currentIndex, target)
                                showProgress()
                            }
                        }
                        true
                    }
                    android.view.MotionEvent.ACTION_CANCEL -> {
                        seekingBar = false
                        showProgress()
                        true
                    }
                    else -> false
                }
            }
        }
        elapsedText = TextView(this).apply {
            setTextColor(android.graphics.Color.WHITE)
            setTextSize(if (isTvDevice) 16f else 13f)
            if (isTvDevice) setTypeface(null, android.graphics.Typeface.BOLD)
            // 压在亮画面上也要看得清
            setShadowLayer(3f, 0f, 1f, 0x99000000.toInt())
            setPadding(0, 0, dp(10), 0)
        }
        timeText = TextView(this).apply {
            setTextColor(android.graphics.Color.WHITE)
            setTextSize(if (isTvDevice) 16f else 13f)
            setShadowLayer(3f, 0f, 1f, 0x99000000.toInt())
            setPadding(dp(10), 0, 0, 0)
        }
        // 参考图：左侧当前时间 → 中间进度条 → 右侧总时长。
        // 电视端多一个播放/暂停图标，放到最右边，避免把「当前时间」挤出左端。
        progressRow.addView(elapsedText)
        progressRow.addView(seekBar)
        progressRow.addView(timeText)
        if (isTvDevice) progressRow.addView(playPauseIcon, LinearLayout.LayoutParams(dp(40), dp(34)).apply { leftMargin = dp(8) })

        // 底部控制条：按钮行 + 进度行合成**一整条**，共用一层从下往上的黑色渐变。
        // 以前是 6 个实心圆角块直接飘在画面上：既挡内容，又和全站「细描边 + 深色底」的语言不一致。
        // 现在整条贴在画面底部，按钮是扁平文字（轻按/聚焦才浮起一层浅浅的白），进度条同一底色，
        // 全屏模式下整条还能整体隐掉 —— 一箭双雕。
        bottomChrome = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                if (isTvDevice) intArrayOf(0xF2101716.toInt(), 0xCF101716.toInt(), 0x00101716)
                else intArrayOf(0xF0000000.toInt(), 0xA9000000.toInt(), 0x00000000),
            )
        }
        bottomChrome.addView(progressRow, LinearLayout.LayoutParams(-1, -2))
        if (!isTvDevice) {
            val touchBar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(1), dp(8), dp(7))
            }
            val largeTouchLabels = resources.configuration.fontScale > 1.15f
            fun addTouchAction(button: TextView) {
                button.setTextSize(13f)
                button.gravity = Gravity.CENTER
                button.setPadding(dp(2), dp(10), dp(2), dp(10))
                touchBar.addView(button, (if (largeTouchLabels)
                    LinearLayout.LayoutParams(dp(68), dp(52))
                else LinearLayout.LayoutParams(0, dp(43), 1f)).apply {
                    rightMargin = dp(2)
                })
            }
            touchBar.addView(playPauseIcon, LinearLayout.LayoutParams(dp(46), dp(43)))
            actionButton("片头") { markIntroHere() }.also {
                introButtons.add(it)
                it.setOnLongClickListener { showSkipMarks(); true }
                addTouchAction(it)
                it.background = GradientDrawable().apply {
                    setColor(0x66000000)
                    cornerRadius = dp(20).toFloat()
                }
            }
            actionButton("片尾") { markOutroHere() }.also {
                outroButtons.add(it)
                it.setOnLongClickListener { showSkipMarks(); true }
                addTouchAction(it)
                it.background = GradientDrawable().apply {
                    setColor(0x66000000)
                    cornerRadius = dp(20).toFloat()
                }
            }
            addTouchAction(actionButton("上集") {
                if (player?.hasPreviousMediaItem() == true) player?.seekToPreviousMediaItem()
                else toast("已是第一集")
                showProgress()
            })
            addTouchAction(actionButton("下集") {
                if (player?.hasNextMediaItem() == true) player?.seekToNextMediaItem()
                else toast("已是最后一集")
                showProgress()
            })
            speedBarBtn = actionButton(speedButtonLabel()) { showSpeedMenu() }
            addTouchAction(speedBarBtn!!)
            addTouchAction(actionButton("选集") { showEpisodePicker() })
            addTouchAction(actionButton("换源") { switchPlaybackSource() })
            addTouchAction(fullscreenButton())
            addTouchAction(actionButton("更多") { showMoreMenu() })
            val touchBarContainer: View = if (largeTouchLabels) HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                isFocusable = false
                addView(touchBar)
            } else touchBar
            bottomChrome.addView(
                touchBarContainer,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        root.addView(
            bottomChrome,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ),
        )

        // 底部操作栏（默认隐藏）
        actionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            if (isTvDevice) {
                setPadding(dp(5), dp(5), dp(5), dp(5))
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    setColor(0xA4233530.toInt())
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(1), 0x447AB4A4)
                }
            }
        }
        // 选集放在第一位：按下键 → 焦点就落在这里，两下就能跳到任意一集
        actionBar.addView(actionButton("选集") { showEpisodePicker() })
        actionBar.addView(actionButton("片头") { markIntroHere() }.also { introButtons.add(it) })
        actionBar.addView(actionButton("片尾") { markOutroHere() }.also { outroButtons.add(it) })
        undoSkipButton = actionButton("撤销标记") { undoSkipMark() }.also {
            it.visibility = View.GONE
            actionBar.addView(it)
        }
        if (!isTvDevice) {
            touchUndoSkipButton = skipAction("撤销标记") { undoSkipMark() }.also {
                it.visibility = View.GONE
                root.addView(it, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                    rightMargin = dp(12)
                    bottomMargin = dp(116)
                })
            }
        }
        actionBar.addView(actionButton("换源") { switchPlaybackSource() })
        actionBar.addView(actionButton("更多") { showMoreMenu() })
        actionBar.addView(actionButton("跳过设置") { showSkipMarks() })
        updateSkipButtons()
        actionBar.addView(actionButton("上集") {
            if (player?.hasPreviousMediaItem() == true) {
                player?.seekToPreviousMediaItem()
            } else {
                toast("已是第一集")
            }
            showActions()
        })
        actionBar.addView(actionButton("下集") {
            if (player?.hasNextMediaItem() == true) {
                player?.seekToNextMediaItem()
            } else {
                toast("已是最后一集")
            }
            showActions()
        })
        actionBar.addView(actionButton("刷新") {
            player?.let {
                it.seekTo(currentIndex, it.currentPosition)
                it.prepare()
            }
            toast("已重新加载")
            showActions()
        })
        actionBar.addView(actionButton("重播") {
            if (isTvDevice) resetAutoNextState()
            player?.seekTo(currentIndex, 0L)
            player?.play()
            showActions()
        })
        speedActionBtn = actionButton("倍速 X1.00") { showSpeedMenu() }
        actionBar.addView(speedActionBtn)
        actionBar.addView(actionButton("解码") { showDecodeMenu() })
        actionBar.addView(actionButton("比例") { showAspectMenu() })
        actionBar.addView(fullscreenButton())
        actionBar.addView(actionButton("锁屏") { lockScreen() })
        actionBar.addView(actionButton("音轨/字幕") { showTrackMenu() })
        actionBar.addView(actionButton("退出") { exitPlayback() })
        if (isTvDevice) {
            val grouped = setOf("跳过设置", "上集", "刷新", "重播", "解码", "比例", "音轨/字幕", "退出")
            for (i in 0 until actionBar.childCount) {
                val action = actionBar.getChildAt(i) as? TextView ?: continue
                if (action.text.toString() in grouped) action.visibility = View.GONE
            }
        }

        actionScroll = HorizontalScrollView(this).apply {
            isFocusable = false
            descendantFocusability = android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS
            setPadding(dp(48), 0, dp(48), 0)
            if (isTvDevice) {
                isFillViewport = true
                isHorizontalScrollBarEnabled = false
                clipToPadding = false
            }
            addView(actionBar)
            visibility = View.GONE
        }
        if (isTvDevice) {
            // A single dim scrim contains the status, actions and progress bar. The
            // existing actionScroll visibility/focus and hide timers remain authoritative.
            tvMenuInfo = TextView(this).apply {
                text = ""
                gravity = Gravity.CENTER_VERTICAL
                setTextColor(0xFFE3F5EC.toInt())
                setShadowLayer(dp(3).toFloat(), 0f, 1f, 0xCC000000.toInt())
                setTextSize(15f)
                setPadding(dp(50), dp(20), dp(50), dp(8))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                visibility = View.GONE
                isFocusable = false
            }.also { bottomChrome.addView(it, 0, LinearLayout.LayoutParams(-1, -2)) }
            bottomChrome.addView(actionScroll, 1, LinearLayout.LayoutParams(-1, -2))
        } else root.addView(
            actionScroll,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ).apply { bottomMargin = dp(48) },
        )

        // 缓冲提示 + 网速
        bufferingText = TextView(this).apply {
            setText("缓冲中…")
            setTextColor(android.graphics.Color.parseColor("#cbd5e1"))
            setTextSize(18f)
            visibility = View.VISIBLE
        }
        speedText = TextView(this).apply {
            setText("测速中…")
            setTextColor(android.graphics.Color.parseColor("#94a3b8"))
            setTextSize(13f)
            setPadding(0, dp(6), 0, 0)
            visibility = View.VISIBLE
        }
        val bufferingBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(bufferingText)
            addView(speedText)
        }
        root.addView(
            bufferingBox,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )

        if (!isTvDevice) addLockButton()

        setContentView(root)
        if (isTvDevice) playerView.requestFocus()
        applyPlayerSafeArea(root)
        if (Build.VERSION.SDK_INT >= 33) {
            backGestureCallback = OnBackInvokedCallback { onBackPressed() }.also {
                onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, it,
                )
            }
        }

        if (urls.isEmpty()) {
            Toast.makeText(this, "没有播放地址", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        // 起播缓冲按设置分档：minBufferMs 决定"等多久才开播"，
        // 均衡 1.5 秒 ≈ 公共采集站的正常首片耗时；快速档牺牲抗抖动换秒开。
        val (minBuf, maxBuf, playBuf, rebootBuf) = when (prefs.bufferMode) {
            0 -> listOf(8_000, 25_000, 500, 1_000)
            2 -> listOf(40_000, 120_000, 3_000, 6_000)
            else -> listOf(20_000, 60_000, 1_500, 3_000)
        }
        val loadControl = if (prefs.bufferMode == 3) {
            val connection = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager
            val kbps = runCatching { connection?.getNetworkCapabilities(connection.activeNetwork)?.linkDownstreamBandwidthKbps ?: 0 }.getOrDefault(0)
            val policy = AutoBufferPolicy(playbackLowRam, kbps)
            autoBufferPolicy = policy
            AdaptiveVodLoadControl(policy, playbackLowRam)
        } else DefaultLoadControl.Builder().setBufferDurationsMs(minBuf, maxBuf, playBuf, rebootBuf).build()
        if (isTvDevice) tvDiagnosticToken = TvVodDiagnostics.begin(sourceName, sourceUrl, prefs.sources())
        if (isTvDevice && adoptedPlayer == null) tvFirstFrameStart = TvPerf.begin(TvPerf.Metric.PLAY_FIRST_FRAME)

        // 分片级磁盘缓存：看过的片段落盘，回拖/重看不再重复下载
        val httpFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
            .setUserAgent("CloudScreen-Android")
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(15_000)
        val cacheFactory = androidx.media3.datasource.cache.CacheDataSource.Factory()
            .setCache(PlaybackCache.get(this))
            .setUpstreamDataSourceFactory(httpFactory)
            .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        val mediaSourceFactory =
            androidx.media3.exoplayer.source.DefaultMediaSourceFactory(cacheFactory)

        player = (adoptedPlayer ?: ExoPlayer.Builder(applicationContext)
            .setLoadControl(loadControl)
            .setRenderersFactory(buildRenderers())
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(androidx.media3.common.AudioAttributes.DEFAULT, true)
            .setHandleAudioBecomingNoisy(true)
            .build())
            .also { exo ->
                playerView.player = exo
                exo.addAnalyticsListener(statsListener)
                exo.addAnalyticsListener(object : AnalyticsListener {
                    override fun onBandwidthEstimate(eventTime: AnalyticsListener.EventTime, totalLoadTimeMs: Int, totalBytesLoaded: Long, bitrateEstimate: Long) {
                        autoBufferPolicy?.bandwidth(bitrateEstimate)
                    }
                    override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
                        if (eventTime.windowIndex !in 0 until eventTime.timeline.windowCount) return
                        val renderedUrl = eventTime.timeline.getWindow(eventTime.windowIndex, androidx.media3.common.Timeline.Window()).mediaItem.localConfiguration?.uri?.toString()
                        if (isTvDevice && sourceSwitchJob == null && renderedUrl == currentUrl()) {
                            TvVodDiagnostics.rendered(tvDiagnosticToken)
                            if (tvFirstFrameStart >= 0L) {
                                TvPerf.end(TvPerf.Metric.PLAY_FIRST_FRAME, tvFirstFrameStart)
                                TvVodDiagnostics.frame(tvDiagnosticToken, TvVodFrameKind.START, tvFirstFrameStart)
                                tvFirstFrameStart = -1L
                            }
                            if (tvEpisodeFrameStart >= 0L && renderedUrl == tvEpisodeFrameUrl) {
                                TvPerf.end(TvPerf.Metric.EPISODE_FIRST_FRAME, tvEpisodeFrameStart)
                                TvVodDiagnostics.frame(tvDiagnosticToken, TvVodFrameKind.EPISODE, tvEpisodeFrameStart)
                                tvEpisodeFrameStart = -1L
                            }
                        }
                        if (sourceSwitchJob == null) return
                        switchFirstFrameUrl = eventTime.timeline.getWindow(eventTime.windowIndex, androidx.media3.common.Timeline.Window())
                            .mediaItem.localConfiguration?.uri?.toString()
                    }
                })
                exo.setPlaybackSpeed(configuredSpeed())
                exo.pauseAtEndOfMediaItems = (isTvDevice && tvForeground) || !prefs.autoNext

                exo.addListener((object : Player.Listener {
                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        if (isTvDevice) cancelTvSeek()
                        handler.removeCallbacks(retryPlayback)
                        if (sourceSwitchJob != null) return
                        val previousIndex = currentIndex
                        if (isTvDevice && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && previousIndex != exo.currentMediaItemIndex) {
                            markTvEpisodeFinished(previousIndex)
                        }
                        currentIndex = exo.currentMediaItemIndex
                        if (isTvDevice && previousIndex != currentIndex) resetAutoNextState()
                        if (recoveryPoint?.matches(currentUrl(), currentIndex) != true) {
                            recoveryPoint = null
                            awaitingNetwork = false
                            tvRecoveryStart = -1L
                        }
                        if (lastSafeUrl != currentUrl()) {
                            lastSafeUrl = currentUrl(); lastSafePosition = 0L
                            readySeen = false
                        }
                        updateBackgroundSnapshot()
                        currentVideoWidth = 0
                        currentVideoHeight = 0
                                        hasError = false
                        // 换集之后重新给这一集一次「原地重试」的机会
                        autoRetried = false
                        baseText = labelFor(currentIndex)
                        // 每集字幕是分开存的，换集时把「当前挂的是哪份」同步过来，
                        // 不然菜单里还显示着上一集的字幕名
                        loadSubtitleForCurrent()
                        if (!hasError) {
                            titleText.text = baseText
                            titleText.setTextColor(android.graphics.Color.parseColor("#cbd5e1"))
                        }
                        // 换集的缓冲提示交给 onPlaybackStateChanged 的延迟逻辑：
                        // 秒开的集数不该闪一下「缓冲中…」，真卡住了自然会显示
                        bufferingText.visibility = View.GONE
                        speedText.visibility = View.GONE
                        updateChrome()
                        if (urls.size > 1 && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                            rememberCurrentPlaybackSource()
                            toast("自动播放：第 ${currentIndex + 1} 集")
                        }
                        // 每一集（含起播、自动连播、手动切集）都过一遍片头跳过。
                        // 延迟给 setMediaItems 的起播位置落地，否则刚 seek 到续播点就被误判成"在片头"
                        pendingIntroIndex = if (skipIntroOnTransitionTo == currentUrl()) null else currentIndex
                        skipIntroOnTransitionTo = null
                        if (exo.playbackState == Player.STATE_READY) handler.post { applyAutoIntroSkipWhenReady() }
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (isTvDevice && sourceSwitchJob == null) TvVodDiagnostics.buffering(tvDiagnosticToken, playbackState == Player.STATE_BUFFERING)
                        handler.removeCallbacks(longBufferActions)
                        if (playbackState == Player.STATE_READY) {
                            readySeen = true
                            stalledSourceUrl = null
                            hidePlaybackErrorActions()
                            handler.post { applyAutoIntroSkipWhenReady() }
                        } else if (playbackState == Player.STATE_BUFFERING && exo.playWhenReady) {
                            if (readySeen) autoBufferPolicy?.stalled(SystemClock.elapsedRealtime())
                            handler.postDelayed(longBufferActions, 15_000L)
                        }
                        val buffering = playbackState == Player.STATE_BUFFERING
                        // 中央「缓冲中…」延迟 700ms 才出现：HLS 换分片经常卡几百毫秒，
                        // 每次都弹大字会闪个不停；短暂卡顿用户根本无感，长卡才需要解释。
                        handler.removeCallbacks(showBufferingUi)
                        if (buffering) {
                            handler.postDelayed(showBufferingUi, BUFFERING_UI_DELAY_MS)
                        } else {
                            bufferingText.visibility = View.GONE
                            speedText.visibility = View.GONE
                        }
                        handler.removeCallbacks(speedTick)
                        if (buffering) {
                            handler.removeCallbacks(hideAfterBuffering)
                        } else if (playbackState == Player.STATE_READY && player?.playWhenReady == true) {
                            handler.removeCallbacks(hideAfterBuffering)
                            handler.postDelayed(hideAfterBuffering, 3_000L)
                        }
                        if (playbackState == Player.STATE_ENDED && sourceSwitchJob == null) {
                            if (isTvDevice && currentIndex == exo.currentMediaItemIndex) markTvEpisodeFinished(currentIndex)
                            rememberCurrentPlaybackSource()
                            prefs.clearProgress(currentUrl())
                            // 跨源那份也要清，否则换源重看会从片尾开始
                            prefs.clearEpisodeProgress(skipKey(), currentIndex)
                            if (isTvDevice) {
                                val item = tvCurrentItem()
                                handler.post { requestTvNext(item) }
                            }
                        }
                        updateChrome()
                    }

                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                        if (isTvDevice && !playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                            if (sourceSwitchJob == null && currentIndex == exo.currentMediaItemIndex) markTvEpisodeFinished(currentIndex)
                            val item = tvCurrentItem()
                            handler.post { requestTvNext(item) }
                        }
                    }

                    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                        if (isTvDevice && reason == Player.DISCONTINUITY_REASON_SEEK && tvCompletedItem == tvCurrentItem() &&
                            exo.duration > 0L && newPosition.positionMs < exo.duration - 1000L) {
                            tvCompletedItem = null
                            hideNextHint()
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        updatePlayPauseIcon()
                        updateChrome()
                        if (!isPlaying) {
                            showProgress()
                        } else if (player?.playbackState == Player.STATE_READY) {
                            handler.removeCallbacks(hideAfterBuffering)
                            handler.postDelayed(hideAfterBuffering, 3_000L)
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (sourceSwitchJob != null) return
                        val decodeFail = error.errorCodeName.contains("DECODER", true) ||
                            error.errorCodeName.contains("DECODING", true)
                        // 硬解挂了先别急着让用户换源：同一个片源换软解往往就能放。
                        // 只把「这部剧」标成软解（不写全局 decodeMode，否则所有片源都会变卡），
                        // 记下当前位置后重启播放页，起来能接着放；标记生效后不会再进这个分支。
                        if (decodeFail && prefs.decodeMode != 1 && !prefs.softDecodeFor(skipKey())) {
                            prefs.setSoftDecodeFor(skipKey(), true)
                            // 出错时播放器已经是 IDLE，persistProgress 会自己早退，
                            // 这里直接写当前位置，重启后能接着放而不是从头上开始
                            val pos = player?.currentPosition ?: 0L
                            if (pos > 3_000L) prefs.saveProgress(currentUrl(), pos)
                            toast("硬解失败，本剧已改用软解，正在重试…")
                            handler.postDelayed({ if (sourceSwitchJob == null && exo.playerError != null) recreate() }, 300)
                            return
                        }
                        // 非解码类错误多半是分片超时/源站抖动，换源成本比原地重试高得多：
                        // 先原地重试一次，再显示重试和换源操作。
                        if (!decodeFail) {
                            captureRecoveryPoint(exo)
                            if (!hasActiveNetwork(this@PlayerActivity)) {
                                awaitingNetwork = true
                                hasError = true
                                showPlaybackErrorActions("网络中断 · 恢复后从原进度续播")
                                return
                            }
                            if (!autoRetried) {
                                autoRetried = true
                                toast("播放中断，正在重试…")
                                baseText = "网络抖动，正在重试…"
                                titleText.text = baseText
                                handler.postDelayed(retryPlayback, 1_000L)
                                return
                            }
                            hasError = true
                            if (hasActiveNetwork(this@PlayerActivity)) prefs.recordPlaybackSourceFailure(seasonKey(), sourceUrl)
                            showPlaybackErrorActions(if (hasActiveNetwork(this@PlayerActivity)) "当前来源暂时不可用，请重试或换源" else "网络未连接，请检查网络后重试")
                            return
                        }
                        val msg = if (decodeFail) {
                            "解码失败：这个片源可能是 H.265 / 不支持的编码 · 点击底部换源"
                        } else {
                            "播放失败：${error.errorCodeName} · 点击底部换源"
                        }
                        hasError = true
                        baseText = msg
                        titleText.text = msg
                        titleText.setTextColor(android.graphics.Color.parseColor("#fca5a5"))
                        handler.removeCallbacks(showBufferingUi)
                        bufferingText.visibility = View.GONE
                        speedText.visibility = View.GONE
                        updateChrome()
                        showPlaybackErrorActions(if (decodeFail) "解码失败，请尝试其他来源" else "播放失败，请重试或换源")
                    }

                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        currentVideoWidth = videoSize.width
                        currentVideoHeight = videoSize.height
                        applyOrientationForVideo(videoSize.width, videoSize.height)
                                    }

                    override fun onTracksChanged(tracks: Tracks) {
                        if (isTvDevice && sourceSwitchJob == null) applyTvSubtitleChoice(exo, tracks)
                    }
                }).also { activityPlayerListener = it })

                ChildrenQuota.attach(this, exo, isChildPlayback(), seriesTitle.ifEmpty { singleLabel })
                if (adoptedPlayer == null) {
                    val items = buildMediaItems()
                    val resume = resumePositionOf(currentUrl(), currentIndex)
                    val threshold = prefs.resumeThresholdSeconds * 1000L
                    exo.setMediaItems(items, currentIndex, if (resume > threshold) resume else 0L)
                    exo.prepare()
                    if (resume > threshold) toast("从上次位置继续（${formatTime(resume)}）")
                    exo.playWhenReady = ChildrenQuota.canPlay(this, exo)
                }
            }
        BackgroundPlayback.timerPlayer = player
        if (prefs.backgroundPlay) startBackgroundService()

        updateSpeedAction()
        if (kotlin.math.abs(configuredSpeed() - 1f) > 0.01f) {
            toast("当前倍速 ${speedLabel(configuredSpeed())}（在上键菜单里可改回 X1.00）")
        }
        handler.postDelayed(saveTick, SAVE_INTERVAL_MS)
        updatePlayPauseIcon()
        updateChrome()
        // 只有一个播放地址时（从历史 / 单集直链进来），起播 4 秒后静默回查整季。
        // 不回查的话 urls 永远只有一条，片尾跳过会把「第 1033 集」当成最后一集而不跳。
        // 放 4 秒是为了避开起播那几秒的解码/缓冲高峰。
        metadataWarmAt = SystemClock.elapsedRealtime() + 4_000L
        // 起播后 3 秒把控制条收起来（暂停时不收）：进页面时能看到按钮在哪，之后只剩画面
        handler.postDelayed(hideUi, 3_000)
    }

    /* ------------------------------------------------------------ 显示逻辑 */

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /**
     * 播放页安全区：横屏时挖孔/机身圆角会压住进度条两端。
     *
     * 只给覆盖层（片名、控制条）加内边距，画面本身继续铺满 —— 视频被缩进一圈
     * 反而更难看。沉浸式下系统栏是隐藏的，所以这里只处理 displayCutout。
     */
    private fun applyPlayerSafeArea(root: View) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.P) return
        root.setOnApplyWindowInsetsListener { _, insets ->
            val cut = insets.displayCutout
            val left = cut?.safeInsetLeft ?: 0
            val right = cut?.safeInsetRight ?: 0
            val bottom = cut?.safeInsetBottom ?: 0
            if (::bottomChrome.isInitialized) bottomChrome.setPadding(left, 0, right, bottom)
            if (::titleText.isInitialized) {
                if (isTvDevice) titleText.setPadding(dp(48) + left, dp(20), dp(48) + right, dp(22))
                else titleText.setPadding(48 + left, 28, 48 + right, 0)
            }
            insets
        }
        root.requestApplyInsets()
    }

    /**
     * 竖屏片源自动切竖屏。
     *
     * manifest 里默认 landscape（绝大多数剧集是横屏），但竖屏短剧/短视频在横屏下
     * 两侧会留出一条画面、其余全是黑边。按宽高比判断后切到对应方向，用户不用手动转。
     */
    private fun applyOrientationForVideo(w: Int, h: Int) {
        if (orientationLocked) return
        if (w <= 0 || h <= 0) return
        val target = if (h > w * 1.08f) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        if (requestedOrientation != target) {
            runCatching { requestedOrientation = target }
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    /* ------------------------------------------------------ 片尾自动连播提示 */

    /** 片尾多少毫秒开始浮出倒计时。3 秒太短（数字只跳两下），6 秒留得住反应时间 */
    private val nextHintWindowMs = 6_000L

    private fun updateNextHint() {
        if (isTvDevice) {
            updateTvNextCountdown()
            return
        }
        if (locked) {
            hideNextHint()
            return
        }
        val p = player
        val canNext = prefs.autoNext && urls.size > 1 && currentIndex + 1 in urls.indices
        if (p == null || !canNext || p.playbackState != Player.STATE_READY || !p.isPlaying) {
            hideNextHint()
            return
        }
        if (nextCancelledFor == currentIndex) {
            hideNextHint()
            return
        }
        val duration = p.duration
        if (duration <= 0) {
            hideNextHint()
            return
        }
        val remain = duration - p.currentPosition
        if (remain < 0 || remain > nextHintWindowMs) {
            hideNextHint()
            return
        }
        val secs = ((remain + 999) / 1000).toInt().coerceAtLeast(1)
        showNextHint("${secs} 秒后播放第 ${currentIndex + 2} 集 · 返回取消 · 下键选集")
    }

    private fun showNextHint(text: String) {
        if (!::rootBox.isInitialized) return
        val tv = nextHint ?: TextView(this).apply {
            setTextColor(android.graphics.Color.WHITE)
            setTextSize(15f)
            setPadding(dp(20), dp(10), dp(20), dp(10))
            background = GradientDrawable().apply {
                setColor(0xD910141C.toInt())
                cornerRadius = dp(20).toFloat()
            }
            rootBox.addView(
                this,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
                ).apply { bottomMargin = dp(120) },
            )
        }.also { nextHint = it }
        tv.text = text
        tv.visibility = View.VISIBLE
    }

    private fun hideNextHint() {
        nextHint?.visibility = View.GONE
        if (isTvDevice) {
            tvNextCountdown.clear()
            val hadFocus = tvNextPanel?.hasFocus() == true
            tvNextPanel?.visibility = View.GONE
            if (hadFocus && !locked && ::playerView.isInitialized) playerView.requestFocus()
        }
    }

    private fun tvCurrentItem() = TvNextItem(currentUrl(), currentIndex)

    private fun tvBoundaries() {
        if (!isTvDevice) return
        player?.pauseAtEndOfMediaItems = (tvForeground && !locked) || !prefs.autoNext ||
            nextCancelledFor == currentIndex || stopAtEpisodeEnd
    }

    /** Called only from Media3's natural item-end event, never from a near-end polling estimate. */
    private fun requestTvNext(item: TvNextItem) {
        val p = player ?: return
        if (!isTvDevice || !tvForeground || isFinishing || isDestroyed || item != tvCurrentItem() ||
            p.currentMediaItemIndex != currentIndex || sourceSwitchJob != null || tvCompletedItem == item) return
        if (p.playWhenReady && p.playbackState != Player.STATE_ENDED) return
        tvCompletedItem = item
        prefs.clearProgress(item.url)
        prefs.clearEpisodeProgress(workProgressSeries(skipKey(), workYear), savedEpisodeIndex(currentIndex))
        if (stopAtEpisodeEnd) {
            stopAtEpisodeEnd = false
            nextCancelledFor = currentIndex
            p.pause()
            toast("本集播完，已按定时关闭暂停")
            showProgress()
            return
        }
        if (!prefs.autoNext || locked || nextCancelledFor == currentIndex || currentIndex + 1 !in urls.indices ||
            quotaDialogShown || !ChildrenQuota.canPlay(this, p) || (sleepUntil > 0 && SystemClock.elapsedRealtime() >= sleepUntil)) return
        p.pause()
        if (tvNextCountdown.request(item)) updateTvNextCountdown()
    }

    private fun updateTvNextCountdown() {
        val item = tvNextCountdown.item ?: return
        val p = player ?: run { hideNextHint(); return }
        val now = SystemClock.elapsedRealtime()
        if (!tvForeground || isFinishing || locked || hasError || sourceSwitchJob != null || item != tvCurrentItem() ||
            p.currentMediaItemIndex != item.index || nextCancelledFor == currentIndex || !prefs.autoNext || p.playWhenReady ||
            currentIndex + 1 !in urls.indices || stopAtEpisodeEnd || quotaDialogShown || !ChildrenQuota.canPlay(this, p) ||
            (sleepUntil > 0 && now >= sleepUntil)) {
            hideNextHint()
            return
        }
        // A modal adjustment dialog cannot steal the user's countdown; restart the visible countdown after return.
        if (!hasWindowFocus()) {
            tvNextCountdown.defer()
            tvNextPanel?.visibility = View.GONE
            return
        }
        val seconds = tvNextCountdown.secondsRemaining(now)
        if (seconds == 0) {
            playTvNextNow()
            return
        }
        showTvNextPanel(seconds)
    }

    private fun showTvNextPanel(seconds: Int) {
        if (!::rootBox.isInitialized) return
        val panel = tvNextPanel ?: LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(12))
            background = GradientDrawable().apply {
                setColor(0xED172924.toInt()); cornerRadius = dp(18).toFloat(); setStroke(dp(1), 0x807AB4A4.toInt())
            }
            tvNextLabel = TextView(this@PlayerActivity).apply {
                setTextSize(19f); setTextColor(Color.WHITE)
                setPadding(dp(5), dp(2), dp(5), dp(8))
            }
            addView(tvNextLabel)
            val row = LinearLayout(this@PlayerActivity).apply { gravity = Gravity.END }
            tvNextPlay = actionButton("立即播放") { playTvNextNow() }.also { row.addView(it) }
            tvNextCancel = actionButton("取消连播") { cancelAutoNext() }.also { row.addView(it) }
            addView(row, LinearLayout.LayoutParams(-1, -2))
            rootBox.addView(this, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                bottomMargin = dp(102); rightMargin = dp(48)
            })
            visibility = View.GONE
        }.also { tvNextPanel = it }
        val nextEpisode = savedEpisodeIndex(currentIndex + 1) + 1
        val text = "本集已播完 · 第 ${nextEpisode.takeIf { it > 0 } ?: currentIndex + 2} 集将在 ${seconds} 秒后播放"
        if (tvNextLabel?.text?.toString() != text) tvNextLabel?.text = text
        if (panel.visibility != View.VISIBLE) {
            if (isActionBarVisible()) closeActionBar()
            panel.visibility = View.VISIBLE
            tvNextPlay?.requestFocus()
        }
    }

    private fun playTvNextNow() {
        val p = player ?: return
        val item = tvCurrentItem()
        val now = SystemClock.elapsedRealtime()
        if (tvNextCountdown.item != item || !tvForeground || !hasWindowFocus() || locked || hasError || p.playWhenReady ||
            p.currentMediaItemIndex != currentIndex || sourceSwitchJob != null || !prefs.autoNext ||
            nextCancelledFor == currentIndex || currentIndex + 1 !in urls.indices || stopAtEpisodeEnd ||
            quotaDialogShown || !ChildrenQuota.canPlay(this, p) || (sleepUntil > 0 && now >= sleepUntil)) {
            hideNextHint()
            return
        }
        if (!tvNextCountdown.take(item)) return
        hideNextHint()
        rememberCurrentPlaybackSource()
        switchEpisode(item.index + 1)
    }

    /**
     * 取消这一集的自动连播：让播放器在本集播完时停下（pauseAtEndOfMediaItems）。
     * 只对当前这一集生效 —— 手动切到下一集后自动恢复连播，不会「取消一次，永久关闭」。
     */
    private fun cancelAutoNext() {
        nextCancelledFor = currentIndex
        player?.pauseAtEndOfMediaItems = true
        hideNextHint()
        toast(if (isTvDevice && tvCompletedItem == tvCurrentItem()) "已取消连播，本集已结束" else "已取消自动播放，本集播完会停下")
    }

    /** 换集/重播时重置：连播能力跟着当集状态走 */
    private fun resetAutoNextState() {
        nextCancelledFor = -1
        if (isTvDevice) {
            tvCompletedItem = null
            tvBoundaries()
        } else player?.pauseAtEndOfMediaItems = !prefs.autoNext
        hideNextHint()
    }

    /* ------------------------------------------------------ 片头 / 片尾跳过 */

    /**
     * 跳过标记挂在「剧名」上：同一部剧的每一集共用一组秒数。
     * 单集视频（直播、电影）没有剧名时退化成 label，但那种场景本来也不需要跳片头。
     */
    private fun skipKey(): String {
        val key = seriesTitle.trim().ifEmpty { seriesName.trim().ifEmpty { singleLabel.trim() } }
        return key
    }

    private fun seasonKey(): String {
        val title = skipKey()
        seasonTitleCache?.takeIf { it.first == title }?.let { return it.second }
        return skipMarksSeasonKey(title).also { seasonTitleCache = title to it }
    }

    private fun activeSkipMarks(): SkipMarks {
        val key = seasonKey()
        skipMarksCache?.takeIf { it.first == key }?.let { return it.second }
        return prefs.skipMarks(key, skipKey()).also { skipMarksCache = key to it }
    }

    private fun saveActiveSkipMarks(key: String, marks: SkipMarks) {
        prefs.saveSkipMarks(key, marks)
        skipMarksCache = key to marks
        updateSkipButtons()
    }

    private fun rememberCurrentPlaybackSource() {
        prefs.rememberPlaybackSource(seasonKey(), sourceUrl)
    }

    /**
     * 续播位置：先按播放地址找，找不到再按「剧名 + 集号」兜底。
     *
     * 采集站换源就是换 URL，只按地址记的话换完源同一集又要从头拖 ——
     * 而换源恰恰是因为原源卡了，这个场景很常见。
     */
    private fun resumePositionOf(url: String, index: Int): Long {
        if (!prefs.resumeEnabled) return 0L
        val byUrl = prefs.progressOf(url)
        if (byUrl > 0L) return byUrl
        return prefs.episodeProgressOf(workProgressSeries(skipKey(), workYear), savedEpisodeIndex(index))
    }

    private fun savedEpisodeIndex(index: Int): Int = playbackEpisodeIndex(
        index, episodeNumbers.getOrElse(index) { 0 }, historyOnly,
        intent.getIntExtra(EXTRA_HISTORY_EPISODE_INDEX, -1), singleLabel,
    )

    /**
     * 起播 / 切集后自动跳片头。
     *
     * 只在「当前位置还在片头区间内」时才跳 —— 续播点已经在 20 分钟时不能被拽回片头。
     * 播放器就绪后执行，确保续播定位和本集时长已经可用。
     */
    private fun applyAutoIntroSkipWhenReady() {
        if (sourceSwitchJob != null) return
        val p = player ?: return
        if (p.playbackState != Player.STATE_READY || pendingIntroIndex != p.currentMediaItemIndex) return
        pendingIntroIndex = null
        applyAutoIntroSkip()
        if (startAfterIntroIndex == p.currentMediaItemIndex) {
            startAfterIntroIndex = null
            p.play()
        }
    }

    private fun applyAutoIntroSkip() {
        if (!prefs.skipIntroEnabled) return
        val p = player ?: return
        if (p.currentMediaItemIndex != currentIndex) return
        val mark = activeSkipMarks().intro ?: return
        val end = safeIntroEnd(mark, p.duration) ?: return
        val pos = p.currentPosition
        if (pos >= end) return
        p.seekTo(currentIndex, end)
        toast("已跳过片头（${formatTime(end)} 处开始）")
    }

    /**
     * 到达片尾开始点时直接切下一集。
     *
     * 放在 400ms 的 nextTick 里跑，而不是等 STATE_ENDED：片尾曲通常有几十秒，
     * 「自动跳片尾」使用本剧的标记。「自动连播」控制本集自然播完后的行为。
     */
    private fun checkOutroSkip() {
        if (!prefs.skipOutroEnabled || nextCancelledFor == currentIndex || stopAtEpisodeEnd) return
        if (currentUrl() == skipOutroForUrl) return
        val p = player ?: return
        if (p.playbackState != Player.STATE_READY || !p.isPlaying) return
        val mark = activeSkipMarks().outro ?: return
        val start = safeOutroStart(mark, p.duration) ?: return
        if (p.currentPosition < start) return
        if (currentIndex + 1 !in urls.indices) {
            // 列表只有一条时，很可能只是「还没回查到整季」，并不真的是最后一集。
            // 这里再补一次静默回查：拿到了列表，下一帧就会正常跳片尾。
            silentResolveEpisodes(urgent = true)
            return
        }
        val next = currentIndex + 1
        rememberCurrentPlaybackSource()
        switchEpisode(next, fromOutro = true)
        toast("已跳过片尾，播放第 ${next + 1} 集")
    }

    private fun markIntroHere() {
        val p = player ?: return
        val key = seasonKey()
        val pos = p.currentPosition
        if (key.isEmpty() || pos <= 0L) {
            toast("播放到片头结束处，再点片头")
            return
        }
        val previous = activeSkipMarks()
        captureSkipUndo(key, previous, p, isIntro = true)
        saveActiveSkipMarks(key, previous.copy(intro = SkipPoint(pos, p.duration.coerceAtLeast(0L))))
        prefs.skipIntroEnabled = true
        toast("已记片头 ${formatTime(pos)}，本剧后续集数自动跳过")
    }

    private fun markOutroHere() {
        val p = player ?: return
        val key = seasonKey()
        val pos = p.currentPosition
        val recorded = key.isNotEmpty() && pos > 0L && (p.duration <= 0 || pos < p.duration)
        val undo = if (recorded) {
            val previous = activeSkipMarks()
            captureSkipUndo(key, previous, p, isIntro = false, manualOutro = true).also {
                saveActiveSkipMarks(key, previous.copy(outro = SkipPoint(pos, p.duration.coerceAtLeast(0L))))
            }
        } else null
        if (undo != null) {
            prefs.skipOutroEnabled = true
        }
        val originalUrl = currentUrl()
        fun playNext() {
            if (isFinishing || isDestroyed || currentUrl() != originalUrl) return
            if (undo != null && skipUndo !== undo) return
            if (currentIndex + 1 in urls.indices) {
                undo?.advanced = true
                rememberCurrentPlaybackSource()
                switchEpisode(currentIndex + 1, fromOutro = true)
                if (recorded) toast("已记片尾 ${formatTime(pos)}，后续集数自动跳过片尾")
            } else {
                toast(if (recorded) "已记录片尾，当前没有下一集" else "当前没有下一集")
            }
        }
        if (currentIndex + 1 in urls.indices) {
            playNext()
        } else if (urls.size <= 1) {
            toast("正在查找下一集…")
            resolveEpisodes(onDone = { playNext() }, silent = true)
        } else {
            toast(if (recorded) "已记录片尾，当前没有下一集" else "当前没有下一集")
        }
    }

    private fun updateSkipButtons() {
        val marks = activeSkipMarks()
        val introColor = if (marks.intro != null) 0xFFB7E981.toInt() else 0xFFE5E7EB.toInt()
        val outroColor = if (marks.outro != null) 0xFFB7E981.toInt() else 0xFFE5E7EB.toInt()
        introButtons.forEach { it.setTextColor(introColor) }
        outroButtons.forEach { it.setTextColor(outroColor) }
    }

    private val hideTouchUndo = Runnable { touchUndoSkipButton?.visibility = View.GONE }

    private fun captureSkipUndo(
        key: String, previous: SkipMarks, p: ExoPlayer, isIntro: Boolean, manualOutro: Boolean = false,
    ): SkipUndo =
        SkipUndo(key, previous, isIntro, if (isIntro) prefs.skipIntroEnabled else prefs.skipOutroEnabled, manualOutro,
            currentUrl(), p.currentPosition, p.playWhenReady).also {
            skipUndo = it
            undoSkipButton?.visibility = View.VISIBLE
            touchUndoSkipButton?.visibility = View.VISIBLE
            handler.removeCallbacks(hideTouchUndo)
            handler.postDelayed(hideTouchUndo, 8_000L)
        }

    private fun clearSkipUndo() {
        skipUndo = null
        undoSkipButton?.visibility = View.GONE
        touchUndoSkipButton?.visibility = View.GONE
    }

    private fun undoSkipMark() {
        val undo = skipUndo ?: return
        val p = player ?: return
        if (sourceSwitchJob != null || undo.key != seasonKey()) return
        clearSkipUndo()
        saveActiveSkipMarks(undo.key, undo.previous)
        if (undo.isIntro) prefs.skipIntroEnabled = undo.wasEnabled
        else prefs.skipOutroEnabled = undo.wasEnabled
        if (undo.manualOutro) skipOutroForUrl = undo.url
        if (undo.advanced) {
            val index = urls.indexOf(undo.url)
            if (index >= 0) {
                persistProgress()
                if (p.currentMediaItemIndex != index) skipIntroOnTransitionTo = undo.url
                pendingIntroIndex = null
                startAfterIntroIndex = null
                resetAutoNextState()
                p.seekTo(index, undo.position)
                if (p.playbackState == Player.STATE_IDLE) p.prepare()
                p.playWhenReady = undo.wasPlaying && !quotaDialogShown
                showProgress()
            }
        }
        toast("已恢复之前的标记")
    }

    private fun adjustSkipPoint(isIntro: Boolean) {
        val p = player ?: return
        val key = seasonKey()
        val marks = activeSkipMarks()
        val original = (if (isIntro) marks.intro else marks.outro) ?: return
        var value = original
        val time = hintLine(formatTime(value.position))
        val actions = LinearLayout(this)
        for (seconds in listOf(-5, -1, 1, 5)) {
            val label = if (seconds > 0) "+$seconds 秒" else "$seconds 秒"
            actions.addView(skipAction(label) {
                value = value.adjusted(seconds * 1000L)
                time.text = formatTime(value.position)
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(time)
            addView(actions)
        }
        playerDialogBuilder()
            .setTitle(if (isIntro) "微调片头结束" else "微调片尾开始")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                if (value != original && key == seasonKey()) {
                    captureSkipUndo(key, marks, p, isIntro)
                    saveActiveSkipMarks(key, if (isIntro) marks.copy(intro = value) else marks.copy(outro = value))
                }
            }
            .show().also(::styleTvPlayerDialog)
    }

    /**
     * 「跳过」面板：把当前位置记成片头结束 / 片尾开始，或清除记录。
     *
     * 为什么不做"自动识别片头"：采集站给的 m3u8 没有章节信息，靠黑帧/音量检测在
     * 这种转码过一遍的源上误判率很高，用户会碰到"每集都被跳掉前 3 分钟"。
     * 标一次、整部剧复用，是所有国产 TV 端 App 的通行做法，也最可控。
     */
    private fun showSkipMarks() {
        val key = skipKey()
        if (key.isEmpty()) {
            toast("这个视频没有剧名，无法按剧记录片头片尾")
            return
        }
        val p = player
        val pos = p?.currentPosition ?: 0L
        val duration = p?.duration ?: 0L
        val marks = activeSkipMarks()
        val intro = marks.intro?.position ?: 0L
        val outro = marks.outro?.position ?: 0L

        lateinit var dlg: AlertDialog
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        box.addView(TextView(this).apply {
            text = "《$key》\n当前位置 ${formatTime(pos)}" +
                if (duration > 0) " / ${formatTime(duration)}" else ""
            setTextColor(0xFF94A3B8.toInt())
            setTextSize(13f)
            setPadding(0, 0, 0, dp(10))
        })
        box.addView(hintLine("片头结束：" + if (intro > 0) formatTime(intro) else "未设置"))
        box.addView(skipAction("记当前位置为片头结束") {
            dlg.dismiss()
            markIntroHere()
        })
        if (intro > 0) {
            box.addView(skipAction("微调片头") { dlg.dismiss(); adjustSkipPoint(isIntro = true) })
            box.addView(skipAction("试跳片头（跳到 ${formatTime(intro)}）") {
                player?.seekTo(currentIndex, intro)
                dlg.dismiss()
            })
        }
        box.addView(hintLine("片尾开始：" + if (outro > 0) formatTime(outro) else "未设置"))
        box.addView(skipAction("记片尾开始并播放下一集") {
            dlg.dismiss()
            markOutroHere()
        })
        if (outro > 0) box.addView(skipAction("微调片尾") { dlg.dismiss(); adjustSkipPoint(isIntro = false) })
        if (skipUndo != null) box.addView(skipAction("撤销最近一次标记") { dlg.dismiss(); undoSkipMark() })
        box.addView(skipAction(
            "自动跳片头：" + (if (prefs.skipIntroEnabled) "开" else "关"),
        ) {
            prefs.skipIntroEnabled = !prefs.skipIntroEnabled
            toast(if (prefs.skipIntroEnabled) "自动跳片头已开启" else "自动跳片头已关闭")
        })
        box.addView(skipAction(
            "自动跳片尾：" + (if (prefs.skipOutroEnabled) "开" else "关"),
        ) {
            prefs.skipOutroEnabled = !prefs.skipOutroEnabled
            toast(if (prefs.skipOutroEnabled) "自动跳片尾已开启" else "自动跳片尾已关闭")
        })
        if (intro > 0 || outro > 0) {
            box.addView(skipAction("清除本剧的片头片尾记录") {
                clearSkipUndo()
                saveActiveSkipMarks(seasonKey(), SkipMarks())
                toast("已清除")
            })
        }
        dlg = playerDialogBuilder()
            .setTitle("片头 / 片尾")
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("关闭", null)
            .create()
        dlg.show()
        styleTvPlayerDialog(dlg)
    }

    private fun hintLine(text: String): TextView = TextView(this).apply {
        setText(text)
        setTextColor(0xFFE5E7EB.toInt())
        setTextSize(14f)
        setPadding(0, dp(8), 0, dp(2))
    }

    private fun skipAction(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        setText(label)
        setTextColor(0xFFD9F5A9.toInt())
        setTextSize(15f)
        setPadding(dp(10), dp(12), dp(10), dp(12))
        isFocusable = true
        isFocusableInTouchMode = true
        setOnClickListener { onClick() }
        background = GradientDrawable().apply {
            setColor(0xFF141A26.toInt())
            cornerRadius = dp(8).toFloat()
            setStroke(dp(1), 0xFF2A3648.toInt())
        }
    }

    /** 片名可见性：出错 / 暂停 / 控制条或操作栏显示中 */
    private fun updateChrome() {
        // 中央播放按钮跟着「是否暂停」走，所以放在最前面：锁定 / 出错时它自己会收掉
        updateCenterPlay()
        if (!::titleText.isInitialized) return
        if (locked) {
            // 锁屏期间任何操作层都不许自己冒出来
            touchUndoSkipButton?.visibility = View.GONE
            titleText.visibility = View.GONE
            backButton?.visibility = View.GONE
            topCastButton?.visibility = View.GONE
            return
        }
        val p = player
        val paused = p != null && !p.playWhenReady && p.playbackState != Player.STATE_IDLE
        val chromeVisible = (::progressRow.isInitialized && progressRow.visibility == View.VISIBLE) ||
            isActionBarVisible()
        val visible = if (hasError || paused || chromeVisible) View.VISIBLE else View.GONE
        titleText.visibility = visible
        if (isTvDevice && isActionBarVisible()) refreshTvMenuInfo()
        backButton?.visibility = visible
        topCastButton?.visibility = visible
    }

    /**
     * 中央播放按钮只在「暂停」时出现：播放中、缓冲中、锁屏、出错都不显示。
     * 播完停在最后一帧也算暂停（pauseAtEndOfMediaItems），这时同样给一个播放键。
     */
    private fun updateCenterPlay() {
        val icon = centerPlay ?: return
        // 画中画小窗里不要这个大播放键，挡住画面
        if (inPipMode()) {
            icon.visibility = View.GONE
            return
        }
        val p = player
        val paused = p != null && !p.playWhenReady && p.playbackState != Player.STATE_IDLE
        icon.visibility = if (paused && !locked && !hasError) View.VISIBLE else View.GONE
    }

    private fun updateProgress() {
        val p = player ?: return
        // 手指正在拖进度条：这段谁也别碰进度和时间，交给 OnTouchListener
        if (seekingBar) return
        val dur = p.duration
        // seek 刚发出、还没落地时用 pendingSeek，避免进度条先回跳再跳到目标位置
        val pos = if (pendingSeek >= 0) pendingSeek else p.currentPosition
        if (dur > 0) {
            seekBar.progress = (pos * 1000 / dur).toInt().coerceIn(0, 1000)
            // 缓冲区间由 MarkedSeekBar 自绘，secondaryProgress 提供其终点
            seekBar.secondaryProgress = (p.bufferedPosition * 1000 / dur).toInt().coerceIn(0, 1000)
            elapsedText.text = formatTime(pos)
            timeText.text = formatTime(dur)
        } else {
            seekBar.progress = 0
            seekBar.secondaryProgress = 0
            elapsedText.text = formatTime(pos)
            timeText.text = "--:--"
        }
        updatePlayPauseIcon()
    }

    /** 显示当前实际画质；只有片源提供的轨道才会出现在选择菜单。 */
    private fun currentQualityLabel(): String {
        val format = selectedVideoFormat()
        val width = currentVideoWidth.takeIf { it > 0 } ?: format?.width ?: -1
        val height = currentVideoHeight.takeIf { it > 0 } ?: format?.height ?: -1
        val actual = if (width > 0 && height > 0) qualityLabel(width, height) else "未知"
        return if (selectedQualityLabel == null) "自动 · $actual" else if (actual == "未知") selectedQualityLabel!! else actual
    }

    /** 当前实际输出尺寸优先匹配到已选视频轨道。 */
    private fun selectedVideoFormat(): Format? {
        val p = player ?: return null
        val tracks = p.currentTracks.groups
            .filter { it.type == C.TRACK_TYPE_VIDEO }
            .flatMap { group ->
                (0 until group.length).filter { group.isTrackSupported(it) }
                    .map { index -> Triple(group, index, group.getTrackFormat(index)) }
            }
        val selected = tracks.filter { (group, index, _) -> group.isTrackSelected(index) }
        if (currentVideoWidth > 0 && currentVideoHeight > 0) {
            val actual = (selected.ifEmpty { tracks }).firstOrNull { (_, _, f) ->
                (f.width == currentVideoWidth && f.height == currentVideoHeight) ||
                    (f.width == currentVideoHeight && f.height == currentVideoWidth)
            }
            if (actual != null) return actual.third
        }
        return selected.maxByOrNull { (_, _, f) -> f.width.toLong() * f.height }
            ?.third
            ?: tracks.maxByOrNull { (_, _, f) -> f.width.toLong() * f.height }?.third
    }

    private fun qualityLabel(width: Int, height: Int): String {
        val resolution = minOf(width, height)
        return when {
            resolution >= 2160 -> "4K"
            resolution >= 1440 -> "2K"
            resolution >= 1080 -> "1080P"
            resolution >= 720 -> "720P"
            resolution >= 480 -> "480P"
            resolution >= 360 -> "360P"
            else -> "${resolution}P"
        }
    }

    private fun qualityOptions(p: ExoPlayer): List<VideoQualityOption> {
        val formats = p.currentTracks.groups
            .filter { it.type == C.TRACK_TYPE_VIDEO }
            .flatMap { group ->
                (0 until group.length).filter { group.isTrackSupported(it) }
                    .map { group.getTrackFormat(it) }
            }
            .filter { it.width > 0 && it.height > 0 }
            .sortedWith(
                compareByDescending<Format> { minOf(it.width, it.height) }
                    .thenByDescending { it.width.toLong() * it.height },
            )
            .distinctBy { qualityLabel(it.width, it.height) }
        return formats.map { format ->
            VideoQualityOption(qualityLabel(format.width, format.height), format)
        }
    }

    private fun applyQualitySelection(p: ExoPlayer, options: List<VideoQualityOption>, which: Int) {
        val parameters = p.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO)
        if (which == 0) {
            parameters.clearVideoSizeConstraints()
            selectedQualityLabel = null
        } else {
            val option = options[which - 1]
            parameters.setMaxVideoSize(option.format.width, option.format.height)
            selectedQualityLabel = option.label
        }
        p.trackSelectionParameters = parameters.build()
    }

    private fun showQualityMenu() {
        if (isTvDevice) { showTvQuickPanel("quality"); return }
        val p = player ?: return
        val options = qualityOptions(p)
        val labels = listOf("自动（自适应）") + options.map { it.label }
        val checked = if (selectedQualityLabel == null) 0
            else options.indexOfFirst { it.label == selectedQualityLabel }.let { if (it < 0) 0 else it + 1 }
        AlertDialog.Builder(this)
            .setTitle("清晰度")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                applyQualitySelection(p, options, which)
                dialog.dismiss()
                        showProgress()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 用 Canvas 画播放/暂停图标，省掉两张 png */
    private fun drawPauseIcon(paused: Boolean, sizePx: Int = dp(16)): android.graphics.Bitmap {
        val size = sizePx
        val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#e5e7eb")
            style = android.graphics.Paint.Style.FILL
        }
        if (paused) {
            val w = size * 0.20f
            val gap = size * 0.18f
            val top = size * 0.10f
            c.drawRect(size / 2f - gap / 2f - w, top, size / 2f - gap / 2f, size - top, paint)
            c.drawRect(size / 2f + gap / 2f, top, size / 2f + gap / 2f + w, size - top, paint)
        } else {
            val path = android.graphics.Path()
            path.moveTo(size * 0.26f, size * 0.12f)
            path.lineTo(size * 0.84f, size * 0.5f)
            path.lineTo(size * 0.26f, size * 0.88f)
            path.close()
            c.drawPath(path, paint)
        }
        return bmp
    }

    private fun updatePlayPauseIcon() {
        if (!::playPauseIcon.isInitialized) return
        val playing = player?.isPlaying == true
        playPauseIcon.setImageBitmap(drawPauseIcon(paused = playing, sizePx = dp(23)))
    }

    private fun formatSpeed(bitsPerSecond: Long): String {
        if (bitsPerSecond <= 0L) return "测速中…"
        val kbps = bitsPerSecond / 1000.0
        return if (kbps < 1000) "${kbps.toInt()} KB/s"
        else String.format(java.util.Locale.US, "%.1f MB/s", kbps / 1000.0)
    }

    /* ------------------------------------------------------------ 控制条 */

    private fun showProgress() {
        if (locked) return
        if (::bottomChrome.isInitialized) bottomChrome.visibility = View.VISIBLE
        progressRow.visibility = View.VISIBLE
        updateProgress()
        handler.removeCallbacks(hideUi)
        handler.removeCallbacks(hideAfterBuffering)
        handler.removeCallbacks(uiTick)
        handler.post(uiTick)
        if (!isActionBarVisible()) {
            handler.postDelayed(hideUi, HIDE_UI_DELAY_MS)
        }
        updateChrome()
    }

    private fun isActionBarVisible(): Boolean =
        ::actionScroll.isInitialized && actionScroll.visibility == View.VISIBLE

    /**
     * 点击画面左右两侧：控制条可见就收起，不可见就唤出。
     *
     * 收起是自己动手收（不等 4 秒超时），但**暂停时不收**：暂停状态下控制条是唯一的
     * 继续播放入口，收掉了就只剩点中间这一条路，容易让人以为卡住了。
     */
    private fun toggleChrome() {
        val visible = (::bottomChrome.isInitialized && bottomChrome.visibility == View.VISIBLE) ||
            (::progressRow.isInitialized && progressRow.visibility == View.VISIBLE)
        if (!visible) {
            showProgress()
            return
        }
        val p = player
        val paused = p != null && !p.playWhenReady && p.playbackState != Player.STATE_IDLE
        if (paused) {
            // 暂停中再点侧边 → 只把它重新亮一次（顺便续上自动隐藏的计时）
            showProgress()
            return
        }
        handler.removeCallbacks(hideUi)
        handler.removeCallbacks(uiTick)
        if (isActionBarVisible()) setActionBarVisible(false)
        progressRow.visibility = View.GONE
        if (::bottomChrome.isInitialized) bottomChrome.visibility = View.GONE
        updateChrome()
    }

    /* -------------------------------------------------- 亮度 / 音量手势 */

    /** 当前亮度（0~1）。窗口没设过是 -1（跟随系统），那就从系统设置里换算一个当前值当基准 */
    private fun currentBrightness(): Float {
        val w = window.attributes.screenBrightness
        if (w >= 0f) return w.coerceIn(0.02f, 1f)
        val sys = runCatching {
            android.provider.Settings.System.getInt(
                contentResolver,
                android.provider.Settings.System.SCREEN_BRIGHTNESS,
            )
        }.getOrDefault(128)
        return (sys / 255f).coerceIn(0.02f, 1f)
    }

    private fun setBrightness(value: Float) {
        val level = value.coerceIn(0.02f, 1f)
        val attrs = window.attributes
        attrs.screenBrightness = level
        window.attributes = attrs
        // 记下来，下次进播放页直接恢复（窗口亮度不跨会话）
        prefs.playerBrightness = level
        showGestureHud("亮度 ${(level * 100).toInt()}%")
    }

    private fun audioManager(): android.media.AudioManager? =
        getSystemService(AUDIO_SERVICE) as? android.media.AudioManager

    private fun setVolume(value: Float) {
        val am = audioManager() ?: return
        val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val index = (value * max).toInt().coerceIn(0, max)
        // 自己调就不要再让系统弹出那个音量条，否则和我们的 HUD 叠在一起
        am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, index, 0)
        showGestureHud("音量 ${index * 100 / max}%")
    }

    /** 松手恢复用户自己设定的倍速（不一定是 1.0，他可能本来就选着 1.5 倍在看） */
    private fun endBoost() {
        if (!boosting) return
        boosting = false
        player?.setPlaybackSpeed(configuredSpeed())
        handler.removeCallbacks(hideGestureHud)
        handler.postDelayed(hideGestureHud, 400)
        updateSpeedAction()
    }

    /** 顶部居中的小胶囊：滑动时显示「亮度 62%」这类提示，900ms 后自己消失 */
    private fun showGestureHud(text: String) {
        val hud = gestureHud ?: TextView(this).apply {
            setTextColor(0xFFE5E7EB.toInt())
            setTextSize(14f)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply {
                setColor(0xCC000000.toInt())
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), 0x33FFFFFF)
            }
            visibility = View.GONE
        }.also { tv ->
            gestureHud = tv
            rootBox.addView(
                tv,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL,
                ).apply { topMargin = dp(72) },
            )
        }
        hud.text = text
        hud.visibility = View.VISIBLE
        handler.removeCallbacks(hideGestureHud)
        handler.postDelayed(hideGestureHud, 900)
    }

    private fun setActionBarVisible(visible: Boolean) {
        if (!::actionScroll.isInitialized) return
        val focusWasInMenu = actionBar.hasFocus()
        actionScroll.visibility = if (visible) View.VISIBLE else View.GONE
        tvMenuInfo?.visibility = actionScroll.visibility
        if (visible && isTvDevice) refreshTvMenuInfo()
        if (!visible) {
            actionBar.clearFocus()
            if (isTvDevice && focusWasInMenu && !locked && errorActions == null) playerView.requestFocus()
        }
    }

    private fun refreshTvMenuInfo() {
        val label = tvMenuInfo ?: return
        val source = sourceName.ifBlank { "未知来源" }
        val episode = if (urls.size > 1) "第 ${savedEpisodeIndex(currentIndex) + 1} 集" else "当前影片"
        val text = "$episode   ·   来源：$source   ·   ← / → 选择   OK 确认   ↓ 收起；未开菜单 ↑ 快捷设置"
        if (label.text.toString() != text) label.text = text
    }

    /** TV uses the platform dark dialog theme for legible title/buttons as well as content. */
    private fun playerDialogBuilder(): AlertDialog.Builder = if (isTvDevice)
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert) else AlertDialog.Builder(this)

    private fun styleTvPlayerDialog(dialog: AlertDialog) {
        if (!isTvDevice) return
        dialog.window?.setBackgroundDrawable(GradientDrawable().apply {
            setColor(0xF1172824.toInt()); cornerRadius = dp(16).toFloat()
            setStroke(dp(1), 0x667AB4A4)
        })
        for (button in listOf(android.content.DialogInterface.BUTTON_POSITIVE, android.content.DialogInterface.BUTTON_NEGATIVE, android.content.DialogInterface.BUTTON_NEUTRAL)) {
            dialog.getButton(button)?.setTextColor(0xFFBFE8D5.toInt())
        }
    }

    /** 下键 / 菜单键：呼出操作栏，焦点落到第一个按钮 */
    /**
     * 「更多」：把低频操作收进一个列表。
     *
     * 手机上点原来的「设置」会拉出一整排 12 个按钮，和底部按钮条同时存在 —— 屏幕上两套操作层，
     * 这才是"冗余"的来源。现在一次只展开一屏列表，选完就走。
     */
    /**
     * A single native TV-only side panel. Changing a setting does not replace the Activity or pause
     * playback; submenu back returns to its corresponding row. Android retains touch/mobile dialogs.
     */
    private fun showTvQuickPanel(startSection: String = "main") {
        if (!isTvDevice || locked || isFinishing || isDestroyed || tvQuickDialog?.isShowing == true) return
        val p = player ?: return
        val previousFocus = currentFocus
        val dialog = Dialog(this).apply {
            requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            setCanceledOnTouchOutside(false)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(16))
        }
        val title = TextView(this).apply {
            setTextColor(Color.WHITE); setTextSize(22f)
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(dp(8), 0, dp(8), dp(8))
        }
        content.addView(title)
        val desc = TextView(this).apply {
            text = "↑ ↓ 选择 · OK 确认 · 返回"
            setTextSize(14f); setTextColor(0xFFB4D9CC.toInt())
            setPadding(dp(8), 0, dp(8), dp(10))
        }
        content.addView(desc)
        val choices = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false; addView(choices)
        }
        content.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        var section = startSection
        var preferredMainRow = startSection
        var target: TextView? = null
        fun addRow(text: String, selected: Boolean = false, onClick: () -> Unit) {
            val row = actionButton((if (selected) "✓  " else "") + text, onClick).apply {
                gravity = Gravity.CENTER_VERTICAL
                maxLines = 2
                setPadding(dp(14), dp(6), dp(14), dp(6))
                minHeight = dp(48)
            }
            choices.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
            if (target == null || selected) target = row
        }
        fun subtitleStatus(): String {
            if (p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) return "关闭"
            val selected = p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
                .flatMap { g -> (0 until g.length).filter { g.isTrackSelected(it) }.map { g.getTrackFormat(it) } }.firstOrNull()
            return selected?.label?.takeIf { it.isNotBlank() } ?: selected?.language?.takeIf { it.isNotBlank() && it != "und" }
                ?: if (selected != null) "已开启" else "未选择"
        }
        fun render(next: String) {
            if (next != "main") preferredMainRow = next
            section = next
            choices.removeAllViews()
            target = null
            title.text = when (next) {
                "speed" -> "播放倍速"
                "quality" -> "清晰度"
                "subtitle" -> "字幕"
                "subtitleSize" -> "字幕大小"
                "subtitleBackground" -> "字幕背景"
                "subtitleOffset" -> "字幕位置"
                else -> "快捷设置"
            }
            when (next) {
                "speed" -> {
                    val current = p.playbackParameters.speed
                    for (value in listOf(.5f, .75f, 1f, 1.25f, 1.5f, 2f)) addRow(speedLabel(value), kotlin.math.abs(current - value) < .01f) {
                        p.setPlaybackSpeed(value); saveTvSpeed(value); updateSpeedAction(); render("main")
                    }
                }
                "quality" -> {
                    val options = qualityOptions(p)
                    addRow("自动（自适应）", selectedQualityLabel == null || options.none { it.label == selectedQualityLabel }) {
                        applyQualitySelection(p, options, 0); render("main")
                    }
                    options.forEachIndexed { index, option -> addRow(option.label, option.label == selectedQualityLabel) {
                        applyQualitySelection(p, options, index + 1); render("main")
                    } }
                }
                "subtitle" -> {
                    val groups = p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
                    val disabled = p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
                    addRow("关闭字幕", disabled) {
                        saveTvSubtitleChoice(TvSubtitleChoice(off = true))
                        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                        render("main")
                    }
                    addRow("自动选择字幕", !disabled && tvSubtitleChoice == TvSubtitleChoice()) {
                        saveTvSubtitleChoice(TvSubtitleChoice())
                        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                            .clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
                        render("main")
                    }
                    groups.forEach { g ->
                        for (i in 0 until g.length) {
                            if (!g.isTrackSupported(i)) continue
                            val f = g.getTrackFormat(i)
                            val name = listOfNotNull(f.label?.takeIf { it.isNotBlank() }, f.language?.takeIf { it.isNotBlank() && it != "und" })
                                .joinToString(" · ").ifBlank { "字幕 ${i + 1}" }
                            addRow(name, !disabled && g.isTrackSelected(i)) {
                                rememberTvTrack(g.getTrackFormat(i))
                                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                    .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)).build()
                                render("main")
                            }
                        }
                    }
                    addRow("字幕大小") { render("subtitleSize") }
                    addRow("字幕背景透明度") { render("subtitleBackground") }
                    addRow("字幕底部位置") { render("subtitleOffset") }
                    addRow("外挂字幕…") { dialog.dismiss(); showSubtitleMenu() }
                }
                "subtitleSize" -> {
                    listOf("默认", "小", "中", "大", "特大").forEachIndexed { i, label ->
                        addRow(label, tvSubtitleSize == i) { tvSubtitleSize = i; saveTvSubtitleStyle(); render("subtitle") }
                    }
                }
                "subtitleBackground" -> {
                    listOf("默认", "透明（100%）", "半透明（50%）", "不透明（0%）").forEachIndexed { i, label ->
                        addRow(label, tvSubtitleBackground == i - 1) { tvSubtitleBackground = i - 1; saveTvSubtitleStyle(); render("subtitle") }
                    }
                }
                "subtitleOffset" -> {
                    listOf("默认", "靠底", "稍高", "更高").forEachIndexed { i, label ->
                        addRow(label, tvSubtitleOffset == i) { tvSubtitleOffset = i; saveTvSubtitleStyle(); render("subtitle") }
                    }
                }
                else -> {
                    addRow("倍速    ${speedLabel(p.playbackParameters.speed)}", preferredMainRow == "speed") { render("speed") }
                    addRow("清晰度    ${currentQualityLabel()}", preferredMainRow == "quality") { render("quality") }
                    addRow("字幕    ${subtitleStatus()}", preferredMainRow == "subtitle") { render("subtitle") }
                    addRow("恢复本片默认播放设置") {
                        resetTvWorkSettings(p); render("main")
                    }
                    addRow("关闭快捷设置") { dialog.dismiss() }
                }
            }
            if (next != "main") addRow("‹ 返回快捷设置") { render("main") }
            val focus = target
            content.post { if (dialog.isShowing && focus?.isAttachedToWindow == true) focus.requestFocus() }
        }
        tvQuickDialog = dialog
        dialog.setContentView(content)
        dialog.setOnDismissListener {
            if (tvQuickDialog === dialog) tvQuickDialog = null
            if (!isFinishing && !isDestroyed && tvForeground) rootBox.post {
                if (tvQuickDialog == null && !locked && errorActions == null) {
                    if (isActionBarVisible() && previousFocus?.isShown == true) previousFocus.requestFocus()
                    else playerView.requestFocus()
                }
            }
        }
        dialog.setOnKeyListener { _, code, event ->
            if (event.action == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_BACK) {
                if (event.repeatCount == 0) { if (section == "main") dialog.dismiss() else render("main") }
                true
            } else event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0 &&
                code in setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)
        }
        render(startSection)
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(GradientDrawable().apply {
                setColor(0xF0172823.toInt()); cornerRadius = dp(16).toFloat()
                setStroke(dp(1), 0x667AB4A4)
            })
            setLayout(minOf(dp(410), (resources.displayMetrics.widthPixels * .48f).toInt()),
                minOf(dp(510), (resources.displayMetrics.heightPixels * .88f).toInt()))
            setGravity(Gravity.END or Gravity.CENTER_VERTICAL)
            attributes = attributes.apply { x = dp(30) }
            setDimAmount(.18f)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        target?.requestFocus()
    }

    private fun showMoreMenu() {
        val items = arrayOf(
            "返回（退出播放）",
            "重新加载这一集",
            "从头重播",
            "上一集",
            "下一集",
            "倍速：${speedLabel(configuredSpeed())}",
            "解码方式：${decodeLabel()}",
            "显示比例",
            "音轨 / 字幕",
            sleepLabel(),
            if (orientationLocked) "方向：已锁定（点击解锁）" else "方向：自动旋转（点击锁定）",
            "画中画（缩成小窗继续播）",
            subtitleLabel(),
            "清晰度：${currentQualityLabel()}",
            if (skipOutroForUrl == currentUrl()) "本集恢复自动跳片尾" else "本集暂不跳片尾",
            "片头 / 片尾设置",
        ) + (if (isTvDevice) arrayOf("快捷设置", "播放诊断") else emptyArray<String>())
        val positions = if (isTvDevice) listOf(-1, 1, 2, 3, 4, 16, 5, -2, 6, 7, 8, 12, 13, -3, 9, 14, 15, 17, 0) else items.indices.toList()
        val labels = positions.map { when (it) {
            -1 -> "── 播放与选集 ──"
            -2 -> "── 画质与声音 ──"
            -3 -> "── 播放设置 ──"
            else -> items[it]
        } }.toTypedArray()
        val adapter = object : android.widget.ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, labels) {
            override fun isEnabled(position: Int): Boolean = positions[position] >= 0
            override fun areAllItemsEnabled(): Boolean = !isTvDevice
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = super.getView(position, convertView, parent) as TextView
                if (isTvDevice) {
                    row.setTextColor(if (isEnabled(position)) 0xFFE7F6E9.toInt() else 0xFFA1BFA9.toInt())
                    row.setTextSize(if (isEnabled(position)) 17f else 13f)
                }
                return row
            }
        }
        val menu = playerDialogBuilder()
            .setTitle("更多操作")
            .setAdapter(adapter) { _, selected ->
                when (positions[selected]) {
                    0 -> exitPlayback()
                    1 -> {
                        player?.let {
                            it.seekTo(currentIndex, it.currentPosition)
                            it.prepare()
                        }
                        toast("已重新加载")
                        showProgress()
                    }
                    2 -> {
                        if (isTvDevice) resetAutoNextState()
                        player?.seekTo(currentIndex, 0L)
                        player?.play()
                        showProgress()
                    }
                    3 -> {
                        if (player?.hasPreviousMediaItem() == true) player?.seekToPreviousMediaItem()
                        else toast("已是第一集")
                        showProgress()
                    }
                    4 -> {
                        if (player?.hasNextMediaItem() == true) player?.seekToNextMediaItem()
                        else toast("已是最后一集")
                        showProgress()
                    }
                    5 -> showSpeedMenu()
                    6 -> showDecodeMenu()
                    7 -> showAspectMenu()
                    8 -> showTrackMenu()
                    9 -> showSleepMenu()
                    10 -> toggleOrientationLock()
                    11 -> enterPip()
                    12 -> showSubtitleMenu()
                    13 -> showQualityMenu()
                    14 -> {
                        skipOutroForUrl = if (skipOutroForUrl == currentUrl()) null else currentUrl()
                        toast(if (skipOutroForUrl == null) "本集恢复自动跳片尾" else "本集将正常播放片尾")
                    }
                    15 -> showSkipMarks()
                    16 -> showTvQuickPanel()
                    17 -> if (isTvDevice) TvVodDiagnostics.show(this)
                }
            }
            .setNegativeButton("关闭", null)
            .create()
        menu.show()
        if (isTvDevice) {
            styleTvPlayerDialog(menu)
            menu.listView?.setSelection(1)
        }
    }

    /* ------------------------------------------------------- 定时关闭 / 方向锁 */

    private fun sleepLabel(): String {
        if (stopAtEpisodeEnd) return "定时关闭：播完本集就停"
        if (sleepUntil <= 0L) return "定时关闭"
        val left = (sleepUntil - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        val minutes = (left + 59_999L) / 60_000L
        return "定时关闭：还剩 $minutes 分钟"
    }

    private fun showSleepMenu() {
        val options = arrayOf(
            "关闭定时",
            "播完这一集就停",
            "30 分钟后暂停",
            "60 分钟后暂停",
            "90 分钟后暂停",
        )
        playerDialogBuilder()
            .setTitle("定时关闭")
            .setItems(options) { _, which ->
                sleepUntil = 0L
                stopAtEpisodeEnd = false
                when (which) {
                    1 -> stopAtEpisodeEnd = true
                    2 -> sleepUntil = SystemClock.elapsedRealtime() + 30 * 60_000L
                    3 -> sleepUntil = SystemClock.elapsedRealtime() + 60 * 60_000L
                    4 -> sleepUntil = SystemClock.elapsedRealtime() + 90 * 60_000L
                }
                if (isTvDevice) tvBoundaries()
                val msg = when {
                    stopAtEpisodeEnd -> "本集播完就暂停，不会自动连播"
                    sleepUntil > 0L -> "已设定：${options[which]}自动暂停"
                    else -> "已取消定时关闭"
                }
                toast(msg)
                showProgress()
            }
            .setNegativeButton("关闭", null)
            .show().also(::styleTvPlayerDialog)
    }

    /** 到点就暂停，并把控制条亮出来（屏幕暗着的时候得让用户知道为什么停了） */
    private fun checkSleepTimer() {
        if (sleepUntil <= 0L) return
        if (SystemClock.elapsedRealtime() < sleepUntil) return
        sleepUntil = 0L
        if (isTvDevice && tvNextCountdown.item != null) {
            nextCancelledFor = currentIndex
            hideNextHint()
        }
        sourceSwitchJob?.cancel()
        player?.pause()
        toast("定时关闭时间到，已暂停播放")
        showProgress()
    }

    /**
     * 「播完本集就停」：在片尾最后 0.4 秒自己暂停。
     *
     * 不用 `pauseAtEndOfMediaItems` —— 那是全局开关，改了之后下一集也不会自动播；
     * 这里只在这一集末尾拦一次，拦完就把标记清掉，对后续没有任何影响。
     */
    private fun checkStopAtEpisodeEnd() {
        if (!stopAtEpisodeEnd) return
        val p = player ?: return
        val dur = p.duration
        if (dur <= 0L) return
        if (dur - p.currentPosition > 400L) return
        stopAtEpisodeEnd = false
        if (isTvDevice) {
            nextCancelledFor = currentIndex
            hideNextHint()
            tvBoundaries()
        }
        p.pause()
        toast("本集播完，已按定时关闭暂停")
        showProgress()
    }

    private fun toggleOrientationLock() {
        orientationLocked = !orientationLocked
        if (!orientationLocked) {
            // 解锁时立刻按当前画面比例归位，不用等下一次 onVideoSizeChanged
            val v = player?.videoSize
            applyOrientationForVideo(v?.width ?: 0, v?.height ?: 0)
        }
        toast(if (orientationLocked) "方向已锁定" else "方向已解锁（按画面自动旋转）")
        showProgress()
    }

    /* ------------------------------------------------------------- 画中画 */

    private fun inPipMode(): Boolean =
        android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N && isInPictureInPictureMode

    /** 缩成小窗继续播：边看边刷别的。返回键/Home 之后再点「画中画」也能进 */
    private fun enterPip() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.N) {
            toast("系统版本不支持画中画（需要 Android 7.0 以上）")
            return
        }
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                val params = android.app.PictureInPictureParams.Builder()
                    .setAspectRatio(android.util.Rational(16, 9))
                    .build()
                enterPictureInPictureMode(params)
            } else {
                @Suppress("DEPRECATION")
                enterPictureInPictureMode()
            }
        } catch (t: Throwable) {
            toast("当前设备不支持画中画")
            return
        }
        // 系统直接忽略时不会有异常，只会在几百毫秒后还是原样 —— 那时再提示一次
        handler.postDelayed({
            if (!inPipMode() && !isFinishing) toast("未能进入画中画，可能被系统或厂商限制")
        }, 600)
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            // 小窗里不需要任何覆盖层
            handler.removeCallbacks(hideUi)
            handler.removeCallbacks(uiTick)
            handler.removeCallbacks(hideActions)
            if (::progressRow.isInitialized) progressRow.visibility = View.GONE
            if (::bottomChrome.isInitialized) bottomChrome.visibility = View.GONE
            if (::titleText.isInitialized) titleText.visibility = View.GONE
            backButton?.visibility = View.GONE
            if (::actionScroll.isInitialized) actionScroll.visibility = View.GONE
            hideNextHint()
            gestureHud?.visibility = View.GONE
        } else {
            showProgress()
        }
    }

    private fun togglePlayPause() {
        val p = player ?: return
        if (p.isPlaying) p.pause() else if (ChildrenQuota.canPlay(this, p)) p.play()
        updatePlayPauseIcon()
        showProgress()
    }

    private fun showActions() {
        // 手机已有贴底触控栏；不要再叠出电视遥控器专用的第二排按钮。
        if (!isTvDevice) {
            showProgress()
            return
        }
        val wasOpen = isActionBarVisible()
        setActionBarVisible(true)
        if (::bottomChrome.isInitialized) bottomChrome.visibility = View.VISIBLE
        progressRow.visibility = View.VISIBLE
        handler.removeCallbacks(hideUi)
        handler.removeCallbacks(uiTick)
        handler.post(uiTick)
        updateChrome()
        if (actionBar.childCount > 0 && (!wasOpen || !actionBar.hasFocus())) {
            actionBar.post {
                if (isActionBarVisible() && !locked && hasWindowFocus() && !actionBar.hasFocus()) {
                    val target = actionBar.getChildAt(tvLastActionIndex.coerceIn(0, actionBar.childCount - 1))
                    if (!target.isShown || !target.isEnabled || !target.requestFocus()) actionBar.getChildAt(0).requestFocus()
                }
            }
        }
        extendActionTimeout()
    }

    private fun hidePlaybackErrorActions() {
        errorActions?.let { rootBox.removeView(it) }
        errorActions = null
    }

    private fun showPlaybackErrorActions(message: String) {
        if (!::rootBox.isInitialized || isFinishing || isDestroyed) return
        hidePlaybackErrorActions()
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(14), dp(20), dp(14))
            background = GradientDrawable().apply { setColor(0xE8172523.toInt()); cornerRadius = dp(14).toFloat() }
        }
        panel.addView(TextView(this).apply {
            text = message; setTextColor(Color.WHITE); setTextSize(if (isTvDevice) 19f else 16f)
            gravity = Gravity.CENTER; maxLines = 2
        })
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val retryButton = actionButton("重试") {
            autoRetried = false
            val p = player
            if (p != null) captureRecoveryPoint(p)
            if (!hasActiveNetwork(this)) {
                awaitingNetwork = true
                toast("网络还未恢复")
            } else retryCurrentPlayback()
        }
        actions.addView(retryButton)
        val changeSource = actionButton("换源") { switchPlaybackSource() }
        actions.addView(changeSource)
        actions.addView(actionButton("返回") { hidePlaybackErrorActions(); persistProgress(); finish() })
        panel.addView(actions)
        errorActions = panel
        rootBox.addView(panel, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER,
        ))
        if (isTvDevice) retryButton.post { if (errorActions === panel) retryButton.requestFocus() }
    }

    /**
     * 底部控制条上的按钮。
     *
     * 全站按钮是「深色底 + 白色描边焦点框」，但那个样式放在视频画面上会变成一排色块。
     * 这里退成扁平文字 + 状态色：常态透明，按下/聚焦才浮一层浅浅的白（25%）。
     * 视觉上属于画面而不是贴在画面上，同时保留了遥控器聚焦时「一眼看出停在哪」。
     */
    private fun actionButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(0xFFE5E7EB.toInt())
        setTextSize(if (isTvDevice) 16f else 15f)
        if (isTvDevice) {
            gravity = Gravity.CENTER
            maxLines = 1
            minHeight = dp(44)
            val wide = resources.configuration.screenWidthDp >= 900
            setPadding(dp(if (wide) 15 else 10), dp(8), dp(if (wide) 15 else 10), dp(8))
        } else setPadding(dp(16), dp(10), dp(16), dp(10))
        val normal = GradientDrawable().apply {
            setColor(if (isTvDevice && label in setOf("选集", "换源")) 0x50417F70 else android.graphics.Color.TRANSPARENT)
            if (isTvDevice && label in setOf("选集", "换源")) setStroke(dp(1), 0x557AB4A4)
            cornerRadius = dp(if (isTvDevice) 10 else 8).toFloat()
        }
        val active = GradientDrawable().apply {
            setColor(if (isTvDevice) 0xFF416D60.toInt() else 0x40FFFFFF)
            if (isTvDevice) setStroke(dp(3), 0xFFC4F3CD.toInt())
            cornerRadius = dp(if (isTvDevice) 10 else 8).toFloat()
        }
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), active)
            addState(intArrayOf(android.R.attr.state_focused), active)
            addState(intArrayOf(), normal)
        }
        isFocusable = true
        isFocusableInTouchMode = true
        setOnFocusChangeListener { v, has ->
            (v as TextView).setTextColor(
                if (has) android.graphics.Color.WHITE
                else if (isTvDevice && ((label == "片头" && activeSkipMarks().intro != null) ||
                        (label == "片尾" && activeSkipMarks().outro != null))) 0xFFB7E981.toInt()
                else 0xFFE5E7EB.toInt(),
            )
            if (has && isTvDevice && ::actionBar.isInitialized && v.parent === actionBar) {
                // Do not reopen on destructive or exit actions.
                val index = actionBar.indexOfChild(v)
                tvLastActionIndex = if (label in setOf("退出", "锁屏", "重播", "片尾", "上集", "下集")) 0 else index.coerceAtLeast(0)
                extendActionTimeout()
            }
        }
        setOnClickListener { onClick() }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        lp.rightMargin = dp(if (isTvDevice) 4 else 6)
        layoutParams = lp
    }

    /** 倍速显示成 X1.00 这种形式（大写 X + 两位小数） */
    private fun loadTvPlayerSettings() {
        tvWorkKey = tvPlaybackWorkKey(seriesName.ifBlank { singleLabel }, workYear, workType, sourceUrl, vodId, currentUrl())
        val key = tvWorkKey
        tvWorkSpeed = key?.let { tvPlayerPrefs.getFloat("$it.speed", prefs.playbackSpeed) } ?: prefs.playbackSpeed
        tvWorkSpeed = tvWorkSpeed.takeIf { it.isFinite() && it in .5f..2f } ?: 1f
        tvWorkAspect = key?.let { tvPlayerPrefs.getInt("$it.aspect", 0).coerceIn(0, 2) } ?: 0
        tvSubtitleChoice = key?.let {
            TvSubtitleChoice(tvPlayerPrefs.getBoolean("$it.sub.off", false),
                tvPlayerPrefs.getString("$it.sub.lang", null), tvPlayerPrefs.getString("$it.sub.label", null))
        } ?: TvSubtitleChoice()
        tvSubtitleSize = tvPlayerPrefs.getInt("style.size", 0).coerceIn(0, 4)
        tvSubtitleBackground = tvPlayerPrefs.getInt("style.background", -1).coerceIn(-1, 2)
        tvSubtitleOffset = tvPlayerPrefs.getInt("style.offset", 0).coerceIn(0, 3)
    }

    /** A successfully verified same-work switch keeps the current preference under its new provider identity. */
    private fun rememberVerifiedTvWorkIdentity() {
        if (!isTvDevice || sourceUrl.isBlank() || vodId.isBlank()) return
        val verifiedKey = tvPlaybackWorkKey(seriesName.ifBlank { singleLabel }, workYear, workType, sourceUrl, vodId, currentUrl()) ?: return
        if (verifiedKey == tvWorkKey) return
        tvWorkKey = verifiedKey
        tvPlayerPrefs.edit()
            .putFloat("$verifiedKey.speed", tvWorkSpeed)
            .putInt("$verifiedKey.aspect", tvWorkAspect)
            .putBoolean("$verifiedKey.sub.off", tvSubtitleChoice.off)
            .putString("$verifiedKey.sub.lang", tvSubtitleChoice.language)
            .putString("$verifiedKey.sub.label", tvSubtitleChoice.label)
            .apply()
    }

    private fun configuredSpeed(): Float = if (isTvDevice) tvWorkSpeed else prefs.playbackSpeed

    private fun saveTvSpeed(value: Float) {
        tvWorkSpeed = value
        tvWorkKey?.let { tvPlayerPrefs.edit().putFloat("$it.speed", value).apply() }
    }

    private fun saveTvSubtitleChoice(choice: TvSubtitleChoice) {
        tvSubtitleChoice = choice
        tvManuallySelectedTextUrl = null
        tvWorkKey?.let {
            tvPlayerPrefs.edit().putBoolean("$it.sub.off", choice.off)
                .putString("$it.sub.lang", choice.language).putString("$it.sub.label", choice.label).apply()
        }
    }

    private fun rememberTvTrack(format: Format) {
        // External files stay per-media-url under the existing SAF flow, not per work.
        val external = subtitleUri.isNotEmpty() &&
            (format.label == subtitleName.ifBlank { "外挂字幕" } || format.label == null)
        saveTvSubtitleChoice(if (external) TvSubtitleChoice() else tvTrackChoice(format.language, format.label))
        tvManuallySelectedTextUrl = player?.currentMediaItem?.localConfiguration?.uri?.toString()
    }

    private fun applyTvSubtitleChoice(p: ExoPlayer, tracks: Tracks) {
        val choice = tvSubtitleChoice
        val playingUrl = p.currentMediaItem?.localConfiguration?.uri?.toString()
        if (tvManuallySelectedTextUrl != null && tvManuallySelectedTextUrl == playingUrl) return
        tvManuallySelectedTextUrl = null
        if (choice == TvSubtitleChoice()) return
        val old = p.trackSelectionParameters
        val builder = old.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, choice.off)
        if (!choice.off) {
            val currentHasExternal = prefs.subtitleOf(p.currentMediaItem?.localConfiguration?.uri?.toString().orEmpty()).isNotEmpty()
            // Let the existing per-episode external configuration win.
            if (currentHasExternal) return
            val candidates = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { g ->
                (0 until g.length).filter { g.isTrackSupported(it) }.map { g to it }
            }
            val match = candidates.singleOrNull { (g, index) ->
                val f = g.getTrackFormat(index)
                tvTrackChoice(f.language, f.label) == choice
            }
            if (match != null) builder.setOverrideForType(TrackSelectionOverride(match.first.mediaTrackGroup, match.second))
            else builder.clearOverridesOfType(C.TRACK_TYPE_TEXT)
        } else builder.clearOverridesOfType(C.TRACK_TYPE_TEXT)
        val next = builder.build()
        if (next != old) p.trackSelectionParameters = next
    }

    private fun resetTvWorkSettings(p: ExoPlayer) {
        tvWorkKey?.let {
            tvPlayerPrefs.edit().remove("$it.speed").remove("$it.aspect").remove("$it.sub.off")
                .remove("$it.sub.lang").remove("$it.sub.label").apply()
        }
        tvWorkSpeed = prefs.playbackSpeed
        tvWorkAspect = 0
        tvSubtitleChoice = TvSubtitleChoice()
        tvManuallySelectedTextUrl = null
        p.setPlaybackSpeed(configuredSpeed())
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
        applyAspect(0)
        updateSpeedAction()
    }

    private fun saveTvSubtitleStyle() {
        tvPlayerPrefs.edit().putInt("style.size", tvSubtitleSize)
            .putInt("style.background", tvSubtitleBackground).putInt("style.offset", tvSubtitleOffset).apply()
        applyTvSubtitleStyle()
    }

    private fun applyTvSubtitleStyle() {
        val view = playerView.subtitleView ?: return
        view.setApplyEmbeddedFontSizes(tvSubtitleSize == 0)
        view.setFractionalTextSize(floatArrayOf(.0533f, .042f, .0533f, .067f, .082f)[tvSubtitleSize])
        view.setBottomPaddingFraction(floatArrayOf(.08f, .04f, .14f, .20f)[tvSubtitleOffset])
        view.setApplyEmbeddedStyles(tvSubtitleBackground == -1)
        val style = if (tvSubtitleBackground == -1) androidx.media3.ui.CaptionStyleCompat.DEFAULT else
            androidx.media3.ui.CaptionStyleCompat(Color.WHITE, intArrayOf(0x00000000, 0x80000000.toInt(), Color.BLACK)[tvSubtitleBackground],
                Color.TRANSPARENT, androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null)
        view.setStyle(style)
    }

    private fun speedLabel(v: Float): String =
        "X" + String.format(java.util.Locale.US, "%.2f", v)

    private fun decodeLabel(): String {
        val base = when (prefs.decodeMode) {
            1 -> "强制软解"
            2 -> "强制硬解"
            3 -> "硬解优先"
            else -> "自动"
        }
        // 让用户看得见「本剧走了软解」这件事，否则他会以为自己设的自动失效了
        val autoPick = prefs.decodeMode == 0 || prefs.decodeMode == 3
        return if (autoPick && prefs.softDecodeFor(skipKey())) "$base（本剧软解）" else base
    }

    private fun updateSpeedAction() {
        val s = player?.playbackParameters?.speed ?: configuredSpeed()
        if (::speedActionBtn.isInitialized) speedActionBtn.text = "倍速 " + speedLabel(s)
        speedBarBtn?.text = speedButtonLabel(s)
    }

    /** 底部一级菜单上的倍速标签：1.0 倍时只写「倍速」，别的时候带上当前倍速 */
    private fun speedButtonLabel(speed: Float = player?.playbackParameters?.speed ?: configuredSpeed()): String =
        if (kotlin.math.abs(speed - 1f) < 0.01f) "倍速" else "倍速 " + speedLabel(speed)

    private fun showSpeedMenu() {
        if (isTvDevice) { showTvQuickPanel("speed"); return }
        val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val labels = speeds.map { speedLabel(it) }
        val cur = speeds.indexOfFirst {
            kotlin.math.abs(it - (player?.playbackParameters?.speed ?: 1f)) < 0.01f
        }
        playerDialogBuilder()
            .setTitle("播放倍速")
            .setSingleChoiceItems(labels.toTypedArray(), cur.coerceAtLeast(-1)) { d, which ->
                player?.setPlaybackSpeed(speeds[which])
                prefs.playbackSpeed = speeds[which]
                updateSpeedAction()
                d.dismiss()
                showProgress()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showDecodeMenu() {
        // 索引和 decodeMode 的取值不是一一对应，靠 values 映射，避免以后加档位时错位
        val names = arrayOf("硬解优先（推荐）", "自动", "强制软解", "强制硬解")
        val values = intArrayOf(3, 0, 1, 2)
        val checked = values.indexOf(prefs.decodeMode.coerceIn(0, 3)).coerceAtLeast(0)
        playerDialogBuilder()
            .setTitle("解码方式（下次打开视频生效）")
            .setSingleChoiceItems(names, checked) { d, which ->
                prefs.decodeMode = values[which]
                d.dismiss()
                toast("已设为：${names[which]}，重新打开视频生效")
            }
            .setNegativeButton("取消", null)
            .show().also(::styleTvPlayerDialog)
    }

    private fun showAspectMenu() {
        val names = arrayOf("适应屏幕", "裁切铺满", "拉伸铺满")
        playerDialogBuilder()
            .setTitle("显示比例")
            .setSingleChoiceItems(names, aspectMode) { d, which ->
                if (isTvDevice) {
                    tvWorkAspect = which
                    tvWorkKey?.let { tvPlayerPrefs.edit().putInt("$it.aspect", which).apply() }
                }
                applyAspect(which)
                d.dismiss()
            }
            .setNegativeButton("取消", null)
            .show().also(::styleTvPlayerDialog)
    }

    /* ------------------------------------------------------ 全屏 / 锁屏 */

    /** 手机与电视先接入同一局域网，再交给系统的无线显示入口选择设备。 */
    private fun openSystemCastSettings() {
        val connectivity = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager
        val onLan = connectivity?.allNetworks?.any { network ->
            connectivity.getNetworkCapabilities(network)?.let { capabilities ->
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            } == true
        } == true
        if (!onLan) {
            toast("请先把手机和电视连接到同一局域网，再点投屏")
            return
        }
        val intent = Intent(Settings.ACTION_CAST_SETTINGS)
        try {
            startActivity(intent)
            toast("请选择同一局域网中的电视；连接后手机画面会同步显示")
        } catch (_: Exception) {
            toast("此设备没有系统投屏入口，请从手机快捷设置中开启「投屏 / 无线显示」")
        }
    }

    /**
     * 「比例」里已经有三种模式，但手机上用户想要的是「一键满屏，别让我翻菜单」。
     * 这里做成一键切换：适应 ⇄ 裁切铺满，按钮文字同步变成「还原」，随时能切回去。
     */
    private fun fullscreenButton(): TextView =
        actionButton(fullscreenLabel()) { toggleFullscreen() }.also { fullscreenButtons.add(it) }

    private fun fullscreenLabel(): String = if (pureMode) "还原" else "全屏"

    private fun toggleFullscreen() {
        if (pureMode) exitPureFullscreen() else enterPureFullscreen()
    }

    /**
     * 全屏 = 只剩画面。
     *
     * 铺满（裁掉黑边）+ 把所有覆盖层收起来：底部控制条、片名、连播倒计时。
     * 想再看到按钮就点一下画面 —— 这也是退出全屏的唯一入口。
     */
    private fun enterPureFullscreen() {
        pureMode = true
        applyAspect(1)
        titleText.visibility = View.GONE
        backButton?.visibility = View.GONE
        hideNextHint()
        if (isTvDevice) {
            handler.removeCallbacks(hideActions)
            setActionBarVisible(false)
            progressRow.visibility = View.GONE
        }
        if (::bottomChrome.isInitialized) bottomChrome.visibility = View.GONE
        toast("全屏：点一下画面可唤出按钮")
    }

    private fun exitPureFullscreen() {
        pureMode = false
        applyAspect(if (isTvDevice) tvWorkAspect else 0)
        showProgress()
        toast("已退出全屏")
    }

    private fun applyAspect(mode: Int) {
        aspectMode = mode.coerceIn(0, 2)
        playerView.resizeMode = when (aspectMode) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        fullscreenButtons.forEach { it.text = fullscreenLabel() }
    }

    /** 手机播放画面左侧的锁；自己画图标，避免旧设备缺少 emoji 字形。 */
    private fun addLockButton() {
        val button = object : View(this) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val save = canvas.save()
                canvas.translate((width - dp(48)) / 2f, (height - dp(48)) / 2f)
                canvas.scale(dp(48) / 48f, dp(48) / 48f)
                paint.style = Paint.Style.FILL
                paint.color = if (locked) 0xDD0F766E.toInt() else 0x99000000.toInt()
                canvas.drawCircle(24f, 24f, 22f, paint)
                paint.color = android.graphics.Color.WHITE
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 3f
                paint.strokeCap = Paint.Cap.ROUND
                if (locked) {
                    canvas.drawArc(RectF(17f, 11f, 31f, 29f), 180f, 180f, false, paint)
                } else {
                    canvas.drawArc(RectF(18f, 11f, 32f, 29f), 180f, 145f, false, paint)
                }
                paint.style = Paint.Style.FILL
                canvas.drawRoundRect(14f, 22f, 34f, 37f, 2.5f, 2.5f, paint)
                paint.color = if (locked) 0xFF0F766E.toInt() else 0xFF333333.toInt()
                canvas.drawCircle(24f, 29f, 1.8f, paint)
                canvas.restoreToCount(save)
            }
        }.apply {
            contentDescription = "锁定屏幕"
            isClickable = true
            setOnClickListener {
                if (locked) unlockScreen() else lockScreen()
            }
        }
        rootBox.addView(
            button,
            FrameLayout.LayoutParams(dp(48), dp(48), Gravity.START or Gravity.CENTER_VERTICAL)
                .apply { leftMargin = dp(12) },
        )
        lockButton = button
    }

    /** 锁的是操作，不影响继续播放或自动连播。 */
    private fun lockScreen() {
        if (locked) return
        locked = true
        hideNextHint()
        if (isTvDevice) tvBoundaries()
        handler.removeCallbacks(uiTick)
        handler.removeCallbacks(hideUi)
        handler.removeCallbacks(hideActions)
        setActionBarVisible(false)
        progressRow.visibility = View.GONE
        titleText.visibility = View.GONE
        if (::bottomChrome.isInitialized) bottomChrome.visibility = View.GONE

        val overlay = View(this).apply {
            isClickable = true
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            setOnTouchListener { _, _ -> true }
        }
        rootBox.addView(
            overlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        lockOverlay = overlay
        lockButton?.apply {
            contentDescription = "解锁屏幕"
            bringToFront()
            invalidate()
        }
        updateChrome()
        toast(if (isTvDevice) "已锁屏：按返回键解锁" else "已锁屏：点左侧锁图标解锁")
    }

    private fun unlockScreen() {
        if (!locked) return
        locked = false
        if (isTvDevice) tvBoundaries()
        lockOverlay?.let { v -> (v.parent as? ViewGroup)?.removeView(v) }
        lockOverlay = null
        lockButton?.apply {
            contentDescription = "锁定屏幕"
            invalidate()
        }
        // 全屏纯净模式下解锁后控制条仍然不显示，等用户点画面
        if (::bottomChrome.isInitialized && !pureMode) bottomChrome.visibility = View.VISIBLE
        updateChrome()
        if (!pureMode) showProgress()
        toast("已解锁")
    }

    /** 锁屏时按键提示限流，免得按住方向键时刷一屏 toast */
    private fun lockHint() {
        val now = System.currentTimeMillis()
        if (now - lastLockHintAt < 3_000) return
        lastLockHintAt = now
        toast(if (isTvDevice) "已锁屏：按返回键解锁" else "已锁屏：点左侧锁图标解锁")
    }

    /* ------------------------------------------------------- 后台播放通知 */

    private fun updateBackgroundSnapshot() {
        val p = player ?: return
        if (BackgroundPlayback.player !== p) return
        BackgroundPlayback.urls = urls.toList()
        BackgroundPlayback.title = labelFor(p.currentMediaItemIndex)
        BackgroundPlayback.series = skipKey()
        BackgroundPlayback.vodId = vodId
        BackgroundPlayback.sourceUrl = sourceUrl
        BackgroundPlayback.sourceName = sourceName
        BackgroundPlayback.cover = coverUrl
        BackgroundPlayback.episodeIndexes = IntArray(urls.size, ::savedEpisodeIndex)
        BackgroundPlayback.year = workYear
        BackgroundPlayback.typeName = workType
        BackgroundPlayback.returnIntent = Intent(intent).setClass(this, PlayerActivity::class.java)
            .putStringArrayListExtra(EXTRA_URLS, ArrayList(urls))
            .putExtra(EXTRA_INDEX, p.currentMediaItemIndex)
            .putExtra(EXTRA_FROM_HISTORY, historyOnly)
            .putExtra(EXTRA_EPISODE_NUMBERS, episodeNumbers)
            .putExtra(BackgroundPlayback.SESSION_EXTRA, BackgroundPlayback.token)
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }

    private fun startBackgroundService() {
        val p = player ?: return
        if (adoptedPlayer == null) BackgroundPlayback.token = java.util.UUID.randomUUID().toString()
        BackgroundPlayback.player = p
        updateBackgroundSnapshot()
        try {
            val service = Intent(this, PlaybackService::class.java)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(service) else startService(service)
        } catch (_: Exception) {
            BackgroundPlayback.player = null
            toast("后台播放服务启动失败，离开播放页后可能停止")
        }
    }

    private fun notificationChannel(): String {
        val id = "cloudscreen_playback"
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val nm = getSystemService(android.app.NotificationManager::class.java)
            if (nm?.getNotificationChannel(id) == null) {
                nm?.createNotificationChannel(
                    android.app.NotificationChannel(
                        id,
                        "后台播放",
                        android.app.NotificationManager.IMPORTANCE_LOW,   // 静音、不弹横幅
                    ).apply { description = "退出播放页后继续播放时的控制条" },
                )
            }
        }
        return id
    }

    private fun canNotify(): Boolean =
        android.os.Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun showPlaybackNotification() {
        if (BackgroundPlayback.running) return
        if (!canNotify()) return
        val nm = getSystemService(android.app.NotificationManager::class.java) ?: return
        val p = player
        val playing = p?.isPlaying == true
        fun cmd(action: String, flag: Int): android.app.PendingIntent =
            android.app.PendingIntent.getBroadcast(
                this, action.hashCode(),
                android.content.Intent(this, PlaybackReceiver::class.java).setAction(action),
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or flag,
            )
        val immutable = if (android.os.Build.VERSION.SDK_INT >= 23) {
            android.app.PendingIntent.FLAG_IMMUTABLE
        } else {
            0
        }
        // 点通知回到播放页
        val open = android.app.PendingIntent.getActivity(
            this, 1,
            android.content.Intent(intent).setClass(this, PlayerActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or immutable,
        )
        val builder = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            android.app.Notification.Builder(this, notificationChannel())
        } else {
            @Suppress("DEPRECATION")
            android.app.Notification.Builder(this)
        }
        val n = builder
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(baseText.ifEmpty { "后台播放中" })
            .setContentText("点按回到播放页")
            .setContentIntent(open)
            .setOngoing(playing)
            .setOnlyAlertOnce(true)
            .addAction(
                android.app.Notification.Action.Builder(
                    null,
                    if (playing) "暂停" else "继续",
                    cmd(PlaybackReceiver.ACTION_TOGGLE, immutable),
                ).build(),
            )
            .addAction(
                android.app.Notification.Action.Builder(
                    null, "停止",
                    cmd(PlaybackReceiver.ACTION_STOP, immutable),
                ).build(),
            )
            .build()
        runCatching { nm.notify(NOTIFICATION_ID, n) }
    }

    private fun hidePlaybackNotification() {
        runCatching {
            getSystemService(android.app.NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
    }

    /* --------------------------------------------------------- 音轨/字幕 */

    /** 一条可选轨道 */
    private class TrackOption(
        val label: String,
        val group: Tracks.Group?,
        val trackIndex: Int,
        val disableText: Boolean = false,
    )

    private class VideoQualityOption(
        val label: String,
        val format: Format,
    )

    /**
     * 音轨 / 字幕切换。
     *
     * iTunes 系、Netflix 系的 m3u8 经常带多语言音轨和内嵌字幕，没有这个菜单就只能听默认那条，
     * 而且字幕默认可能是关的，用户会以为"这个源没字幕"。
     */
    /* ---------------------------------------------------------- 外挂字幕 */

    /**
     * 组装播放列表。
     *
     * 每一条都按「自己的播放地址」去找已保存的外挂字幕 —— 同一部剧每集的字幕文件不同，
     * 所以不能只给当前这一条挂，否则选集/自动连播换集之后字幕就没了。
     */
    private fun buildMediaItems(src: List<String> = urls): List<MediaItem> {
        mediaItemsCache?.let { (key, items) -> if (key == src) return items }
        val built = src.map { mediaItemOf(it) }
        mediaItemsCache = src to built
        return built
    }

    /**
     * 字幕配置是烤在 MediaItem 里的，改完字幕必须让缓存失效，
     * 否则 [buildMediaItems] 会把旧配置原样返回。
     */
    private fun invalidateMediaItems() {
        mediaItemsCache = null
    }

    /** 单条媒体项：带上这一集自己的外挂字幕（如果没有就是纯地址） */
    private fun mediaItemOf(u: String): MediaItem {
        val b = MediaItem.Builder().setUri(u)
        val sub = prefs.subtitleOf(u)
        if (sub.isNotEmpty()) {
            val mime = prefs.subtitleMimeOf(u).ifEmpty { MimeTypes.APPLICATION_SUBRIP }
            b.setSubtitleConfigurations(listOf(subtitleConfigOf(sub, mime, prefs.subtitleNameOf(u))))
        }
        return b.build()
    }

    private fun subtitleConfigOf(
        uri: String,
        mime: String,
        label: String,
    ): MediaItem.SubtitleConfiguration =
        MediaItem.SubtitleConfiguration.Builder(android.net.Uri.parse(uri))
            .setMimeType(mime)
            .setLanguage("zh")
            .setLabel(label.ifEmpty { "外挂字幕" })
            // 片源自带的字幕一般没标 default，加上这个位能保证挂上就默认显示
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .setRoleFlags(C.ROLE_FLAG_SUBTITLE)
            .build()

    /** 换集之后要重新读一遍：新的一集可能有自己的字幕，也可能什么都没有 */
    private fun loadSubtitleForCurrent() {
        val u = currentUrl()
        subtitleUri = prefs.subtitleOf(u)
        subtitleMime = prefs.subtitleMimeOf(u)
        subtitleName = prefs.subtitleNameOf(u)
    }

    private fun subtitleLabel(): String = when {
        subtitleUri.isEmpty() -> "外挂字幕：未挂载"
        subtitleName.isEmpty() -> "外挂字幕：已挂载"
        else -> "外挂字幕：$subtitleName"
    }

    private fun showSubtitleMenu() {
        val has = subtitleUri.isNotEmpty()
        val options = if (has) {
            arrayOf(
                "换一个字幕文件…",
                "移除外挂字幕" + if (subtitleName.isEmpty()) "" else "（$subtitleName）",
            )
        } else {
            arrayOf("选一个字幕文件…")
        }
        playerDialogBuilder()
            .setTitle("外挂字幕")
            .setMessage(
                if (has) {
                    "当前：${subtitleName.ifEmpty { subtitleUri }}\n" +
                        "已挂在该集上，换集不会跟着串过去。"
                } else {
                    "手里有现成的字幕文件？直接挂上来，不用等片源自带。\n" +
                        "支持 srt / ass / ssa / vtt。"
                },
            )
            .setItems(options) { _, which ->
                if (has && which == 1) {
                    prefs.clearSubtitle(currentUrl())
                    loadSubtitleForCurrent()
                    applySubtitleNow()
                    toast("已移除外挂字幕")
                } else {
                    pickSubtitleFile()
                }
            }
            .setNegativeButton("关闭", null)
            .show().also(::styleTvPlayerDialog)
    }

    /** 走系统文件选择器：比自绘浏览器可靠，也不用额外申请存储权限（SAF 授权） */
    private fun pickSubtitleFile() {
        val intent = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(android.content.Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_SUBTITLE)
        } catch (t: Throwable) {
            toast("这台设备没有文件选择器，挂不了字幕")
        }
    }

    @Deprecated("SAF 选择结果仍走旧回调，Activity 没有 ActivityResultCaller")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_SUBTITLE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        // 记住授权，否则关掉 App 再进来这份字幕就读不到了
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        val name = displayNameOf(uri)
        val mime = sniffSubtitleMime(uri)
        if (mime == null) {
            toast("认不出格式，只支持 srt / ass / ssa / vtt")
            return
        }
        prefs.saveSubtitle(currentUrl(), uri.toString(), name, mime)
        if (isTvDevice) {
            saveTvSubtitleChoice(TvSubtitleChoice())
            player?.let { p ->
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
            }
        }
        loadSubtitleForCurrent()
        toast("已挂载：$name，正在生效…")
        applySubtitleNow()
    }

    private fun displayNameOf(uri: android.net.Uri): String {
        val queried = runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (i >= 0 && c.moveToFirst()) c.getString(i) else null
            }
        }.getOrNull()
        return queried?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment.orEmpty()
    }

    /**
     * 嗅探字幕格式。
     *
     * 不靠扩展名：SAF 返回的 content:// 地址经常没有后缀，得看文件头。
     * 先读前 512 字节判特征，认不出来再退回按文件名猜。
     */
    private fun sniffSubtitleMime(uri: android.net.Uri): String? {
        val head = runCatching {
            contentResolver.openInputStream(uri)?.use { input ->
                val buf = ByteArray(512)
                val n = input.read(buf)
                if (n <= 0) "" else String(buf, 0, n, Charsets.UTF_8)
            }.orEmpty()
        }.getOrDefault("")
        val lower = head.lowercase()
        when {
            lower.contains("webvtt") -> return MimeTypes.TEXT_VTT
            // ASS/SSA 的节头，比 "Dialogue:" 更早出现也更稳
            lower.contains("[script info]") || lower.contains("dialogue:") ->
                return MimeTypes.TEXT_SSA
            // SRT 最硬的标志：时间轴箭头
            lower.contains("-->") -> return MimeTypes.APPLICATION_SUBRIP
        }
        return when {
            displayNameOf(uri).lowercase().endsWith(".vtt") -> MimeTypes.TEXT_VTT
            displayNameOf(uri).lowercase().let { it.endsWith(".ass") || it.endsWith(".ssa") } ->
                MimeTypes.TEXT_SSA
            displayNameOf(uri).lowercase().endsWith(".srt") -> MimeTypes.APPLICATION_SUBRIP
            else -> null
        }
    }

    /**
     * 让刚改动的字幕立刻生效。
     *
     * 字幕配置是烤在 MediaItem 里的，改完只能替换这一条再重新准备；
     * 位置和播放状态自己记着，替换完停回原处，用户不会觉得「跳回开头了」。
     */
    private fun applySubtitleNow() {
        val p = player ?: return
        // 字幕变了：先把烤在 MediaItem 里的旧配置作废，下面重建才会带上新字幕
        invalidateMediaItems()
        val idx = currentIndex
        val url = urls.getOrNull(idx) ?: return
        val pos = p.currentPosition
        val wasPlaying = p.isPlaying
        val item = buildMediaItems().getOrNull(idx)
            ?: MediaItem.Builder().setUri(url).build()
        val replaced = runCatching { p.replaceMediaItem(idx, item) }.isSuccess
        if (!replaced) {
            // 少数老内核没有 replaceMediaItem：整体重设一遍，位置照样保住
            runCatching { p.setMediaItems(buildMediaItems(), idx, pos) }
        }
        p.seekTo(idx, pos)
        p.prepare()
        if (wasPlaying) p.play()
        hasError = false
        baseText = labelFor(idx)
        titleText.text = baseText
        titleText.setTextColor(android.graphics.Color.parseColor("#cbd5e1"))
        showProgress()
    }

    private fun showTrackMenu() {
        val p = player ?: return
        val groups = p.currentTracks.groups.filter {
            it.type == C.TRACK_TYPE_AUDIO || it.type == C.TRACK_TYPE_TEXT
        }
        val opts = ArrayList<TrackOption>()
        groups.forEach { g ->
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                val f = g.getTrackFormat(i)
                val kind = if (g.type == C.TRACK_TYPE_AUDIO) "音轨" else "字幕"
                val name = listOfNotNull(
                    f.label?.takeIf { it.isNotBlank() },
                    f.language?.takeIf { it.isNotBlank() && it != "und" },
                ).joinToString(" · ").ifEmpty { "轨道 ${i + 1}" }
                val mark = if (g.isTrackSelected(i)) "（当前）" else ""
                opts.add(TrackOption("$kind · $name$mark", g, i))
            }
        }
        if (opts.isEmpty()) {
            toast("这个片源只有一条音轨、也没有字幕")
            return
        }
        if (groups.any { it.type == C.TRACK_TYPE_TEXT }) {
            opts.add(TrackOption("字幕 · 关闭", null, -1, disableText = true))
        }
        playerDialogBuilder()
            .setTitle("音轨 / 字幕")
            .setItems(opts.map { it.label }.toTypedArray()) { _, which ->
                val o = opts[which]
                val b = p.trackSelectionParameters.buildUpon()
                if (o.disableText) {
                    if (isTvDevice) saveTvSubtitleChoice(TvSubtitleChoice(off = true))
                    b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                } else {
                    val g = o.group ?: return@setItems
                    if (g.type == C.TRACK_TYPE_TEXT) {
                        if (isTvDevice) rememberTvTrack(g.getTrackFormat(o.trackIndex))
                        b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    }
                    b.setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, o.trackIndex))
                }
                p.trackSelectionParameters = b.build()
                toast("已切换：" + o.label.substringBefore("（当前）"))
                showActions()
            }
            .setNegativeButton("取消", null)
            .show().also(::styleTvPlayerDialog)
    }

    /* ------------------------------------------------------------ 选集 */

    /** "海贼王 · 第 1135/1180 集" → "海贼王" */
    private fun parseSeriesName(label: String): String =
        label.substringBefore(" · 第").substringBefore("·第").trim()

    /** "海贼王 · 第 1135/1180 集" → 1135；解析不出来返回 -1 */
    private fun parseEpisodeNumber(label: String): Int =
        Regex("第\\s*(\\d+)").find(label)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1

    /** 回查整季列表时的重入锁，避免连点「选集」发起多次搜索 */
    private var resolvingEpisodes = false

    /**
     * 已经有回查在跑时，后来者的回调先挂这里。
     *
     * 场景：起播 4 秒的静默回查还没回来，用户就点了「选集」——
     * 以前 `resolveEpisodes` 直接 return，`onDone` 永远不调，「正在获取…」的面板就卡死了。
     */
    private val pendingEpisodeCallbacks = ArrayList<(Boolean) -> Unit>()

    /**
     * 静默回查已经试过几次。
     *
     * 上限 2：起播后一次、片尾兜底一次。不能无限试 —— 每试一次都是
     * 「1 次搜索 + 最多 8 次详情」，在慢网下很贵，而且失败基本就是没有。
     */
    private var autoResolveAttempts = 0

    /**
     * 起播后自动回查整季（用户没点「选集」也要查）。
     *
     * 为什么必须有这个：从观看历史 / 单集直链进来时 `urls` 只有一条，
     * 而 `checkOutroSkip()` 靠 `currentIndex + 1 in urls.indices` 判断有没有下一集 ——
     * 只有一条时就认定「这是最后一集」，片尾永远不跳。
     * 表现就是：海贼王看到第 1033 集，片尾曲照放；点一下「选集」识别出 1180 集之后，
     * 片尾才开始自动跳。
     *
     * 只走「精确命中」：拿到的分集列表里必须包含当前播放地址，否则什么都不做，
     * 也绝不弹「要不要换源」那种窗 —— 用户没点选集，不该被打断。
     */
    private fun silentResolveEpisodes(urgent: Boolean = false) {
        if (sourceSwitchJob != null || !hasActiveNetwork(this)) return
        val p = player ?: return
        if (!urgent && !canWarmEpisodeMetadata(p.isPlaying, p.playbackState == Player.STATE_READY,
                p.bufferedPosition - p.currentPosition, playbackLowRam || memoryPressure, true)) return
        if (urls.size > 1) return
        if (resolvingEpisodes) return
        if (autoResolveAttempts >= 2) return
        val name = seriesName.ifEmpty { parseSeriesName(singleLabel) }
        val epNo = parseEpisodeNumber(singleLabel)
        // 电影 / 单集：没有集号也没有 vodId，查了也白查，别浪费一次搜索
        if (vodId.isEmpty() && (name.isEmpty() || epNo <= 0)) return
        autoResolveAttempts++
        resolveEpisodes(onDone = {}, silent = true)
    }

    /**
     * 只有一个播放地址时，回查整季列表。
     *
     * **核心原则：必须精确命中当前播放地址，才允许替换整季列表。**
     * （上一版只看"同名"就取搜索结果的第一个源，结果海贼王 1180 集被换成了某个
     *   只有 218 集的源，还从第 1 集重播 —— 这是不能接受的。）
     *
     * 判定顺序：
     *   1. 已知 vodId + 采集站 → 先查这个（新写入的历史记录走这条，最快也最准）；
     *   2. 按剧名搜同名结果，逐个查详情，只看**分集地址里有没有当前正在播的那个 URL**；
     *   3. 一个都对不上 → 不动播放，提示"没找到同一片源的分集列表"。
     * 另有一个明确询问的兜底：找到同名的另一个源、且集数装得下当前集号时，
     * 弹窗问"要不要换到那个源"，用户点了才换，绝不静默切换。
     */
    /** 一个候选采集站：用它的 vodId + 接口地址去查整季 */
    private class EpisodeCandidate(val vodId: String, val conf: SourceConfig, val label: String)

    /** 查到的一份分集列表：current = 当前播放地址在里面的下标 */
    private class EpisodeList(val detail: Detail, val current: Int, val cand: EpisodeCandidate) {
        val episodes get() = detail.episodes
    }

    /** 详情：能直连就直连，拿不到再回退服务端 —— 选集回查也走这条，比绕服务端快 */
    private fun detailOf(id: String, conf: SourceConfig, api: Api): Detail {
        if (DirectCms.shouldTryDirect(conf)) {
            val d = runCatching { DirectCms.detail(conf, id) }.getOrNull()
            if (d != null && d.episodes.isNotEmpty()) return d
        }
        return api.detail(id, conf)
    }

    private fun resolveEpisodes(onDone: (Boolean) -> Unit, silent: Boolean = false) {
        if (resolvingEpisodes) {
            // 已有回查在跑：把它跑完的结果一并通知，不要让调用方干等
            pendingEpisodeCallbacks.add(onDone)
            return
        }
        val name = seriesName.ifEmpty { parseSeriesName(singleLabel) }
        val epNo = parseEpisodeNumber(singleLabel)
        if (vodId.isEmpty() && name.isEmpty()) {
            if (!silent) toast("这个片源只有一集，没有剧集列表")
            onDone(false)
            return
        }
        val playing = currentUrl()

        // ---- 本地缓存：整季列表直接出，不再等网络 ----
        // 上千集的长剧，第二次进来点「选集」应该秒开；后台再默默核对有没有更新。
        val server = prefs.serverUrl.ifEmpty { BuildConfig.DEFAULT_URL }
        val cache = EpisodeCache(this)
        if (vodId.isNotEmpty() && sourceUrl.isNotEmpty() && player != null &&
            (!isChildPlayback() || prefs.sources().any { it.url == sourceUrl && it.enabled && !it.isAdult })) {
            val cached = cache.get(server, sourceUrl, vodId)
            val idx = cached?.urls?.indexOf(playing) ?: -1
            if (cached != null && idx >= 0) {
                val conf = prefs.sources().firstOrNull { it.url == sourceUrl }
                    ?: SourceConfig(sourceName.ifEmpty { "已知源" }, sourceUrl)
                adoptSeriesList(
                    cached.urls, idx, vodId, conf,
                    keepPosition = true, inPlace = true, quiet = silent,
                    labels = cached.labels,
                )
                onDone(true)
                refreshEpisodesInBackground(server, conf, vodId, playing, cached)
                return
            }
        }

        resolvingEpisodes = true
        val childScope = isChildPlayback()
        Thread {
            val api = Api(prefs.serverUrl.ifEmpty { BuildConfig.DEFAULT_URL })
                .apply { restoreCookie(prefs.cookie) }
            val sources = prefs.sources()
            val enabled = enabledSearchSources(sources, childScope)
            fun confOf(url: String, fallbackName: String): SourceConfig =
                sources.firstOrNull { it.url == url } ?: SourceConfig(fallbackName, url)

            // 第一步：**先单独查已知源**。
            //
            // 从历史记录 / 详情页进来时都带着 vodId + sourceUrl，直接查这一个源的详情就能
            // 精确命中，一次请求、一两秒。以前是先 `api.search()` 把所有采集站打一遍再逐个查
            // 详情（最多 8 个），光搜索就要好几秒 —— 这就是「点选集要等半天」的主因。
            var hit: EpisodeList? = null        // 地址精确命中：可以原地换成整季
            var near: EpisodeList? = null       // 只是同名且集数够：换源要问用户
            if (vodId.isNotEmpty() && sourceUrl.isNotEmpty() &&
                (!childScope || enabled.any { it.url == sourceUrl })) {
                val conf = confOf(sourceUrl, sourceName.ifEmpty { "已知源" })
                val detail = runCatching { detailOf(vodId, conf, api) }.getOrNull()
                val eps = detail?.episodes.orEmpty()
                if (eps.size > 1) cache.put(server, conf.url, vodId, eps, detail?.episodeLabels.orEmpty())
                val i = eps.indexOfFirst { it == playing }
                if (i >= 0) {
                    runOnUiThread {
                        resolvingEpisodes = false
                        val stillCurrent = !isFinishing && !isDestroyed && sourceSwitchJob == null && currentUrl() == playing
                        if (stillCurrent) adoptSeriesList(eps, i, vodId, conf, keepPosition = true,
                            inPlace = silent, labels = detail?.episodeLabels.orEmpty())
                        onDone(stillCurrent)
                        if (pendingEpisodeCallbacks.isNotEmpty()) {
                            val waiting = pendingEpisodeCallbacks.toList()
                            pendingEpisodeCallbacks.clear()
                            waiting.forEach { it(stillCurrent) }
                        }
                    }
                    return@Thread
                }
                if (detail != null && epNo > 0) matchingSourceEpisode(detail, epNo)?.let {
                    near = EpisodeList(detail, it, EpisodeCandidate(vodId, conf, "已知源"))
                }
            }

            // 第二步：已知源没命中（没带 vodId，或者地址变了）才去搜同行。
            // 候选：已知源优先，其次是搜索里片名一致的（去重，最多试 5 个，别把采集站打爆）
            val candidates = ArrayList<EpisodeCandidate>()
            if (vodId.isNotEmpty() && sourceUrl.isNotEmpty() &&
                (!childScope || enabled.any { it.url == sourceUrl })) {
                candidates.add(EpisodeCandidate(vodId, confOf(sourceUrl, sourceName.ifEmpty { "已知源" }), "已知源"))
            }
            if (name.isNotEmpty() && enabled.isNotEmpty()) {
                val hits = runCatching { api.search(name, enabled) }.getOrNull()?.items.orEmpty()
                hits.filter { workMatch(name, workYear, workType, it) != WorkMatch.DIFFERENT }
                    .distinctBy { it.sourceUrl }
                    .take(5)
                    .forEach { h ->
                        if (candidates.none { it.conf.url == h.sourceUrl }) {
                            candidates.add(
                                EpisodeCandidate(h.vodId, confOf(h.sourceUrl, h.sourceName), h.sourceName),
                            )
                        }
                    }
            }

            for (c in candidates) {
                val detail = runCatching { detailOf(c.vodId, c.conf, api) }.getOrNull() ?: continue
                val eps = detail.episodes
                if (eps.isEmpty()) continue
                if (eps.size > 1) cache.put(server, c.conf.url, c.vodId, eps, detail.episodeLabels)
                val i = eps.indexOfFirst { it == playing }
                if (i >= 0) {
                    hit = EpisodeList(detail, i, c)
                    break                       // 精确命中，立刻停手
                }
                // 没命中：只有"集数装得下当前集号"的源，才可能是同一部剧
                if (near == null && epNo > 0) matchingSourceEpisode(detail, epNo)?.let {
                    near = EpisodeList(detail, it, c)
                }
            }

            runOnUiThread {
                resolvingEpisodes = false
                val exact = hit
                val loose = near
                var ok = false
                when {
                    isFinishing || isDestroyed || sourceSwitchJob != null || currentUrl() != playing -> onDone(false)
                    exact != null -> {
                        adoptSeriesList(
                            exact.episodes, exact.current, exact.cand.vodId, exact.cand.conf,
                            keepPosition = true,
                            inPlace = silent,
                            labels = exact.detail.episodeLabels,
                        )
                        ok = true
                    }
                    loose != null -> {
                        // 地址一条都对不上，说明这不是同一个源。换源会改变播放内容，
                        // 必须用户自己点，不能替他决定（否则就会出现"1180 集变 218 集"）。
                        // 静默回查时不问 —— 用户没点选集，跳个「要不要换源」的窗太突兀，
                        // 下次他点「选集」时这条兜底还在。
                        if (!silent) {
                            playerDialogBuilder()
                                .setTitle("当前源查不到分集列表")
                                .setMessage(
                                    "这个播放地址所属的源没有整季列表。\n\n" +
                                        "同名剧在「${loose.cand.label}」有 ${loose.episodes.size} 集，" +
                                        "可以从第 ${loose.current + 1} 集接着看。\n\n" +
                                        "切过去会重新加载这一集，当前播放位置不保留。",
                                )
                                .setPositiveButton("换到该源") { _, _ ->
                                    adoptSeriesList(
                                        loose.episodes, loose.current, loose.cand.vodId, loose.cand.conf,
                                        keepPosition = false,
                                        labels = loose.detail.episodeLabels,
                                    )
                                    showEpisodePicker()
                                }
                                .setNegativeButton("继续看当前这集", null)
                                .show()
                        }
                        onDone(false)
                    }
                    else -> {
                        if (!silent) {
                            toast(
                                if (epNo > 0) "没找到含第 $epNo 集的同一片源，只能播当前这一集"
                                else "没找到这部剧的分集列表，只能播当前这一集",
                            )
                        }
                        onDone(false)
                    }
                }
                // 回查期间点了选集、排队等着的那几个调用方，一起通知（否则面板会一直转）
                if (pendingEpisodeCallbacks.isNotEmpty()) {
                    val waiting = pendingEpisodeCallbacks.toList()
                    pendingEpisodeCallbacks.clear()
                    waiting.forEach { it(ok) }
                }
            }
        }.start()
    }

    /**
     * 缓存已经用上了，后台再悄悄核对一次：
     *   · 当前这集还在 → 更新缓存；如果只是尾部多了几集，直接把新的追加进播放列表
     *     （不 setMediaItems、不重载，画面不闪）
     *   · 当前这集没了 / 片源换了 → 什么都不动，绝不把正在播的内容切走
     */
    private fun refreshEpisodesInBackground(
        server: String,
        conf: SourceConfig,
        id: String,
        playing: String,
        cached: EpisodeCache.Entry,
    ) {
        Thread {
            val api = Api(server).apply { restoreCookie(prefs.cookie) }
            val detail = runCatching { detailOf(id, conf, api) }.getOrNull() ?: return@Thread
            val eps = detail.episodes
            if (eps.size <= 1) return@Thread
            if (!eps.contains(playing)) return@Thread
            EpisodeCache(this).put(server, conf.url, id, eps, detail.episodeLabels)
            if (eps == cached.urls && detail.episodeLabels == cached.labels) return@Thread
            runOnUiThread {
                val p = player ?: return@runOnUiThread
                if (isFinishing || isDestroyed || sourceSwitchJob != null) return@runOnUiThread
                val cur = urls
                // 老列表必须整体是新列表的前缀：否则集号可能错位，宁可不追加
                if (conf.url == sourceUrl && id == vodId && eps.size >= cur.size && eps.take(cur.size) == cur) {
                    val tail = eps.subList(cur.size, eps.size).map { mediaItemOf(it) }
                    urls = eps
                    if (detail.episodeLabels.any { sourceEpisodeNumber(it) > 0 }) {
                        episodeNumbers = detail.episodeLabels.map(::sourceEpisodeNumber).toIntArray()
                    }
                    if (tail.isNotEmpty()) p.addMediaItems(cur.size, tail)
                }
            }
        }.start()
    }

    /**
     * 把当前的单集播放替换成整季列表。
     * @param keepPosition 只有"同一个播放地址"才能保留播放位置，否则从该集开头播
     * @param inPlace 静默回查专用：不重新 setMediaItems，只把「前面 / 后面」两段插进播放列表，
     *   正在播的那条媒体项原地不动 —— 画面不闪、不重新缓冲，用户察觉不到列表已经变成整季
     */
    private fun adoptSeriesList(
        list: List<String>,
        index: Int,
        newVodId: String,
        conf: SourceConfig,
        keepPosition: Boolean,
        inPlace: Boolean = false,
        quiet: Boolean = false,
        labels: List<String> = emptyList(),
    ) {
        val p = player ?: return
        val pos = if (keepPosition) p.currentPosition.coerceAtLeast(0L) else 0L
        val idx = index.coerceIn(0, list.size - 1)
        // 只有「当前正在播的那条就是新列表里的第 idx 条」时才允许拼接，
        // 否则换的是别的源，播放内容都不一样了，必须老老实实重建
        val splice = inPlace && keepPosition && urls.size == 1 &&
            list.getOrNull(idx) == urls.firstOrNull() && p.mediaItemCount == 1
        val previousEpisode = if (keepPosition && historyOnly) savedEpisodeIndex(currentIndex) else -1
        urls = list
        historyOnly = false
        episodeNumbers = IntArray(list.size) { labels.getOrNull(it)?.let(::sourceEpisodeNumber) ?: 0 }
        if (previousEpisode >= 0 && episodeNumbers[idx] == 0) {
            if (episodeNumbers.none { it > 0 } && previousEpisode != idx) episodeNumbers.fill(-1)
            episodeNumbers[idx] = previousEpisode + 1
        }
        currentIndex = idx
        if (newVodId.isNotEmpty()) vodId = newVodId
        if (conf.url.isNotEmpty()) {
            sourceUrl = conf.url
            sourceName = conf.name
            if (isTvDevice) TvVodDiagnostics.source(tvDiagnosticToken, sourceName, sourceUrl, prefs.sources())
        }
        if (seriesName.isEmpty()) seriesName = parseSeriesName(singleLabel)
        if (seriesTitle == singleLabel) seriesTitle = seriesName.ifEmpty { singleLabel }
        // 先把剧集信息写进历史，下一次续播就不用再回查
        persistProgress()

        if (splice) {
            // 先补后面再补前面：插到当前项之前会让 currentMediaItemIndex 自动前移，
            // 顺序反了的话两次插入的偏移会叠在一起，容易算错
            val after = list.subList(idx + 1, list.size).map { mediaItemOf(it) }
            val before = list.subList(0, idx).map { mediaItemOf(it) }
            if (after.isNotEmpty()) p.addMediaItems(p.mediaItemCount, after)
            if (before.isNotEmpty()) p.addMediaItems(0, before)
            // ExoPlayer 会自动调整当前下标，这里只做一次防御性核对
            if (p.currentMediaItemIndex != idx) p.seekTo(idx, pos)
            hasError = false
            resetAutoNextState()
            baseText = labelFor(idx)
            titleText.text = baseText
            titleText.setTextColor(android.graphics.Color.parseColor("#cbd5e1"))
            if (!quiet) toast("已识别整季：共 ${list.size} 集，播到片尾会自动接下一集")
            return
        }

        p.setMediaItems(buildMediaItems(), idx, pos)
        p.prepare()
        p.playWhenReady = true
        hasError = false
        resetAutoNextState()
        baseText = labelFor(idx)
        titleText.text = baseText
        titleText.setTextColor(android.graphics.Color.parseColor("#cbd5e1"))
        if (!quiet) toast("已恢复整季：共 ${list.size} 集（${conf.name}）")
    }

    /**
     * 「正在获取整季」的过渡面板。
     *
     * 点「选集」到拿到列表之间有个网络往返（快则半秒，慢则几秒）。这段空白期如果
     * 屏幕上什么都不出现，用户会以为没点上、反复点。所以先把面板开出来，写清楚在查
     * 哪部剧、当前第几集；查到之后 [showEpisodePicker] 会把它换成完整网格。
     */
    private fun showEpisodesLoadingPanel() {
        episodeDialog?.dismiss()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(30), dp(26), dp(30), dp(22))
        }
        box.addView(TextView(this).apply {
            text = "选集"
            setTextColor(0xFFE5E7EB.toInt())
            setTextSize(17f)
            gravity = Gravity.CENTER
        })
        box.addView(TextView(this).apply {
            text = "正在获取《${skipKey().ifEmpty { "这部剧" }}》的剧集列表…"
            setTextColor(0xFF94A3B8.toInt())
            setTextSize(14f)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(6))
        })
        val epNow = parseEpisodeNumber(singleLabel).takeIf { it > 0 } ?: (currentIndex + 1)
        box.addView(TextView(this).apply {
            text = "当前第 $epNow 集 · 拿到列表就能直接跳集"
            setTextColor(0xFF64748B.toInt())
            setTextSize(13f)
            gravity = Gravity.CENTER
        })
        box.addView(
            pagerButton("取消") { episodeDialog?.dismiss() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(16) },
        )

        val dialog = Dialog(this).apply {
            requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            setContentView(box)
            setCanceledOnTouchOutside(true)
        }
        dialog.window?.apply {
            setBackgroundDrawable(
                GradientDrawable().apply {
                    setColor(if (isTvDevice) 0xEE172723.toInt() else 0xF210141C.toInt())
                    cornerRadius = dp(14).toFloat()
                    if (isTvDevice) setStroke(dp(1), 0x447AB4A4)
                },
            )
            setLayout(
                (resources.displayMetrics.widthPixels * 0.62f).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        episodeDialog = dialog
        dialog.show()

        resolveEpisodes(onDone = { ok ->
            if (ok) {
                showEpisodePicker()
            } else {
                dialog.dismiss()
                if (episodeDialog === dialog) episodeDialog = null
            }
        })
    }

    /**
     * 选集面板。
     *
     * 用自绘的「多行 + 可聚焦 TextView」而不是 GridView：GridView 的 selector 画在子项
     * 下面，子项一旦有背景就完全看不见焦点框，电视上等于没有焦点提示。自绘每一格可以
     * 同时表达两件事 —— 「当前正在播的是哪一集」（浅绿底）和「遥控器停在哪」（白框）。
     */
    private fun showEpisodePicker() {
        if (urls.isEmpty()) return
        if (urls.size <= 1) {
            // 从观看历史 / 单集直链进来时只有一个地址，得先回查整季。
            // 以前是「toast 一句正在获取 → 干等网络 → 才弹面板」，慢网下十几秒没反应，
            // 看着就像点了没生效。现在先把面板开出来、明确写着在查什么，查到了就地换成完整列表。
            showEpisodesLoadingPanel()
            return
        }
        episodeDialog?.dismiss()

        val columns = when {
            isTvDevice -> (resources.configuration.screenWidthDp / 100).coerceIn(5, 10)
            resources.configuration.screenWidthDp >= 960 -> 12
            resources.configuration.screenWidthDp >= 720 -> 9
            resources.configuration.screenWidthDp >= 480 -> 6
            else -> 5
        }
        val cellHeight = dp(if (isTvDevice) 58 else 46)
        val gap = dp(8)
        val rowHeight = cellHeight + gap

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(26), dp(18), dp(26), dp(18))
        }
        content.addView(TextView(this).apply {
            text = "选集 · 共 ${urls.size} 集（当前第 ${currentIndex + 1} 集）"
            setTextColor(0xFFE5E7EB.toInt())
            setTextSize(if (isTvDevice) 22f else 17f)
            if (isTvDevice) setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, dp(10))
        })
        if (isTvDevice) content.addView(TextView(this).apply {
            text = "浅绿底：当前播放   ·   已看：播完   ·   未看完：有进度   ·   无记录≠未看"
            setTextColor(0xFFB4D9CC.toInt())
            setTextSize(14f)
            setPadding(0, 0, 0, dp(12))
        })

        tvPickerStates = if (isTvDevice) tvPickerEpisodeStates() else emptyList()
        epColumns = columns
        epRowHeight = rowHeight
        epPageCount = (urls.size + epPageSize - 1) / epPageSize
        // 打开面板时自动翻到当前集所在的那一页，不用手动跳到第 800 集
        epPage = (currentIndex / epPageSize).coerceIn(0, epPageCount - 1)
        epCurrentCell = null
        epContent = content

        val pagerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        epPrevBtn = pagerButton("‹ 上一页") {
            if (epPage > 0) {
                epPage--
                renderEpisodePage()
                focusEpisodePage(epFocusColumn)
            }
        }
        epNextBtn = pagerButton("下一页 ›") {
            if (epPage < epPageCount - 1) {
                epPage++
                renderEpisodePage()
                focusEpisodePage(epFocusColumn)
            }
        }
        epPrevBtn?.setOnLongClickListener {
            epPage = 0; renderEpisodePage(); focusEpisodePage(epFocusColumn); true
        }
        epNextBtn?.setOnLongClickListener {
            epPage = epPageCount - 1; renderEpisodePage(); focusEpisodePage(epFocusColumn); true
        }
        epPageLabel = TextView(this).apply {
            setTextColor(0xFF94A3B8.toInt())
            setTextSize(13f)
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
        }
        pagerRow.addView(
            epPrevBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { rightMargin = dp(8) },
        )
        pagerRow.addView(epPageLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        pagerRow.addView(
            pagerButton("跳到…") { jumpToEpisode() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { rightMargin = dp(8) },
        )
        pagerRow.addView(
            epNextBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        // 只有一页时不必占用视线
        if (isTvDevice) {
            // Only move the focus; clicking the highlighted episode is still required to play.
            val jump = tvEpisodeJump(tvPickerStates, currentIndex)
            if (jump != null) content.addView(pagerButton(jump.label) {
                val target = tvEpisodeJump(tvPickerStates, currentIndex)
                if (target != null) focusTvEpisodeIndex(target.index)
                else toast("没有可定位的集数")
            }, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(8) })
        }
        pagerRow.visibility = if (epPageCount > 1) View.VISIBLE else View.GONE
        content.addView(pagerRow)

        val gridBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        epGridBox = gridBox
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(gridBox)
        }
        epScroll = scroll
        content.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        renderEpisodePage()

        val dialog = Dialog(this).apply {
            requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            setContentView(content)
            setCanceledOnTouchOutside(true)
        }
        dialog.window?.apply {
            setBackgroundDrawable(
                GradientDrawable().apply {
                    setColor(if (isTvDevice) 0xEE172723.toInt() else 0xF210141C.toInt())
                    cornerRadius = dp(14).toFloat()
                    if (isTvDevice) setStroke(dp(1), 0x447AB4A4)
                },
            )
            setLayout(
                (resources.displayMetrics.widthPixels * 0.86f).toInt(),
                (resources.displayMetrics.heightPixels * 0.82f).toInt(),
            )
            setDimAmount(0.65f)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setGravity(Gravity.CENTER)
        }
        dialog.setOnDismissListener {
            episodeDialog = null
            updateChrome()
        }
        episodeDialog = dialog
        dialog.show()
        dialog.setOnKeyListener { _, code, ev ->
            if (ev.action == KeyEvent.ACTION_DOWN &&
                (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_M)
            ) {
                dialog.dismiss()
                true
            } else {
                false
            }
        }
        // 焦点落在当前集上，并把它滚进可视区（长篇剧集动辄上百集）
        focusEpisodePage()
    }

    /** 翻页条上的小按钮：同样用描边表示焦点，天然比自绘 selector 可靠 */
    private fun pagerButton(label: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(if (isTvDevice) 16f else 14f)
            setTextColor(0xFFE5E7EB.toInt())
            isFocusable = true
            isFocusableInTouchMode = true
            setPadding(dp(14), dp(8), dp(14), dp(8))
            if (isTvDevice) minHeight = dp(40)
            background = GradientDrawable().apply {
                setColor(if (isTvDevice) 0xFF263D37.toInt() else 0xFF20212B.toInt())
                cornerRadius = dp(8).toFloat()
            }
            setOnClickListener { onClick() }
            setOnFocusChangeListener { v, hasFocus ->
                (v as TextView).background = GradientDrawable().apply {
                    setColor(if (isTvDevice) (if (hasFocus) 0xFF416D60.toInt() else 0xFF263D37.toInt()) else 0xFF20212B.toInt())
                    cornerRadius = dp(8).toFloat()
                    if (hasFocus) setStroke(dp(3), if (isTvDevice) 0xFFC4F3CD.toInt() else 0xFFFFFFFF.toInt())
                }
            }
        }

    /** 只重建当前页的网格 —— 这是分页的全部意义：不碰另外 1000 集 */
    private fun renderEpisodePage() {
        val box = epGridBox ?: return
        box.removeAllViews()
        epCurrentCell = null
        val start = epPage * epPageSize
        val end = minOf(start + epPageSize, urls.size)
        val marked = prefs.resumeThresholdSeconds * 1000L
        val states = tvPickerStates
        (start until end).chunked(epColumns).forEach { rowIndices ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            rowIndices.forEach { idx ->
                val isCurrent = idx == currentIndex
                // 「看过」= 这一集有超过续播阈值的进度记录，在千集长剧里非常实用
                val watched = !isCurrent && prefs.resumeEnabled &&
                    prefs.progressOf(urls[idx]) > marked
                val state = states.getOrNull(idx)
                val cell = TextView(this).apply {
                    text = if (state != null) (idx + 1).toString() + "\n" + state.label else if (watched) (idx + 1).toString() + "·" else (idx + 1).toString()
                    tag = idx
                    gravity = Gravity.CENTER
                    setTextSize(if (isTvDevice) 14f else 15f)
                    isFocusable = true
                    isFocusableInTouchMode = true
                    layoutParams = LinearLayout.LayoutParams(0, dp(if (isTvDevice) 58 else 46), 1f).apply {
                        rightMargin = dp(8)
                    }
                    setOnClickListener {
                        switchEpisode(idx)
                        episodeDialog?.dismiss()
                    }
                    styleEpisodeCell(this, isCurrent, watched, false, state)
                    setOnFocusChangeListener { v, hasFocus ->
                        if (hasFocus) epFocusColumn = (idx - start) % epColumns
                        styleEpisodeCell(v as TextView, isCurrent, watched, hasFocus, state)
                    }
                }
                if (isCurrent) epCurrentCell = cell
                row.addView(cell)
            }
            // 补齐空位，保证每格等宽
            repeat(epColumns - rowIndices.size) {
                row.addView(View(this), LinearLayout.LayoutParams(0, dp(46), 1f))
            }
            box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, epRowHeight))
        }
        epPageLabel?.text = "第 ${epPage + 1}/${epPageCount} 页 · 第 ${start + 1}–${end} 集（长按翻页到首页/末页）"
        val multi = epPageCount > 1
        epPrevBtn?.apply {
            alpha = if (multi && epPage > 0) 1f else 0.35f
            isEnabled = multi
        }
        epNextBtn?.apply {
            alpha = if (multi && epPage < epPageCount - 1) 1f else 0.35f
            isEnabled = multi
        }
    }

    /** 把焦点放到「当前集」；若当前集不在本页，则放到本页第一格 */
    private fun focusEpisodePage(preferredColumn: Int? = null) {
        val box = epGridBox ?: return
        epContent?.post {
            val firstRow = box.getChildAt(0) as? ViewGroup
            val target = if (preferredColumn != null) {
                (firstRow?.getChildAt(preferredColumn.coerceAtMost((firstRow.childCount - 1).coerceAtLeast(0))) as? TextView)
                    ?: (firstRow?.getChildAt(0) as? TextView)
            } else epCurrentCell ?: (firstRow?.getChildAt(0) as? TextView)
            target?.requestFocus()
            val idx = (target?.tag as? Int) ?: (epPage * epPageSize)
            val rowInPage = ((idx - epPage * epPageSize) / epColumns).coerceAtLeast(0)
            epScroll?.scrollTo(0, maxOf(0, rowInPage * epRowHeight - epRowHeight * 2))
        }
    }

    private fun focusTvEpisodeIndex(index: Int) {
        if (index !in urls.indices) return
        epPage = index / epPageSize
        renderEpisodePage()
        val offset = index - epPage * epPageSize
        val targetRow = offset / epColumns
        val targetCol = offset % epColumns
        epContent?.post {
            val row = epGridBox?.getChildAt(targetRow) as? ViewGroup
            (row?.getChildAt(targetCol) as? TextView)?.requestFocus()
            epScroll?.scrollTo(0, maxOf(0, targetRow * epRowHeight - epRowHeight * 2))
        }
    }

    /** 千集长剧：直接输入集数跳过去，不用一页页翻 */
    private fun jumpToEpisode() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            if (isTvDevice) { setTextColor(Color.WHITE); setHintTextColor(0xFFB4D9CC.toInt()) }
            hint = "1 – ${urls.size}"
            setText("${currentIndex + 1}")
            setSelectAllOnFocus(true)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
            addView(TextView(this@PlayerActivity).apply {
                text = "跳到第几集？（共 ${urls.size} 集）"
                setTextColor(0xFFE5E7EB.toInt())
                setTextSize(15f)
            })
            addView(input)
        }
        playerDialogBuilder()
            .setTitle("跳到指定集")
            .setView(box)
            .setPositiveButton("跳过去") { _, _ ->
                val n = input.text.toString().trim().toIntOrNull()
                if (n == null || n < 1 || n > urls.size) {
                    toast("请输入 1 – ${urls.size} 之间的集数")
                    return@setPositiveButton
                }
                epPage = (n - 1) / epPageSize
                renderEpisodePage()
                val offset = n - 1 - epPage * epPageSize
                val targetRow = (offset / epColumns)
                val targetCol = offset % epColumns
                epContent?.post {
                    val row = epGridBox?.getChildAt(targetRow) as? ViewGroup
                    (row?.getChildAt(targetCol) as? TextView)?.requestFocus()
                    epScroll?.scrollTo(0, maxOf(0, targetRow * epRowHeight - epRowHeight * 2))
                }
            }
            .setNegativeButton("取消", null)
            .show().also(::styleTvPlayerDialog)
    }

    /** 一格选集按钮的三态样式：当前集浅绿底、「看过」暗绿底、焦点白框 + 轻微放大 */
    private fun styleEpisodeCell(cell: TextView, isCurrent: Boolean, watched: Boolean, focused: Boolean, state: TvEpisodeState? = null) {
        cell.background = GradientDrawable().apply {
            setColor(
                when {
                    isCurrent -> if (isTvDevice) 0xFFBFE8D5.toInt() else 0xFFD9F5A9.toInt()
                    state == TvEpisodeState.FINISHED -> 0xFF28473B.toInt()
                    state == TvEpisodeState.PARTIAL -> 0xFF54472C.toInt()
                    state == TvEpisodeState.UNWATCHED -> 0xFF2D3C52.toInt()
                    watched && !isTvDevice -> 0xFF1F2E24.toInt()
                    else -> if (isTvDevice) 0xFF263D37.toInt() else 0xFF20212B.toInt()
                },
            )
            cornerRadius = dp(8).toFloat()
            if (focused) setStroke(dp(if (isTvDevice) 3 else 4), 0xFFFFFFFF.toInt())
            else if (state == TvEpisodeState.FINISHED || (watched && !isTvDevice)) setStroke(dp(2), 0xFF2F6B45.toInt())
        }
        cell.setTextColor(
            when {
                isCurrent -> 0xFF17321B.toInt()
                state == TvEpisodeState.FINISHED -> 0xFF8FD3A8.toInt()
                state == TvEpisodeState.PARTIAL -> 0xFFFFD68B.toInt()
                state == TvEpisodeState.UNWATCHED -> 0xFFB7D6FF.toInt()
                watched && !isTvDevice -> 0xFF8FD3A8.toInt()
                else -> 0xFFE5E7EB.toInt()
            },
        )
        val s = if (focused && !isTvDevice) 1.06f else 1f
        cell.scaleX = s
        cell.scaleY = s
    }

    /** 切到指定集：先存当前进度，再按该集自己的续播点起播。 */
    private fun switchEpisode(index: Int, fromOutro: Boolean = false) {
        val p = player ?: return
        if (index !in urls.indices) return
        if (!ChildrenQuota.canPlay(this, p)) { toast("今日儿童时间已用完"); return }
        if (isTvDevice) cancelTvSeek()
        persistProgress()
        if (isTvDevice && index != currentIndex) {
            tvEpisodeFrameUrl = urls[index]
            tvEpisodeFrameStart = TvPerf.begin(TvPerf.Metric.EPISODE_FIRST_FRAME)
        }
        recoveryPoint = null
        awaitingNetwork = false
        tvRecoveryStart = -1L
        val target = urls[index]
        val resume = resumePositionOf(target, index)
        val threshold = prefs.resumeThresholdSeconds * 1000L
        val start = nextEpisodeStart(fromOutro, resume, threshold, prefs.skipIntroEnabled, activeSkipMarks().intro?.position ?: 0L)
        val startAt = start.position
        val awaitIntro = start.awaitIntro
        startAfterIntroIndex = if (awaitIntro) index else null
        if (awaitIntro) p.pause()

        currentIndex = index
        hasError = false
        resetAutoNextState()
        baseText = labelFor(index)
        titleText.text = baseText
        titleText.setTextColor(android.graphics.Color.parseColor("#cbd5e1"))
        // 缓冲提示交给延迟逻辑：卡住超过 700ms 才显示，秒开不闪大字
        bufferingText.visibility = View.GONE
        speedText.visibility = View.GONE
        p.seekTo(index, startAt)
        if (!awaitIntro) p.play()
        else if (p.playbackState == Player.STATE_READY) handler.post { applyAutoIntroSkipWhenReady() }
        updateChrome()
        showProgress()
        toast(
            if (startAt > 0) "第 ${index + 1} 集 · 从上次位置继续"
            else "第 ${index + 1} 集",
        )
    }


    /** 解码方式：0 自动 / 1 强制软解 / 2 强制硬解 / 3 硬解优先（默认） */
    private fun buildRenderers(): DefaultRenderersFactory {
        val factory = DefaultRenderersFactory(applicationContext).setEnableDecoderFallback(true)
        // 全局设置优先；此外「这部剧以前硬解失败过」也走软解（只影响这一部）。
        // 0 和 3 都属于「会自动挑硬解」的档位，所以要一并让本剧软解标记生效，
        // 否则默认档改成 3 之后，历史标记会被忽略、每次进这一集都重新撞一次硬解失败。
        var mode = prefs.decodeMode
        if ((mode == 0 || mode == 3) && prefs.softDecodeFor(skipKey())) mode = 1
        if (mode != 0) {
            factory.setMediaCodecSelector { mime, secure, tunneling ->
                val all = MediaCodecUtil.getDecoderInfos(mime, secure, tunneling)
                when (mode) {
                    1 -> all.filterNot { it.hardwareAccelerated }
                    2 -> all.filter { it.hardwareAccelerated }.ifEmpty { all }
                    // 3 硬解优先：只是排序，软解仍留在候选里。
                    // 硬解初始化失败时 setEnableDecoderFallback 会顺着列表换到下一个解码器，
                    // 也就是软解，全程在播放器内部完成 —— 不报错、不闪屏、不重建 Activity。
                    else -> all.sortedByDescending { it.hardwareAccelerated }
                }
            }
        }
        return factory
    }

    /* ------------------------------------------------------------ 进度与退出 */

    private fun queueTvSeek(deltaMs: Long) {
        val p = player ?: return
        if (sourceSwitchJob != null || !p.isCurrentMediaItemSeekable || p.currentMediaItemIndex != currentIndex) return
        val now = SystemClock.uptimeMillis()
        val base = if (pendingSeek >= 0) pendingSeek else p.currentPosition
        val delay = tvSeekBurst.queue(now, currentUrl(), base, deltaMs, p.duration, currentIndex)
        pendingSeek = tvSeekBurst.targetMs
        handler.removeCallbacks(clearPendingSeek)
        handler.removeCallbacks(flushTvSeek)
        handler.postDelayed(flushTvSeek, delay)
        showProgress()
    }

    private fun commitTvSeek() {
        handler.removeCallbacks(flushTvSeek)
        val p = player
        val target = tvSeekBurst.take(currentUrl(), currentIndex)
        if (target == null || p == null || sourceSwitchJob != null ||
            p.currentMediaItemIndex != currentIndex || !p.isCurrentMediaItemSeekable) {
            pendingSeek = -1L
            return
        }
        val duration = p.duration
        val actual = if (duration > 0) target.coerceIn(0L, duration) else target.coerceAtLeast(0L)
        pendingSeek = actual
        p.seekTo(actual)
        handler.removeCallbacks(clearPendingSeek)
        handler.postDelayed(clearPendingSeek, 1_500L)
    }

    private fun cancelTvSeek() {
        handler.removeCallbacks(flushTvSeek)
        handler.removeCallbacks(clearPendingSeek)
        tvSeekBurst.cancel()
        pendingSeek = -1L
    }

    private fun remoteSeekBy(deltaMs: Long) {
        if (isTvDevice) queueTvSeek(deltaMs) else seekBy(deltaMs)
    }

    private fun seekBy(deltaMs: Long) {
        val p = player ?: return
        val dur = p.duration.coerceAtLeast(0)
        val base = if (pendingSeek >= 0) pendingSeek else p.currentPosition
        val raw = base + deltaMs
        val target = if (dur > 0) raw.coerceIn(0, dur) else raw.coerceAtLeast(0)
        pendingSeek = target
        p.seekTo(target)
        handler.removeCallbacks(clearPendingSeek)
        handler.postDelayed(clearPendingSeek, 1_500)
        showProgress()
    }

    private fun currentUrl(): String = urls.getOrNull(currentIndex).orEmpty()

    private fun labelFor(index: Int): String {
        // 只有一个地址：显示传进来的原始标题（历史记录里那句"海贼王 · 第 1135/1180 集"）
        if (urls.size <= 1) return singleLabel.ifEmpty { seriesTitle }.ifEmpty { "正在播放" }
        val episode = episodeNumbers.getOrNull(index) ?: 0
        if (episode > 0 && episode != index + 1) return "$seriesTitle · 第 $episode 集"
        return "$seriesTitle · 第 ${index + 1}/${urls.size} 集"
    }

    private fun markTvEpisodeFinished(index: Int) {
        if (!isTvDevice) return
        val url = urls.getOrNull(index) ?: return
        prefs.recordTvEpisodeEvidence(url, workProgressSeries(skipKey(), workYear), sourceUrl, vodId, TvEpisodeState.FINISHED)
    }

    private fun tvPickerEpisodeStates(): List<TvEpisodeState> =
        prefs.tvEpisodeStates(urls, workProgressSeries(skipKey(), workYear), sourceUrl, vodId)

    private fun persistProgress(force: Boolean = false) {
        if (sourceSwitchJob != null) return
        val p = player ?: return
        lastPersistAt = SystemClock.uptimeMillis()
        if (force || p.isPlaying || p.playbackState == Player.STATE_READY) {
            val url = currentUrl()
            if (url.isEmpty()) return
            if (p.currentMediaItemIndex != currentIndex) return
            if (isTvDevice && tvCompletedItem == tvCurrentItem()) {
                // Do not overwrite cleared end-of-item progress with a paused last-frame snapshot.
                if (p.playbackState == Player.STATE_ENDED || p.duration <= 0L || p.duration - p.currentPosition <= 1000L) return
                tvCompletedItem = null // a deliberate seek/replay before the end
            }
            val valid = p.playbackState == Player.STATE_READY && p.playerError == null
            if (isTvDevice && valid && recoveryPoint == null) {
                tvEpisodeSnapshot(p.currentPosition, p.duration)?.let { state ->
                    prefs.recordTvEpisodeEvidence(url, workProgressSeries(skipKey(), workYear), sourceUrl, vodId, state)
                }
            }
            val recovering = recoveryPoint?.takeIf { it.matches(url, currentIndex) }
            val position = if (recovering != null && (!valid || p.currentPosition < recovering.positionMs - 1000L)) recovering.positionMs else recoveryPosition(
                p.currentPosition, lastSafePosition.takeIf { lastSafeUrl == url } ?: 0L, prefs.progressOf(url), valid)
            if (!valid && position == 0L) return
            val episode = savedEpisodeIndex(currentIndex)
            val entry = if (position > 5_000L) HistoryEntry(
                title = labelFor(currentIndex),
                playUrl = url,
                positionMs = position,
                durationMs = p.duration.coerceAtLeast(0L),
                updatedAt = System.currentTimeMillis(),
                cover = coverUrl,
                seriesTitle = seriesTitle,
                vodId = vodId,
                sourceUrl = sourceUrl,
                sourceName = sourceName,
                episodeIndex = episode,
                year = workYear,
                typeName = workType,
            ) else null
            prefs.savePlaybackSnapshot(url, workProgressSeries(skipKey(), workYear), episode, position, entry)
        }
    }

    private fun formatTime(ms: Long): String {
        val total = ms / 1000
        return "%d:%02d".format(total / 60, total % 60)
    }

    private fun hideSystemUi() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!isTvDevice || !::actionScroll.isInitialized) return
        if (hasFocus) extendActionTimeout() else handler.removeCallbacks(hideActions)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!isTvDevice) return super.dispatchKeyEvent(event)
        val code = event.keyCode
        if (event.action == KeyEvent.ACTION_UP) {
            val direct = tvDirectKeys.remove(code)
            if (code == tvCapturedKey) {
                tvCapturedKey = KeyEvent.KEYCODE_UNKNOWN
                return true
            }
            if (direct) return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        if (code == tvCapturedKey && event.repeatCount > 0) return true
        tvLastInputAt = SystemClock.uptimeMillis()
        if (locked || errorActions != null) return super.dispatchKeyEvent(event)
        if (tvNextPanel?.visibility == View.VISIBLE) {
            when (code) {
                KeyEvent.KEYCODE_BACK -> { if (event.repeatCount == 0) { tvCapturedKey = code; cancelAutoNext() }; return true }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP -> { tvNextPlay?.requestFocus(); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN -> { tvNextCancel?.requestFocus(); return true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (event.repeatCount == 0) { tvCapturedKey = code; if (tvNextCancel?.hasFocus() == true) cancelAutoNext() else playTvNextNow() }
                    return true
                }
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_M -> {
                    if (event.repeatCount == 0) { tvCapturedKey = code; cancelAutoNext(); showActions() }; return true
                }
                KeyEvent.KEYCODE_MEDIA_NEXT -> { if (event.repeatCount == 0) { tvCapturedKey = code; playTvNextNow() }; return true }
                else -> if (TvRemoteKeys.isPlaybackKey(code)) return true
            }
        }
        if (isActionBarVisible()) {
            extendActionTimeout()
            when (code) {
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_M -> {
                    if (event.repeatCount == 0) {
                        tvCapturedKey = code
                        closeActionBar()
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val index = actionBar.indexOfChild(actionBar.findFocus())
                    val step = if (code == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                    if (index < 0) actionBar.getChildAt(tvLastActionIndex)?.requestFocus()
                    else {
                        var i = index + step
                        while (i in 0 until actionBar.childCount) {
                            val next = actionBar.getChildAt(i)
                            if (next.isShown && next.isEnabled && next.isFocusable && next.requestFocus()) break
                            i += step
                        }
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> return true
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (!actionBar.hasFocus()) {
                        actionBar.getChildAt(tvLastActionIndex)?.requestFocus()
                        tvCapturedKey = code
                        return true
                    }
                }
            }
        }
        // A held OK/menu/back/episode key must not repeatedly trigger a button or toggle playback.
        if (event.repeatCount > 0 && TvRemoteKeys.isOneShot(code)) return true
        if (tvSeekBurst.isPending && TvRemoteKeys.isOneShot(code)) commitTvSeek()
        // With no menu, arrows belong to playback rather than Android focus search.
        if (!isActionBarVisible() && TvRemoteKeys.isPlaybackKey(code)) {
            val handled = onKeyDown(code, event)
            if (handled) tvDirectKeys.add(code)
            return handled
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // 手机上只有左侧锁图标能解锁；电视没有触屏，保留返回键解锁。
        if (locked) {
            when (keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    if (isTvDevice) unlockScreen() else lockHint()
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_UP,
                KeyEvent.KEYCODE_VOLUME_DOWN,
                KeyEvent.KEYCODE_VOLUME_MUTE,
                -> return super.onKeyDown(keyCode, event)
                else -> {
                    lockHint()
                    return true
                }
            }
        }

        if (keyCode == KeyEvent.KEYCODE_BACK) {
            onBackPressed()
            return true
        }

        // 全屏纯净模式：按键先把控制条/操作栏唤出来，本次按键不执行动作（避免全屏时误操作）。
        if (pureMode && !isActionBarVisible() && (!isTvDevice || !progressRow.isShown)) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP,
                KeyEvent.KEYCODE_VOLUME_DOWN,
                KeyEvent.KEYCODE_VOLUME_MUTE,
                -> return super.onKeyDown(keyCode, event)
                else -> {
                    if (isTvDevice) tvCapturedKey = keyCode
                    showProgress()
                    if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                        keyCode == KeyEvent.KEYCODE_MENU ||
                        keyCode == KeyEvent.KEYCODE_M
                    ) {
                        showActions()
                    }
                    return true
                }
            }
        }

        val p = player ?: return super.onKeyDown(keyCode, event)

        // 操作栏打开时：按键全部交给菜单（按钮可聚焦、可点击）
        if (isActionBarVisible()) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                handler.removeCallbacks(hideActions)
                handler.postDelayed(hideActions, HIDE_ACTIONS_DELAY_MS)
                when (keyCode) {
                    KeyEvent.KEYCODE_MENU,
                    KeyEvent.KEYCODE_M,
                    -> {
                        hideActions.run()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        // 已经在操作栏上，再按下键就收起
                        hideActions.run()
                        return true
                    }
                }
            }
            return false
        }

        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE,
            -> {
                if (p.isPlaying) p.pause() else if (ChildrenQuota.canPlay(this, p)) p.play()
                showProgress()
                true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (isTvDevice) showTvQuickPanel() else showSpeedMenu()
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                showActions()
                true
            }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_M -> {
                showActions()
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                remoteSeekBy(if (event.repeatCount > 0) 15_000L else 10_000L)
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                remoteSeekBy(if (event.repeatCount > 0) -15_000L else -10_000L)
                true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                remoteSeekBy(30_000L)
                true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                remoteSeekBy(-30_000L)
                true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (p.hasNextMediaItem()) {
                    p.seekToNextMediaItem()
                    showProgress()
                }
                true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (p.hasPreviousMediaItem()) {
                    p.seekToPreviousMediaItem()
                    showProgress()
                }
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onBackPressed() {
        if (isTvDevice && tvNextCountdown.item != null) { cancelAutoNext(); return }
        if (locked) {
            if (isTvDevice) unlockScreen() else lockHint()
            return
        }
        exitPlayback()
    }

    private fun exitPlayback() {
        if (isFinishing || isDestroyed) return
        if (isTvDevice && tvSeekBurst.isPending) commitTvSeek()
        player?.pause()
        persistProgress()
        setResult(RESULT_CANCELED)
        finish()
    }

    private data class PlaybackAlternative(
        val source: SourceConfig,
        val vodId: String,
        val detail: Detail,
        val index: Int,
        val item: SearchItem,
        val match: WorkMatch,
    )

    private fun findPlaybackAlternative(
        api: Api,
        source: SourceConfig,
        title: String,
        year: String,
        type: String,
        episode: Int,
        playing: String,
        evidence: TvSourceLookupEvidence? = null,
    ): PlaybackAlternative? {
        val titleKey = sourceTitleKey(title)
        val keyword = sourceSearchKeyword(title).ifEmpty { title }
        fun matches(items: List<SearchItem>) = items.filter { workMatch(title, year, type, it) != WorkMatch.DIFFERENT }
        val directMatches = if (DirectCms.shouldTryDirect(source)) {
            matches(runCatching { DirectCms.search(source, keyword) }.getOrDefault(emptyList()))
        } else emptyList()
        val hits = directMatches.ifEmpty {
            val result = api.search(keyword, listOf(source), 8_000)
            // The server may return failure records rather than throw.
            if (result.failures > 0) evidence?.requestFailed()
            matches(result.items)
        }
        if (hits.isEmpty()) evidence?.noMatch()
        var uncertain: PlaybackAlternative? = null
        for (hit in hits.distinctBy { it.vodId }) {
            if (SearchConnections.currentCancelled()) return null
            val detail = runCatching { detailOf(hit.vodId, source, api) }
                .onFailure { evidence?.requestFailed(it) }.getOrNull() ?: continue
            if (detail.info.title.isNotBlank() && sourceTitleKey(detail.info.title) != titleKey) {
                evidence?.noMatch()
                continue
            }
            val item = hit.copy(year = detail.info.year.ifBlank { hit.year })
            val identityMatch = workMatch(title, year, type, item)
            if (identityMatch == WorkMatch.DIFFERENT) { evidence?.noMatch(); continue }
            val index = matchingSourceEpisode(detail, episode) ?: run { evidence?.noEpisode(); -1 }
            if (index < 0) continue
            val url = detail.episodes.getOrNull(index) ?: run { evidence?.noEpisode(); "" }
            if (url.isEmpty()) continue
            if (url != playing && (url.startsWith("https://", true) || url.startsWith("http://", true))) {
                val hasEpisodeLabel = detail.episodeLabels.getOrNull(index)?.let(::sourceEpisodeNumber) == episode
                val match = if (hasEpisodeLabel || detail.episodes.size == 1) identityMatch else WorkMatch.UNCERTAIN
                val alternative = PlaybackAlternative(source, hit.vodId, detail, index, item, match)
                if (match == WorkMatch.VERIFIED) return alternative
                if (uncertain == null) uncertain = alternative
            } else evidence?.noAlternativeLink()
        }
        return uncertain
    }

    private var switchFirstFrameUrl: String? = null

    private suspend fun awaitAlternativePlayback(
        p: ExoPlayer, url: String, position: Long,
        onPhase: ((TvSourceTrialPhase) -> Unit)? = null,
    ): TvSourceTrialResult {
        var phase = TvSourceTrialPhase.WAIT_READY
        fun updatePhase(next: TvSourceTrialPhase) {
            phase = next
            onPhase?.invoke(next)
        }
        updatePhase(phase)
        fun playerFailure(): TvSourceTrialResult =
            if (p.playerError?.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
                TvSourceTrialResult.NETWORK_TIMEOUT else TvSourceTrialResult.PLAYBACK_ERROR
        return withTimeoutOrNull(7_000L) {
            while (p.playerError == null && p.playbackState == Player.STATE_BUFFERING) delay(100L)
            if (p.playerError != null) return@withTimeoutOrNull playerFailure()
            if (p.playbackState != Player.STATE_READY) return@withTimeoutOrNull TvSourceTrialResult.NOT_READY
            if (p.isCurrentMediaItemLive) return@withTimeoutOrNull TvSourceTrialResult.NOT_VOD
            updatePhase(TvSourceTrialPhase.CHECK_POSITION)
            if (position > 0 && (!p.isCurrentMediaItemSeekable ||
                    (p.duration != C.TIME_UNSET && p.duration <= position))) return@withTimeoutOrNull TvSourceTrialResult.POSITION_UNSUPPORTED
            val start = p.currentPosition
            if (kotlin.math.abs(start - position) > 250L) return@withTimeoutOrNull TvSourceTrialResult.POSITION_MISMATCH
            if (!ChildrenQuota.canPlay(this@PlayerActivity, p)) return@withTimeoutOrNull TvSourceTrialResult.QUOTA
            p.play()
            updatePhase(TvSourceTrialPhase.WAIT_FIRST_FRAME)
            while (p.playerError == null && p.playWhenReady && p.playbackState != Player.STATE_ENDED) {
                val audioOnly = !p.currentTracks.containsType(C.TRACK_TYPE_VIDEO) &&
                    p.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO)
                if (p.isPlaying && p.currentPosition > start + 100L && (switchFirstFrameUrl == url || audioOnly)) {
                    return@withTimeoutOrNull TvSourceTrialResult.SUCCESS
                }
                delay(100L)
            }
            if (p.playerError != null) playerFailure() else TvSourceTrialResult.STOPPED
        } ?: if (phase == TvSourceTrialPhase.WAIT_FIRST_FRAME) TvSourceTrialResult.NO_FIRST_FRAME else TvSourceTrialResult.READY_TIMEOUT
    }

    private fun switchPlaybackSource() {
        if (isTvDevice && tvSeekBurst.isPending) commitTvSeek()
        val p = player ?: return
        if (sourceSwitchJob != null || isFinishing || isDestroyed) return
        val title = seriesName.ifEmpty { parseSeriesName(singleLabel) }
        val playing = currentUrl()
        val index = currentIndex
        val originalUrls = urls
        val episode = savedEpisodeIndex(index) + 1
        val configuredSources = prefs.sources()
        val sources = configuredSources.filter { it.enabled && !it.isAdult && it.url != sourceUrl }.distinctBy { it.url }
        if (title.isBlank() || playing.isBlank() || p.isCurrentMediaItemLive || sources.isEmpty()) {
            toast("没有可切换的其他播放源")
            return
        }
        if (episode <= 0) {
            toast("当前集号未知，请先从详情页选集")
            return
        }
        if (!hasActiveNetwork(this)) {
            toast("网络未连接，暂时无法换源")
            return
        }

        if (isChildPlayback() && !ChildrenQuota.canPlay(this, p)) {
            toast("今日儿童时间已用完")
            return
        }
        val position = recoveryPoint?.takeIf { it.matches(playing, index) }?.positionMs
            ?: recoveryPosition(p.currentPosition, lastSafePosition.takeIf { lastSafeUrl == playing } ?: 0L, prefs.progressOf(playing), p.playbackState == Player.STATE_READY)
        val season = seasonKey()
        val originalDuration = p.duration
        if (p.playerError != null || stalledSourceUrl == playing) {
            prefs.recordPlaybackSourceFailure(season, sourceUrl)
        }
        val preferred = prefs.preferredPlaybackSource(season)
        val now = System.currentTimeMillis()
        val ranked = sources.groupBy {
            sourcePriority(it.url, preferred, prefs.playbackSourceFailedAt(season, it.url), now)
        }
        val wasPlaying = recoveryPoint?.takeIf { it.matches(playing, index) }?.shouldPlay ?: p.playWhenReady
        val originalPauseAtEnd = p.pauseAtEndOfMediaItems
        val sleepDeadline = sleepUntil
        persistProgress(force = true)
        handler.removeCallbacks(retryPlayback)
        handler.removeCallbacks(longBufferActions)
        hidePlaybackErrorActions()
        hideNextHint()
        p.pause()

        val tvProgress = if (isTvDevice) TvSourceSwitchProgress(sources.size) else null
        val sourceLabel = if (isTvDevice) vodDiagnosticSourceLabel(sourceName, sourceUrl, configuredSources) else ""
        val positionLabel = formatTime(position)
        val dialog = playerDialogBuilder()
            .setTitle("正在换源")
            .setMessage(if (tvProgress != null) tvProgress.message(positionLabel, sourceLabel) else "正在查找同一集的其他来源，将从 ${formatTime(position)} 继续播放。")
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnDismissListener { sourceSwitchJob?.cancel() }
        val requestConnections = SearchConnections()
        val server = prefs.serverUrl.ifEmpty { BuildConfig.DEFAULT_URL }
        val cookie = prefs.cookie
        val year = workYear
        val type = workType
        val candidates = Channel<PlaybackAlternative>(sources.size)
        val cooledCandidates = Channel<PlaybackAlternative>(sources.size)
        val preferredCandidate = CompletableDeferred<PlaybackAlternative?>()
        sourceSwitchJob = sourceSwitchScope.launch(start = CoroutineStart.LAZY) {
            fun refreshTvProgress() {
                if (tvProgress != null && dialog.isShowing && !isFinishing && !isDestroyed)
                    dialog.setMessage(tvProgress.message(positionLabel, sourceLabel))
            }
            fun discovery(sources: List<SourceConfig>, channel: Channel<PlaybackAlternative>, slots: Int): List<Job> {
                val concurrency = Semaphore(slots)
                val workers = sources.map { source -> launch {
                    concurrency.withPermit {
                        val evidence = if (tvProgress != null) TvSourceLookupEvidence() else null
                        val alternative = withContext(Dispatchers.IO) { runCatching {
                            requestConnections.run {
                                val api = Api(server).apply { restoreCookie(cookie) }
                                findPlaybackAlternative(api, source, title, year, type, episode, playing, evidence)
                            }
                        }.onFailure { evidence?.requestFailed(it) }.getOrNull() }
                        if (tvProgress != null) {
                            tvProgress.discoveryFinished(evidence?.result(alternative != null) ?: TvSourceLookupResult.INCONCLUSIVE)
                            refreshTvProgress()
                        }
                        if (source.url == preferred && channel === candidates) preferredCandidate.complete(alternative)
                        if (alternative != null) channel.send(alternative)
                    }
                } }
                launch { workers.joinAll(); channel.close() }
                return workers
            }
            val favorites = ranked[SourcePriority.PREFERRED].orEmpty()
            val regularSources = favorites + ranked[SourcePriority.NORMAL].orEmpty()
            val backupSources = ranked[SourcePriority.RECENT_FAILURE].orEmpty()
            val regularSlots = if (backupSources.isEmpty()) 4 else 3
            val backupSlots = if (regularSources.isEmpty()) 4 else 1
            val preferredWaitMs = 1_200L
            val priorityUntil = SystemClock.elapsedRealtime() + preferredWaitMs
            val workers = discovery(regularSources, candidates, regularSlots) +
                discovery(backupSources, cooledCandidates, backupSlots)

            val tested = mutableSetOf(playing)
            var attempted = false
            var switched = false
            var tvFailureMessage: String? = null
            try {
                val uncertain = mutableListOf<PlaybackAlternative>()
                suspend fun tryAlternative(alternative: PlaybackAlternative, confirmed: Boolean = false): Boolean {
                        if (alternative.match == WorkMatch.UNCERTAIN && !confirmed) {
                            if (alternative !in uncertain) uncertain.add(alternative)
                            return false
                        }
                        val url = alternative.detail.episodes[alternative.index]
                        if (quotaDialogShown || !ChildrenQuota.canPlay(this@PlayerActivity, p) || !tested.add(url)) return false
                        if (tvProgress != null) {
                            tvProgress.beginTrial()
                            refreshTvProgress()
                        } else dialog.setMessage("正在尝试「${alternative.source.name}」，续播位置 ${formatTime(position)}。")
                        attempted = true
                        p.pauseAtEndOfMediaItems = true
                        switchFirstFrameUrl = null
                        p.setMediaItems(buildMediaItems(alternative.detail.episodes), alternative.index, position)
                        p.prepare()
                        val probe = awaitAlternativePlayback(p, url, position, if (tvProgress != null) { phase ->
                            tvProgress.trialPhase(phase)
                            refreshTvProgress()
                        } else null)
                        if (probe != TvSourceTrialResult.SUCCESS) {
                            tvProgress?.trialFailed(probe)
                            refreshTvProgress()
                            p.pause()
                            if (!quotaDialogShown && hasActiveNetwork(this@PlayerActivity)) {
                                prefs.recordPlaybackSourceFailure(season, alternative.source.url)
                            }
                            return false
                        }
                        return true
                }
                var roundCompleted = false
                var replacement = withTimeoutOrNull(24_000L) {
                    val first = if (favorites.isEmpty()) null else withTimeoutOrNull(preferredWaitMs) { preferredCandidate.await() }
                    if (first != null && tryAlternative(first)) {
                        roundCompleted = true
                        return@withTimeoutOrNull first
                    }
                    firstPlayableSource(candidates, cooledCandidates,
                        (priorityUntil - SystemClock.elapsedRealtime()).coerceAtLeast(0L)) { tryAlternative(it) }.also {
                        roundCompleted = true
                    }
                }
                if (!roundCompleted) tvProgress?.deadlineReached()
                if (replacement == null && uncertain.isNotEmpty() && !quotaDialogShown) {
                    tvProgress?.awaitConfirmation()
                    refreshTvProgress()
                    requestConnections.cancel()
                    workers.forEach { it.cancel() }
                    val chosen = confirmUncertainSource(uncertain)
                    if (chosen != null && tryAlternative(chosen, confirmed = true)) replacement = chosen
                    else if (chosen == null) tvProgress?.confirmationDeclined()
                }
                if (replacement == null) {
                    if (tvProgress != null) {
                        if (!quotaDialogShown) tvFailureMessage = tvProgress.failureMessage(hasActiveNetwork(this@PlayerActivity), positionLabel)
                    } else toast("暂无能从 ${formatTime(position)} 续播的其他来源")
                } else {
                    val marks = activeSkipMarks()
                    val dated = SkipMarks(
                        marks.intro?.withReferenceDuration(originalDuration),
                        marks.outro?.withReferenceDuration(originalDuration),
                    )
                    if (dated != marks) saveActiveSkipMarks(season, dated)
                    val differentCut = listOfNotNull(dated.intro, dated.outro).any {
                        !matchingSkipDuration(it.duration, p.duration)
                    }
                    clearSkipUndo()
                    urls = replacement.detail.episodes
                    historyOnly = false
                    episodeNumbers = replacement.detail.episodeLabels.map(::sourceEpisodeNumber).toIntArray()
                    currentIndex = replacement.index
                    vodId = replacement.vodId
                    sourceUrl = replacement.source.url
                    sourceName = replacement.source.name
                    if (isTvDevice) TvVodDiagnostics.source(tvDiagnosticToken, sourceName, sourceUrl, prefs.sources())
                    seriesTitle = title
                    seriesName = title
                    workYear = replacement.item.year.ifBlank { year }
                    workType = replacement.item.typeName.ifBlank { type }
                    rememberCurrentPlaybackSource()
                    if (originalUrls.size > 1) singleLabel = "$title · 第 $episode 集"
                    intent.putStringArrayListExtra(EXTRA_URLS, ArrayList(urls))
                        .putExtra(EXTRA_INDEX, currentIndex)
                        .putExtra(EXTRA_TITLE, singleLabel)
                        .putExtra(EXTRA_VOD_ID, vodId)
                        .putExtra(EXTRA_SOURCE_URL, sourceUrl)
                        .putExtra(EXTRA_SOURCE_NAME, sourceName)
                        .putExtra(EXTRA_SERIES_NAME, seriesName)
                        .putExtra(EXTRA_EPISODE_NUMBERS, episodeNumbers)
                        .putExtra(EXTRA_FROM_HISTORY, false)
                        .putExtra(EXTRA_WORK_YEAR, workYear)
                        .putExtra(EXTRA_WORK_TYPE, workType)
                    loadSubtitleForCurrent()
                    switched = true
                    val displayedSource = if (isTvDevice) vodDiagnosticSourceLabel(sourceName, sourceUrl, configuredSources) else sourceName
                    val message = "已切换到「$displayedSource」，从 ${formatTime(position)} 继续播放"
                    toast(if (differentCut) "$message\n时长差异较大，已暂停套用不匹配的标记" else message)
                }
            } finally {
                requestConnections.cancel()
                workers.forEach { it.cancel() }
                sourceSwitchJob = null
                dialog.setOnDismissListener(null)
                dialog.dismiss()
                if (isFinishing || isDestroyed) {
                    if (attempted) p.stop()
                } else {
                    pendingIntroIndex = null
                    startAfterIntroIndex = null
                    if (switched) {
                        autoRetried = false
                        recoveryPoint = null
                        awaitingNetwork = false
                        if (nextCancelledFor == index) nextCancelledFor = currentIndex
                        hasError = false
                        if (isTvDevice && player === p) {
                            rememberVerifiedTvWorkIdentity()
                            applyTvSubtitleChoice(p, p.currentTracks)
                        }
                        persistProgress()
                    } else {
                        if (attempted) {
                            p.setMediaItems(buildMediaItems(originalUrls), index, position)
                            p.prepare()
                        }
                        val timerExpired = sleepDeadline > 0 && SystemClock.elapsedRealtime() >= sleepDeadline
                        p.playWhenReady = wasPlaying && !quotaDialogShown && !timerExpired && ChildrenQuota.canPlay(this@PlayerActivity, p)
                        if (p.playerError != null || p.playbackState == Player.STATE_BUFFERING) {
                            showPlaybackErrorActions("当前来源暂时不可用，可以重试或换源")
                        }
                    }
                    if (isTvDevice) tvBoundaries() else p.pauseAtEndOfMediaItems = originalPauseAtEnd
                    baseText = labelFor(currentIndex)
                    titleText.text = baseText
                    titleText.setTextColor(0xFFCBD5E1.toInt())
                    updateChrome()
                    updateBackgroundSnapshot()
                    tvFailureMessage?.let { reason ->
                        if (!quotaDialogShown && !isFinishing && !isDestroyed) {
                            val failure = playerDialogBuilder()
                                .setTitle("未切换来源")
                                .setMessage(reason)
                                .setPositiveButton("关闭", null)
                                .create()
                            failure.show()
                            styleTvPlayerDialog(failure)
                        }
                    }
                }
            }
        }
        dialog.show()
        styleTvPlayerDialog(dialog)
        sourceSwitchJob?.start()
    }

    private suspend fun confirmUncertainSource(candidates: List<PlaybackAlternative>): PlaybackAlternative? =
        kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            val configured = if (isTvDevice) prefs.sources() else emptyList()
            val labels = candidates.map {
                if (isTvDevice) listOf(
                    vodDiagnosticSourceLabel(it.source.name, it.source.url, configured),
                    workYear(it.item.year).ifBlank { "年份未知" },
                    workKind(it.item.typeName).ifBlank { "类型未知" },
                ).joinToString(" · ")
                else listOf(it.source.name, it.item.year.ifBlank { "年份未知" }, it.item.typeName.ifBlank { "类型未知" })
                    .joinToString(" · ")
            }
            val dialog = playerDialogBuilder().setTitle("请选择可确认的同一作品来源")
                .setItems(labels.toTypedArray()) { _, index ->
                    if (continuation.isActive) continuation.resumeWith(Result.success(candidates[index]))
                }
                .setNegativeButton("取消", null).create()
            dialog.setOnDismissListener {
                if (continuation.isActive) continuation.resumeWith(Result.success(null))
            }
            continuation.invokeOnCancellation { dialog.dismiss() }
            dialog.show()
            styleTvPlayerDialog(dialog)
        }

    private fun isChildPlayback(): Boolean =
        intent.getBooleanExtra("children_daily_content", false) || ChildrenQuota.isChild(this, seriesName.ifEmpty { singleLabel })

    private fun captureRecoveryPoint(p: ExoPlayer) {
        val url = currentUrl()
        if (url.isEmpty() || p.currentMediaItemIndex != currentIndex) return
        if (recoveryPoint?.matches(url, currentIndex) == true) return
        val known = lastSafePosition.takeIf { lastSafeUrl == url } ?: 0L
        val pos = recoveryPosition(p.currentPosition, known, prefs.progressOf(url), p.playbackState == Player.STATE_READY && p.playerError == null)
        recoveryPoint = VodRecoveryPoint(url, currentIndex, pos, p.playWhenReady)
        if (pos > 0L) persistProgress(force = true)
        if (isTvDevice) tvRecoveryStart = TvPerf.begin(TvPerf.Metric.NETWORK_RECOVERY)
    }

    private fun retryCurrentPlayback() {
        val p = player ?: return
        if (sourceSwitchJob != null || isFinishing || isDestroyed) return
        if (!hasActiveNetwork(this)) { awaitingNetwork = true; return }
        val point = recoveryPoint?.takeIf { it.matches(currentUrl(), currentIndex) }
        awaitingNetwork = false
        hidePlaybackErrorActions()
        hasError = false
        if (point != null) p.seekTo(point.index, point.positionMs)
        p.prepare()
        if (point != null) p.playWhenReady = point.shouldPlay && ChildrenQuota.canPlay(this, p)
        else p.playWhenReady = p.playWhenReady && ChildrenQuota.canPlay(this, p)
        baseText = labelFor(currentIndex)
        titleText.text = baseText
        titleText.setTextColor(0xFFCBD5E1.toInt())
        updateChrome()
    }

    private fun monitorPlaybackRecovery() {
        val p = player ?: return
        if (sourceSwitchJob != null || p.currentMediaItemIndex != currentIndex) return
        val url = currentUrl()
        val ready = p.playbackState == Player.STATE_READY && p.playerError == null
        if (ready) {
            lastSafeUrl = url
            lastSafePosition = p.currentPosition.coerceAtLeast(0L)
            val sourceKey = seasonKey() + "|" + sourceUrl
            if (p.isPlaying && lastSafePosition > 3_000L && sourceUrl.isNotBlank() && lastRememberedSourceKey != sourceKey) {
                lastRememberedSourceKey = sourceKey
                rememberCurrentPlaybackSource()
            }
            val point = recoveryPoint?.takeIf { it.matches(url, currentIndex) }
            if (point != null && ((p.isPlaying && lastSafePosition > point.positionMs + 100L) ||
                    (!point.shouldPlay && kotlin.math.abs(lastSafePosition - point.positionMs) < 1000L))) {
                if (isTvDevice && p.isPlaying && tvRecoveryStart >= 0L) TvPerf.end(TvPerf.Metric.NETWORK_RECOVERY, tvRecoveryStart)
                tvRecoveryStart = -1L
                recoveryPoint = null
                awaitingNetwork = false
                autoRetried = false
            }
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastNetworkPollAt >= 1_000L) {
            lastNetworkPollAt = now
            val online = hasActiveNetwork(this)
            if (!online && !ready && p.playWhenReady && (p.playbackState == Player.STATE_BUFFERING || p.playerError != null)) {
                captureRecoveryPoint(p)
                awaitingNetwork = true
                if (errorActions == null) showPlaybackErrorActions("网络中断 · 恢复后从原进度续播")
            } else if (online && awaitingNetwork) {
                awaitingNetwork = false
                if (recoveryPoint?.matches(url, currentIndex) == true) {
                    handler.removeCallbacks(retryPlayback)
                    autoRetried = true
                    retryCurrentPlayback()
                }
            }
            if (urls.size == 1 && now >= metadataWarmAt && autoResolveAttempts < 2 &&
                canWarmEpisodeMetadata(p.isPlaying, ready, p.bufferedPosition - p.currentPosition, playbackLowRam || memoryPressure, online)) {
                metadataWarmAt = now + 30_000L
                silentResolveEpisodes()
            }
        }
    }

    private var quotaDialogShown = false
    private val quotaWatch = object : Runnable {
        override fun run() {
            val child = isChildPlayback()
            if (child && ChildrenQuota.remaining(this@PlayerActivity) <= 0L && !quotaDialogShown) {
                quotaDialogShown = true
                sourceSwitchJob?.cancel()
                if (isTvDevice) {
                    if (tvNextCountdown.item != null) { nextCancelledFor = currentIndex; hideNextHint() }
                    tvQuickDialog?.dismiss()
                }
                persistProgress()
                ChildrenQuota.locked(this@PlayerActivity, onClose = { finish() }) { quotaDialogShown = false; if (ChildrenQuota.remaining(this@PlayerActivity) > 0) player?.play() }
            }
            if (!child || ChildrenQuota.remaining(this@PlayerActivity) > 0L) quotaDialogShown = false
            handler.postDelayed(this, 1000)
        }
    }
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            memoryPressure = true
            invalidateMediaItems()
        }
    }

    override fun onStart() {
        handler.removeCallbacks(quotaWatch)
        handler.post(quotaWatch)
        super.onStart()
        if (isTvDevice) { tvForeground = true; tvBoundaries() }
        live = this
        hidePlaybackNotification()
        handler.post(nextTick)
    }

    override fun onStop() {
        if (isTvDevice) {
            tvForeground = false
            tvQuickDialog?.dismiss()
            if (tvNextCountdown.item != null) { nextCancelledFor = currentIndex; hideNextHint() }
            tvBoundaries()
            if (tvSeekBurst.isPending) commitTvSeek()
            cancelTvSeek()
            tvDirectKeys.clear()
            tvCapturedKey = KeyEvent.KEYCODE_UNKNOWN
            handler.removeCallbacks(hideActions)
        }
        super.onStop()
        sourceSwitchJob?.cancel()
        handler.removeCallbacks(quotaWatch)
        handler.removeCallbacks(nextTick)
        hideNextHint()
        persistProgress()
        updateBackgroundSnapshot()
        // 后台播放开着就不暂停：用户按 Home 或返回后声音继续；
        // 关着则立刻暂停，配合退出时的 release 把播放器内存还给系统。
        if (!prefs.backgroundPlay) {
            player?.pause()
        } else if (player?.isPlaying == true) {
            // 退到后台还在放：给一条常驻通知，能暂停/停止，也免得用户以为声音关不掉
            showPlaybackNotification()
        }
    }

    override fun onDestroy() {
        if (isTvDevice) { tvForeground = false; tvQuickDialog?.dismiss(); hideNextHint() }
        sourceSwitchScope.cancel()
        if (Build.VERSION.SDK_INT >= 33) {
            backGestureCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            backGestureCallback = null
        }
        hidePlaybackNotification()
        if (live === this) live = null
        handler.removeCallbacks(saveTick)
        handler.removeCallbacks(childTimerCheck)
        handler.removeCallbacks(uiTick)
        handler.removeCallbacks(hideUi)
        handler.removeCallbacks(hideAfterBuffering)
        handler.removeCallbacks(speedTick)
        handler.removeCallbacks(showBufferingUi)
        handler.removeCallbacks(longBufferActions)
        handler.removeCallbacks(hideTouchUndo)
        handler.removeCallbacks(retryPlayback)
        handler.removeCallbacks(hideActions)
        handler.removeCallbacks(clearPendingSeek)
        handler.removeCallbacks(flushTvSeek)
        handler.removeCallbacks(nextTick)
        episodeDialog?.dismiss()
        episodeDialog = null
        hidePlaybackErrorActions()
        val p = player
        p?.let { exo ->
            activityPlayerListener?.let { exo.removeListener(it) }
            exo.removeAnalyticsListener(statsListener)
        }
        playerView.player = null
        val keepPlaying = !isFinishing && prefs.backgroundPlay && BackgroundPlayback.running &&
            p != null && BackgroundPlayback.player === p
        if (keepPlaying) {
            updateBackgroundSnapshot()
            BackgroundPlayback.detached = true
        } else {
            if (BackgroundPlayback.player === p) {
                BackgroundPlayback.sleepUntil = 0L
                BackgroundPlayback.player = null
                stopService(Intent(this, PlaybackService::class.java))
            }
            if (BackgroundPlayback.timerPlayer === p) { BackgroundPlayback.sleepUntil = 0L; BackgroundPlayback.timerPlayer = null }
            ChildrenQuota.detach(p)
            p?.release()
            PlaybackCache.playerClosed()
        }
        player = null
        super.onDestroy()
    }
}
