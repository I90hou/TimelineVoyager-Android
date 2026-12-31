// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.data

import android.content.Context
import com.timelinevoyager.app.diagnostics.AppLog
import java.io.File

/**
 * “清除本机数据”时清理数据库之外仍可能包含位置信息的应用私有残留：
 * - 首屏场景快照 startup_scene_v1.bin（含轨迹/离散点 GeoJSON）；
 * - GPS 异常定位日志 files/gps_tracker/rejected_fixes*.jsonl（含被拒定位坐标与时间）；
 * - 数据库升级/恢复前备份 files/db_backups（数据库完整副本及 .sha256）；
 * - 诊断日志 files/logs/tv-*.log（GPS 日志包含保存点/拒收点经纬度）。
 * 仅删除应用私有目录内本应用创建的文件，不触碰用户通过 SAF 导出的文件。
 */
object LocalDataResidue {
    fun clear(context: Context) {
        val app = context.applicationContext
        runCatching {
            File(app.filesDir, "startup_scene_v1.bin").delete()
            File(app.filesDir, "startup_scene_v1.bin.tmp").delete()
        }
        runCatching { File(app.filesDir, "gps_tracker").deleteRecursively() }
        runCatching { File(app.filesDir, "db_backups").deleteRecursively() }
        runCatching { AppLog.clearAll(app) }
    }
}
