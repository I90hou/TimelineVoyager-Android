// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app

import android.app.Application
import com.timelinevoyager.app.diagnostics.AppLog

class TvApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
        // 不取消正在运行/已排队的 WorkManager 任务；仅补建缺失的计划任务（升级、强制停止后恢复）
        runCatching {
            val settings = com.timelinevoyager.app.data.SettingsStore(this)
            if (!settings.workSchedulerReady) {
                // 旧版本升级：旧调度器无 WorkManager 任务，按当前本地计划补建一次
                settings.workSchedulerReady = true
                WorkScheduler.reschedule(this)
            } else {
                WorkScheduler.ensureScheduled(this)
            }
        }.onFailure { AppLog.w("AppInit", "启动时检查本地定时任务失败", it) }
    }
}
