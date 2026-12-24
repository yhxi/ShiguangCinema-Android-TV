package com.lshai.cloudscreen

import java.net.SocketTimeoutException

/** Observations for one lookup worker. Never retain URLs, throwable messages or remote metadata. */
internal enum class TvSourceLookupResult {
    FOUND, NETWORK_TIMEOUT, REQUEST_FAILED, NO_MATCH, NO_EPISODE, NO_ALTERNATIVE_LINK, INCONCLUSIVE,
}

internal class TvSourceLookupEvidence {
    private var timeout = false
    private var failed = false
    private var unmatched = false
    private var episodeMissing = false
    private var unavailable = false

    fun requestFailed(error: Throwable? = null) {
        var cause = error
        repeat(8) {
            if (cause is SocketTimeoutException) timeout = true
            cause = cause?.cause
        }
        failed = true
    }
    fun noMatch() { unmatched = true }
    fun noEpisode() { episodeMissing = true }
    fun noAlternativeLink() { unavailable = true }

    // A failed query/detail is not proof that the matching episode is missing.
    fun result(found: Boolean): TvSourceLookupResult = when {
        found -> TvSourceLookupResult.FOUND
        timeout -> TvSourceLookupResult.NETWORK_TIMEOUT
        failed -> TvSourceLookupResult.REQUEST_FAILED
        unavailable -> TvSourceLookupResult.NO_ALTERNATIVE_LINK
        episodeMissing -> TvSourceLookupResult.NO_EPISODE
        unmatched -> TvSourceLookupResult.NO_MATCH
        else -> TvSourceLookupResult.INCONCLUSIVE
    }
}

internal enum class TvSourceTrialPhase(val label: String) {
    WAIT_READY("正在缓冲，等待播放器就绪"),
    CHECK_POSITION("正在核对原续播位置"),
    WAIT_FIRST_FRAME("正在验证首帧及播放进度（纯音频检查实际播放）"),
}

internal enum class TvSourceTrialResult(val label: String) {
    SUCCESS("已验证播放"),
    NETWORK_TIMEOUT("播放器网络连接超时"),
    PLAYBACK_ERROR("播放器报告线路错误"),
    NOT_READY("播放器未进入就绪状态"),
    NOT_VOD("并非可续播的点播节目"),
    POSITION_UNSUPPORTED("不支持原续播位置"),
    POSITION_MISMATCH("实际位置与原位置不匹配"),
    QUOTA("儿童时长限制"),
    STOPPED("未完成有效播放验证"),
    READY_TIMEOUT("等待就绪超时"),
    NO_FIRST_FRAME("超时未验证首帧及播放进度"),
}

/** Main-thread only. Counters describe attempts, not eligibility of every source in a parallel race. */
internal class TvSourceSwitchProgress(private val totalSources: Int) {
    private var completed = 0
    private var attempts = 0
    private var currentPhase = ""
    private var lastFailure: TvSourceTrialResult? = null
    private var timedOut = false
    private var declined = false
    private val lookupResults = mutableMapOf<TvSourceLookupResult, Int>()
    private val probeFailures = mutableMapOf<TvSourceTrialResult, Int>()

    fun discoveryFinished(result: TvSourceLookupResult) {
        completed = (completed + 1).coerceAtMost(totalSources)
        lookupResults[result] = (lookupResults[result] ?: 0) + 1
    }

    fun beginTrial() {
        attempts++
        currentPhase = TvSourceTrialPhase.WAIT_READY.label
    }

    fun trialPhase(phase: TvSourceTrialPhase) { currentPhase = phase.label }

    fun trialFailed(result: TvSourceTrialResult) {
        if (result == TvSourceTrialResult.SUCCESS) return
        lastFailure = result
        probeFailures[result] = (probeFailures[result] ?: 0) + 1
        currentPhase = ""
    }

    fun deadlineReached() { timedOut = true; currentPhase = "" }
    fun awaitConfirmation() { currentPhase = "发现候选线路，等待确认同一作品" }
    fun confirmationDeclined() { declined = true; currentPhase = "" }

    fun message(position: String, safeSourceLabel: String): String = buildString {
        append("当前来源：$safeSourceLabel · 原续播位置 $position\n")
        append("已完成检查 $completed/$totalSources 个来源")
        val found = lookupResults[TvSourceLookupResult.FOUND] ?: 0
        if (found > 0) append(" · 找到 $found 个候选")
        append("\n\n")
        if (currentPhase.isNotBlank() && currentPhase != "发现候选线路，等待确认同一作品") {
            append("正在尝试第 $attempts 条线路\n")
            append(currentPhase)
        } else {
            append(currentPhase.ifBlank { "正在查找可续播的同一集线路" })
            if (lastFailure != null) append("\n上一条：${lastFailure!!.label}")
        }
    }

    fun failureMessage(online: Boolean, position: String): String = buildString {
        append("已保留原来源与续播位置 $position；能否恢复播放取决于原线路状态。\n\n")
        if (!online) append("网络未连接。")
        else if (declined) append("候选作品未获确认，未执行切换。")
        else if (timedOut) append("本轮换源检查期限已到，部分来源可能尚未完成。")
        else if (lastFailure != null) append("试播未通过：${lastFailure!!.label}。")
        else append("未找到可确认并续播的同一集线路。")
        append("\n已完成 $completed/$totalSources 个来源；实际试播 $attempts 条线路。")
        val results = listOf(
            TvSourceLookupResult.NETWORK_TIMEOUT to "请求超时",
            TvSourceLookupResult.REQUEST_FAILED to "查询或详情失败",
            TvSourceLookupResult.NO_MATCH to "未匹配作品",
            TvSourceLookupResult.NO_EPISODE to "未匹配集数",
            TvSourceLookupResult.NO_ALTERNATIVE_LINK to "没有其他可试链接",
        ).mapNotNull { (result, label) ->
            lookupResults[result]?.takeIf { it > 0 }?.let { "$label $it" }
        }
        if (results.isNotEmpty()) append("\n查询结果：" + results.joinToString("；"))
        if (probeFailures.isNotEmpty()) {
            append("\n试播结果：" + probeFailures.entries.joinToString("；") { "${it.key.label} ${it.value}" })
        }
    }
}
