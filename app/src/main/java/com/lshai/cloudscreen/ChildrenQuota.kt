package com.lshai.cloudscreen

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Main-thread owner of one shared child playback allowance. */
internal object ChildrenQuota {
    private lateinit var app: Context
    private val handler = Handler(Looper.getMainLooper())
    private var started = false
    private var last = 0L
    private var day = ""
    private var used = 0L
    private var persistedUsed = 0L
    private var lastPersistedAt = 0L
    private var player: ExoPlayer? = null
    private var childPlayback = false
    private var playbackTitle = ""
    private var attachedTitle = ""
    private val dailyDetails = linkedMapOf<String, Long>()
    private var wasActive = false
    private var warnedDay = ""
    private val catalogKeys by lazy { ChildrenCatalog.preloadOrder().map(::normalizeSeries).toSet() }
    private val store get() = app.getSharedPreferences("children_daily_quota", Context.MODE_PRIVATE)
    private fun today() = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    private val tick = object : Runnable {
        override fun run() {
            settle(); enforce()
            if (active() && remaining() in 1..60_000L && warnedDay != day) {
                warnedDay = day
                android.widget.Toast.makeText(app, "今天的儿童时间还剩 1 分钟", android.widget.Toast.LENGTH_LONG).show()
            }
            handler.postDelayed(this, 1000)
        }
    }
    fun init(context: Context) {
        if (started) return
        app = context.applicationContext
        day = store.getString("day", "").orEmpty()
        used = store.getLong("used", 0L)
        runCatching {
            val json = org.json.JSONObject(store.getString("details", "{}").orEmpty())
            json.keys().forEach { key -> dailyDetails[key] = json.optLong(key).coerceAtLeast(0L) }
        }
        last = SystemClock.elapsedRealtime()
        persistedUsed = used
        lastPersistedAt = last
        started = true
        settle()
        handler.post(tick)
    }
    private fun active() = quotaPlaybackActive(childPlayback, player?.isPlaying == true)
    private fun settle() {
        if (!started) return
        val now = SystemClock.elapsedRealtime()
        val currentDay = today()
        val previousUsed = used
        val sameDay = day == currentDay
        if (!sameDay) {
            val calendar = java.util.Calendar.getInstance()
            val midnight = (calendar.clone() as java.util.Calendar).apply {
                set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
            }
            used = quotaUsage(false, used, now - last, wasActive, calendar.timeInMillis - midnight.timeInMillis)
            day = currentDay
            store.edit().putString("day", day).putLong("used", used).putString("details", "{}").putInt("bonus", 0).apply()
            persistedUsed = -1L
            lastPersistedAt = now
        } else if (wasActive && now > last) {
            used = quotaUsage(true, used, now - last, true, 0)

        }
        val charged = if (sameDay) (used - previousUsed).coerceAtLeast(0L) else used
        addQuotaDetail(dailyDetails, playbackTitle, charged, newDay = !sameDay)
        last = now
        wasActive = active()
        persistUsage(false)
    }
    private fun persistUsage(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (used != persistedUsed && (force || now - lastPersistedAt >= 5_000L)) {
            val details = org.json.JSONObject()
            dailyDetails.forEach { (title, millis) -> details.put(title, millis) }
            store.edit().putLong("used", used).putString("details", details.toString()).apply()
            persistedUsed = used
            lastPersistedAt = now
        }
    }
    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) { settle(); if (!isPlaying) persistUsage(true); enforce() }
        // Media keys, notifications and source retries can request play while still buffering.
        // Pause the request, not just isPlaying, so an exhausted child cannot resume briefly.
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            settle()
            if (!playWhenReady) persistUsage(true)
            enforce()
        }
    }
    fun attach(context: Context, target: ExoPlayer, child: Boolean, title: String) {
        init(context); settle()
        player?.removeListener(listener)
        player = target; childPlayback = child
        attachedTitle = seriesNameOf(title).trim()
        playbackTitle = if (child) attachedTitle.ifBlank { "未命名作品" } else ""
        target.addListener(listener)
        wasActive = active(); enforce()
    }
    fun detach(target: ExoPlayer?) {
        if (player !== target) return
        settle(); persistUsage(true); player?.removeListener(listener); player = null; childPlayback = false; playbackTitle = ""; attachedTitle = ""; wasActive = active()
    }
    fun canPlay(context: Context, target: ExoPlayer): Boolean {
        init(context)
        return !quotaBlocksPlay(player === target && childPlayback, remaining())
    }
    private fun enforce() {
        val target = player ?: return
        if (quotaBlocksPlay(childPlayback, remaining()) && target.playWhenReady) {
            target.pause()
            if (BackgroundPlayback.player === target) BackgroundPlayback.persist(app)
        }
    }
    fun dailyMinutes(context: Context): Int { init(context); return store.getInt("limit", 15) }
    fun totalMillis(context: Context): Long {
        init(context); settle()
        return (store.getInt("limit", 15).toLong() + store.getInt("bonus", 0)).coerceAtLeast(1L) * 60_000L
    }
    fun remaining(): Long {
        settle()
        return ((store.getInt("limit", 15).toLong() + store.getInt("bonus", 0)) * 60_000L - used).coerceAtLeast(0L)
    }
    fun remaining(context: Context): Long { init(context); return remaining() }
    fun label(context: Context): String {
        val left = remaining(context)
        return quotaRemainingLabel(left, isTv(context))
    }
    fun isChild(context: Context, title: String): Boolean {
        init(context)
        val key = childQuotaKey(title)
        return key.isNotEmpty() && matchesChildQuotaTitle(title, catalogKeys + store.getStringSet("titles", emptySet()).orEmpty())
    }
    fun mark(context: Context, title: String) {
        init(context)
        val key = childQuotaKey(title)
        if (key.isEmpty() || isBuiltIn(title)) return
        val titles = store.getStringSet("titles", emptySet()).orEmpty().toMutableSet()
        if (titles.add(key)) {
            store.edit().putStringSet("titles", titles).apply()
            // A parent may mark the currently playing work while the player is detached
            // in the background. Start charging from this instant, not from its earlier
            // unregulated playback, and retain child protection for this session.
            if (player != null && !childPlayback && matchesChildQuotaTitle(attachedTitle, titles)) {
                settle()
                childPlayback = true
                playbackTitle = attachedTitle.ifBlank { "未命名作品" }
                wasActive = active()
                enforce()
            }
        }
    }
    private fun isTv(context: Context): Boolean =
        context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK ==
            android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
            context.packageManager.hasSystemFeature("android.software.leanback")

    private data class Palette(
        val surface: Int, val panel: Int, val button: Int, val focused: Int,
        val ink: Int, val muted: Int, val border: Int, val focus: Int,
        val primary: Int, val warning: Int, val danger: Int
    )
    private fun palette(activity: Activity) = if (isTv(activity))
        Palette(0xFF17313A.toInt(), 0xFF25434E.toInt(), 0xFF294954.toInt(), 0xFF375C65.toInt(),
            0xFFF5F4E8.toInt(), 0xFFC2D5D7.toInt(), 0xFF41616E.toInt(), 0xFFE9D89F.toInt(),
            0xFF216459.toInt(), 0xFF5A4832.toInt(), 0xFFFFB1A3.toInt())
    else Palette(0xFFFFFDF6.toInt(), 0xFFFFFFFF.toInt(), 0xFFE6F2EA.toInt(), 0xFFC5E9D7.toInt(),
            0xFF173B35.toInt(), 0xFF40645A.toInt(), 0xFFDFE8E2.toInt(), 0xFF0F766E.toInt(),
            0xFF0F766E.toInt(), 0xFFFFE8CE.toInt(), 0xFFAE3B32.toInt())
    private fun builder(activity: Activity): AlertDialog.Builder =
        AlertDialog.Builder(android.view.ContextThemeWrapper(activity,
            if (isTv(activity)) android.R.style.Theme_Material_Dialog_Alert
            else android.R.style.Theme_Material_Light_Dialog_Alert))
    private fun restoreFocus(activity: Activity, original: android.view.View?) {
        if (!isTv(activity)) return
        activity.window.decorView.post {
            if (!activity.isFinishing && !activity.isDestroyed && original?.isAttachedToWindow == true &&
                original.isShown && original.isFocusable) original.requestFocus()
        }
    }
    private fun panelTitle(activity: Activity, title: String): android.view.View {
        fun dp(n: Int) = (n * activity.resources.displayMetrics.density).toInt()
        val colors = palette(activity)
        return android.widget.LinearLayout(activity).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(10))
            addView(ChildrenArtworkView(activity).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(colors.panel); cornerRadius = dp(12).toFloat()
                }
                clipToOutline = true
                importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, android.widget.LinearLayout.LayoutParams(dp(72), dp(58)))
            addView(android.widget.TextView(activity).apply {
                text = title; textSize = if (isTv(activity)) 22f else 20f; setTextColor(colors.ink)
                setTypeface(null, android.graphics.Typeface.BOLD)
                setPadding(dp(12), 0, 0, 0)
            }, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
        }
    }
    private fun stylePanel(activity: Activity, dialog: AlertDialog) {
        val density = activity.resources.displayMetrics.density
        val colors = palette(activity)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.GradientDrawable().apply {
            setColor(colors.surface); cornerRadius = 22 * density
            setStroke((density * 1).toInt().coerceAtLeast(1), colors.border)
        })
        val available = activity.resources.displayMetrics.widthPixels
        dialog.window?.setLayout(minOf(((if (isTv(activity)) 540 else 480) * density).toInt(), (available * .94f).toInt()), -2)
        listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE).forEach { which ->
            dialog.getButton(which)?.setTextColor(colors.focus)
        }
    }

    private fun numberPanel(
        activity: Activity, title: String, explanation: String, maxDigits: Int,
        preview: (String) -> String = { "" },
        validate: (Int?) -> String?, accepted: (Int) -> Unit, cancelled: () -> Unit = {},
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val colors = palette(activity)
        val tv = isTv(activity)
        fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
        val content = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(8))
        }
        content.addView(android.widget.TextView(activity).apply { text = explanation; textSize = if (tv) 17f else 15f; setTextColor(colors.muted) })
        val display = android.widget.TextView(activity).apply {
            textSize = 28f; gravity = android.view.Gravity.CENTER
            setTextColor(colors.ink)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(colors.panel); cornerRadius = dp(14).toFloat()
                setStroke(dp(1), colors.border)
            }
            setPadding(0, dp(8), 0, dp(8)); contentDescription = "尚未输入数字"
        }
        content.addView(display)
        val detail = android.widget.TextView(activity).apply { textSize = if (tv) 16f else 14f; minLines = 2; setTextColor(colors.muted); setPadding(0, dp(6), 0, 0) }
        content.addView(detail)
        val error = android.widget.TextView(activity).apply { setTextColor(colors.danger); minLines = 1 }
        content.addView(error)
        val dialog = builder(activity).setCustomTitle(panelTitle(activity, title))
            .setView(android.widget.ScrollView(activity).apply { addView(content) })
            .setNegativeButton("取消", null).create()
        var input = ""
        var submitted = false
        dialog.setOnDismissListener { if (!submitted) cancelled() }
        fun refresh() {
            display.text = input.ifEmpty { "—" }
            display.contentDescription = "已输入：${input.ifEmpty { "空" }}"
            detail.text = preview(input)
            error.text = ""
        }
        fun append(digit: String) {
            if (input.length >= maxDigits) return
            input = if (input == "0") digit else input + digit
            refresh()
        }
        fun submit() {
            if (submitted) return
            val number = input.toIntOrNull()
            val message = validate(number)
            if (message != null) { error.text = message; return }
            submitted = true
            dialog.dismiss()
            accepted(number!!)
        }
        val labels = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "删除", "0", "确认")
        val buttons = mutableListOf<android.widget.Button>()
        labels.chunked(3).forEach { keys ->
            val row = android.widget.LinearLayout(activity)
            keys.forEach { key ->
                val button = android.widget.Button(activity).apply {
                    text = key; textSize = if (tv) 20f else 18f
                    isAllCaps = false
                    background = android.graphics.drawable.StateListDrawable().apply {
                        fun shape(color: Int, focused: Boolean = false) = android.graphics.drawable.GradientDrawable().apply {
                            setColor(color); cornerRadius = dp(12).toFloat()
                            setStroke(dp(if (focused) 3 else 1), if (focused) colors.focus else colors.border)
                        }
                        addState(intArrayOf(android.R.attr.state_focused), shape(if (key == "确认") colors.primary else colors.focused, true))
                        addState(intArrayOf(android.R.attr.state_pressed), shape(if (key == "确认") colors.primary else colors.focused, true))
                        addState(intArrayOf(), shape(when (key) { "确认" -> colors.primary; "删除" -> colors.warning; else -> colors.panel }))
                    }
                    setTextColor(if (key == "确认") android.graphics.Color.WHITE else colors.ink)
                    stateListAnimator = null
                    backgroundTintList = null
                    setOnClickListener {
                        when (key) {
                            "删除" -> { input = input.dropLast(1); refresh() }
                            "确认" -> submit()
                            else -> append(key)
                        }
                    }
                }
                buttons.add(button)
                row.addView(button, android.widget.LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                    setMargins(dp(3), dp(3), dp(3), dp(3))
                })
            }
            content.addView(row)
        }
        // Explicit neighbours keep D-pad movement inside the number pad predictable.
        buttons.forEach { button ->
            button.id = android.view.View.generateViewId()
        }
        buttons.forEachIndexed { index, button ->
            if (index % 3 > 0) button.nextFocusLeftId = buttons[index - 1].id
            if (index % 3 < 2) button.nextFocusRightId = buttons[index + 1].id
            if (index >= 3) button.nextFocusUpId = buttons[index - 3].id
            if (index + 3 < buttons.size) button.nextFocusDownId = buttons[index + 3].id
        }
        dialog.setOnKeyListener { _, code, event ->
            val digit = when (code) {
                in android.view.KeyEvent.KEYCODE_0..android.view.KeyEvent.KEYCODE_9 -> code - android.view.KeyEvent.KEYCODE_0
                in android.view.KeyEvent.KEYCODE_NUMPAD_0..android.view.KeyEvent.KEYCODE_NUMPAD_9 -> code - android.view.KeyEvent.KEYCODE_NUMPAD_0
                else -> -1
            }
            if (digit >= 0 || code == android.view.KeyEvent.KEYCODE_DEL) {
                if (event.action == android.view.KeyEvent.ACTION_DOWN) {
                    if (event.repeatCount == 0) {
                        if (digit >= 0) append(digit.toString()) else { input = input.dropLast(1); refresh() }
                    }
                }
                true
            } else false
        }
        refresh()
        dialog.setOnShowListener {
            stylePanel(activity, dialog)
            dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
            buttons.first().requestFocus()
        }
        dialog.show()
    }

    private fun verifyParent(activity: Activity, cancelled: () -> Unit = {}, accepted: () -> Unit) {
        init(activity)
        val random = java.util.Random()
        val a = random.nextInt(8) + 2; val b = random.nextInt(8) + 2
        val digits = arrayOf("零", "壹", "贰", "叁", "肆", "伍", "陆", "柒", "捌", "玖")
        numberPanel(activity, "家长验证：${digits[a]} × ${digits[b]} = ？", "点击数字输入答案，输入 10 请依次按 1、0。", 2,
            validate = { if (it == a * b) null else "答案不正确，请删除后重新输入" },
            accepted = { accepted() }, cancelled = cancelled)
    }
    fun parent(activity: Activity, after: () -> Unit) {
        val origin = activity.currentFocus
        val restore = { restoreFocus(activity, origin) }
        parentFlow(activity, { after(); restore() }, restore)
    }
    private fun parentFlow(activity: Activity, after: () -> Unit, cancelled: () -> Unit) {
        verifyParent(activity, cancelled = cancelled) { showParentMenu(activity, after, cancelled) }
    }
    private fun showParentMenu(activity: Activity, after: () -> Unit, cancelled: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        settle()
        val colors = palette(activity)
        val tv = isTv(activity)
        fun dp(n: Int) = (n * activity.resources.displayMetrics.density).toInt()
        val daily = dailyMinutes(activity)
        val left = remaining(activity)
        val total = (daily.toLong() + store.getInt("bonus", 0)).coerceAtLeast(1L) * 60_000L
        val manual = store.getStringSet("titles", emptySet()).orEmpty().filterNot(::isBuiltIn).sorted()
        val ink = colors.ink
        val muted = colors.muted
        fun rounded(color: Int, stroke: Int? = null) = android.graphics.drawable.GradientDrawable().apply {
            setColor(color); cornerRadius = dp(15).toFloat()
            if (stroke != null) setStroke(dp(if (stroke == colors.focus) 3 else 1).coerceAtLeast(1), stroke)
        }
        fun label(text: String, size: Float, color: Int = ink) = android.widget.TextView(activity).apply {
            this.text = text; textSize = size; setTextColor(color)
        }
        fun action(text: String, primary: Boolean = false, click: () -> Unit) = android.widget.TextView(activity).apply {
            this.text = text; textSize = 16f; gravity = android.view.Gravity.CENTER
            setTextColor(if (primary) android.graphics.Color.WHITE else colors.ink)
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            isFocusable = true; isClickable = true
            background = rounded(if (primary) colors.primary else colors.button)
            setOnFocusChangeListener { view, focused ->
                view.background = rounded(if (primary) colors.primary else if (focused) colors.focused else colors.button,
                    if (focused) colors.focus else null)
                if (focused) view.post {
                    view.requestRectangleOnScreen(android.graphics.Rect(0, 0, view.width, view.height), false)
                }
            }
            setOnClickListener { click() }
        }
        lateinit var dialog: AlertDialog
        var advancing = false
        fun advance(next: () -> Unit) {
            advancing = true
            dialog.dismiss()
            next()
        }
        fun reopen() = showParentMenu(activity, after, cancelled)
        fun openLimit(fixed: Boolean) = advance {
            numberPanel(activity, if (fixed) "修改每日固定额度" else "仅今天加时",
                if (fixed) "当前每天 $daily 分钟。修改后今天立即生效，以后每天沿用新额度；已用时间不清零。"
                else "每日固定 $daily 分钟。这里只增加今天的时间，不改变每日固定额度。", 3,
                preview = { input ->
                    val minutes = input.toIntOrNull()
                    if (minutes == null || minutes !in 1..240) "请输入 1—240 分钟"
                    else if (fixed) "确认后：每天 $minutes 分钟，明天也是 $minutes 分钟。"
                    else "今天额外增加 $minutes 分钟；明天恢复为 $daily 分钟。"
                },
                validate = { if (it != null && it in 1..240) null else "请输入 1—240 的分钟数" },
                accepted = { minutes ->
                    settle()
                    store.edit().putInt(if (fixed) "limit" else "bonus",
                        if (fixed) minutes else (store.getInt("bonus", 0).toLong() + minutes).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()).apply()
                    if (remaining() > 60_000L) warnedDay = ""
                    enforce()
                    android.widget.Toast.makeText(activity,
                        if (fixed) "每日固定额度已改为 $minutes 分钟，明天同样生效" else "今天已加 $minutes 分钟，明天仍为 $daily 分钟",
                        android.widget.Toast.LENGTH_LONG).show()
                    after()
                }, cancelled = { reopen() })
        }
        val content = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(16))
        }
        val heading = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
        }
        heading.addView(label("儿童时间管理", 22f).apply { setTypeface(null, android.graphics.Typeface.BOLD) },
            android.widget.LinearLayout.LayoutParams(0, -2, 1f))
        val close = action("关闭") { dialog.dismiss() }.apply {
            setTextColor(muted); background = rounded(colors.surface); setTypeface(null, android.graphics.Typeface.NORMAL)
        }
        heading.addView(close, android.widget.LinearLayout.LayoutParams(-2, dp(48)))
        content.addView(heading)
        val status = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = rounded(colors.panel, colors.border)
        }
        val statusLine = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
        }
        statusLine.addView(label(quotaRemainingLabel(left, tv), 19f).apply {
            setTypeface(null, android.graphics.Typeface.BOLD)
        }, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
        statusLine.addView(label("每日 $daily 分钟", 14f, muted))
        status.addView(statusLine)
        if (tv) status.addView(label("已看 ${(used + 59_999) / 60_000} 分钟  ·  今天总额度 ${total / 60_000} 分钟", 14f, muted).apply {
            setPadding(0, dp(6), 0, 0)
        })
        val progress = android.widget.ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000; this.progress = ((left.toDouble() / total).coerceIn(0.0, 1.0) * 1000).toInt()
            progressTintList = android.content.res.ColorStateList.valueOf(if (tv) colors.focus else 0xFF599F7D.toInt())
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(colors.button)
            contentDescription = "今日剩余时间"
        }
        status.addView(progress, android.widget.LinearLayout.LayoutParams(-1, dp(5)).apply { topMargin = dp(12) })
        content.addView(status, android.widget.LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        val actions = android.widget.LinearLayout(activity).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
        actions.addView(action("改每日额度") { openLimit(true) }, android.widget.LinearLayout.LayoutParams(0, dp(56), 1f).apply { rightMargin = dp(6) })
        actions.addView(action("仅今天加时", true) { openLimit(false) }, android.widget.LinearLayout.LayoutParams(0, dp(56), 1f).apply { leftMargin = dp(6) })
        content.addView(actions, android.widget.LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        content.addView(label("今日观看明细", 16f, muted).apply { setPadding(0, dp(18), 0, dp(8)) })
        if (dailyDetails.isEmpty()) content.addView(label("暂无本次更新后的观看明细，原有总用时仍保留。", 14f, muted))
        else dailyDetails.entries.sortedByDescending { it.value }.forEach { (title, millis) ->
            content.addView(label("$title  ·  约 ${(millis + 59_999) / 60_000} 分钟", 14f, ink).apply { setPadding(0, dp(4), 0, dp(4)) })
        }
        content.addView(label("手动加入的作品（${manual.size}）", 16f, muted).apply { setPadding(0, dp(18), 0, dp(8)) })
        if (manual.isEmpty()) content.addView(label("还没有手动加入的作品。内置儿童清单里的动画已自动计时。", 14f, muted))
        else manual.forEach { title ->
            content.addView(action("$title  ·  管理") {
                advance { confirmRemove(activity, title, after, { reopen() }) }
            }, android.widget.LinearLayout.LayoutParams(-1, dp(50)).apply { topMargin = dp(4) })
        }
        content.addView(label("内置清单自动识别，不能移除；手动加入的作品须经家长验证后移除。", 13f, muted).apply { setPadding(0, dp(14), 0, 0) })
        content.addView(action("查看全部受管理作品") { advance { showManagedTitles(activity, after, { reopen() }) } },
            android.widget.LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(10) })
        val scroll = android.widget.ScrollView(activity).apply { isFillViewport = false; addView(content) }
        dialog = builder(activity).setView(scroll).create()
        dialog.setOnDismissListener { if (!advancing) cancelled() }
        dialog.setOnShowListener {
            stylePanel(activity, dialog)
            dialog.window?.setLayout(minOf(dp(if (tv) 620 else 520), (activity.resources.displayMetrics.widthPixels * .94f).toInt()),
                android.view.WindowManager.LayoutParams.WRAP_CONTENT)
            actions.getChildAt(0).requestFocus()
        }
        dialog.show()
    }

    private fun isBuiltIn(title: String): Boolean = matchesChildQuotaTitle(title, catalogKeys)
    fun origin(context: Context, title: String): String {
        init(context)
        return if (isBuiltIn(title)) "自动识别" else "手动/历史加入"
    }
    private fun confirmRemove(activity: Activity, title: String, after: () -> Unit, cancelled: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        var advancing = false
        val dialog = builder(activity).setTitle("移除《$title》的儿童计时？")
            .setMessage("移除后该作品不再计入儿童额度，不会清零今天已用时间。")
            .setPositiveButton("家长验证后移除") { _, _ ->
                advancing = true
                verifyParent(activity, cancelled = cancelled) {
                    val titles = store.getStringSet("titles", emptySet()).orEmpty().toMutableSet()
                    titles.remove(title)
                    store.edit().putStringSet("titles", titles).apply()
                    after()
                }
            }.setNegativeButton("取消", null).create()
        dialog.setOnDismissListener { if (!advancing) cancelled() }
        dialog.setOnShowListener { stylePanel(activity, dialog) }
        dialog.show()
    }

    private fun showManagedTitles(activity: Activity, after: () -> Unit, cancelled: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        val automatic = ChildrenCatalog.preloadOrder()
        val manual = store.getStringSet("titles", emptySet()).orEmpty().filterNot(::isBuiltIn).sorted()
        val rows = manual.map { "手动/历史 · $it" } + automatic.map { "自动 · $it" }
        var advancing = false
        val dialog = builder(activity).setTitle("受管理作品 · 自动 ${automatic.size} 部 / 手动 ${manual.size} 部")
            .setItems(rows.toTypedArray()) { _, index ->
                advancing = true
                val reopen = { showManagedTitles(activity, after, cancelled) }
                if (index >= manual.size) {
                    val info = builder(activity).setTitle(automatic[index - manual.size])
                        .setMessage("内置系列自动纳入，每季及匹配的系列副标题共同受每日额度限制。")
                        .setPositiveButton("关闭", null).create()
                    info.setOnDismissListener { reopen() }
                    info.setOnShowListener { stylePanel(activity, info) }
                    info.show()
                } else {
                    confirmRemove(activity, manual[index], after, reopen)
                }
            }.setNegativeButton("返回", null).create()
        dialog.setOnDismissListener { if (!advancing) cancelled() }
        dialog.setOnShowListener { stylePanel(activity, dialog) }
        dialog.show()
    }
    fun locked(activity: Activity, onClose: (() -> Unit)? = null, after: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        val origin = activity.currentFocus
        var advancing = false
        fun reopen() {
            if (!activity.isFinishing && !activity.isDestroyed) {
                if (remaining(activity) > 0L) after() else locked(activity, onClose, after)
            }
        }
        val dialog = builder(activity)
            .setCustomTitle(panelTitle(activity, "今天的儿童时间已用完"))
            .setMessage("每日固定 ${dailyMinutes(activity)} 分钟，明天恢复为 ${dailyMinutes(activity)} 分钟。家长可通过计算题仅给今天加时。")
            .setPositiveButton("家长加时") { _, _ ->
                advancing = true
                parentFlow(activity, { reopen() }, { reopen() })
            }
            .setNegativeButton(if (onClose == null) "关闭" else "返回", null).create()
        dialog.setOnDismissListener {
            if (!advancing) {
                onClose?.invoke()
                restoreFocus(activity, origin)
            }
        }
        dialog.setOnShowListener { stylePanel(activity, dialog) }
        dialog.show()
    }
}
