// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.timelinevoyager.app.diagnostics.AppLog

/** 系统时间或时区变化后重新计算本地定时任务的触发时刻；不依赖精确闹钟。 */
class ScheduleChangeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_TIME_CHANGED || action == Intent.ACTION_TIMEZONE_CHANGED) {
            AppLog.i("WorkScheduler", "系统时间/时区变化，重新计算定时任务 action=$action")
            runCatching { WorkScheduler.reschedule(context) }
                .onFailure { AppLog.w("WorkScheduler", "时间变化后重排定时任务失败", it) }
        }
    }
}
