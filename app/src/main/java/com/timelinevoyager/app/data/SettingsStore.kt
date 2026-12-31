// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.data

import android.content.Context
import java.util.Calendar

/** 原生设置存储（SharedPreferences），只保存本机配置与本地文件授权信息。 */
class SettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("tv_native_prefs", Context.MODE_PRIVATE)

    init {
        purgeRemovedKeys()
    }

    /** 升级后清理旧版 WebDAV 配置、凭据与旧单文件授权键，避免残留；不触碰任何本地轨迹数据或远程文件。 */
    private fun purgeRemovedKeys() {
        val removed = prefs.all.keys.filter { key ->
            key == "last_sync_at" ||
                key.startsWith("webdav_") ||
                key.startsWith("dav_sync_") ||
                key.startsWith("dav_upload_") ||
                key == "local_import_uri" ||
                key == "local_import_name" ||
                key == "local_export_uri" ||
                key == "local_export_name"
        }
        if (removed.isNotEmpty()) {
            prefs.edit().apply { removed.forEach { remove(it) } }.apply()
        }
    }

    /** WorkManager 调度初始化标记：用于从旧版本首次升级时补建任务，避免每次启动取消正在运行的任务 */
    var workSchedulerReady: Boolean
        get() = prefs.getBoolean("work_scheduler_ready", false)
        set(v) { prefs.edit().putBoolean("work_scheduler_ready", v).apply() }

    /** system / zh / en；应用内显示语言，默认跟随系统。 */
    var appLanguage: String
        get() = prefs.getString("app_language", "system")?.takeIf { it == "zh" || it == "en" } ?: "system"
        set(v) { prefs.edit().putString("app_language", if (v == "zh" || v == "en") v else "system").apply() }

    /** metric / imperial；距离与长度显示单位，默认公制（km、m）；速度单位跟随自动切换（km/h 或 mph）。 */
    var unitSystem: String
        get() = prefs.getString("unit_system", "metric")?.takeIf { it == "metric" || it == "imperial" } ?: "metric"
        set(v) { prefs.edit().putString("unit_system", if (v == "imperial") "imperial" else "metric").apply() }

    /** system / dark / bright；默认跟随系统外观。 */
    var mapStyleKey: String
        get() = prefs.getString("map_style", "system") ?: "system"
        set(v) { prefs.edit().putString("map_style", v).apply() }

    /** 上次主动选择的热力图模式：h3 / photo / gps；只用于下拉预选高亮，不在启动时自动开启。 */
    var heatLastMode: String
        get() = prefs.getString("heat_last_mode", "h3") ?: "h3"
        set(v) { prefs.edit().putString("heat_last_mode", v).apply() }

    fun resolveMapStyleUrl(systemDark: Boolean): String = when (mapStyleKey) {
        "dark" -> "asset://styles/dark/style.json"
        "bright" -> "asset://styles/bright/style.json"
        else -> if (systemDark) "asset://styles/dark/style.json" else "asset://styles/bright/style.json"
    }

    var lineRulesJson: String
        get() = prefs.getString("line_rules", "") ?: ""
        set(v) { prefs.edit().putString("line_rules", v).apply() }

    var linePresetId: String
        get() = prefs.getString("line_preset_id", "default") ?: "default"
        set(v) { prefs.edit().putString("line_preset_id", v).apply() }

    /** GPS 采样配置；只在本机保存，服务每次启动时读取快照。 */
    var gpsProfileId: String
        get() = (prefs.getString("gps_profile_id", "balanced") ?: "balanced")
            .takeIf { it in setOf("sparse", "balanced", "precise", "custom") } ?: "balanced"
        set(v) { prefs.edit().putString("gps_profile_id", v).apply() }
    var gpsIntervalSeconds: Int
        get() = prefs.getInt("gps_interval_seconds", 10).coerceIn(5, 300)
        set(v) { prefs.edit().putInt("gps_interval_seconds", v.coerceIn(5, 300)).apply() }
    var gpsMinDistanceMeters: Int
        get() = prefs.getInt("gps_min_distance_meters", 10).coerceIn(0, 500)
        set(v) { prefs.edit().putInt("gps_min_distance_meters", v.coerceIn(0, 500)).apply() }
    var gpsMaxAccuracyMeters: Int
        get() = prefs.getInt("gps_max_accuracy_meters", 100).coerceIn(10, 1000)
        set(v) { prefs.edit().putInt("gps_max_accuracy_meters", v.coerceIn(10, 1000)).apply() }

    /** dynamic（默认，按速度区间动态采样）/ fixed（保留的固定档位模式）。 */
    var gpsSamplingMode: String
        get() = prefs.getString("gps_sampling_mode", "dynamic")?.takeIf { it == "dynamic" || it == "fixed" } ?: "dynamic"
        set(v) { prefs.edit().putString("gps_sampling_mode", if (v == "fixed") "fixed" else "dynamic").apply() }

    /** 用户主动启用的高精度模式：覆盖速度区间与静止降频，固定 5 秒 / 0 米 / 50 米并优先 GPS。 */
    var gpsHighAccuracyMode: Boolean
        get() = prefs.getBoolean("gps_high_accuracy_mode", false)
        set(v) { prefs.edit().putBoolean("gps_high_accuracy_mode", v).apply() }

    /** 动态速度区间 JSON；读取时校验失败会回退默认配置，避免损坏配置导致服务崩溃。 */
    var gpsZonesJson: String
        get() = prefs.getString("gps_zones_json", "") ?: ""
        set(v) { prefs.edit().putString("gps_zones_json", v).apply() }

    fun gpsSamplingConfig(): com.timelinevoyager.app.domain.DynamicSamplingConfig =
        com.timelinevoyager.app.domain.DynamicSamplingConfig(
            mode = if (gpsSamplingMode == "fixed") com.timelinevoyager.app.domain.SamplingMode.FIXED
                else com.timelinevoyager.app.domain.SamplingMode.DYNAMIC,
            zones = com.timelinevoyager.app.domain.SamplingZones.fromStored(gpsZonesJson),
            highAccuracyMode = gpsHighAccuracyMode,
            fixedProfileId = gpsProfileId,
            fixedIntervalSeconds = gpsIntervalSeconds,
            fixedMinDistanceMeters = gpsMinDistanceMeters,
            fixedMaxAccuracyMeters = gpsMaxAccuracyMeters,
            fixedPreferGpsProvider = gpsProfileId == "precise"
        )

    // ---------- 本地定时导入 / 备份（WorkManager 非精确后台调度） ----------

    /** 用户通过 SAF 授权的导入文件夹 tree URI */
    var localImportFolderUri: String
        get() = prefs.getString("local_import_folder_uri", "") ?: ""
        set(v) { prefs.edit().putString("local_import_folder_uri", v).apply() }

    var localImportFolderName: String
        get() = prefs.getString("local_import_folder_name", "") ?: ""
        set(v) { prefs.edit().putString("local_import_folder_name", v).apply() }

    /** full / incremental；full 为最新文件整体替换，incremental 为逐个追加新文件 */
    var localImportMode: String
        get() = prefs.getString("local_import_mode", "full") ?: "full"
        set(v) { prefs.edit().putString("local_import_mode", v).apply() }

    /** 最近一次导入（或检查）的文件名 */
    var localImportLastFile: String
        get() = prefs.getString("local_import_last_file", "") ?: ""
        set(v) { prefs.edit().putString("local_import_last_file", v).apply() }

    /** 全量模式最近一次成功应用的文件 SHA-256，用于判断最新文件是否变化 */
    var localImportSnapshotSha: String
        get() = prefs.getString("local_import_snapshot_sha", "") ?: ""
        set(v) { prefs.edit().putString("local_import_snapshot_sha", v).apply() }

    /** 增量模式已处理文件指纹（JSON：文件名 -> {size, lastModified, sha256}） */
    var localImportProcessed: String
        get() = prefs.getString("local_import_processed", "{}") ?: "{}"
        set(v) { prefs.edit().putString("local_import_processed", v).apply() }

    /** off / daily / weekly / monthly */
    var localImportFreq: String
        get() = prefs.getString("local_import_freq", "off") ?: "off"
        set(v) { prefs.edit().putString("local_import_freq", v).apply() }

    /** 24 小时制 HH:mm */
    var localImportTime: String
        get() = prefs.getString("local_import_time", "08:30") ?: "08:30"
        set(v) { prefs.edit().putString("local_import_time", v).apply() }

    /** Calendar.MONDAY(2) .. Calendar.SUNDAY(1) */
    var localImportWeekday: Int
        get() = prefs.getInt("local_import_weekday", Calendar.MONDAY)
        set(v) { prefs.edit().putInt("local_import_weekday", v).apply() }

    var localImportMonthDay: Int
        get() = prefs.getInt("local_import_monthday", 1)
        set(v) { prefs.edit().putInt("local_import_monthday", v.coerceIn(1, 28)).apply() }

    /** 最近一次执行对应的计划触发时刻（手动立即执行时记录为点击时刻） */
    var localImportPlannedAt: Long
        get() = prefs.getLong("local_import_planned_at", 0L)
        set(v) { prefs.edit().putLong("local_import_planned_at", v).apply() }

    /** 任务实际开始时间 */
    var localImportStartedAt: Long
        get() = prefs.getLong("local_import_started_at", 0L)
        set(v) { prefs.edit().putLong("local_import_started_at", v).apply() }

    /** 任务完成时间（最近一次执行结束时间） */
    var localImportLastAt: Long
        get() = prefs.getLong("local_import_last_at", 0L)
        set(v) { prefs.edit().putLong("local_import_last_at", v).apply() }

    /** SUCCESS / UNCHANGED / FAILED / EMPTY_SNAPSHOT */
    var localImportLastResult: String
        get() = prefs.getString("local_import_last_result", "") ?: ""
        set(v) { prefs.edit().putString("local_import_last_result", v).apply() }

    var localImportLastMessage: String
        get() = prefs.getString("local_import_last_message", "") ?: ""
        set(v) { prefs.edit().putString("local_import_last_message", v).apply() }

    /** 用户通过 SAF 授权的备份根文件夹 tree URI；实际备份写入其下 TimelineVoyagerBackup 子文件夹 */
    var localExportFolderUri: String
        get() = prefs.getString("local_export_folder_uri", "") ?: ""
        set(v) { prefs.edit().putString("local_export_folder_uri", v).apply() }

    var localExportFolderName: String
        get() = prefs.getString("local_export_folder_name", "") ?: ""
        set(v) { prefs.edit().putString("local_export_folder_name", v).apply() }

    /** json / geojson / gpx / csv */
    var localExportFormat: String
        get() = prefs.getString("local_export_format", "json") ?: "json"
        set(v) { prefs.edit().putString("local_export_format", v).apply() }

    /** full / incremental；仅 JSON 备份支持 incremental */
    var localExportMode: String
        get() = prefs.getString("local_export_mode", "full") ?: "full"
        set(v) { prefs.edit().putString("local_export_mode", v).apply() }

    /** off / daily / weekly / monthly */
    var localExportFreq: String
        get() = prefs.getString("local_export_freq", "off") ?: "off"
        set(v) { prefs.edit().putString("local_export_freq", v).apply() }

    /** 24 小时制 HH:mm */
    var localExportTime: String
        get() = prefs.getString("local_export_time", "09:00") ?: "09:00"
        set(v) { prefs.edit().putString("local_export_time", v).apply() }

    /** Calendar.MONDAY(2) .. Calendar.SUNDAY(1) */
    var localExportWeekday: Int
        get() = prefs.getInt("local_export_weekday", Calendar.MONDAY)
        set(v) { prefs.edit().putInt("local_export_weekday", v).apply() }

    var localExportMonthDay: Int
        get() = prefs.getInt("local_export_monthday", 1)
        set(v) { prefs.edit().putInt("local_export_monthday", v.coerceIn(1, 28)).apply() }

    /** 最近一次执行对应的计划触发时刻（手动立即执行时记录为点击时刻） */
    var localExportPlannedAt: Long
        get() = prefs.getLong("local_export_planned_at", 0L)
        set(v) { prefs.edit().putLong("local_export_planned_at", v).apply() }

    /** 任务实际开始时间 */
    var localExportStartedAt: Long
        get() = prefs.getLong("local_export_started_at", 0L)
        set(v) { prefs.edit().putLong("local_export_started_at", v).apply() }

    /** 任务完成时间（最近一次执行结束时间） */
    var localExportLastAt: Long
        get() = prefs.getLong("local_export_last_at", 0L)
        set(v) { prefs.edit().putLong("local_export_last_at", v).apply() }

    /** SUCCESS / UNCHANGED / FAILED */
    var localExportLastResult: String
        get() = prefs.getString("local_export_last_result", "") ?: ""
        set(v) { prefs.edit().putString("local_export_last_result", v).apply() }

    var localExportLastMessage: String
        get() = prefs.getString("local_export_last_message", "") ?: ""
        set(v) { prefs.edit().putString("local_export_last_message", v).apply() }

    // ---------- 定时导入 / 导出的云端 WebDAV 配置（新增字段使用 cloud_ 前缀，避免与旧版遗留键冲突） ----------

    /** local / webdav；定时导入的数据来源 */
    var localImportBackend: String
        get() = prefs.getString("local_import_backend", "local")?.takeIf { it == "webdav" } ?: "local"
        set(v) { prefs.edit().putString("local_import_backend", if (v == "webdav") "webdav" else "local").apply() }

    /** local / webdav；定时导出的目标位置 */
    var localExportBackend: String
        get() = prefs.getString("local_export_backend", "local")?.takeIf { it == "webdav" } ?: "local"
        set(v) { prefs.edit().putString("local_export_backend", if (v == "webdav") "webdav" else "local").apply() }

    var webDavUrl: String
        get() = prefs.getString("cloud_webdav_url", "") ?: ""
        set(v) { prefs.edit().putString("cloud_webdav_url", v.trim()).apply() }

    var webDavUsername: String
        get() = prefs.getString("cloud_webdav_username", "") ?: ""
        set(v) { prefs.edit().putString("cloud_webdav_username", v).apply() }

    /** 仅保存在本机 SharedPreferences，不写入手动导出的配置文件；allowBackup=false。 */
    var webDavPassword: String
        get() = prefs.getString("cloud_webdav_password", "") ?: ""
        set(v) { prefs.edit().putString("cloud_webdav_password", v).apply() }

    /** WebDAV 连接状态：unknown（未测试）/ connected（已连接）/ disconnected（已断开）。 */
    var webDavStatus: String
        get() = prefs.getString("cloud_webdav_status", "unknown")?.takeIf { it == "connected" || it == "disconnected" } ?: "unknown"
        set(v) { prefs.edit().putString("cloud_webdav_status", v.takeIf { it == "connected" || it == "disconnected" } ?: "unknown").apply() }

    /** 云端导入目录（相对服务器地址的绝对路径，如 /TimelineVoyager/import） */
    var webDavImportFolderPath: String
        get() = prefs.getString("cloud_webdav_import_path", "") ?: ""
        set(v) { prefs.edit().putString("cloud_webdav_import_path", normalizeWebDavPath(v)).apply() }

    /** 云端导出目录（实际备份写入其下 TimelineVoyagerBackup 子目录） */
    var webDavExportFolderPath: String
        get() = prefs.getString("cloud_webdav_export_path", "") ?: ""
        set(v) { prefs.edit().putString("cloud_webdav_export_path", normalizeWebDavPath(v)).apply() }

    fun webDavConfig(): WebDavConfig = WebDavConfig(webDavUrl.trim(), webDavUsername, webDavPassword)

    private fun normalizeWebDavPath(raw: String): String {
        val cleaned = raw.trim().replace('\\', '/')
        if (cleaned.isBlank() || cleaned == "/") return if (cleaned.isBlank()) "" else "/"
        val withSlash = if (cleaned.startsWith("/")) cleaned else "/$cleaned"
        return withSlash.replace(Regex("/+"), "/").trimEnd('/').ifBlank { "/" }
    }
}
