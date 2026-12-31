// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.timelinevoyager.app.data.SettingsStore
import com.timelinevoyager.app.diagnostics.AppLog
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 基于 WorkManager 的定时导出调度（不申请精确闹钟，不绕过系统后台限制）。
 * - 仅保留“下一次”导出任务；成功后安排下一次；
 * - 计划变更时取消旧任务并重新计算；
 * - 启动与重排时会清理旧版本遗留的“导入计划”任务。
 */
object WorkScheduler {
    const val DIRECTION_EXPORT = "export"
    const val ACTION_LOCAL_TASK_DONE = "com.timelinevoyager.app.action.LOCAL_TASK_DONE"
    const val EXTRA_DIRECTION = "direction"
    const val EXTRA_OK = "ok"
    const val EXTRA_CHANGED = "changed"
    const val EXTRA_COUNT = "count"
    const val EXTRA_MESSAGE = "message"
    const val KEY_DIRECTION = "direction"
    const val KEY_SCHEDULED_AT = "scheduled_at"
    private const val TAG_PREFIX = "timeline_local_"
    private const val LEGACY_IMPORT_TAG = "timeline_local_import"

    private fun tagExport() = "${TAG_PREFIX}${DIRECTION_EXPORT}"
    private fun workName(at: Long) = "${TAG_PREFIX}${DIRECTION_EXPORT}_$at"

    private fun fmt(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(ms))

    /** 下一次导出触发时间；关闭或缺少可执行目标时返回 0。 */
    fun nextTrigger(s: SettingsStore, now: Long = System.currentTimeMillis()): Long {
        if (s.localExportFreq == "off" || s.localExportFreq.isBlank() || !hasTarget(s)) return 0L
        return computeNextTrigger(
            s.localExportFreq, s.localExportTime, s.localExportWeekday, s.localExportMonthDay, now
        )
    }

    /** 当前导出计划是否已经选择可执行目标：本地文件夹 URI，或已配置的 WebDAV 账号与目录。 */
    fun hasTarget(s: SettingsStore): Boolean {
        return if (s.localExportBackend == "webdav") {
            s.webDavConfig().isConfigured && s.webDavExportFolderPath.isNotBlank()
        } else s.localExportFolderUri.isNotBlank()
    }

    fun backendLabel(s: SettingsStore): String {
        return if (s.localExportBackend == "webdav") "WebDAV 云端" else "本地文件夹"
    }

    fun reschedule(ctx: Context) {
        val c = ctx.applicationContext
        val s = SettingsStore(c)
        // 删除旧版本可能残留的导入计划任务
        WorkManager.getInstance(c).cancelAllWorkByTag(LEGACY_IMPORT_TAG)
        rescheduleExport(c, s)
    }

    private fun rescheduleExport(c: Context, s: SettingsStore) {
        val wm = WorkManager.getInstance(c)
        wm.cancelAllWorkByTag(tagExport())
        val next = nextTrigger(s)
        if (next == 0L) {
            AppLog.i("WorkScheduler", "定时导出未开启或未选择目标，已取消定时任务")
            return
        }
        enqueueAt(c, next)
    }

    /**
     * 启动时确保已有导出计划存在可执行任务，但不取消正在运行或已排队的工作。
     * 用于覆盖旧版本升级、系统强制停止后重新打开等场景；设备重启与任务持久化由 WorkManager 负责。
     */
    fun ensureScheduled(ctx: Context) {
        val c = ctx.applicationContext
        val s = SettingsStore(c)
        runCatching { WorkManager.getInstance(c).cancelAllWorkByTag(LEGACY_IMPORT_TAG) }
        val wm = WorkManager.getInstance(c)
        val future = wm.getWorkInfosByTag(tagExport())
        future.addListener({
            runCatching {
                val infos = future.get()
                val hasActive = infos.any { !it.state.isFinished }
                if (!hasActive) {
                    val next = nextTrigger(s)
                    if (next > 0L) {
                        AppLog.i("WorkScheduler", "启动检查发现定时导出缺少待执行任务，补建下一次")
                        enqueueAt(c, next)
                    }
                }
            }.onFailure { AppLog.w("WorkScheduler", "启动检查调度状态失败", it) }
        }, androidx.core.content.ContextCompat.getMainExecutor(c))
    }

    /** 定时导出任务完成后调用：按当前时间计算下一次并排入 WorkManager。 */
    fun enqueueNext(ctx: Context) {
        val c = ctx.applicationContext
        val s = SettingsStore(c)
        val next = nextTrigger(s)
        if (next == 0L) {
            AppLog.i("WorkScheduler", "定时导出计划已关闭或无目标位置，不再安排下一次")
            return
        }
        s.localExportPlannedAt = next
        enqueueAt(c, next)
    }

