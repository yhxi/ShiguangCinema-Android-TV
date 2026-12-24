package com.lshai.cloudscreen

import android.app.Activity
import android.app.AlertDialog
import android.os.Debug
import android.os.SystemClock
import android.widget.TextView
import java.util.Locale

internal enum class TvVodFrameKind { START, EPISODE }

internal data class TvVodSnapshot(
    val sourceLabel: String,
    val firstFrameMs: Long?,
    val firstFrameKind: TvVodFrameKind?,
    val rebufferCount: Int?,
)

/** This tracker deliberately holds only the last VOD session, in memory. No title, URL or raw source name. */
internal class TvVodDiagnosticStore {
    private data class Session(
        val token: Long,
        var sourceLabel: String,
        var rendered: Boolean = false,
        var buffering: Boolean = false,
        var framesMs: Long? = null,
        var frameKind: TvVodFrameKind? = null,
        var rebuffers: Int = 0,
    )
    private var generation = 0L
    private var current: Session? = null

    @Synchronized fun begin(sourceLabel: String): Long {
        generation++
        current = Session(generation, sourceLabel)
        return generation
    }
    @Synchronized fun rendered(token: Long) {
        current?.takeIf { it.token == token }?.rendered = true
    }
    @Synchronized fun frame(token: Long, kind: TvVodFrameKind, start: Long, end: Long) {
        val session = current?.takeIf { it.token == token } ?: return
        if (start < 0L || end < start || end - start > TvPerf.MAX_ELAPSED_MS) return
        session.rendered = true
        session.framesMs = end - start
        session.frameKind = kind
    }
    @Synchronized fun buffering(token: Long, entered: Boolean) {
        val session = current?.takeIf { it.token == token } ?: return
        if (session.rendered && entered && !session.buffering && session.rebuffers < Int.MAX_VALUE) session.rebuffers++
        session.buffering = entered
    }
    @Synchronized fun source(token: Long, sourceLabel: String) {
        val session = current?.takeIf { it.token == token } ?: return
        session.sourceLabel = sourceLabel
        // Source probing has its own state machine and is excluded from the buffering count.
        session.buffering = false
    }
    @Synchronized fun snapshot(): TvVodSnapshot? = current?.let {
        TvVodSnapshot(it.sourceLabel, it.framesMs, it.frameKind, if (it.rendered) it.rebuffers else null)
    }
    @Synchronized fun clear() { current = null }
}

/** Canonical built-in display labels or a numbered custom source; never return untrusted raw text. */
internal fun vodDiagnosticSourceLabel(name: String, url: String, configured: List<SourceConfig>): String {
    val cleanUrl = url.trim().trimEnd('/')
    if (cleanUrl.isNotEmpty()) {
        BuiltInSources.ALL.firstOrNull { it.url.trimEnd('/') == cleanUrl }?.let { return it.name }
        val position = configured.indexOfFirst { it.url.trim().trimEnd('/') == cleanUrl }
        return if (position >= 0) "自定义片源（配置第 ${position + 1} 项）" else "自定义片源"
    }
    return BuiltInSources.ALL.firstOrNull { it.name == name }?.name
        ?: if (name.isBlank()) "未知来源" else "自定义片源"
}

/** On-device diagnostics. Existing numeric TvPerf log schema is unchanged. */
internal object TvVodDiagnostics {
    private val store = TvVodDiagnosticStore()

    fun begin(name: String, url: String, configured: List<SourceConfig>): Long =
        store.begin(vodDiagnosticSourceLabel(name, url, configured))

    fun rendered(token: Long) = store.rendered(token)

    fun frame(token: Long, kind: TvVodFrameKind, startedAt: Long) =
        store.frame(token, kind, startedAt, SystemClock.elapsedRealtime())

    fun buffering(token: Long, entered: Boolean) = store.buffering(token, entered)

    fun source(token: Long, name: String, url: String, configured: List<SourceConfig>) =
        store.source(token, vodDiagnosticSourceLabel(name, url, configured))

    private fun memoryLabel(): String = runCatching {
        val info = Debug.MemoryInfo()
        Debug.getMemoryInfo(info)
        if (info.totalPss > 0) String.format(Locale.ROOT, "%.1f MB", info.totalPss / 1024.0) else "未取得"
    }.getOrDefault("未取得")

    fun show(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val snapshot = store.snapshot()
        val kind = when (snapshot?.firstFrameKind) {
            TvVodFrameKind.START -> "起播"
            TvVodFrameKind.EPISODE -> "切集"
            null -> null
        }
        val elapsed = snapshot?.firstFrameMs
        val firstFrame = if (kind != null && elapsed != null)
            "$kind · " + String.format(Locale.ROOT, "%.2f 秒", elapsed / 1000.0)
        else "暂无实测"
        val description = buildString {
            appendLine("当前 / 最近一次点播会话")
            appendLine()
            appendLine("最近测得首帧：$firstFrame")
            appendLine("首帧后缓冲次数：${snapshot?.rebufferCount ?: "暂无实测"}")
            appendLine("最近来源：${snapshot?.sourceLabel ?: "暂无记录"}")
            appendLine("本进程 PSS 内存：${memoryLabel()}")
            appendLine()
            appendLine("缓冲次数包括切集、拖动等首帧后的状态转换，不含初始起播和换源试播。")
            append("诊断仅在本进程内存保存，不含原始地址、影视标题和账号；不上传。清空后，下次打开点播重新记录。")
        }
        val dialog = AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("播放诊断")
            .setMessage(description)
            .setPositiveButton("关闭", null)
            .setNegativeButton("刷新") { _, _ -> show(activity) }
            .setNeutralButton("清空记录") { _, _ -> store.clear(); show(activity) }
            .create()
        dialog.show()
        dialog.findViewById<TextView>(android.R.id.message)?.textSize = 16f
    }
}
