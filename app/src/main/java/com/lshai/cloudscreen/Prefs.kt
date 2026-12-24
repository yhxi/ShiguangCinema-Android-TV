package com.lshai.cloudscreen

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** App 本地观看历史条目。完全本地，不与网页版/其它设备同步。 */
/**
 * 一条观看记录。
 *
 * 后四个字段是「从历史继续看时能不能恢复选集」的关键：
 * 以前只存当前这一集的 playUrl 和一句标题（"海贼王 · 第 1135/1180 集"），
 * 于是从历史进去播放器只有 1 个地址，点「选集」就提示"当前片源只有一集"。
 * 现在记下剧名 / 采集站 / vodId / 集号，播放器可以回查整季列表。
 */
data class HistoryEntry(
    val title: String,
    val playUrl: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long,
    val cover: String = "",
    /** 干净剧名，不含「 · 第 x/y 集」 */
    val seriesTitle: String = "",
    /** 采集站 vodId，能直接查详情 */
    val vodId: String = "",
    /** 采集站接口地址 */
    val sourceUrl: String = "",
    val sourceName: String = "",
    /** 在整季里的下标（从 0 开始）；-1 表示不知道 */
    val episodeIndex: Int = -1,
    val year: String = "",
    val typeName: String = "",
)

/** 本地配置：服务器、会话 Cookie、片源列表。全部存在应用私有 SharedPreferences。 */
class Prefs(ctx: Context) {
    var childrenTimerMinutes: Int
        get() = sp.getInt("children_timer_minutes", 0)
        set(value) { sp.edit().putInt("children_timer_minutes", value.coerceIn(0, 90)).apply() }

    var smoothUi: Boolean
        get() = sp.getBoolean("smooth_ui", false)
        set(value) { sp.edit().putBoolean("smooth_ui", value).apply() }
    var tvDisplayFont: Int
        get() = sp.getInt("tv_display_font", 0).coerceIn(-1, 1)
        set(value) { sp.edit().putInt("tv_display_font", value.coerceIn(-1, 1)).apply() }
    var tvPosterDensity: Int
        get() = sp.getInt("tv_poster_density", 0).coerceIn(-1, 1)
        set(value) { sp.edit().putInt("tv_poster_density", value.coerceIn(-1, 1)).apply() }
    var tvSafeGutter: Int
        get() = sp.getInt("tv_safe_gutter", 0).coerceIn(0, 2)
        set(value) { sp.edit().putInt("tv_safe_gutter", value.coerceIn(0, 2)).apply() }
    var uiStatsEnabled: Boolean
        get() = sp.getBoolean("ui_stats_enabled", false)
        set(value) { sp.edit().putBoolean("ui_stats_enabled", value).apply() }

    data class ServerProfile(val url: String, val password: String, val cookie: String)

