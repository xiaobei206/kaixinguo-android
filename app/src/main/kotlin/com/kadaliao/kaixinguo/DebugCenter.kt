package com.kadaliao.kaixinguo

import android.content.Context
import android.os.Build
import com.kadaliao.kaixinguo.model.sanitizeDiagnosticText
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

enum class DebugCategory(val preferenceKey: String, val title: String, val description: String, val logFileName: String) {
    APP_DATA("debug_app_data", "应用 / SDK / 数据", "启动、SDK、片库、追更与封面事件", "app-data.log"),
    PLAYBACK("debug_playback", "播放 / 解码 / 切集", "MediaCodec 解码/色彩、缓冲、队列/双核切集与异常", "playback.log"),
    HANDOFF("debug_handoff", "局域网接力", "NSD 发现/广播、TCP 探测、出站/入站接力与回执", "handoff.log"),
    UPDATE_INSTALL("debug_update_install", "更新与安装", "版本检查、APK 校验与 PackageInstaller 会话回调", "update-install.log"),
}

enum class DebugVerbosity(val id: String, val title: String, val summary: String, val exportLimitPerCategory: Int) {
    COMPACT("compact", "精简模式", "记录里程碑、解码器协商、切集、接力与异常；每类导出最近 40 条。", 40),
    DETAILED("detailed", "详尽模式", "额外记录丢帧窗口等细节；每类导出最近 250 条。", 250);

    companion object {
        fun fromId(id: String?): DebugVerbosity = entries.firstOrNull { it.id == id } ?: COMPACT
    }
}

enum class DebugPreset(val title: String, val verbosity: DebugVerbosity, val categories: Set<DebugCategory>) {
    DAILY_COMPACT("日常精简", DebugVerbosity.COMPACT, setOf(DebugCategory.PLAYBACK, DebugCategory.HANDOFF)),
    PLAYBACK_TRANSITION("查播放切集", DebugVerbosity.DETAILED, setOf(DebugCategory.PLAYBACK)),
    HANDOFF_DEBUG("查接力", DebugVerbosity.DETAILED, setOf(DebugCategory.HANDOFF)),
    UPDATE_DEBUG("查更新安装", DebugVerbosity.DETAILED, setOf(DebugCategory.UPDATE_INSTALL)),
}