    private fun enqueueAt(c: Context, at: Long) {
        val now = System.currentTimeMillis()
        val delay = (at - now).coerceAtLeast(1L)
        val request = OneTimeWorkRequestBuilder<LocalTaskWorker>()
            .setInputData(workDataOf(KEY_DIRECTION to DIRECTION_EXPORT, KEY_SCHEDULED_AT to at))
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
            .addTag(tagExport())
            .build()
        val result = runCatching {
            WorkManager.getInstance(c).enqueueUniqueWork(workName(at), ExistingWorkPolicy.KEEP, request)
        }
        result.onSuccess {
            AppLog.i(
                "WorkScheduler",
                "已安排定时导出 next=${fmt(at)} delay=${delay}ms work=${request.id}"
            )
        }.onFailure {
            AppLog.w("WorkScheduler", "安排定时导出失败", it)
        }
    }

    /** 计算下一次触发时间（毫秒时间戳），未开启时返回 0。 */
    fun computeNextTrigger(freq: String, time: String, weekday: Int, monthDay: Int, now: Long): Long {
        if (freq == "off" || freq.isBlank()) return 0L
        val (hour, minute) = parseTime(time)
        val cal = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
        }
        when (freq) {
            "daily" -> {
                if (cal.timeInMillis <= now) cal.add(Calendar.DAY_OF_MONTH, 1)
                return cal.timeInMillis
            }
            "weekly" -> {
                val target = if (weekday in 1..7) weekday else Calendar.MONDAY
                val cur = cal.get(Calendar.DAY_OF_WEEK)
                var delta = (target - cur + 7) % 7
                if (delta == 0 && cal.timeInMillis <= now) delta = 7
                if (delta > 0) cal.add(Calendar.DAY_OF_MONTH, delta)
                return cal.timeInMillis
            }
            "monthly" -> {
                val wantDay = monthDay.coerceIn(1, 28)
                cal.set(Calendar.DAY_OF_MONTH, 1)
                cal.set(Calendar.DAY_OF_MONTH, Math.min(wantDay, cal.getActualMaximum(Calendar.DAY_OF_MONTH)))
                if (cal.timeInMillis <= now) {
                    cal.set(Calendar.DAY_OF_MONTH, 1)
                    cal.add(Calendar.MONTH, 1)
                    cal.set(Calendar.DAY_OF_MONTH, Math.min(wantDay, cal.getActualMaximum(Calendar.DAY_OF_MONTH)))
                }
                return cal.timeInMillis
            }
        }
        return 0L
    }

    fun parseTime(text: String): Pair<Int, Int> {
        val parts = text.trim().split(":")
        val h = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 8
        val m = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 0
        return h to m
    }

    fun isValidTime(text: String): Boolean {
        val parts = text.trim().split(":")
        if (parts.size != 2) return false
        val h = parts[0].toIntOrNull() ?: return false
        val m = parts[1].toIntOrNull() ?: return false
        return h in 0..23 && m in 0..59
    }

    fun formatTime(text: String): String {
        val (h, m) = parseTime(text)
        return String.format(Locale.US, "%02d:%02d", h, m)
    }

    fun freqLabel(freq: String): String = when (freq) {
        "daily" -> "每天"
        "weekly" -> "每周"
        "monthly" -> "每月"
        else -> "关闭"
    }

    fun weekdayLabel(calendarDow: Int): String = when (calendarDow) {
        Calendar.MONDAY -> "周一"
        Calendar.TUESDAY -> "周二"
        Calendar.WEDNESDAY -> "周三"
        Calendar.THURSDAY -> "周四"
        Calendar.FRIDAY -> "周五"
        Calendar.SATURDAY -> "周六"
        Calendar.SUNDAY -> "周日"
        else -> "周一"
    }

    fun describeSummary(s: SettingsStore): String {
        val freq = s.localExportFreq
        val offLabel = "关闭（仍可手动备份）"
        if (freq == "off") return offLabel
        if (!hasTarget(s)) {
            return if (s.localExportBackend != "webdav") "未选择文件夹"
            else if (!s.webDavConfig().isConfigured) "未配置 WebDAV 连接" else "未选择云端目录"
        }
        val t = formatTime(s.localExportTime)
        return when (freq) {
            "daily" -> "每天 $t"
            "weekly" -> "每${weekdayLabel(s.localExportWeekday)} $t"
            "monthly" -> "每月 ${s.localExportMonthDay.coerceIn(1, 28)} 日 $t"
            else -> offLabel
        }
    }

    fun describeNext(s: SettingsStore): String {
        val next = nextTrigger(s)
        if (next == 0L) return "自动备份未开启"
        return "下次备份：" + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(next))
    }
}