    private val appContext = ctx.applicationContext
    private val sp = appContext.getSharedPreferences("cloudscreen", Context.MODE_PRIVATE)
    // The raw preference string is the cache key, so writes by other Prefs instances invalidate it.
    private var cachedHistoryRaw: String? = null
    private var cachedHistory: List<HistoryEntry> = emptyList()
    private var cachedFavoritesRaw: String? = null
    private var cachedFavorites: List<Favorite> = emptyList()
    private companion object {
        val keyMigrationLock = Any()
        val serverProfileLock = Any()
        val playbackLock = Any()
        var playbackRevision = 0L
        val playbackWriter = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "playback-persistence").apply { isDaemon = true }
        }
    }

    fun savePlaybackSnapshot(url: String, series: String, index: Int, position: Long, entry: HistoryEntry?) {
        val revision = synchronized(playbackLock) { playbackRevision }
        playbackWriter.execute {
            synchronized(playbackLock) {
                if (revision == playbackRevision) {
                    saveProgress(url, position)
                    saveEpisodeProgress(series, index, position)
                    if (entry != null) upsertHistory(entry)
                }
            }
        }
    }

    internal fun awaitPendingPlaybackWrites() {
        playbackWriter.submit {}.get()
    }

    /** Migrate the old 32-bit key lazily, preserving its value type. */
    private fun stableKey(prefix: String, value: String): String {
        val digest = stableDigest(value)
        val key = prefix + "v2:" + digest
        val legacy = prefix + value.hashCode()
        synchronized(keyMigrationLock) {
            if (!sp.contains(key) && sp.contains(legacy)) {
                val editor = sp.edit()
                when (val old = sp.all[legacy]) {
                    is String -> editor.putString(key, old)
                    is Long -> editor.putLong(key, old)
                    is Int -> editor.putInt(key, old)
                    is Boolean -> editor.putBoolean(key, old)
                    is Float -> editor.putFloat(key, old)
                }
                editor.remove(legacy).apply()
            }
        }
        return key
    }

    private fun scoped(key: String): String = stableKey("$key:", serverUrl)

    private fun saveEncrypted(key: String, value: String) {
        val encrypted = runCatching { Secret.encrypt(value) }.getOrNull()
        if (encrypted == null) return
        sp.edit().putString(key, encrypted).apply()
    }

    var serverUrl: String
        get() = sp.getString("server_url", "") ?: ""
        set(v) = synchronized(serverProfileLock) {
            sp.edit().putString("server_url", v.trim().trimEnd('/')).apply()
        }

    /** 访问密码：落盘前用 AndroidKeyStore 的 AES-GCM 加密（兼容旧的明文值） */
    var password: String
        get() = Secret.decrypt(sp.getString("password", "") ?: "")
        set(v) = saveEncrypted("password", v)

    /** 会话 Cookie：同上是敏感凭据，加密存 */
    var cookie: String
        get() = Secret.decrypt(sp.getString("cookie", "") ?: "")
        set(v) = saveEncrypted("cookie", v)

    fun savedServers(): List<ServerProfile> = try {
        val arr = JSONArray(Secret.decrypt(sp.getString("server_profiles", "[]") ?: "[]"))
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val url = o.optString("url", "")
            if (url.isBlank()) null else ServerProfile(
                url, o.optString("password", ""), o.optString("cookie", ""))
        }
    } catch (_: Exception) {
        emptyList()
    }

    fun rememberServer(
        url: String, password: String, cookie: String,
        expectedCurrentUrl: String? = null, makeCurrent: Boolean = false,
    ): Boolean = synchronized(serverProfileLock) {
        if (expectedCurrentUrl != null && serverUrl != expectedCurrentUrl) return@synchronized false
        val normalized = url.trim().trimEnd('/')
        try {
            val stored = sp.getString("server_profiles", "[]").orEmpty()
            val decoded = Secret.decrypt(stored)
            // A temporarily inaccessible keystore must not turn existing profiles into an empty list.
            if (!serverProfilesReadable(stored, decoded)) return@synchronized false
            val profiles = savedServers().filterNot { it.url == normalized }.toMutableList()
            profiles.add(0, ServerProfile(normalized, password, cookie))
            val arr = JSONArray()
            profiles.take(8).forEach { profile ->
                arr.put(JSONObject().apply {
                    put("url", profile.url); put("password", profile.password); put("cookie", profile.cookie)
                })
            }
            val encryptedProfiles = Secret.encrypt(arr.toString())
            val encryptedPassword = Secret.encrypt(password)
            val encryptedCookie = Secret.encrypt(cookie)
            val oldProfiles = sp.getString("server_profiles", null)
            val oldUrl = sp.getString("server_url", null)
            val oldPassword = sp.getString("password", null)
            val oldCookie = sp.getString("cookie", null)
            val editor = sp.edit().putString("server_profiles", encryptedProfiles)
                .putString("password", encryptedPassword).putString("cookie", encryptedCookie)
            if (makeCurrent) editor.putString("server_url", normalized)
            val saved = editor.commit()
            if (!saved) {
                // commit() can fail after changing the in-memory map: restore the prior values too.
                val rollback = sp.edit()
                fun restore(key: String, value: String?) {
                    if (value == null) rollback.remove(key) else rollback.putString(key, value)
                }
                restore("server_profiles", oldProfiles); restore("password", oldPassword); restore("cookie", oldCookie)
                if (makeCurrent) restore("server_url", oldUrl)
                rollback.apply()
            }
            saved
        } catch (_: Exception) {
            // Keep existing stored credentials; never replace them with unencrypted new values.
            false
        }
    }

    fun sources(): MutableList<SourceConfig> {
        val text = sp.getString(scoped("sources"), "[]") ?: "[]"
        val out = ArrayList<SourceConfig>()
        try {
            val arr = JSONArray(text)
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { o -> SourceConfig.fromJson(o)?.let { out.add(it) } }
            }
        } catch (_: Exception) {
        }
        // Per-server, one-time addition; existing disabled sources and custom entries retain their state.
        val marker = scoped("builtin_sources_nov2026_migrated")
        if (out.isNotEmpty() && !sp.getBoolean(marker, false)) {
            val merged = supplementBuiltInSources(out)
            if (merged.size != out.size) {
                out.clear()
                out.addAll(merged)
                saveSources(out)
            }
            sp.edit().putBoolean(marker, true).apply()
        }
        val feifanMarker = scoped("builtin_feifan_https_migrated")
        if (out.isNotEmpty() && !sp.getBoolean(feifanMarker, false)) {
            val merged = supplementFeifanSource(out)
            if (merged.size != out.size) {
                out.clear(); out.addAll(merged)
                saveSources(out)
            }
            sp.edit().putBoolean(feifanMarker, true).apply()
        }
        return out
    }

    fun saveSources(list: List<SourceConfig>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        sp.edit().putString(scoped("sources"), arr.toString()).apply()
    }

    fun addSources(newOnes: List<SourceConfig>): Int {
        val current = sources()
        val urlSet = current.map { it.url }.toHashSet()
        var added = 0
        for (s in newOnes) {
            if (urlSet.add(s.url)) {
                current.add(s)
                added++
            }
        }
        saveSources(current)
        return added
    }

    /** 续播进度：按 m3u8 地址记（换线路就是另一条记录，符合预期）。 */
    fun progressOf(playUrl: String): Long = sp.getLong(stableKey("pos:", playUrl), 0L)

    fun saveProgress(playUrl: String, positionMs: Long) {
        if (positionMs <= 5_000L) return // 开头几秒不值得记
        sp.edit().putLong(stableKey("pos:", playUrl), positionMs).apply()
    }

    fun clearProgress(playUrl: String) = synchronized(playbackLock) {
        playbackRevision++
        sp.edit().remove(stableKey("pos:", playUrl)).apply()
    }

    /*
     * 跨源进度：除了「按播放地址记」，再按「剧名 + 集号」记一份。
     *
     * 采集站换源就是换 URL，原来那份 pos 记录对不上，于是换源之后同一集又得从头拖 ——
     * 但换源恰恰是因为原源卡了/失效了，这个场景很常见。剧名 + 集号 是跨源唯一稳定的坐标
     * （片头片尾标记也是这么存的，见 skipKey）。
     *
     * 剧名先做一遍归一化（规则见 [normalizeSeries]）：不同采集站返回的标题经常差在空格、
     * 全角括号、`·` 分隔符上（「海贼王」/「海贼王 · 更新至 1000 集」），不归一化就白白匹配不上。
     */
    private fun episodeKey(series: String, index: Int): String {
        val s = normalizeSeries(series)
        if (s.isEmpty() || index < 0) return ""
        return stableKey("ep:", s + "#" + index)
    }

    fun episodeProgressOf(series: String, index: Int): Long {
        val k = episodeKey(series, index)
        return if (k.isEmpty()) 0L else sp.getLong(k, 0L)
    }


    /** TV-only playback evidence. Store no raw URL/title/address in the marker key. */
    internal fun recordTvEpisodeEvidence(url: String, series: String, source: String, vodId: String, observed: TvEpisodeState) {
        val key = tvEpisodeEvidenceKey(url, series, source, vodId)
        if (key.isEmpty()) return
        synchronized(playbackLock) {
            val previous = TvEpisodeState.values().getOrNull(sp.getInt(key, -1))
            val evidence = mergeTvEpisodeEvidence(previous, observed)
            if (evidence != previous) sp.edit().putInt(key, evidence.ordinal).apply()
        }
    }

    internal fun tvEpisodeStates(urls: List<String>, series: String, source: String, vodId: String): List<TvEpisodeState> {
        val matchingHistory = history().filter { h ->
            normalizeSeries(workProgressSeries(h.seriesTitle.ifEmpty { seriesNameOf(h.title) }, h.year)) == normalizeSeries(series) &&
                h.sourceUrl.trimEnd('/') == source.trimEnd('/') && h.vodId == vodId
        }.associateBy { it.playUrl }
        return urls.map { url ->
            val key = tvEpisodeEvidenceKey(url, series, source, vodId)
            val saved = if (key.isEmpty()) null else TvEpisodeState.values().getOrNull(sp.getInt(key, -1))
            tvEpisodeState(saved, progressOf(url), matchingHistory[url])
        }
    }

    /** 详情页批量标记已看集数：剧名只归一化一次，长剧不必每集重新跑正则。 */
    fun watchedEpisodes(series: String, urls: List<String>, thresholdMs: Long, episodeNumbers: IntArray = IntArray(0)): BooleanArray {
        val normalized = normalizeSeries(series)
        return BooleanArray(urls.size) { index ->
            val byUrl = sp.getLong(stableKey("pos:", urls[index]), 0L)
            val episode = playbackEpisodeIndex(index, episodeNumbers.getOrElse(index) { 0 }, false, -1, "")
            val byEpisode = if (normalized.isEmpty()) 0L else
                sp.getLong(stableKey("ep:", normalized + "#" + episode), 0L)
            maxOf(byUrl, byEpisode) > thresholdMs
        }
    }

    fun saveEpisodeProgress(series: String, index: Int, positionMs: Long) {
        val k = episodeKey(series, index)
        if (k.isEmpty() || positionMs <= 5_000L) return
        sp.edit().putLong(k, positionMs).apply()
    }

    fun clearEpisodeProgress(series: String, index: Int) = synchronized(playbackLock) {
        playbackRevision++
        val k = episodeKey(series, index)
        if (k.isNotEmpty()) sp.edit().remove(k).apply()
    }

    /* --------------------------------------------------------------- 直播源 */

    fun liveUrls(): MutableList<String> {
        val text = sp.getString(scoped("live_urls"), "").orEmpty()
        val urls = text.split("\n").filter { it.isNotBlank() }.toMutableList()
        val marker = scoped("legacy_live_removed")
        if (!sp.getBoolean(marker, false)) {
            urls.removeAll(BuiltInLiveSources.LEGACY.toSet())
            saveLiveUrls(urls)
            sp.edit().putBoolean(marker, true).apply()
        }
        return urls
    }

    fun removeServerDefaultLiveSources(defaults: List<String>) {
        val marker = scoped("server_live_defaults_removed")
        if (sp.getBoolean(marker, false)) return
        saveLiveUrls(liveUrls().filterNot { it in defaults })
        sp.edit().putBoolean(marker, true).apply()
    }

    fun ensureBundledLiveSource() {
        val id = "builtin-live:cctv"
        val marker = scoped("bundled_cctv_v1_installed")
        if (!sp.getBoolean(marker, false)) {
            saveLiveUrls((listOf(id) + liveUrls()).distinct())
            activeLiveUrl = id
            sp.edit().putBoolean(marker, true).apply()
        } else if (id !in liveUrls()) {
            saveLiveUrls(listOf(id) + liveUrls())
        }
    }

    private fun localLiveFile(id: String): android.util.AtomicFile =
        android.util.AtomicFile(java.io.File(appContext.filesDir, "live-" + stableDigest(serverUrl + "|" + id) + ".json"))

    private fun writeLiveFile(id: String, text: String) {
        val file = localLiveFile(id)
        writeLiveFile(file, text)
    }

    private fun writeLiveFile(file: android.util.AtomicFile, text: String) {
        val output = file.startWrite()
        try {
            output.write(text.toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
    }

    private fun encodeLiveChannels(channels: List<Channel>): String {
        val json = JSONArray()
        channels.forEach { json.put(JSONObject().put("name", it.name).put("url", it.url).put("group", it.group).put("logo", it.logo).put("headers", JSONObject(it.headers))) }
        return json.toString()
    }

    fun saveLocalLivePlaylist(name: String, channels: List<Channel>): String {
        val text = encodeLiveChannels(channels)
        val id = "local-live:" + stableDigest(text)
        writeLiveFile(id, text)
        sp.edit().putString(scoped("label:$id"), name).apply()
        saveLiveUrls((liveUrls() + id).distinct())
        activeLiveUrl = id
        return id
    }
    fun localLiveChannels(id: String): List<Channel> {
        val file = localLiveFile(id)
        val legacy = sp.getString(scoped(id), null)
        val text = try {
            file.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: java.io.FileNotFoundException) {
            if (legacy != null) {
                writeLiveFile(id, legacy)
                sp.edit().remove(scoped(id)).apply()
                legacy
            } else "[]"
        }
        return decodeLiveChannels(text)
    }

    private fun decodeLiveChannels(text: String): List<Channel> {
        val json = JSONArray(text)
        return (0 until json.length()).map { i ->
            val o = json.getJSONObject(i)
            Channel(o.optString("name"), o.optString("url"), o.optString("group", "其他"), o.optString("logo"), readLiveHeaders(o))
        }
    }

    internal data class CachedLiveChannels(val channels: List<Channel>, val updatedAt: Long)

    internal fun cachedLiveChannels(id: String, server: String): CachedLiveChannels? = runCatching {
        val file = remoteLiveFile(id, server)
        val bytes = file.openRead().use { readBounded(it, 16 * 1024 * 1024) }
        val channels = decodeLiveChannels(bytes.toString(Charsets.UTF_8))
        channels.takeIf { it.isNotEmpty() }?.let { CachedLiveChannels(it, file.baseFile.lastModified()) }
    }.getOrNull()

    internal fun saveRemoteLiveChannels(id: String, server: String, channels: List<Channel>) {
        if (channels.isEmpty()) return
        val text = encodeLiveChannels(channels)
        if (text.toByteArray(Charsets.UTF_8).size <= 16 * 1024 * 1024) writeLiveFile(remoteLiveFile(id, server), text)
    }

    private fun remoteLiveFile(id: String, server: String) =
        android.util.AtomicFile(java.io.File(appContext.filesDir, "live-remote-" + stableDigest("$server|$id") + ".json"))
    fun removeLiveSource(id: String) {
        saveLiveUrls(liveUrls().filterNot { it == id })
        if (id.startsWith("local-live:")) {
            localLiveFile(id).delete()
            sp.edit().remove(scoped(id)).remove(scoped("label:$id")).apply()
        }
        remoteLiveFile(id, serverUrl).delete()
    }
    fun liveSourceLabel(id: String): String = when {
        id == "builtin-live:cctv" -> "内置 · 三网央卫视"
        id.startsWith("local-live:") -> sp.getString(scoped("label:$id"), "本地直播列表").orEmpty()
        else -> id
    }

    fun saveLiveUrls(list: List<String>) {
        sp.edit().putString(scoped("live_urls"), list.joinToString("\n")).apply()
    }

    var activeLiveUrl: String
        get() = sp.getString(scoped("active_live"), "") ?: ""
        set(v) = sp.edit().putString(scoped("active_live"), v).apply()

    /* ------------------------------------------------------------- 搜索历史 */

    fun searchHistory(): MutableList<String> {
        val text = sp.getString("search_history", "") ?: ""
        return if (text.isEmpty()) ArrayList() else text.split("\n").toMutableList()
    }

    fun addSearchHistory(keyword: String) {
        val kw = keyword.trim()
        if (kw.isEmpty()) return
        val list = searchHistory()
        list.remove(kw)
        list.add(0, kw)
        while (list.size > 12) list.removeAt(list.size - 1)
        sp.edit().putString("search_history", list.joinToString("\n")).apply()
    }

    fun removeSearchHistory(keyword: String) {
        val list = searchHistory()
        if (list.remove(keyword)) {
            sp.edit().putString("search_history", list.joinToString("\n")).apply()
        }
    }

    fun clearSearchHistory() {
        sp.edit().remove("search_history").apply()
    }

    /* ------------------------------------------------------------- 观看历史 */

    /**
     * 「同一部剧」的判定键。
     *
     * 优先用播放器传下来的干净剧名（`seriesTitle`），没有就把标题里的「 · 第 x 集」砍掉。
     * 归一化之后比较，`海贼王` / `海贼王·` / `海贼 王` 算同一部。
     */
    private fun seriesKeyOf(e: HistoryEntry): String {
        val name = e.seriesTitle.ifEmpty {
            e.title.substringBefore(" · 第").substringBefore("·第")
        }.trim()
        return normalizeSeries(workProgressSeries(name, e.year))
    }

    fun history(): MutableList<HistoryEntry> = synchronized(playbackLock) {
        val raw = parseHistory()
        // 老版本只按播放地址去重，同一部剧每看一集就多一条 —— 「最近观看」里会出现
        // 海贼王 1134 / 1133 / 1132 三张并排的卡。这里按剧收成一条（保留最新的那条，
        // 列表本身已经是时间倒序），只在真有重复时写回一次，避免每次读都落盘。
        val seen = HashSet<String>()
        val kept = ArrayList<HistoryEntry>(raw.size)
        var dropped = false
        for (e in raw) {
            val k = seriesKeyOf(e)
            if (k.isNotEmpty() && !seen.add(k)) {
                dropped = true
                continue
            }
            if (kept.size >= 20) {
                dropped = true
                continue
            }
            kept.add(e)
        }
        if (dropped) writeHistory(kept)
        kept
    }

    private fun parseHistory(): MutableList<HistoryEntry> {
        val text = sp.getString("history", "[]") ?: "[]"
        if (text == cachedHistoryRaw) return cachedHistory.toMutableList()
        val out = ArrayList<HistoryEntry>()
        try {
            val arr = JSONArray(text)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("playUrl", "")
                if (url.isEmpty()) continue
                out.add(
                    HistoryEntry(
                        title = o.optString("title", ""),
                        playUrl = url,
                        positionMs = o.optLong("positionMs", 0),
                        durationMs = o.optLong("durationMs", 0),
                        updatedAt = o.optLong("updatedAt", 0),
                        cover = o.optString("cover", ""),
                        seriesTitle = o.optString("seriesTitle", ""),
                        vodId = o.optString("vodId", ""),
                        sourceUrl = o.optString("sourceUrl", ""),
                        sourceName = o.optString("sourceName", ""),
                        episodeIndex = o.optInt("episodeIndex", -1),
                        year = o.optString("year"),
                        typeName = o.optString("typeName"),
                    ),
                )
            }
        } catch (_: Exception) {
        }
        cachedHistoryRaw = text
        cachedHistory = out.toList()
        return out
    }

    /** 历史记录的 JSON 表示。三处写回共用，避免加字段时漏掉某一个。 */
    private fun historyJson(e: HistoryEntry): JSONObject = JSONObject()
        .put("title", e.title)
        .put("playUrl", e.playUrl)
        .put("positionMs", e.positionMs)
        .put("durationMs", e.durationMs)
        .put("updatedAt", e.updatedAt)
        .put("cover", e.cover)
        .put("seriesTitle", e.seriesTitle)
        .put("vodId", e.vodId)
        .put("sourceUrl", e.sourceUrl)
        .put("sourceName", e.sourceName)
        .put("episodeIndex", e.episodeIndex)
        .put("year", e.year)
        .put("typeName", e.typeName)

    /**
     * 写入/更新一条历史。
     *
     * **按「剧」去重，不只按播放地址**：同一部剧换一集就是换 URL，只按地址去重的话
     * 「最近观看」会变成同一部剧的好几张卡（海贼王 1134 / 1133 / 1132 并排）。
     * 现在同一部剧只保留最近播放的那一集 —— 「最近观看」的语义本来就是「接着看」。
     * 想回看更早的集，从详情页的选集面板进。
     * 最近观看排最前，最多 20 条。
     */
    fun upsertHistory(entry: HistoryEntry) = synchronized(playbackLock) {
        val all = history()
        // 从历史页进入播放时拿不到封面（传的是旧记录里的空值），
        // 这里保留已有封面，避免"点一次历史，海报就没了"
        val existing = all.firstOrNull { it.playUrl == entry.playUrl }
        // 逐字段兜底：旧记录可能没有剧名/vodId，播放器这次也没带上，
        // 那就沿用已有值 —— 否则"从历史进去看一集"，选集能力反而被这次播放抹掉了
        val merged = if (existing != null) {
            entry.copy(
                cover = entry.cover.ifEmpty { existing.cover },
                title = entry.title.ifEmpty { existing.title },
                seriesTitle = entry.seriesTitle.ifEmpty { existing.seriesTitle },
                vodId = entry.vodId.ifEmpty { existing.vodId },
                sourceUrl = entry.sourceUrl.ifEmpty { existing.sourceUrl },
                sourceName = entry.sourceName.ifEmpty { existing.sourceName },
                episodeIndex = if (entry.episodeIndex >= 0) entry.episodeIndex else existing.episodeIndex,
                year = entry.year.ifEmpty { existing.year },
                typeName = entry.typeName.ifEmpty { existing.typeName },
            )
        } else {
            entry
        }
        val key = seriesKeyOf(merged)
        val list = all.filterNot {
            it.playUrl == merged.playUrl || (key.isNotEmpty() && seriesKeyOf(it) == key)
        }.toMutableList()
        list.add(0, merged)
        while (list.size > 20) list.removeAt(list.size - 1)
        writeHistory(list)
    }

    private fun writeHistory(list: List<HistoryEntry>) {
        val arr = JSONArray()
        list.take(20).forEach { e ->
            arr.put(historyJson(e))
        }
        sp.edit().putString("history", arr.toString()).apply()
    }

    fun removeHistory(playUrl: String) = synchronized(playbackLock) {
        playbackRevision++
        writeHistory(history().filterNot { it.playUrl == playUrl })
    }

    fun clearHistory() = synchronized(playbackLock) {
        playbackRevision++
        sp.edit().remove("history").apply()
    }

    /* ---------------------------------------------------------------- 追剧 */

    private fun favoriteJson(f: Favorite): JSONObject = JSONObject()
        .put("title", f.title)
        .put("cover", f.cover)
        .put("sourceName", f.sourceName)
        .put("vodId", f.vodId)
        .put("sourceUrl", f.sourceUrl)
        .put("episodeCount", f.episodeCount)
        .put("checkedAt", f.checkedAt)
        .put("newEpisodes", f.newEpisodes)
        .put("year", f.year)
        .put("typeName", f.typeName)

    fun favorites(): MutableList<Favorite> = synchronized(playbackLock) {
        val raw = sp.getString("favorites", null) ?: return@synchronized mutableListOf()
        if (raw == cachedFavoritesRaw) return@synchronized cachedFavorites.toMutableList()
        val result = runCatching {
            val arr = JSONArray(raw)
            val out = mutableListOf<Favorite>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val title = o.optString("title", "")
                if (title.isEmpty()) continue
                out.add(
                    Favorite(
                        title = title,
                        cover = o.optString("cover", ""),
                        sourceName = o.optString("sourceName", ""),
                        vodId = o.optString("vodId", ""),
                        sourceUrl = o.optString("sourceUrl", ""),
                        episodeCount = o.optInt("episodeCount", 0),
                        checkedAt = o.optLong("checkedAt", 0L),
                        newEpisodes = o.optInt("newEpisodes", 0),
                        year = o.optString("year", ""),
                        typeName = o.optString("typeName", ""),
                    ),
                )
            }
            out
        }.getOrDefault(mutableListOf())
        cachedFavoritesRaw = raw
        cachedFavorites = result.toList()
        result
    }

    private fun saveFavorites(list: List<Favorite>) {
        val arr = JSONArray()
        list.forEach { arr.put(favoriteJson(it)) }
        sp.edit().putString("favorites", arr.toString()).apply()
    }

    fun favoriteMatch(candidate: Favorite): Favorite? = synchronized(playbackLock) {
        val list = favorites()
        val idx = list.indexOfFirst { sameFavorite(it, candidate) }
        if (idx < 0) return@synchronized null
        val existing = list[idx]
        if (existing.year.isBlank() || existing.typeName.isBlank()) {
            val migrated = existing.copy(year = existing.year.ifBlank { candidate.year },
                typeName = existing.typeName.ifBlank { candidate.typeName })
            if (migrated != existing) {
                list[idx] = migrated
                saveFavorites(list)
                return@synchronized migrated
            }
        }
        existing
    }

    fun addFavorite(f: Favorite) = synchronized(playbackLock) {
        val list = favorites().filterNot { sameFavorite(it, f) }.toMutableList()
        list.add(0, f)
        while (list.size > 100) list.removeAt(list.size - 1)
        saveFavorites(list)
    }

    fun removeFavorite(f: Favorite) = synchronized(playbackLock) {
        saveFavorites(favorites().filterNot { favoriteIdentity(it) == favoriteIdentity(f) || sameFavorite(it, f) })
    }

    fun markFavoriteChecked(favorite: Favorite, episodes: Int, now: Long = System.currentTimeMillis()) = synchronized(playbackLock) {
        val list = favorites()
        val idx = list.indexOfFirst { sameFavorite(it, favorite) || favoriteIdentity(it) == favoriteIdentity(favorite) }
        if (idx >= 0) {
            list[idx] = updatedFavorite(list[idx], episodes, now)
            saveFavorites(list)
        }
    }

    fun pendingEpisodes(f: Favorite): Int = pendingFavoriteEpisodes(f, history().firstOrNull { favoriteHistoryMatch(f, it) })

    fun favoriteUpdateCount(): Int = favorites().count { pendingEpisodes(it) > 0 }

    /* ---------------------------------------------------------------- 外挂字幕 */

    /**
     * 每一集单独记一份外挂字幕。
     *
     * 不按「剧名」记：同一部剧每集的 SRT 是不同文件，串了会直接对不上画面。
     */
    fun subtitleOf(playUrl: String): String = sp.getString(stableKey("sub:", playUrl), "").orEmpty()

    /** 返回给用户看的文件名（和 uri 一起存，取的时候不用再查一次 ContentResolver） */
    fun subtitleNameOf(playUrl: String): String =
        sp.getString(stableKey("subname:", playUrl), "").orEmpty()

    /** 字幕格式（SubRip / SSA / WebVTT），挂载时嗅探一次就存下来，避免每次播放都读文件头 */
    fun subtitleMimeOf(playUrl: String): String =
        sp.getString(stableKey("submime:", playUrl), "").orEmpty()

    fun saveSubtitle(playUrl: String, uri: String, name: String, mime: String) {
        sp.edit()
            .putString(stableKey("sub:", playUrl), uri)
            .putString(stableKey("subname:", playUrl), name)
            .putString(stableKey("submime:", playUrl), mime)
            .apply()
    }

    fun clearSubtitle(playUrl: String) {
        sp.edit()
            .remove(stableKey("sub:", playUrl))
            .remove(stableKey("subname:", playUrl))
            .remove(stableKey("submime:", playUrl))
            .apply()
    }

    /* ------------------------------------------------------------- 播放设置 */

    /** 快进/快退步长（秒） */
    var seekStepSeconds: Int
        get() = sp.getInt("seek_step", 10)
        set(v) = sp.edit().putInt("seek_step", v).apply()

    /** 一集放完是否自动播下一集 */
    var autoNext: Boolean
        get() = sp.getBoolean("auto_next", true)
        set(v) = sp.edit().putBoolean("auto_next", v).apply()

    /**
     * 后台播放：开启后按返回键退出播放页，音频继续播；
     * 关闭时退出即停止播放并释放播放器内存。
     */
    var backgroundPlay: Boolean
        get() = sp.getBoolean("background_play", false)
        set(v) = sp.edit().putBoolean("background_play", v).apply()

    /** 是否记住播放进度并在下次续播 */
    var resumeEnabled: Boolean
        get() = sp.getBoolean("resume_enabled", true)
        set(v) = sp.edit().putBoolean("resume_enabled", v).apply()

    /** 进度超过这个秒数才续播（避免片头就被"续"到几秒处） */
    var resumeThresholdSeconds: Int
        get() = sp.getInt("resume_threshold", 5)
        set(v) = sp.edit().putInt("resume_threshold", v).apply()

    /** 播放倍速（1.0 = 原速） */
    var playbackSpeed: Float
        get() = sp.getFloat("playback_speed", 1f)
        set(v) = sp.edit().putFloat("playback_speed", v).apply()

    /**
     * 播放页亮度（0~1）。-1 = 跟随系统。
     * `window.attributes.screenBrightness` 只对当前窗口有效，不记下来的话
     * 每次进播放页都要重新拉一遍亮度条。
     */
    var playerBrightness: Float
        get() = sp.getFloat("player_brightness", -1f)
        set(v) = sp.edit().putFloat("player_brightness", v).apply()

    /**
     * 解码方式（下次打开播放器生效）：
     * 0 自动（交给 ExoPlayer 默认顺序）/ 1 强制软解 / 2 强制硬解 / 3 硬解优先。
     *
     * 3 是默认档：selector 把硬解排在前面、软解留在后面，硬解失败时由
     * [androidx.media3.exoplayer.DefaultRenderersFactory.setEnableDecoderFallback] 在
     * 播放器内部直接换到软解，不抛错、不重建播放页。省电是这里的主要目的：
     * 软解吃 CPU，1080p 的功耗通常是硬解的 3~10 倍。
     */
    var decodeMode: Int
        get() = sp.getInt("decode_mode", 3).coerceIn(0, 3)
        set(v) = sp.edit().putInt("decode_mode", v.coerceIn(0, 3)).apply()

    /**
     * 「这部剧硬解不了，以后都走软解」的按剧标记。
     *
     * 解码失败的自动降级不能写全局 [decodeMode]：那会把**所有**片源都锁成软解，
     * 老设备上整体变卡，而用户完全不知道发生了什么。这里按剧名记，只影响那一部。
     */
    fun softDecodeFor(key: String): Boolean =
        key.isNotEmpty() && sp.getBoolean(stableKey("soft_decode:", key), false)

    fun setSoftDecodeFor(key: String, value: Boolean) {
        if (key.isEmpty()) return
        if (value) sp.edit().putBoolean(stableKey("soft_decode:", key), true).apply()
        else sp.edit().remove(stableKey("soft_decode:", key)).apply()
    }

    /** 播放磁盘缓存上限（MB），默认 2048 */
    var cacheLimitMb: Int
        get() = sp.getInt("cache_limit_mb", 2048)
        set(v) = sp.edit().putInt("cache_limit_mb", v).apply()

    /**
     * 起播缓冲档位：0 快速 / 1 均衡 / 2 稳定。
     * 直接决定 ExoPlayer 的 minBufferMs——越小起播越快，弱网越容易卡。
     * 公共采集站的 m3u8 首片经常要 1~3 秒，默认给"均衡"。
     */
    var bufferMode: Int
        get() = sp.getInt("buffer_mode", 1).coerceIn(0, 3)
        set(v) = sp.edit().putInt("buffer_mode", v.coerceIn(0, 3)).apply()

    /** 首页推荐取哪个榜单："" = 最新+热门混合，"最新"，"热门" */
    var recommendTag: String
        get() = sp.getString("recommend_tag", "") ?: ""
        set(v) = sp.edit().putString("recommend_tag", v).apply()

    /* --------------------------------------------------------- 片头 / 片尾 */

    var skipIntroEnabled: Boolean
        get() = sp.getBoolean("skip_intro_on", true)
        set(v) = sp.edit().putBoolean("skip_intro_on", v).apply()

    var skipOutroEnabled: Boolean
        get() = sp.getBoolean("skip_outro_on", true)
        set(v) = sp.edit().putBoolean("skip_outro_on", v).apply()

    internal fun skipMarks(key: String, legacyTitle: String): SkipMarks {
        if (key.isEmpty()) return SkipMarks()
        val saved = sp.getString(stableKey("skip_marks:", key), null)
        if (saved != null) {
            val data = runCatching { JSONObject(saved) }.getOrNull() ?: return SkipMarks()
            fun point(name: String): SkipPoint? {
                val value = data.optJSONObject(name) ?: return null
                val position = value.optLong("position")
                return position.takeIf { it > 0L }?.let { SkipPoint(it, value.optLong("duration")) }
            }
            return SkipMarks(point("intro"), point("outro"))
        }
        // Preserve older marks under their original title until this season is saved.
        val intro = sp.getLong(stableKey("intro_end:", legacyTitle), 0L)
        val outro = sp.getLong(stableKey("outro_start:", legacyTitle), 0L)
        val duration = sp.getLong(stableKey("outro_duration:", legacyTitle), 0L)
        val remaining = sp.getLong(stableKey("outro_remaining:", legacyTitle), 0L)
        val migrated = SkipMarks(
            intro.takeIf { it > 0L }?.let { SkipPoint(it) },
            outro.takeIf { it > 0L }?.let {
                SkipPoint(it, if (remaining > 0L && duration - remaining == it) duration else 0L)
            },
        )
        if (migrated != SkipMarks()) saveSkipMarks(key, migrated)
        return migrated
    }

    internal fun saveSkipMarks(key: String, marks: SkipMarks) {
        if (key.isEmpty()) return
        fun encode(mark: SkipPoint) = JSONObject()
            .put("position", mark.position).put("duration", mark.duration)
        val data = JSONObject()
        marks.intro?.let { data.put("intro", encode(it)) }
        marks.outro?.let { data.put("outro", encode(it)) }
        sp.edit().putString(stableKey("skip_marks:", key), data.toString()).apply()
    }

    internal fun preferredPlaybackSource(title: String): String =
        sp.getString(stableKey("playable_source:", "$serverUrl|$title"), "").orEmpty()

    internal fun playbackSourceFailedAt(title: String, source: String): Long =
        sp.getLong(stableKey("playback_source_failed:", "$serverUrl|$title|$source"), 0L)

    internal fun recordPlaybackSourceFailure(title: String, source: String) {
        if (title.isEmpty() || source.isEmpty()) return
        sp.edit().putLong(stableKey("playback_source_failed:", "$serverUrl|$title|$source"), System.currentTimeMillis()).apply()
    }

    internal fun rememberPlaybackSource(title: String, source: String) {
        if (title.isEmpty() || source.isEmpty()) return
        if (preferredPlaybackSource(title) == source && playbackSourceFailedAt(title, source) == 0L) return
        sp.edit().putString(stableKey("playable_source:", "$serverUrl|$title"), source)
            .remove(stableKey("playback_source_failed:", "$serverUrl|$title|$source")).apply()
    }

    internal fun cachedArtworkUrl(title: String): String =
        sp.getString(stableKey("last_artwork:", "$serverUrl|$title"), "").orEmpty()

    internal fun rememberArtworkUrl(title: String, url: String) {
        if (title.isBlank() || url.isBlank() || cachedArtworkUrl(title) == url) return
        sp.edit().putString(stableKey("last_artwork:", "$serverUrl|$title"), url).apply()
    }

    /* ------------------------------------------------------- 首页推荐缓存 */

    /**
     * 首页推荐落盘。启动时先用上次的海报墙渲染，网络回来再替换 ——
     * 冷启动/断网/服务端慢的时候，首页不再是空白。
     */
    var lastRecommendType: String
        get() = sp.getString(scoped("recommend_type"), "tv")?.takeIf { it in listOf("tv", "movie", "show") } ?: "tv"
        set(value) = sp.edit().putString(scoped("recommend_type"), value).apply()

    private fun recommendCacheKey(mediaType: String, tag: String) =
        "recommend_cache_v3:" + recommendationCacheIdentity(serverUrl, mediaType, tag)

    fun saveRecommendCache(mediaType: String, items: List<DoubanItem>, tag: String = recommendTag) {
        if (items.isEmpty()) return
        val arr = JSONArray()
        items.take(120).forEach { d ->
            arr.put(
                JSONObject().put("title", d.title)
                    .put("cover", d.cover)
                    .put("rating", d.rating).put("id", d.subjectId)
                    .put("year", d.year).put("mediaKind", d.mediaKind).put("summary", d.summary),
            )
        }
        sp.edit()
            .putString(recommendCacheKey(mediaType, tag), JSONObject().put("type", mediaType).put("items", arr).toString())
            .apply()
    }

    /** 返回 (分类, 列表)；没有缓存返回 null */
    fun loadRecommendCache(mediaType: String? = null, tag: String = recommendTag): Pair<String, List<DoubanItem>>? {
        val wantedType = mediaType ?: lastRecommendType
        val scopedText = sp.getString(recommendCacheKey(wantedType, tag), "").orEmpty()
        // Legacy v1.5.13 cache had no tag/server metadata. Import at most once on startup, never on an explicit switch.
        val legacy = scopedText.isEmpty() && mediaType == null && !sp.contains("recommend_cache_v3_migrated")
        val text = if (legacy) sp.getString("recommend_cache", "").orEmpty() else scopedText
        if (legacy) sp.edit().putBoolean("recommend_cache_v3_migrated", true).apply()
        if (text.isEmpty()) return null
        return try {
            val o = JSONObject(text)
            val arr = o.optJSONArray("items") ?: return null
            val list = ArrayList<DoubanItem>(arr.length())
            for (i in 0 until arr.length()) {
                val d = arr.optJSONObject(i) ?: continue
                val title = d.optString("title", "")
                if (title.isEmpty()) continue
                list.add(DoubanItem(title, d.optString("cover", ""), d.optString("rating", ""), d.optString("id", ""),
                    recommendationText(d.optString("year", ""), 16), recommendationText(d.optString("mediaKind", ""), 44),
                    recommendationText(d.optString("summary", ""), 210)))
            }
            val type = o.optString("type", wantedType)
            if (legacy && type in listOf("tv", "movie", "show") && list.isNotEmpty()) {
                saveRecommendCache(type, list, tag)
                lastRecommendType = type
            }
            if (list.isEmpty()) null else type to list
        } catch (_: Exception) {
            null
        }
    }

    private val rankLock = Any()
    private fun searchRanks(): MutableMap<String, SearchRankSample> = runCatching {
        val o = JSONObject(sp.getString(scoped("search_source_ranks"), "{}").orEmpty())
        o.keys().asSequence().mapNotNull { key ->
            val v = o.optJSONObject(key) ?: return@mapNotNull null
            key to SearchRankSample(v.optInt("success"), v.optInt("failure"), v.optLong("ms", 2500), v.optLong("at"))
        }.toMap().toMutableMap()
    }.getOrDefault(mutableMapOf())

    fun rankedSearchSources(sources: List<SourceConfig>, now: Long = System.currentTimeMillis()): List<SourceConfig> = synchronized(rankLock) {
        val rank = searchRanks()
        sources.sortedByDescending { rank[stableDigest(it.url)]?.rank(now) ?: 0.0 }
    }

    fun recordSearchOutcome(sourceUrl: String, success: Boolean, elapsedMs: Long, expectedServer: String) = synchronized(rankLock) {
        if (expectedServer != serverUrl) return@synchronized
        val ranks = searchRanks()
        val now = System.currentTimeMillis()
        val key = stableDigest(sourceUrl)
        ranks[key] = (ranks[key] ?: SearchRankSample()).updated(success, elapsedMs, now)
        val o = JSONObject()
        ranks.entries.sortedByDescending { it.value.lastAt }.take(128).forEach { (k, v) ->
            o.put(k, JSONObject().put("success", v.successes).put("failure", v.failures)
                .put("ms", v.latencyMs).put("at", v.lastAt))
        }
        sp.edit().putString(scoped("search_source_ranks"), o.toString()).apply()
    }

    /** Children's poster URL index, isolated by server and enabled source set. */
    fun loadChildrenCoverCache(signature: String): Map<String, String> {
        val raw = sp.getString("children_cover_cache", "").orEmpty()
        if (raw.isEmpty()) return emptyMap()
        return try {
            val root = JSONObject(raw)
            if (root.optString("signature") != signature) return emptyMap()
            val items = root.optJSONObject("items") ?: return emptyMap()
            val result = mutableMapOf<String, String>()
            for (section in ChildrenCatalog.sections) for (title in section.titles) {
                val cover = items.optString(title, "")
                if (cover.isNotEmpty()) result[title] = cover
            }
            result
        } catch (_: Exception) { emptyMap() }
    }

    fun saveChildrenCoverCache(signature: String, covers: Map<String, String>) {
        val items = JSONObject()
        covers.forEach { (title, cover) -> if (cover.isNotEmpty()) items.put(title, cover) }
        val raw = JSONObject().put("signature", signature).put("items", items).toString()
        sp.edit().putString("children_cover_cache", raw).apply()
    }

    /**
     * 手动指定的封面（片名 → 图片 URL，通常从搜索结果里挑）。
     * 与源签名无关、跨签名保留；自动解析永远不能覆盖它。
     * 服务端若支持 /api/custom-covers，则全屋设备共享这份映射。
     */
    fun pinnedChildrenCovers(): Map<String, String> {
        val raw = sp.getString("children_pinned_covers", "").orEmpty()
        if (raw.isEmpty()) return emptyMap()
        return try {
            val o = JSONObject(raw)
            val result = mutableMapOf<String, String>()
            o.keys().forEach { t ->
                val u = o.optString(t).trim()
                if (t.isNotBlank() && u.startsWith("http")) result[t] = u
            }
            result
        } catch (_: Exception) { emptyMap() }
    }

    fun setPinnedChildrenCovers(map: Map<String, String>) {
        val items = JSONObject()
        map.forEach { (t, u) -> if (t.isNotBlank() && u.startsWith("http")) items.put(t, u) }
        sp.edit().putString("children_pinned_covers", items.toString()).apply()
    }

    /** 首页右上角更新提示开关（关闭后只在设置页页脚显示红点） */
    var updateBannerEnabled: Boolean
        get() = sp.getBoolean("update_banner", true)
        set(v) = sp.edit().putBoolean("update_banner", v).apply()

    /** 已经看过详情的版本 tag，用于把胶囊从"未读"变成普通状态 */
    var updateBannerSeen: String
        get() = sp.getString("update_banner_seen", "") ?: ""
        set(v) = sp.edit().putString("update_banner_seen", v).apply()

    /** 最新版本的更新说明与页面地址（首页胶囊点开时展示） */
    var latestNotes: String
        get() = sp.getString("latest_notes", "") ?: ""
        set(v) = sp.edit().putString("latest_notes", v).apply()

    var latestUrl: String
        get() = sp.getString("latest_url", "") ?: ""
        set(v) = sp.edit().putString("latest_url", v).apply()

    var latestReleaseUrl: String
        get() = sp.getString("latest_release_url", "") ?: ""
        set(v) = sp.edit().putString("latest_release_url", v).apply()

    var updateApkPath: String
        get() = sp.getString("update_apk_path", "") ?: ""
        set(v) = sp.edit().putString("update_apk_path", v).apply()

    var updateInstallPending: Boolean
        get() = sp.getBoolean("update_install_pending", false)
        set(v) = sp.edit().putBoolean("update_install_pending", v).apply()
    /** 远端最新 tag（空表示已是最新或还没检查过） */
    var latestTag: String
        get() = sp.getString("latest_tag", "") ?: ""
        set(v) = sp.edit().putString("latest_tag", v).apply()

    /** 上次检查更新的时间戳，避免每次启动都请求 */
    var lastUpdateCheck: Long
        get() = sp.getLong("last_update_check", 0L)
        set(v) = sp.edit().putLong("last_update_check", v).apply()
    /** 播放进度存在 pos:<hash> 键里，这里统计并整体清掉 */
    fun progressCount(): Int = sp.all.keys.count { it.startsWith("pos:") }

    private val backupLongKey = Regex("(pos|ep|intro_end|outro_start|outro_duration|outro_remaining):(?:v2:[0-9a-f]{64}|-?[0-9]{1,10})")
    private val backupMarksKey = Regex("skip_marks:(?:v2:[0-9a-f]{64}|-?[0-9]{1,10})")

    fun exportViewingBackup(): String = synchronized(playbackLock) {
        val playback = JSONObject()
        sp.all.forEach { (key, value) ->
            when {
                backupLongKey.matches(key) && value is Long -> playback.put(key, value)
                backupMarksKey.matches(key) && value is String -> playback.put(key, JSONObject(value))
            }
        }
        JSONObject()
            .put("format", "shiguang-cinema-viewing-backup")
            .put("version", 1)
            .put("history", JSONArray(history().map(::historyJson)))
            .put("favorites", JSONArray(favorites().map(::favoriteJson)))
            .put("sources", JSONArray(sources().map(SourceConfig::toJson)))
            .put("playback", playback)
            .toString()
    }

    /** Merge a backup into the active server's VOD sources and the local viewing library. */
    fun restoreViewingBackup(text: String) = synchronized(playbackLock) {
        val backup = JSONObject(text)
        require(backup.optString("format") == "shiguang-cinema-viewing-backup" && backup.optInt("version") == 1) {
            "备份格式或版本不受支持"
        }
        fun objects(name: String): List<JSONObject> {
            val list = backup.getJSONArray(name)
            return List(list.length()) { list.getJSONObject(it) }
        }
        val importedHistory = objects("history").onEach {
            require(it.optString("playUrl").isNotBlank()) { "备份中的观看记录缺少播放地址" }
        }
        val importedFavorites = objects("favorites").onEach {
            require(it.optString("title").isNotBlank()) { "备份中的收藏缺少片名" }
        }
        val importedSources = objects("sources").map {
            requireNotNull(SourceConfig.fromJson(it)) { "备份中的点播片源缺少地址" }
        }
        val savedPlayback = backup.getJSONObject("playback")
        val playbackValues = savedPlayback.keys().asSequence().associateWith { key ->
            val value = savedPlayback.get(key)
            when {
                backupLongKey.matches(key) && (value is Int || value is Long) && (value as Number).toLong() >= 0 ->
                    value.toLong()
                backupMarksKey.matches(key) && value is JSONObject -> value.toString()
                else -> throw IllegalArgumentException("备份中存在无效的播放记录")
            }
        }

        val mergedHistory = mergeViewingHistory(history().map(::historyJson), importedHistory)
        val importedFavoriteRows = importedFavorites.map { f ->
            Favorite(f.optString("title"), f.optString("cover"), f.optString("sourceName"), f.optString("vodId"),
                f.optString("sourceUrl"), f.optInt("episodeCount"), f.optLong("checkedAt"),
                f.optInt("newEpisodes"), f.optString("year"), f.optString("typeName"))
        }
        val mergedFavorites = mergeFavoriteRows(favorites(), importedFavoriteRows).map(::favoriteJson)
        val mergedSources = (importedSources + sources()).distinctBy { it.url }
        val editor = sp.edit()
            .putString("history", JSONArray(mergedHistory).toString())
            .putString("favorites", JSONArray(mergedFavorites).toString())
            .putString(scoped("sources"), JSONArray(mergedSources.map(SourceConfig::toJson)).toString())
        val localValues = sp.all
        playbackValues.forEach { (key, value) ->
            if (key !in localValues) {
                when (value) {
                    is Long -> editor.putLong(key, value)
                    is String -> editor.putString(key, value)
                }
            }
        }
        // The winning history and its resume position must be restored as one record.
        for (entry in mergedHistory) {
            if (entry !in importedHistory) continue
            val url = entry.getString("playUrl")
            val position = entry.optLong("positionMs").coerceAtLeast(0L)
            editor.putLong(stableKey("pos:", url), position)
            val title = entry.optString("title")
            val series = entry.optString("seriesTitle").ifBlank { title.substringBefore(" · 第") }
            val episode = playbackEpisodeIndex(0, 0, true, entry.optInt("episodeIndex", -1), title)
            val key = episodeKey(workProgressSeries(series, entry.optString("year")), episode)
            if (key.isNotEmpty()) editor.putLong(key, position)
        }
        editor.apply()
    }

    fun clearAllProgress() = synchronized(playbackLock) {
        playbackRevision++
        val editor = sp.edit()
        sp.all.keys.filter { it.startsWith("pos:") || it.startsWith("ep:") || it.startsWith("tv-ep-view:") }.forEach { editor.remove(it) }
        editor.apply()
    }
    /** 首页顶部按钮顺序（id 列表） */
    fun homeBarOrder(): MutableList<String> {
        val text = sp.getString("home_bar_order", "") ?: ""
        if (text.isEmpty()) return HomeBar.DEFAULT.toMutableList()
        return migrateHomeOrder(text.split(',').filter { it.isNotEmpty() }).toMutableList()
    }

    fun saveHomeBarOrder(list: List<String>) {
        sp.edit().putString("home_bar_order", list.joinToString(",")).apply()
    }

    /** 记录某个源最近一次连通性测试结果（列表直接展示，不用每次重测） */
    fun saveSourceTest(url: String, ok: Boolean, ms: Long) {
        val k = stableKey("st_ok:", url)
        sp.edit()
            .putBoolean(k, ok)
            .putLong(stableKey("st_ms:", url), ms)
            .putLong(stableKey("st_at:", url), System.currentTimeMillis())
            .apply()
    }

    /** 最近一次测试结果：null 表示没测过 */
    fun sourceTest(url: String): Pair<Boolean, Long>? {
        val k = stableKey("st_ok:", url)
        if (!sp.contains(k)) return null
        return sp.getBoolean(k, false) to sp.getLong(stableKey("st_ms:", url), 0L)
    }

    /** 上次检测这条源的时间戳（毫秒）；没测过返回 0 */
    fun sourceTestAt(url: String): Long = sp.getLong(stableKey("st_at:", url), 0L)
    /** 首页顶部被隐藏的按钮 id */
    fun homeBarHidden(): Set<String> {
        val text = sp.getString("home_bar_hidden", "") ?: ""
        return if (text.isEmpty()) emptySet() else text.split(',').filter { it.isNotEmpty() }.toSet()
    }

    fun saveHomeBarHidden(ids: Set<String>) {
        sp.edit().putString("home_bar_hidden", ids.joinToString(",")).apply()
    }

    /** 给某条历史补封面（历史页自动补图用） */
    fun updateHistoryCover(playUrl: String, cover: String) = synchronized(playbackLock) {
        val list = history()
        val idx = list.indexOfFirst { it.playUrl == playUrl }
        if (idx < 0) return@synchronized
        list[idx] = list[idx].copy(cover = cover)
        val arr = JSONArray()
        list.take(20).forEach { e ->
            arr.put(historyJson(e))
        }
        sp.edit().putString("history", arr.toString()).apply()
    }
}

object HomeBar {
    val DEFAULT = listOf("tv", "kids", "search", "fav", "setup")

    fun label(id: String): String = when (id) {
        "movie" -> "电影"
        "tv" -> "剧集"
        "show" -> "综艺"
        "search" -> "搜索"
        "live" -> "直播"
        "kids" -> "儿童"
        "history" -> "继续"
        "fav" -> "收藏"
        "sources" -> "片源"
        "setup" -> "设置"
        else -> id
    }
}

/**
 * 追剧条目。
 *
 * [episodeCount] 是收藏那一刻这部剧的总集数；下次检查时发现服务端更多了，
 * 就说明更新了 —— 纯本地比对，不需要服务端推送。
 */
data class Favorite(
    val title: String,
    val cover: String,
    val sourceName: String,
    val vodId: String,
    val sourceUrl: String,
    val episodeCount: Int,
    /** 上次检查更新的时间（毫秒） */
    val checkedAt: Long = 0L,
    /** 检查出来的新增集数 */
    val newEpisodes: Int = 0,
    val year: String = "",
    val typeName: String = "",
)