object DebugCenter {
    private const val PREFS = "diagnostic_debug_preferences"
    private const val KEY_VERBOSITY = "debug_verbosity"
    private const val MAX_FILE_BYTES = 512L * 1024L
    private const val MAX_REPORT_BYTES = 160 * 1024
    private const val MAX_EVENT_CHARS = 1200
    private const val MAX_QUEUE = 256
    private val uuidRegex = Regex("""\b[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}\b""")
    private val logTimestampFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US)
    private val lock = Any()
    @Volatile private var appContext: Context? = null
    @Volatile private var appDataEnabled = false
    @Volatile private var playbackEnabled = false
    @Volatile private var handoffEnabled = false
    @Volatile private var updateInstallEnabled = false
    @Volatile private var currentVerbosity = DebugVerbosity.COMPACT

    private val writerLazy = lazy {
        ThreadPoolExecutor(
            0, 1, 30L, TimeUnit.SECONDS,
            ArrayBlockingQueue(MAX_QUEUE),
            { task -> Thread(task, "KaixinguoDebugWriter").apply { isDaemon = true } },
            RejectedExecutionHandler { task, executor ->
                if (!executor.isShutdown) {
                    executor.queue.poll()
                    executor.queue.offer(task)
                }
            },
        )
    }
    private val writer: ThreadPoolExecutor get() = writerLazy.value

    data class LogOverview(val lines: List<String>, val counts: Map<DebugCategory, Int>, val storageBytes: Long)

    internal fun formatLogTimestamp(instant: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String =
        instant.atZone(zone).format(logTimestampFormatter)

    internal fun parseLogTimestampMillis(line: String): Long? {
        val prefix = line.substringBefore(" [", missingDelimiterValue = "").trim()
        if (prefix.isEmpty()) return null
        return runCatching { OffsetDateTime.parse(prefix, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
            ?: runCatching { Instant.parse(prefix).toEpochMilli() }.getOrNull()
    }

    fun shortFingerprint(value: String?): String {
        val clean = value?.trim().orEmpty()
        if (clean.isEmpty()) return "none"
        return runCatching {
            MessageDigest.getInstance("SHA-256").digest(clean.toByteArray(StandardCharsets.UTF_8))
                .take(3).joinToString("") { "%02x".format(Locale.US, it.toInt() and 0xff) }
        }.getOrDefault("err")
    }

    fun errorTypeChain(error: Throwable?): String {
        if (error == null) return "none"
        val types = mutableListOf<String>()
        var current: Throwable? = error
        while (current != null && types.size < 6) {
            types += current.javaClass.name
            val next = current.cause
            if (next === current) break
            current = next
        }
        return types.joinToString(" <- ")
    }

    fun initialize(context: Context) {
        val app = context.applicationContext
        appContext = app
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        appDataEnabled = prefs.getBoolean(DebugCategory.APP_DATA.preferenceKey, false)
        playbackEnabled = prefs.getBoolean(DebugCategory.PLAYBACK.preferenceKey, false)
        handoffEnabled = prefs.getBoolean(DebugCategory.HANDOFF.preferenceKey, false)
        updateInstallEnabled = prefs.getBoolean(DebugCategory.UPDATE_INSTALL.preferenceKey, false)
        currentVerbosity = DebugVerbosity.fromId(prefs.getString(KEY_VERBOSITY, DebugVerbosity.COMPACT.id))
    }

    fun isEnabled(category: DebugCategory): Boolean = when (category) {
        DebugCategory.APP_DATA -> appDataEnabled
        DebugCategory.PLAYBACK -> playbackEnabled
        DebugCategory.HANDOFF -> handoffEnabled
        DebugCategory.UPDATE_INSTALL -> updateInstallEnabled
    }

    fun isAnyEnabled(): Boolean = appDataEnabled || playbackEnabled || handoffEnabled || updateInstallEnabled
    fun verbosity(): DebugVerbosity = currentVerbosity

    fun setVerbosity(next: DebugVerbosity) {
        currentVerbosity = next
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putString(KEY_VERBOSITY, next.id)?.apply()
    }

    fun applyPreset(preset: DebugPreset) {
        setVerbosity(preset.verbosity)
        DebugCategory.entries.forEach { setEnabled(it, it in preset.categories) }
    }

    fun enabledCategories(): Set<DebugCategory> = DebugCategory.entries.filter { isEnabled(it) }.toSet()

    fun setEnabled(category: DebugCategory, enabled: Boolean) {
        val context = appContext ?: return
        if (isEnabled(category) == enabled) return
        if (enabled) {
            setFlag(category, true)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(category.preferenceKey, true).apply()
            enqueue(category, "DEBUG 已开启", true)
        } else {
            enqueue(category, "DEBUG 已关闭", true)
            setFlag(category, false)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(category.preferenceKey, false).apply()
        }
    }

    fun record(category: DebugCategory, message: String) {
        if (isEnabled(category)) enqueue(category, message, false)
    }

    fun recordVerbose(category: DebugCategory, message: String) {
        if (currentVerbosity == DebugVerbosity.DETAILED) record(category, message)
    }

    /** Always enqueue without waiting; safe for Android framework callbacks. */
    fun recordCritical(category: DebugCategory, message: String) {
        if (isEnabled(category)) enqueue(category, message, false)
    }

    fun readLogs(categories: Set<DebugCategory> = DebugCategory.entries.toSet(), limitPerCategory: Int? = null): List<String> {
        flushPendingWrites()
        val root = logDirectory() ?: return emptyList()
        val merged = mutableListOf<Triple<Long, Int, String>>()
        var order = 0
        synchronized(lock) {
            for (category in categories) {
                val all = mutableListOf<String>()
                for (file in listOf(File(root, category.logFileName + ".1"), File(root, category.logFileName))) {
                    if (file.isFile) runCatching { all.addAll(file.readLines(StandardCharsets.UTF_8)) }
                }
                val kept = if (limitPerCategory != null && all.size > limitPerCategory) all.takeLast(limitPerCategory) else all
                kept.forEach { line -> merged += Triple(parseLogTimestampMillis(line) ?: Long.MAX_VALUE, order++, line) }
            }
        }
        return merged.sortedWith(compareBy<Triple<Long, Int, String>>({ it.first }, { it.second })).map { it.third }
    }

    fun readOverview(): LogOverview {
        val root = logDirectory() ?: return LogOverview(emptyList(), emptyMap(), 0L)
        val lines = readLogs()
        val counts = LinkedHashMap<DebugCategory, Int>()
        var bytes = 0L
        synchronized(lock) {
            for (category in DebugCategory.entries) {
                var count = 0
                for (file in listOf(File(root, category.logFileName + ".1"), File(root, category.logFileName))) {
                    if (!file.isFile) continue
                    bytes += file.length()
                    count += runCatching { file.readLines(StandardCharsets.UTF_8).size }.getOrDefault(0)
                }
                counts[category] = count
            }
        }
        return LogOverview(lines, counts, bytes)
    }

    fun clearAll() {
        val work = Runnable {
            val root = logDirectory() ?: return@Runnable
            synchronized(lock) {
                DebugCategory.entries.forEach {
                    File(root, it.logFileName).delete()
                    File(root, it.logFileName + ".1").delete()
                }
            }
        }
        if (writerLazy.isInitialized()) {
            runCatching { writer.submit(work).get(5, TimeUnit.SECONDS) }
        } else {
            work.run()
        }
    }

    fun buildReport(snapshot: String, categories: Set<DebugCategory> = enabledCategories()): String {
        val mode = currentVerbosity
        val logs = readLogs(categories, mode.exportLimitPerCategory)
        val safeSnapshot = sanitizeDiagnosticText(snapshot).take(1200)
        val header = buildString {
            appendLine("=== BEIXIAOGUO DIAGNOSTIC REPORT v1 ===")
            appendLine("app=kaixinguo-android version=" + appVersionTag() + " platform=android api=" + Build.VERSION.SDK_INT)
            appendLine("mode=" + mode.id + " domains=" + categories.joinToString(",") { it.name.lowercase(Locale.US) }.ifBlank { "none" })
            appendLine()
            appendLine(safeSnapshot.trim())
            appendLine()
            appendLine("===== DEBUG 事件日志 =====")
            appendLine("模式：" + mode.title + "（每类上限 " + mode.exportLimitPerCategory + " 条）· 启用分类：" +
                categories.joinToString { it.title }.ifBlank { "无（仅本次快照）" })
            appendLine("日志条数：" + logs.size)
        }
        val headerBytes = header.toByteArray(StandardCharsets.UTF_8).size
        val full = header + if (logs.isEmpty()) "当前没有已采集的 DEBUG 事件。\n" else logs.joinToString("\n", postfix = "\n")
        if (full.toByteArray(StandardCharsets.UTF_8).size <= MAX_REPORT_BYTES) return full
        val notice = "[日志已截断：保留最近的事件记录。]\n"
        val budget = (MAX_REPORT_BYTES - headerBytes - notice.toByteArray(StandardCharsets.UTF_8).size).coerceAtLeast(0)
        val kept = ArrayDeque<String>()
        var used = 0
        for (line in logs.asReversed()) {
            val lineBytes = (line + "\n").toByteArray(StandardCharsets.UTF_8).size
            if (used + lineBytes > budget) break
            kept.addFirst(line)
            used += lineBytes
        }
        return header + notice + kept.joinToString("\n", postfix = "\n")
    }

    private fun appVersionTag(): String = appContext?.let { ctx ->
        runCatching {
            val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            (info.versionName ?: "unknown") + "(" + info.longVersionCode + ")"
        }.getOrDefault("unknown")
    } ?: "unknown"

    private fun enqueue(category: DebugCategory, message: String, force: Boolean) {
        if (!force && !isEnabled(category)) return
        val safe = sanitize(message).take(MAX_EVENT_CHARS)
        val line = formatLogTimestamp() + " [" + category.title + "] " + safe + "\n"
        runCatching {
            writer.execute {
                val root = logDirectory() ?: return@execute
                val file = File(root, category.logFileName)
                synchronized(lock) {
                    root.mkdirs()
                    val bytes = line.toByteArray(StandardCharsets.UTF_8)
                    if (file.isFile && file.length() + bytes.size > MAX_FILE_BYTES) {
                        val previous = File(root, category.logFileName + ".1")
                        previous.delete()
                        if (!file.renameTo(previous)) file.delete()
                    }
                    file.appendBytes(bytes)
                }
            }
        }
    }

    private fun flushPendingWrites() {
        if (!writerLazy.isInitialized()) return
        runCatching { writer.submit {}.get(3, TimeUnit.SECONDS) }
    }

    private fun logDirectory(): File? = appContext?.let { File(it.filesDir, "debug-logs") }

    private fun setFlag(category: DebugCategory, enabled: Boolean) {
        when (category) {
            DebugCategory.APP_DATA -> appDataEnabled = enabled
            DebugCategory.PLAYBACK -> playbackEnabled = enabled
            DebugCategory.HANDOFF -> handoffEnabled = enabled
            DebugCategory.UPDATE_INSTALL -> updateInstallEnabled = enabled
        }
    }

    private fun sanitize(input: String): String {
        val oneLine = input.replace('\r', ' ').replace('\n', ' ').trim()
        return uuidRegex.replace(sanitizeDiagnosticText(oneLine), "<id-redacted>")
    }
}
