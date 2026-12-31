// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.diagnostics

import android.annotation.TargetApi
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Process
import android.util.Log
import com.timelinevoyager.app.BuildConfig
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 本机诊断日志：记录崩溃、未捕获异常与捕获取消的异常。
 * 日志按天写入 App 私有目录 files/logs，保留最近 7 天；启动和跨天时自动清理旧文件。
 * 通过设置页底部版本信息长按进入隐藏诊断日志页查看预览、复制并导出为 txt。
 */
object AppLog {
    private const val TAG = "TVLog"
    private const val RETENTION_DAYS = 7L
    private const val MAX_DAY_FILE_BYTES = 4L * 1024 * 1024
    private const val MAX_TRACE_CHARS = 12000
    private val dayFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)
    private val timeFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val exportFmt = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm", Locale.US)
    private val lock = Any()

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var initialized = false
    @Volatile
    private var lastPruneDay: String? = null

    data class LogSummary(val fileCount: Int, val bytes: Long, val latestTimestamp: Long?)

    /** 在 Application.onCreate 中调用一次。 */
    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        synchronized(lock) {
            logDir(app).mkdirs()
            pruneOldLogsLocked(app)
            if (!initialized) {
                initialized = true
                installCrashHandler()
            }
        }
        Thread({
            writeInternal(
                "INFO", "App",
                "启动 app=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) " +
                    "android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT} " +
                    "device=${Build.MANUFACTURER} ${Build.MODEL}"
            )
            recordPreviousExitIfNeeded(app)
        }, "tv-log-init").start()
    }

    fun i(tag: String, message: String) = writeInternal("INFO", tag, message)
    fun w(tag: String, message: String, t: Throwable? = null) = writeInternal("WARN", tag, message, t)
    fun e(tag: String, message: String, t: Throwable? = null) = writeInternal("ERROR", tag, message, t)

    /**
     * 诊断日志坐标脱敏：经纬度圆整到 2 位小数（约 1 km 网格），保留排障所需的区域级信息，
     * 避免用户复制/导出诊断日志时带出精确轨迹点。
     */
    fun redactCoordinate(lat: Double, lng: Double): String {
        if (!lat.isFinite() || !lng.isFinite()) return "lat≈? lng≈?"
        return String.format(Locale.US, "lat≈%.2f lng≈%.2f", lat, lng)
    }

    fun exportFileName(): String =
        "TimelineVoyager-logs-${exportFmt.format(LocalDateTime.now())}.txt"

    /** 清除全部诊断日志文件（“清除本机数据”使用）；不重置崩溃处理器与日志目录。 */
    fun clearAll(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            val dir = logDir(app)
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith("tv-") && f.name.endsWith(".log")) f.delete()
            }
            lastPruneDay = null
        }
    }

    fun summary(context: Context): LogSummary {
        val app = context.applicationContext
        val files = synchronized(lock) {
            pruneOldLogsLocked(app)
            listLogFiles(app)
        }
        return LogSummary(
            fileCount = files.size,
            bytes = files.sumOf { it.length() },
            latestTimestamp = files.maxOfOrNull { it.lastModified() }?.takeIf { it > 0L }
        )
    }

    /** 读取最近日志尾部用于预览，最多 maxChars 个字符。 */
    fun readPreview(context: Context, maxChars: Int = 14000): String {
        val app = context.applicationContext
        val files = synchronized(lock) {
            pruneOldLogsLocked(app)
            listLogFiles(app)
        }
        if (files.isEmpty()) return "暂无诊断日志"
        val sb = StringBuilder()
        for (f in files) {
            val text = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            sb.append("\n===== ${f.name} =====\n")
            sb.append(text)
            if (sb.length > maxChars) sb.delete(0, sb.length - maxChars)
        }
        return if (sb.isBlank()) "暂无诊断日志" else sb.toString().trimStart()
    }

    /** 导出当前保留的全部日志到用户选择的位置。 */
    fun exportTo(context: Context, uri: Uri): Boolean {
        val app = context.applicationContext
        return try {
            val files = synchronized(lock) {
                pruneOldLogsLocked(app)
                listLogFiles(app)
            }
            val out = context.contentResolver.openOutputStream(uri, "wt")
                ?: context.contentResolver.openOutputStream(uri)
                ?: return false
            out.use { os ->
                val header = buildString {
                    append("TimelineVoyager 诊断日志\n")
                    append("导出时间: ${timeFmt.format(LocalDateTime.now())}\n")
                    append("应用版本: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n")
                    append("设备: ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n")
                    append("保留策略: 最近 $RETENTION_DAYS 天，共 ${files.size} 个日志文件\n")
                    append("=".repeat(48)).append("\n")
                }
                os.write(header.toByteArray(Charsets.UTF_8))
                for (f in files) {
                    os.write("\n===== ${f.name} =====\n".toByteArray(Charsets.UTF_8))
                    f.inputStream().use { it.copyTo(os) }
                }
                os.flush()
            }
            true
        } catch (t: Throwable) {
            e("LogExport", "导出诊断日志失败", t)
            false
        }
    }

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                writeInternal("FATAL", "Crash", "未捕获异常 thread=${thread.name}", throwable)
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                Process.killProcess(Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }

    @TargetApi(Build.VERSION_CODES.R)
    private fun recordPreviousExitIfNeeded(app: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            val infos = am.getHistoricalProcessExitReasons(app.packageName, 0, 5) ?: return
            val prefs = app.getSharedPreferences("tv_native_prefs", Context.MODE_PRIVATE)
            val lastLogged = prefs.getLong("diag_last_exit_ts", 0L)
            val now = System.currentTimeMillis()
            val minTs = now - RETENTION_DAYS * 24 * 60 * 60 * 1000L
            var newest = lastLogged
            for (info in infos.take(5)) {
                val ts = info.timestamp
                if (ts <= lastLogged || ts < minTs) continue
                if (ts > newest) newest = ts
                if (!isSeriousExitReason(info.reason)) continue
                val reason = exitReasonLabel(info.reason)
                val desc = runCatching { info.description }.getOrNull()?.takeIf { it.isNotBlank() }
                writeInternal(
                    "WARN", "ExitInfo",
                    "检测到上次运行异常退出 reason=$reason time=${formatTime(ts)}" +
                        (if (desc != null) " desc=$desc" else "")
                )
                val trace = runCatching {
                    info.traceInputStream?.bufferedReader(Charsets.UTF_8)?.use { r ->
                        r.readText().take(MAX_TRACE_CHARS)
                    }
                }.getOrNull()
                if (!trace.isNullOrBlank()) {
                    writeInternal("WARN", "ExitInfo", "退出追踪:\n$trace")
                }
            }
            if (newest > lastLogged) prefs.edit().putLong("diag_last_exit_ts", newest).apply()
        } catch (t: Throwable) {
            Log.w(TAG, "recordPreviousExitIfNeeded failed", t)
        }
    }

    @TargetApi(Build.VERSION_CODES.R)
    private fun isSeriousExitReason(reason: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return reason == ApplicationExitInfo.REASON_CRASH ||
            reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
            reason == ApplicationExitInfo.REASON_ANR ||
            reason == ApplicationExitInfo.REASON_SIGNALED ||
            reason == ApplicationExitInfo.REASON_LOW_MEMORY
    }

    @TargetApi(Build.VERSION_CODES.R)
    private fun exitReasonLabel(reason: Int): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return reason.toString()
        return when (reason) {
            ApplicationExitInfo.REASON_CRASH -> "CRASH"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
            ApplicationExitInfo.REASON_ANR -> "ANR"
            ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
            ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
            ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
            ApplicationExitInfo.REASON_OTHER -> "OTHER"
            else -> "REASON_$reason"
        }
    }

    private fun formatTime(ts: Long): String =
        timeFmt.format(Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()))

    private fun writeInternal(level: String, tag: String, message: String, t: Throwable? = null) {
        val app = appContext ?: return
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val local = Instant.ofEpochMilli(now).atZone(zone)
        val day = local.toLocalDate().format(dayFmt)
        val sb = StringBuilder(256)
        sb.append(timeFmt.format(local))
            .append(" [").append(level).append("] [").append(tag).append("] [")
            .append(Thread.currentThread().name).append("] ")
            .append(message).append('\n')
        if (t != null) sb.append(Log.getStackTraceString(t)).append('\n')
        // Debug 构建同时镜像到 logcat，便于电脑端实时连续采集；正式包保持只写本机文件。
        if (BuildConfig.DEBUG) {
            val priority = when (level) {
                "ERROR", "FATAL" -> Log.ERROR
                "WARN" -> Log.WARN
                else -> Log.INFO
            }
            Log.println(priority, TAG, sb.toString().trimEnd())
        }
        synchronized(lock) {
            try {
                if (lastPruneDay != day) {
                    pruneOldLogsLocked(app)
                    lastPruneDay = day
                }
                val dir = logDir(app)
                dir.mkdirs()
                val file = File(dir, "tv-$day.log")
                if (file.exists() && file.length() > MAX_DAY_FILE_BYTES) {
                    val rotated = File(dir, "tv-$day.1.log")
                    rotated.delete()
                    file.renameTo(rotated)
                }
                file.appendText(sb.toString(), Charsets.UTF_8)
            } catch (e: Throwable) {
                Log.w(TAG, "写入诊断日志失败", e)
            }
        }
    }

    private fun logDir(context: Context): File = File(context.filesDir, "logs")

    private fun listLogFiles(context: Context): List<File> {
        val dir = logDir(context)
        return dir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("tv-") && it.name.endsWith(".log") }
            ?.sortedBy { it.name }
            ?: emptyList()
    }

    private fun pruneOldLogsLocked(context: Context) {
        val dir = logDir(context)
        val cutoff = System.currentTimeMillis() - RETENTION_DAYS * 24 * 60 * 60 * 1000L
        val files = dir.listFiles() ?: return
        for (f in files) {
            if (!f.isFile || !f.name.startsWith("tv-") || !f.name.endsWith(".log")) continue
            val last = f.lastModified()
            val expired = if (last > 0L) {
                last < cutoff
            } else {
                val date = runCatching {
                    LocalDate.parse(f.name.removePrefix("tv-").removeSuffix(".log"), dayFmt)
                }.getOrNull()
                date != null && date.isBefore(LocalDate.now().minusDays(RETENTION_DAYS))
            }
            if (expired) f.delete()
        }
        lastPruneDay = LocalDate.now().format(dayFmt)
    }
}
