// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app

import android.content.Context
import android.content.Intent
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.timelinevoyager.app.data.PointRepository
import com.timelinevoyager.app.diagnostics.AppLog

/**
 * 本地定时导入/导出执行器。
 * 成功或“无变化”后安排下一次；可重试失败采用 WorkManager 指数退避重试（最多 2 次），
 * 不可重试或重试耗尽后记录失败原因并继续安排下一次，避免任务链中断或重复注册。
 */
class LocalTaskWorker(appContext: Context, params: WorkerParameters) : Worker(appContext, params) {

    override fun doWork(): Result {
        if (isStopped) {
            AppLog.i("LocalWork", "后台任务在开始前已被取消")
            return Result.failure()
        }
        val direction = inputData.getString(WorkScheduler.KEY_DIRECTION)
        if (direction != WorkScheduler.DIRECTION_IMPORT && direction != WorkScheduler.DIRECTION_EXPORT) {
            AppLog.w("LocalWork", "后台任务缺少有效方向参数，结束")
            return Result.failure()
        }
        val ctx = applicationContext
        val repo = PointRepository(ctx)
        val s = repo.settings
        val scheduledAt = inputData.getLong(WorkScheduler.KEY_SCHEDULED_AT, 0L)
            .takeIf { it > 0L } ?: System.currentTimeMillis()
        // 记录本次执行对应的计划时间，之后 LocalAutoSync 再写入实际开始/完成时间
        if (direction == WorkScheduler.DIRECTION_IMPORT) s.localImportPlannedAt = scheduledAt
        else s.localExportPlannedAt = scheduledAt
        AppLog.i(
            "LocalWork",
            "后台任务开始 direction=$direction attempt=$runAttemptCount " +
                "planned=$scheduledAt actualStart=${System.currentTimeMillis()}"
        )
        val result = try {
            if (direction == WorkScheduler.DIRECTION_IMPORT) LocalAutoSync.importNow(ctx, repo)
            else LocalAutoSync.exportNow(ctx, repo)
        } catch (t: Throwable) {
            AppLog.w("LocalWork", "后台任务异常", t)
            LocalTaskResult(false, false, 0, LocalAutoSync.RESULT_FAILED, t.message ?: "未知错误")
        }
        if (isStopped) {
            AppLog.i("LocalWork", "后台任务执行后被取消，不发送最终状态")
            return Result.failure()
        }
        if (result.ok) {
            notifyDone(ctx, direction, result)
            WorkScheduler.enqueueNext(ctx, direction)
            return Result.success()
        }
        // 失败但尚未耗尽重试时不通知 UI 最终失败，避免重试期间错误显示失败状态
        val retryable = result.result != LocalAutoSync.RESULT_EMPTY_SNAPSHOT &&
            !result.message.contains("尚未选择导入文件夹") &&
            !result.message.contains("尚未选择导出文件夹") &&
            !result.message.contains("尚未配置 WebDAV") &&
            !result.message.contains("尚未选择 WebDAV") &&
            !result.message.contains("WebDAV 认证失败") &&
            !result.message.contains("WebDAV 没有访问权限") &&
            !result.message.contains("WebDAV 地址") &&
            !result.message.contains("重新选择") &&
            !result.message.contains("不可用")
        if (retryable && runAttemptCount < MAX_RETRY) {
            AppLog.i("LocalWork", "后台任务失败，第 ${runAttemptCount + 1} 次退避重试 direction=$direction message=${result.message}")
            return Result.retry()
        }
        AppLog.w("LocalWork", "后台任务最终失败 direction=$direction message=${result.message}")
        notifyDone(ctx, direction, result)
        WorkScheduler.enqueueNext(ctx, direction)
        return Result.success()
    }

    private fun notifyDone(ctx: Context, direction: String, result: LocalTaskResult) {
        val intent = Intent(WorkScheduler.ACTION_LOCAL_TASK_DONE).apply {
            setPackage(ctx.packageName)
            putExtra(WorkScheduler.EXTRA_DIRECTION, direction)
            putExtra(WorkScheduler.EXTRA_OK, result.ok)
            putExtra(WorkScheduler.EXTRA_CHANGED, result.changed)
            putExtra(WorkScheduler.EXTRA_COUNT, result.count)
            putExtra(WorkScheduler.EXTRA_MESSAGE, result.message)
        }
        runCatching { ctx.sendBroadcast(intent) }
    }

    companion object {
        private const val MAX_RETRY = 2
    }
}
