package com.lshai.cloudscreen

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.text.TextUtils
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.ui.PlayerView
import org.json.JSONArray
import java.io.File

/** Live TV has its own controls and never writes VOD history or episode progress. */
class LivePlayerActivity : EdgeSwipeBackActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private lateinit var httpFactory: androidx.media3.datasource.DefaultHttpDataSource.Factory
    private var playlistFile: File? = null
    private var channels = emptyList<Channel>()
    private var channelLines = emptyList<List<Channel>>()
    private var lineIndex = 0
    private var lineOrder = emptyList<Int>()
    private var lineAttempt = 0
    private var tuneGeneration = 0
    private val successfulLines by lazy { getSharedPreferences("live_successful_lines", Context.MODE_PRIVATE) }
    private val isTvDevice by lazy {
        resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature("android.software.leanback")
    }
    private val recentStore by lazy { getSharedPreferences("live_recent_channels", Context.MODE_PRIVATE) }
    private var historyScope: String? = null
    private var recentChannelIds = emptyList<String>()
    private var channelIds = emptyList<String>()
    private var foreground = true
    private var waitingForNetwork = false
    private var fallbackGeneration: Int? = null
    private var firstFrameStartedAt: Long? = null
    private var recoveryStartedAt: Long? = null
    private var firstFrameGeneration: Int? = null
    private val recoveryPoll = object : Runnable {
        override fun run() {
            if (!foreground || !waitingForNetwork || isFinishing || isDestroyed) return
            if (hasActiveNetwork(this@LivePlayerActivity)) {
                waitingForNetwork = false
                tune(index, recovering = true)
            } else handler.postDelayed(this, 2_000L)
        }
    }
    private var index = 0
    private lateinit var banner: TextView
    private lateinit var status: TextView
    private lateinit var controls: LinearLayout
    private var picker: AlertDialog? = null
    private var lastSwitch = 0L
    private var digits = ""
    private var resumeWanted = true
    private val bufferWatchdog = Runnable {
        if (player?.playWhenReady == true && player?.playbackState == Player.STATE_BUFFERING) {
            advanceLiveLine("接收信号超时")
        }
    }
    private val hideBanner = Runnable {
        banner.visibility = View.GONE
        controls.visibility = View.GONE
    }
    private val commitDigits = Runnable {
        val number = digits.toIntOrNull()
        digits = ""
        if (number != null && number in 1..channels.size) tune(number - 1)
        else {
            Toast.makeText(this, "频道号不存在", Toast.LENGTH_SHORT).show()
            showBanner()
        }
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()

    private fun previousChannelIndex(): Int? =
        previousLiveChannelIndex(recentChannelIds, channelIds, index)

    private fun switchToPreviousChannel() {
        val previous = previousChannelIndex()
        if (previous != null) tune(previous)
        else Toast.makeText(this, "暂无上次观看的频道", Toast.LENGTH_SHORT).show()
    }

    private fun recordSuccessfulChannel() {
        if (!isTvDevice) return
        val updated = rememberLiveChannel(recentChannelIds, channelIds[index])
        if (updated == recentChannelIds) return
        recentChannelIds = updated
        historyScope?.let { recentStore.edit().putString(it, updated.joinToString(",")).apply() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        val filename = intent.getStringExtra("playlist_file").orEmpty()
        val file = File(cacheDir, filename)
        try {
            require(filename.startsWith("live-session-") && filename == file.name && file.isFile)
            val json = JSONArray(file.readText(Charsets.UTF_8))
            val incoming = (0 until json.length()).mapNotNull { i ->
                val o = json.getJSONObject(i)
                val url = o.optString("url")
                if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) null
                else Channel(o.optString("name"), url, o.optString("group", "其他"), "", readLiveHeaders(o))
            }
            require(incoming.isNotEmpty())
            val initial = incoming[intent.getIntExtra("channel_index", 0).coerceIn(incoming.indices)]
            val grouped = linkedMapOf<String, MutableList<Channel>>()
            incoming.forEach { channel ->
                val key = liveChannelKey(channel.name).ifBlank { channel.url }
                val lines = grouped.getOrPut(key) { mutableListOf() }
                if (lines.none { it.url == channel.url && it.headers == channel.headers }) lines.add(channel)
            }
            channelLines = grouped.values.map { it.toList() }
            channels = channelLines.map { it.first() }
            index = channelLines.indexOfFirst { list -> list.any { it.url == initial.url && it.headers == initial.headers } }.coerceAtLeast(0)
            if (isTvDevice) {
                // Scope is a server + playlist digest, never raw URLs or credentials.
                historyScope = intent.getStringExtra("live_history_scope")?.takeIf { isLiveChannelDigest(it) }
                channelIds = channels.map { stableDigest(liveChannelKey(it.name).ifBlank { it.url }) }
                val stored = historyScope?.let { recentStore.getString(it, "").orEmpty() }.orEmpty()
                recentChannelIds = sanitizeLiveRecents(stored.split(","))
                if (savedInstanceState == null && intent.getBooleanExtra("resume_last_channel", false)) {
                    index = recentLiveChannelIndices(recentChannelIds, channelIds).firstOrNull() ?: index
                }
            }
            playlistFile = file
        } catch (_: Exception) {
            Toast.makeText(this, "无法读取频道列表，请重新进入电视直播", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val video = PlayerView(this).apply {
            useController = false
            isFocusable = false
            setOnClickListener { showChannels() }
        }
        root.addView(video, FrameLayout.LayoutParams(-1, -1))
        banner = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = if (isTvDevice) 22f else 20f
            setTypeface(null, if (isTvDevice) Typeface.NORMAL else Typeface.BOLD)
            setPadding(dp(if (isTvDevice) 24 else 18), dp(12), dp(if (isTvDevice) 24 else 18), dp(12))
            if (isTvDevice) {
                maxWidth = (resources.displayMetrics.widthPixels * 0.82f).toInt()
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(dp(4).toFloat(), 1f)
            }
            background = GradientDrawable().apply {
                setColor(if (isTvDevice) 0xE61A2528.toInt() else 0xCC103E38.toInt())
                cornerRadius = dp(if (isTvDevice) 16 else 12).toFloat()
                if (isTvDevice) setStroke(dp(1), 0x806DA99E.toInt())
            }
        }
        root.addView(banner, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
            setMargins(dp(28), dp(24), dp(28), 0)
        })
        status = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER
            setPadding(dp(24), dp(20), dp(24), dp(20))
            if (isTvDevice) background = GradientDrawable().apply {
                setColor(0xE61A2528.toInt()); cornerRadius = dp(14).toFloat()
            } else setBackgroundColor(0xAA000000.toInt())
        }
        root.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(0xBB102D29.toInt())
        }
        fun action(label: String, callback: () -> Unit) {
            controls.addView(TextView(this).apply {
                text = label; setTextColor(Color.WHITE); textSize = 16f
                setPadding(dp(18), dp(12), dp(18), dp(12))
                isClickable = true; setOnClickListener { callback() }
            })
        }
        action("上一台") { change(-1) }
        action("选频道") { showChannels() }
        action("下一台") { change(1) }
        action("退出直播") { finish() }
        root.addView(controls, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(24)
        })
        setContentView(root)
        BackgroundPlayback.player?.pause()
        httpFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(androidx.media3.exoplayer.source.DefaultMediaSourceFactory(httpFactory))
            .build().also { p ->
            p.setAudioAttributes(AudioAttributes.DEFAULT, true)
            p.setHandleAudioBecomingNoisy(true)
            video.player = p
            p.addAnalyticsListener(object : AnalyticsListener {
                override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
                    if (eventTime.windowIndex !in 0 until eventTime.timeline.windowCount) return
                    val rendered = eventTime.timeline.getWindow(eventTime.windowIndex, Timeline.Window()).mediaItem
                    if (rendered.mediaId == tuneGeneration.toString() &&
                        (!isTvDevice || (foreground && !waitingForNetwork && fallbackGeneration != tuneGeneration))) {
                        val line = channelLines[index][lineIndex]
                        successfulLines.edit().putString(channelPreferenceKey(index), lineFingerprint(line)).apply()
                        status.visibility = View.GONE
                        if (isTvDevice && firstFrameGeneration != tuneGeneration) {
                            firstFrameGeneration = tuneGeneration
                            recordSuccessfulChannel()
                            firstFrameStartedAt?.let { TvPerf.end(TvPerf.Metric.LIVE_FIRST_FRAME, it) }
                            recoveryStartedAt?.let { TvPerf.end(TvPerf.Metric.LIVE_NETWORK_RECOVERY, it) }
                            firstFrameStartedAt = null
                            recoveryStartedAt = null
                            if (digits.isEmpty() && banner.visibility == View.VISIBLE) renderBannerText()
                        }
                    }
                }
            })
            p.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    handler.removeCallbacks(bufferWatchdog)
                    when (playbackState) {
                        Player.STATE_READY -> status.visibility = View.GONE
                        Player.STATE_BUFFERING -> {
                            status.text = "正在接收直播信号…"
                            status.visibility = View.VISIBLE
                            if (p.playWhenReady) handler.postDelayed(bufferWatchdog, 15_000L)
                        }
                        Player.STATE_ENDED -> advanceLiveLine("直播信号已结束")
                    }
                }
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    handler.removeCallbacks(bufferWatchdog)
                    if (playWhenReady && p.playbackState == Player.STATE_BUFFERING) handler.postDelayed(bufferWatchdog, 15_000L)
                }
                override fun onPlayerError(error: PlaybackException) {
                    handler.removeCallbacks(bufferWatchdog)
                    advanceLiveLine("当前线路不可用")
                }
            })
        }
        tune((savedInstanceState?.getInt("channel_index") ?: index).coerceIn(channels.indices))
    }

    private fun advanceLiveLine(reason: String) {
        if (channels.isEmpty() || isFinishing || isDestroyed || (isTvDevice && !foreground)) return
        val channel = index
        val generation = tuneGeneration
        if (isTvDevice && (waitingForNetwork || fallbackGeneration == generation)) return
        val online = hasActiveNetwork(this)
        if (online) {
            val key = channelPreferenceKey(channel)
            if (successfulLines.getString(key, null) == lineFingerprint(channelLines[channel][lineIndex])) {
                successfulLines.edit().remove(key).apply()
            }
        }
        val next = nextLiveLine(lineAttempt, lineOrder.size, online)
        if (next != null) {
            status.text = "$reason，正在切换备用线路…"
            status.visibility = View.VISIBLE
            fallbackGeneration = generation
            handler.post {
                if (tuneGeneration == generation && !isFinishing && !isDestroyed && (!isTvDevice || foreground)) tune(channel, next)
            }
        } else {
            player?.pause()
            if (isTvDevice && !online) {
                waitingForNetwork = true
                if (recoveryStartedAt == null) recoveryStartedAt = TvPerf.begin(TvPerf.Metric.LIVE_NETWORK_RECOVERY)
                handler.removeCallbacks(recoveryPoll)
                handler.postDelayed(recoveryPoll, 2_000L)
            }
            status.text = when {
                isTvDevice && !online -> "网络未连接，恢复后自动重试\n确定选频道 · 可手动重试"
                !online -> "网络未连接，请检查网络\n确定选频道或重试"
                else -> "当前频道的备用线路均不可用\n上下换台 · 确定选频道或重试"
            }
            if (online) {
                recoveryStartedAt = null
                firstFrameStartedAt = null
            }
            status.visibility = View.VISIBLE
            showBanner()
        }
    }

    private fun channelPreferenceKey(target: Int): String {
        val channel = channels[target]
        return stableDigest(liveChannelKey(channel.name).ifBlank { channel.url })
    }

    private fun lineFingerprint(line: Channel): String =
        stableDigest(line.url + "\n" + line.headers.toSortedMap().entries.joinToString("\n"))

    private fun tune(target: Int, attempt: Int? = null, recovering: Boolean = false) {
        handler.removeCallbacks(bufferWatchdog)
        handler.removeCallbacks(recoveryPoll)
        waitingForNetwork = false
        fallbackGeneration = null
        if (isTvDevice && attempt == null && !recovering) {
            firstFrameStartedAt = TvPerf.begin(TvPerf.Metric.LIVE_FIRST_FRAME)
            recoveryStartedAt = null
        }
        index = target
        tuneGeneration++
        firstFrameGeneration = null
        if (attempt == null) {
            val preferred = successfulLines.getString(channelPreferenceKey(target), null)
            val lines = channelLines[target]
            val first = lines.indexOfFirst { preferred != null && lineFingerprint(it) == preferred }
            lineOrder = preferredLiveLineOrder(lines.size, first)
        }
        lineAttempt = attempt ?: 0
        lineIndex = lineOrder[lineAttempt]
        digits = ""
        handler.removeCallbacks(commitDigits)
        status.text = "正在打开 ${channels[index].name}…"
        status.visibility = View.VISIBLE
        val line = channelLines[index][lineIndex]
        httpFactory.setDefaultRequestProperties(line.headers)
        player?.apply {
            setMediaItem(MediaItem.Builder().setUri(line.url).setMediaId(tuneGeneration.toString()).build())
            prepare()
            play()
        }
        showBanner()
    }

    private fun change(delta: Int) {
        tune(stepLiveChannel(index, delta, channels.size))
    }

    private fun renderBannerText() {
        val line = if (channelLines[index].size > 1) " · 线路 ${lineIndex + 1}/${channelLines[index].size}" else ""
        if (!isTvDevice) {
            banner.text = "${index + 1}  ${channels[index].name}$line\n${channels[index].group} · 上下换台 / 确定选频道"
            return
        }
        val heading = "${(index + 1).toString().padStart(2, '0')}   ${channels[index].name}"
        val videoSize = player?.videoSize
        val quality = if (firstFrameGeneration == tuneGeneration && videoSize != null && videoSize.height > 0)
            " · ${videoSize.height}p" else ""
        val meta = "${channels[index].group.ifBlank { "其他" }} · 线路 ${lineIndex + 1}/${channelLines[index].size}$quality"
        val guide = "↑↓ 换台 · OK 频道列表"
        val text = android.text.SpannableString("$heading\n$meta · $guide")
        text.setSpan(android.text.style.StyleSpan(Typeface.BOLD), 0, heading.length, 0)
        text.setSpan(android.text.style.ForegroundColorSpan(0xFFB5DACE.toInt()), heading.length + 1, heading.length + 1 + meta.length, 0)
        text.setSpan(android.text.style.RelativeSizeSpan(0.74f), heading.length + 1, text.length, 0)
        text.setSpan(android.text.style.ForegroundColorSpan(0xFFD0D9DD.toInt()), text.length - guide.length, text.length, 0)
        banner.text = text
    }

    private fun showBanner() {
        if (!::banner.isInitialized) return
        renderBannerText()
        banner.visibility = View.VISIBLE
        controls.visibility = if (isTvDevice) View.GONE else View.VISIBLE
        handler.removeCallbacks(hideBanner)
        handler.postDelayed(hideBanner, if (isTvDevice) 5_000L else 4_000L)
    }

    /** TV only: group navigation on the left, searchable channel list on the right. */
    private fun showTvChannels() {
        handler.removeCallbacks(commitDigits)
        handler.removeCallbacks(hideBanner)
        digits = ""
        banner.visibility = View.GONE
        controls.visibility = View.GONE

        val favoriteStore = getSharedPreferences("live_channel_favorites", MODE_PRIVATE)
        val favorites = favoriteStore.getStringSet("channels", emptySet()).orEmpty().toMutableSet()
        val keys = channels.map { liveChannelKey(it.name).ifBlank { it.url } }
        fun channelKey(i: Int) = keys[i]
        fun groupName(i: Int) = channels[i].group.ifBlank { "其他" }
        val byGroup = channels.indices.groupBy { groupName(it) }
        val sections = listOf("全部频道", "最近频道", "我的收藏") + byGroup.keys.sorted()
        val recentIndices = recentLiveChannelIndices(recentChannelIds, channelIds)
        var favoriteIndices = channels.indices.filter { channelKey(it) in favorites }
        var group = 0
        var visible = emptyList<Int>()
        var selected = index
        val panel = 0xFF172B2D.toInt()
        val active = 0xFF284B46.toInt()
        val accent = 0xFF9DE5D0.toInt()
        val secondary = 0xFFB5D0CB.toInt()
        fun surface(fill: Int, radius: Int = 10, stroke: Int? = null) = GradientDrawable().apply {
            setColor(fill); cornerRadius = dp(radius).toFloat()
            stroke?.let { setStroke(dp(1), it) }
        }
        fun focusRing() = GradientDrawable().apply {
            setColor(0x247DD8BD); cornerRadius = dp(9).toFloat(); setStroke(dp(3), accent)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(12))
            background = surface(0xF21A292B.toInt(), 18, 0xFF41625E.toInt())
        }
        content.addView(TextView(this).apply {
            text = "电视直播 · 选择频道"
            textSize = 23f; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD)
            setPadding(dp(4), 0, dp(4), dp(10))
        })
        val body = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBaselineAligned(false) }
        val height = minOf(dp(390), (resources.displayMetrics.heightPixels * .55f).toInt()).coerceAtLeast(dp(160))
        content.addView(body, LinearLayout.LayoutParams(-1, height))
        fun pane() = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(7), dp(7), dp(7), dp(7))
            background = surface(panel)
        }
        val left = pane()
        val right = pane()
        body.addView(left, LinearLayout.LayoutParams(0, -1, .30f).apply { rightMargin = dp(10) })
        body.addView(right, LinearLayout.LayoutParams(0, -1, .70f))
        left.addView(TextView(this).apply {
            text = "频道分组"; textSize = 14f; setTextColor(secondary)
            setPadding(dp(9), dp(3), dp(9), dp(5))
        })
        fun channelList() = android.widget.ListView(this).apply {
            id = View.generateViewId(); divider = null; isVerticalScrollBarEnabled = false
            setSelector(focusRing()); setDrawSelectorOnTop(true)
        }
        val groups = channelList()
        left.addView(groups, LinearLayout.LayoutParams(-1, 0, 1f))
        val search = android.widget.EditText(this).apply {
            id = View.generateViewId(); hint = "搜索频道"; isSingleLine = true
            textSize = 15f; setTextColor(Color.WHITE); setHintTextColor(secondary)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = surface(0xFF21393A.toInt(), 9, 0xFF41625E.toInt())
            setOnFocusChangeListener { _, focused ->
                background = surface(0xFF21393A.toInt(), 9, if (focused) accent else 0xFF41625E.toInt())
            }
        }
        right.addView(search, LinearLayout.LayoutParams(-1, dp(43)))
        val count = TextView(this).apply {
            textSize = 14f; setTextColor(secondary); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(7), dp(6), dp(7), dp(3))
        }
        right.addView(count)
        val list = channelList()
        val empty = TextView(this).apply {
            text = "没有匹配的频道"; setTextColor(secondary); textSize = 16f; gravity = Gravity.CENTER
            visibility = View.GONE
        }
        val listBox = FrameLayout(this).apply {
            addView(list, FrameLayout.LayoutParams(-1, -1))
            addView(empty, FrameLayout.LayoutParams(-1, -1))
        }
        right.addView(listBox, LinearLayout.LayoutParams(-1, 0, 1f))
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0)
        }
        content.addView(actions)
        fun action(label: String, callback: () -> Unit) = TextView(this).apply {
            id = View.generateViewId(); text = label; textSize = 15f; setTextColor(Color.WHITE)
            gravity = Gravity.CENTER; isFocusable = true; isClickable = true
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(dp(5), dp(10), dp(5), dp(10))
            background = surface(0xFF284442.toInt())
            setOnFocusChangeListener { _, focused ->
                background = surface(if (focused) active else 0xFF284442.toInt(), 10, if (focused) accent else null)
            }
            setOnClickListener { callback() }
            actions.addView(this, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
        }
        fun enableAction(view: TextView, enabled: Boolean) {
            view.isEnabled = enabled; view.isFocusable = enabled; view.alpha = if (enabled) 1f else .40f
        }
        val retry = action("重试当前台") { picker?.dismiss(); tune(index) }
        val previous = action("上次频道") { picker?.dismiss(); switchToPreviousChannel() }
        var toggleFavorite: (Int) -> Unit = {}
        val favorite = action("收藏选中台") { if (selected in visible) toggleFavorite(selected) }
        val close = action("关闭") { picker?.dismiss() }
        enableAction(previous, previousChannelIndex() != null)

        fun groupCount(pos: Int): Int = when (pos) {
            0 -> channels.size
            1 -> recentIndices.size
            2 -> favoriteIndices.size
            else -> byGroup[sections[pos]].orEmpty().size
        }
        fun rowView(recycled: View?, size: Float): TextView =
            (recycled as? TextView) ?: TextView(this).apply {
                textSize = size; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(9), dp(9), dp(9))
                minHeight = dp(43); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }
        fun styleRow(row: TextView, marked: Boolean) {
            row.background = surface(if (marked) active else panel, 8)
            row.setTextColor(if (marked) accent else Color.WHITE)
            row.setTypeface(null, if (marked) Typeface.BOLD else Typeface.NORMAL)
        }
        val groupAdapter = object : android.widget.BaseAdapter() {
            override fun getCount() = sections.size
            override fun getItem(position: Int) = sections[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup?): View =
                rowView(convertView, 16f).apply {
                    text = "${sections[position]}  ${groupCount(position)}"
                    styleRow(this, position == group)
                }
        }
        groups.adapter = groupAdapter
        val channelAdapter = object : android.widget.BaseAdapter() {
            override fun getCount() = visible.size
            override fun getItem(position: Int) = visible[position]
            override fun getItemId(position: Int) = visible[position].toLong()
            override fun hasStableIds() = true
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup?): View =
                rowView(convertView, 17f).apply {
                    val target = visible[position]
                    val star = if (channelKey(target) in favorites) " ★" else ""
                    val prefix = if (target == index) "▶ " else "   "
                    val name = channels[target].name.ifBlank { "频道 ${target + 1}" }
                    text = "$prefix${target + 1}   $name$star"
                    styleRow(this, target == index)
                }
        }
        list.adapter = channelAdapter
        fun updateFavoriteAction() {
            favorite.text = if (selected in visible && channelKey(selected) in favorites) "取消收藏" else "收藏选中台"
            enableAction(favorite, selected in visible)
        }
        fun refresh() {
            val query = search.text.toString().trim()
            val candidates = when (group) {
                0 -> channels.indices.toList()
                1 -> recentIndices
                2 -> favoriteIndices
                else -> byGroup[sections[group]].orEmpty()
            }
            val matches = candidates.filter { query.isEmpty() || channels[it].name.contains(query, ignoreCase = true) }
            visible = if (group == 1 || group == 2) matches else matches.sortedBy { if (channelKey(it) in favorites) 0 else 1 }
            if (selected !in visible) selected = visible.firstOrNull() ?: index
            channelAdapter.notifyDataSetChanged()
            groupAdapter.notifyDataSetChanged()
            count.text = "${sections[group]} · ${visible.size} 台"
            if (visible.isEmpty() && list.hasFocus()) groups.requestFocus()
            list.visibility = if (visible.isEmpty()) View.INVISIBLE else View.VISIBLE
            empty.visibility = if (visible.isEmpty()) View.VISIBLE else View.GONE
            list.isFocusable = visible.isNotEmpty()
            updateFavoriteAction()
            visible.indexOf(selected).takeIf { it >= 0 }?.let { list.setSelection(it) }
        }
        toggleFavorite = { target ->
            val key = channelKey(target)
            if (!favorites.add(key)) favorites.remove(key)
            favoriteStore.edit().putStringSet("channels", favorites.toSet()).apply()
            favoriteIndices = channels.indices.filter { channelKey(it) in favorites }
            refresh()
        }
        fun focusChannels(): Boolean {
            if (visible.isEmpty()) return false
            list.requestFocus()
            list.setSelection(visible.indexOf(selected).coerceAtLeast(0))
            return true
        }
        groups.setOnItemClickListener { _, _, position, _ -> group = position; refresh(); focusChannels() }
        groups.setOnKeyListener { _, key, event ->
            if (key == KeyEvent.KEYCODE_DPAD_RIGHT && event.action == KeyEvent.ACTION_DOWN) {
                groups.selectedItemPosition.takeIf { it in sections.indices && it != group }?.let { group = it; refresh() }
                if (!focusChannels()) search.requestFocus()
                true
            } else false
        }
        list.setOnKeyListener { _, key, event ->
            if (key == KeyEvent.KEYCODE_DPAD_LEFT && event.action == KeyEvent.ACTION_DOWN) {
                groups.requestFocus(); groups.setSelection(group); true
            } else false
        }
        list.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                selected = visible.getOrNull(position) ?: return
                updateFavoriteAction()
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        list.setOnItemClickListener { _, _, position, _ ->
            val target = visible.getOrNull(position) ?: return@setOnItemClickListener
            picker?.dismiss(); tune(target)
        }
        list.setOnItemLongClickListener { _, _, position, _ ->
            visible.getOrNull(position)?.let { toggleFavorite(it) }; true
        }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = refresh()
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        search.setOnEditorActionListener { v, actionId, _ ->
            if (actionId != android.view.inputmethod.EditorInfo.IME_ACTION_DONE) false
            else {
                (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                    .hideSoftInputFromWindow(v.windowToken, 0)
                if (!focusChannels()) groups.requestFocus()
                true
            }
        }
        groups.nextFocusRightId = list.id
        list.nextFocusLeftId = groups.id
        list.nextFocusUpId = search.id
        list.nextFocusDownId = close.id
        search.nextFocusLeftId = groups.id
        search.nextFocusDownId = list.id
        retry.nextFocusUpId = groups.id
        previous.nextFocusUpId = list.id
        favorite.nextFocusUpId = list.id
        close.nextFocusUpId = list.id
        refresh()
        picker = AlertDialog.Builder(this).setView(content).create().also { dialog ->
            dialog.setOnKeyListener { _, key, event ->
                if (key == KeyEvent.KEYCODE_MENU && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
                    list.hasFocus() && selected in visible) {
                    toggleFavorite(selected); true
                } else false
            }
            dialog.setOnShowListener {
                dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
                dialog.window?.setLayout(
                    minOf(dp(900), (resources.displayMetrics.widthPixels * .92f).toInt()),
                    WindowManager.LayoutParams.WRAP_CONTENT,
                )
                if (!focusChannels()) groups.requestFocus()
            }
            dialog.setOnDismissListener { if (!isFinishing && !isDestroyed) showBanner() }
            dialog.show()
        }
    }

    private fun showChannels() {
        if (picker?.isShowing == true) return
        if (isTvDevice) { showTvChannels(); return }
        handler.removeCallbacks(commitDigits)
        digits = ""
        showBanner()
        var group = "全部分组"
        var recentOnly = false
        var visible = channels.indices.toList()
        var selectedChannel = index
        val favoriteStore = getSharedPreferences("live_channel_favorites", MODE_PRIVATE)
        val favorites = favoriteStore.getStringSet("channels", emptySet()).orEmpty().toMutableSet()
        fun channelKey(i: Int) = liveChannelKey(channels[i].name).ifBlank { channels[i].url }
        val list = android.widget.ListView(this).apply {
            choiceMode = android.widget.ListView.CHOICE_MODE_SINGLE
        }
        val search = android.widget.EditText(this).apply {
            hint = "搜索频道"
            isSingleLine = true
        }
        val groupButton = android.widget.Button(this).apply { text = group }
        val recentButton = android.widget.Button(this).apply { text = "最近频道" }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
        }
        val filters = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val favoriteButton = android.widget.Button(this).apply { text = "收藏选中台" }
        if (isTvDevice) {
            // Full-width search on a separate line leaves enough space for remote-friendly controls.
            filters.addView(groupButton, LinearLayout.LayoutParams(0, -2, 1f))
            filters.addView(recentButton, LinearLayout.LayoutParams(0, -2, 1f))
            filters.addView(favoriteButton, LinearLayout.LayoutParams(0, -2, 1.3f))
            content.addView(filters)
            content.addView(search, LinearLayout.LayoutParams(-1, -2))
            list.setSelector(GradientDrawable().apply {
                setColor(0x337AB8A8); setStroke(dp(2), 0xFF47877B.toInt()); cornerRadius = dp(8).toFloat()
            })
        } else {
            filters.addView(groupButton, LinearLayout.LayoutParams(-2, -2))
            filters.addView(search, LinearLayout.LayoutParams(0, -2, 1f))
            filters.addView(favoriteButton, LinearLayout.LayoutParams(-2, -2))
            content.addView(filters)
        }
        content.addView(list, LinearLayout.LayoutParams(-1, minOf(dp(340), (resources.displayMetrics.heightPixels * 0.52f).toInt())))
        fun refresh() {
            val query = search.text.toString().trim()
            val candidates = if (recentOnly) recentLiveChannelIndices(recentChannelIds, channelIds) else channels.indices.toList()
            val matches = candidates.filter { i ->
                (recentOnly || group == "全部分组" || channels[i].group == group) &&
                    (query.isEmpty() || channels[i].name.contains(query, ignoreCase = true))
            }
            visible = if (recentOnly) matches else matches.sortedBy { if (channelKey(it) in favorites) 0 else 1 }
            list.adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_list_item_single_choice,
                visible.map { i -> "${if (channelKey(i) in favorites) "★ " else ""}${i + 1}  ${channels[i].name} · ${channels[i].group}" })
            if (selectedChannel !in visible) selectedChannel = visible.firstOrNull() ?: index
            favoriteButton.text = if (channelKey(selectedChannel) in favorites) "取消收藏选中台" else "收藏选中台"
            favoriteButton.isEnabled = visible.isNotEmpty()
            val selected = visible.indexOf(selectedChannel)
            if (selected >= 0) { list.setItemChecked(selected, true); list.setSelection(selected) }
        }
        fun toggleFavorite(target: Int) {
            val key = channelKey(target)
            if (!favorites.add(key)) favorites.remove(key)
            favoriteStore.edit().putStringSet("channels", favorites.toSet()).apply()
            refresh()
        }
        favoriteButton.setOnClickListener { if (selectedChannel in visible) toggleFavorite(selectedChannel) }
        recentButton.setOnClickListener {
            recentOnly = !recentOnly
            recentButton.text = if (recentOnly) "退出最近" else "最近频道"
            groupButton.isEnabled = !recentOnly
            refresh()
            if (visible.isNotEmpty()) list.requestFocus()
            else Toast.makeText(this, "暂无匹配的最近频道", Toast.LENGTH_SHORT).show()
        }
        list.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                selectedChannel = visible.getOrNull(position) ?: return
                favoriteButton.text = if (channelKey(selectedChannel) in favorites) "取消收藏选中台" else "收藏选中台"
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        list.setOnItemLongClickListener { _, _, position, _ ->
            visible.getOrNull(position)?.let { toggleFavorite(it) }
            true
        }
        groupButton.setOnClickListener {
            val groups = listOf("全部分组") + channels.map { it.group }.distinct().sorted()
            AlertDialog.Builder(this).setTitle("选择分组").setItems(groups.toTypedArray()) { _, which ->
                group = groups[which]; groupButton.text = group; refresh()
            }.setNegativeButton("取消", null).show()
        }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = refresh()
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        list.setOnItemClickListener { _, _, position, _ ->
            val target = visible.getOrNull(position) ?: return@setOnItemClickListener
            picker?.dismiss()
            tune(target)
        }
        refresh()
        val builder = AlertDialog.Builder(this).setTitle("电视直播 · 选择频道")
            .setView(content)
            .setNeutralButton("重试当前台") { _, _ -> tune(index) }
            .setNegativeButton("关闭", null)
        if (isTvDevice) builder.setPositiveButton("上次频道") { _, _ -> switchToPreviousChannel() }
        picker = builder.create().also { dialog ->
                dialog.setOnKeyListener { _, key, event ->
                    if (key == KeyEvent.KEYCODE_MENU && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && list.hasFocus() && selectedChannel in visible) {
                        toggleFavorite(selectedChannel); true
                    } else false
                }
                dialog.setOnShowListener {
                    dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
                    if (isTvDevice) {
                        dialog.window?.setLayout(
                            minOf(dp(720), (resources.displayMetrics.widthPixels * 0.90f).toInt()),
                            WindowManager.LayoutParams.WRAP_CONTENT,
                        )
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = previousChannelIndex() != null
                    }
                    if (visible.isNotEmpty()) {
                        list.requestFocus()
                        val selected = visible.indexOf(selectedChannel)
                        if (selected >= 0) list.setSelection(selected)
                    } else if (isTvDevice) recentButton.requestFocus()
                }
                if (isTvDevice) dialog.setOnDismissListener {
                    if (!isFinishing && !isDestroyed) showBanner()
                }
                dialog.show()
            }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (channels.isEmpty()) return super.dispatchKeyEvent(event)
        val code = event.keyCode
        if (isTvDevice && code == KeyEvent.KEYCODE_LAST_CHANNEL) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) switchToPreviousChannel()
            return true
        }
        val navigation = code in listOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN)
        if (navigation) {
            if (event.action == KeyEvent.ACTION_DOWN && (event.repeatCount == 0 || SystemClock.uptimeMillis() - lastSwitch >= 300)) {
                lastSwitch = SystemClock.uptimeMillis()
                change(if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_CHANNEL_DOWN) -1 else 1)
            }
            return true
        }
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) showChannels()
            return true
        }
        if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                (getSystemService(Context.AUDIO_SERVICE) as AudioManager).adjustStreamVolume(
                    AudioManager.STREAM_MUSIC, if (code == KeyEvent.KEYCODE_DPAD_RIGHT) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                    AudioManager.FLAG_SHOW_UI)
            }
            return true
        }
        if (code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                digits = (digits + (code - KeyEvent.KEYCODE_0)).takeLast(4)
                banner.text = "频道 $digits"
                banner.visibility = View.VISIBLE
                handler.removeCallbacks(hideBanner)
                handler.removeCallbacks(commitDigits)
                handler.postDelayed(commitDigits, 1200)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onStart() {
        super.onStart()
        foreground = true
        if (isTvDevice && waitingForNetwork) {
            recoveryStartedAt = TvPerf.begin(TvPerf.Metric.LIVE_NETWORK_RECOVERY)
            handler.removeCallbacks(recoveryPoll)
            handler.post(recoveryPoll)
        } else if (isTvDevice && resumeWanted && fallbackGeneration == tuneGeneration) {
            tune(index, recovering = true)
        } else if (resumeWanted && player?.playbackState != Player.STATE_IDLE) {
            player?.seekToDefaultPosition()
            player?.play()
        }
    }

    override fun onStop() {
        foreground = false
        firstFrameStartedAt = null
        recoveryStartedAt = null
        handler.removeCallbacks(recoveryPoll)
        handler.removeCallbacks(commitDigits)
        handler.removeCallbacks(bufferWatchdog)
        digits = ""
        resumeWanted = player?.playWhenReady == true
        player?.pause()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("channel_index", index)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        picker?.dismiss()
        handler.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        if (isFinishing) playlistFile?.delete()
        super.onDestroy()
    }
}
