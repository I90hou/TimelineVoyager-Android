// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.i18n

import android.content.Context
import android.content.res.Resources

/** App-level language choice: follow system, Chinese, or English. */
object TimelineVoyagerLocale {
    const val SYSTEM = "system"
    const val ZH = "zh"
    const val EN = "en"

    private const val PREFS = "tv_native_prefs"
    private const val KEY = "app_language"

    fun storedChoice(context: Context): String {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, SYSTEM) ?: SYSTEM
        return if (raw == ZH || raw == EN) raw else SYSTEM
    }

    fun saveChoice(context: Context, choice: String) {
        val clean = if (choice == ZH || choice == EN) choice else SYSTEM
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, clean).apply()
    }

    fun resolveTag(context: Context): String =
        resolveChoice(storedChoice(context))

    fun resolveChoice(choice: String): String = when (choice) {
        ZH -> ZH
        EN -> EN
        else -> systemTag()
    }

    private fun systemTag(): String {
        val locales = Resources.getSystem().configuration.locales
        val lang = if (locales.isEmpty) Resources.getSystem().configuration.locale.language
        else locales[0].language
        return if (lang.equals("zh", ignoreCase = true)) ZH else EN
    }

    /** Localized brand name shown in notifications and app chrome. */
    fun brand(context: Context): String = "TimelineVoyager"

    /** Translate a Chinese display string for non-Compose callers (service, worker, etc.). */
    fun tr(context: Context, zh: String, en: String? = null): String =
        if (resolveTag(context) == EN) en ?: TvStrings.translateEnglish(zh) else zh
}

/** Runtime display-layer translation. Domain/storage values stay Chinese; only rendered text is translated. */
object TvStrings {
    private val MONTHS = arrayOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    private val NP = "([0-9][0-9,]*)"

    private val patterns: List<Pair<Regex, (MatchResult) -> String>> = listOf(
        // Guided / parameterized composite messages
        Regex("^(.+) 原生版$") to { m -> "${translateEnglish(m.groupValues[1])} Native" },
        Regex("^备份恢复 (.+)$") to { m -> "Restored from backup ${m.groupValues[1]}" },
        Regex("^失败 (.+)$") to { m -> "Failed: ${translateEnglish(m.groupValues[1])}" },
        Regex("^(.+) 等 (\\d+) 项$") to { m -> "${translateEnglish(m.groupValues[1])} (${m.groupValues[2]} total)" },
        Regex("^已导出 (.+) 完整快照$") to { m -> "Exported ${m.groupValues[1]} full snapshot" },
        Regex("^已保存「(.+)」固定采样配置$") to { m -> "Saved fixed profile “${translateEnglish(m.groupValues[1])}”" },
        Regex("^(.+)，正在应用到当前记录$") to { m -> "${translateEnglish(m.groupValues[1])}; applying to current recording" },
        Regex("^已保存 $NP 个位置$") to { m -> "Saved ${m.groupValues[1]} points" },
        Regex("^围栏 (\\d+)$") to { m -> "Fence ${m.groupValues[1]}" },
        Regex("^半径 (\\d+) 米$") to { m -> "Radius ${m.groupValues[1]} m" },
        Regex("^半径 (.+) (m|ft)$") to { m -> "Radius ${m.groupValues[1]} ${m.groupValues[2]}" },
        Regex("^常去地点 · (.+) (m|ft) 聚类$") to { m -> "Frequent places · ${m.groupValues[1]} ${m.groupValues[2]} clusters" },
        Regex("^中心 (.+)$") to { m -> "Center ${m.groupValues[1]}" },
        Regex("^当前缩放等级 (\\d+(?:\\.\\d+)?)，可上下拖动调整缩放$") to { m ->
            "Zoom level ${m.groupValues[1]} — drag vertically to adjust"
        },
        Regex("^正在导入 (\\d+) 个文件…$") to { m -> "Importing ${m.groupValues[1]} files…" },
        Regex("^正在导出 (.+)…$") to { m -> "Exporting ${m.groupValues[1]}…" },
        Regex("^(.+)（与此前失败内容相同，已跳过重试）$") to { m ->
            "${translateEnglish(m.groupValues[1])} (same content as previous failure; retry skipped)"
        },
        Regex("^(.+) 过大，已取消$") to { m -> "${translateEnglish(m.groupValues[1])} is too large; cancelled" },
        Regex("^空备份，将清空当前 $NP 条数据$") to { m ->
            "Empty backup; will clear the current ${m.groupValues[1]} records"
        },
        Regex("^这是合法空备份；当前有 (\\d+) 条数据，请确认后再清空恢复$") to { m ->
            "This is a valid empty backup; there are ${m.groupValues[1]} records now — confirm before clearing and restoring"
        },
        Regex("^文件存在 (\\d+) 条无法解析的记录，不能作为完整快照替换本地数据$") to { m ->
            "File contains ${m.groupValues[1]} unparsable records; cannot replace local data as a full snapshot"
        },
        Regex("^文件是合法的空快照；为防误删，已保留本地 (\\d+) 条旧数据，请手动确认是否清空$") to { m ->
            "File is a valid empty snapshot; kept ${m.groupValues[1]} local records to avoid accidental loss — confirm whether to clear"
        },
        Regex("^增量导入：成功 (\\d+) 个文件，新增 (\\d+) 个点位$") to { m ->
            "Incremental import: ${m.groupValues[1]} files succeeded, ${m.groupValues[2]} points added"
        },
        Regex("^全量导入成功：(\\d+) 条点位（文件完整性校验通过）$") to { m ->
            "Full import succeeded: ${m.groupValues[1]} points (file integrity verified)"
        },
        Regex("^完整备份恢复成功：(\\d+) 条点位，原来源/时间/类型/分段/元数据已保留（恢复前数据库已备份）$") to { m ->
            "Full backup restored: ${m.groupValues[1]} points; original source/time/type/segment/metadata preserved (database backed up first)"
        },
        Regex("^已导出 JSON 完整快照：(\\d+) 条记录（SHA-256 校验通过）$") to { m ->
            "Exported full JSON snapshot: ${m.groupValues[1]} records (SHA-256 verified)"
        },
        Regex("^已导出 (.+)：(\\d+) 条记录（回读校验通过）$") to { m ->
            "Exported ${m.groupValues[1]}: ${m.groupValues[2]} records (read-back verified)"
        },
        Regex("^文件校验失败: (.+): (.+)$") to { m -> "File verification failed: ${m.groupValues[1]}: ${translateEnglish(m.groupValues[2])}" },
        Regex("^(.+?) 个文件校验失败: (.+): (.+)$") to { m -> "${m.groupValues[1]} files failed verification: ${m.groupValues[2]}: ${translateEnglish(m.groupValues[3])}" },
        Regex("^导入文件失败: (.+)$") to { m -> "File import failed: ${m.groupValues[1]}" },
        Regex("^确认 (.+)$") to { m -> "Confirm ${translateEnglish(m.groupValues[1])}" },
        Regex("^部分探索（$NP/$NP 个子区县）$") to { m ->
            "Partially explored (${m.groupValues[1]}/${m.groupValues[2]} county-level units)"
        },
        Regex("^部分探索 $NP · 完全探索 $NP · 直接到访 $NP 个县级单元$") to { m ->
            "Partially explored ${m.groupValues[1]} · Fully explored ${m.groupValues[2]} · Direct visits ${m.groupValues[3]} county-level units"
        },
        Regex("^$NP/$NP (.+) · $NP 点$") to { m ->
            "${m.groupValues[1]}/${m.groupValues[2]} ${translateEnglish(m.groupValues[3])} · ${m.groupValues[4]} points"
        },

        // Sampling zone validation
        Regex("^速度区间最多 (\\d+) 个$") to { m -> "At most ${m.groupValues[1]} speed zones" },
        Regex("^第 (\\d+) 档速度下限必须为不小于 0 的有限数字$") to { m ->
            "Zone ${m.groupValues[1]} minimum speed must be a finite number ≥ 0"
        },
        Regex("^第 (\\d+) 档采样间隔必须在 1–(\\d+) 秒之间$") to { m ->
            "Zone ${m.groupValues[1]} sampling interval must be 1–${m.groupValues[2]} s"
        },
        Regex("^第 (\\d+) 档最小移动距离必须在 0–(\\d+) 米之间$") to { m ->
            "Zone ${m.groupValues[1]} minimum distance must be 0–${m.groupValues[2]} m"
        },
        Regex("^第 (\\d+) 档最大允许误差必须在 1–(\\d+) 米之间$") to { m ->
            "Zone ${m.groupValues[1]} max accuracy must be 1–${m.groupValues[2]} m"
        },
        Regex("^第 (\\d+) 档速度上限必须大于下限$") to { m ->
            "Zone ${m.groupValues[1]} max speed must be greater than min speed"
        },
        Regex("^第 (\\d+) 档与第 (\\d+) 档速度区间重叠$") to { m ->
            "Zones ${m.groupValues[1]} and ${m.groupValues[2]} overlap"
        },
        Regex("^第 (\\d+) 档与第 (\\d+) 档之间存在速度区间缺口$") to { m ->
            "Gap between zones ${m.groupValues[1]} and ${m.groupValues[2]}"
        },
        Regex("^区间 (\\d+)：速度下限必须为数字$") to { m -> "Zone ${m.groupValues[1]}: minimum speed must be a number" },
        Regex("^区间 (\\d+)：速度上限必须为数字$") to { m -> "Zone ${m.groupValues[1]}: maximum speed must be a number" },
        Regex("^区间 (\\d+)：采样间隔必须为整数秒$") to { m -> "Zone ${m.groupValues[1]}: interval must be an integer number of seconds" },
        Regex("^区间 (\\d+)：最小移动距离必须为整数米$") to { m -> "Zone ${m.groupValues[1]}: minimum distance must be an integer number of meters" },
        Regex("^区间 (\\d+)：最大允许误差必须为整数米$") to { m -> "Zone ${m.groupValues[1]}: maximum accuracy must be an integer number of meters" },
        Regex("^区间 (\\d+)$") to { m -> "Zone ${m.groupValues[1]}" },

        // Importers / backup parser diagnostics
        Regex("^GPX XML 结构错误：多余的结束标签 </(.+)>$") to { m ->
            "GPX XML structure error: unexpected closing tag </${m.groupValues[1]}>"
        },
        Regex("^GPX 点位坐标无效（第 (\\d+) 个点）$") to { m -> "Invalid GPX point coordinates (point ${m.groupValues[1]})" },
        Regex("^GPX 点位无效（第 (\\d+) 个点）$") to { m -> "Invalid GPX point (point ${m.groupValues[1]})" },
        Regex("^KML 第 (\\d+) 个点位坐标无效$") to { m -> "Invalid coordinates for KML point ${m.groupValues[1]}" },
        Regex("^KML 第 (\\d+) 个点位字段无效$") to { m -> "Invalid field for KML point ${m.groupValues[1]}" },
        Regex("^(GeoJSON|JSON points|JSON 数组|CSV) 中没有有效点位（跳过 (\\d+) (?:条|行)）$") to { m ->
            val kind = m.groupValues[1].let {
                when (it) {
                    "JSON 数组" -> "JSON array"
                    "JSON points" -> "JSON points"
                    else -> it
                }
            }
            "No valid points in $kind (${m.groupValues[2]} skipped)"
        },
        Regex("^备份第 (\\d+) 个点位不是对象$") to { m -> "Backup point ${m.groupValues[1]} is not an object" },
        Regex("^备份第 (\\d+) 个点位坐标无效$") to { m -> "Backup point ${m.groupValues[1]} has invalid coordinates" },
        Regex("^备份第 (\\d+) 个点位时间无效$") to { m -> "Backup point ${m.groupValues[1]} has an invalid time" },
        Regex("^备份第 (\\d+) 个点位字段无效$") to { m -> "Backup point ${m.groupValues[1]} has an invalid field" },
        Regex("^备份第 (\\d+) 个点位 kind 无效：(.+)$") to { m ->
            "Backup point ${m.groupValues[1]} has invalid kind: ${m.groupValues[2]}"
        },
        Regex("^备份第 (\\d+) 个围栏不是对象$") to { m -> "Backup fence ${m.groupValues[1]} is not an object" },
        Regex("^备份第 (\\d+) 个围栏坐标或半径无效$") to { m -> "Backup fence ${m.groupValues[1]} has invalid coordinates or radius" },
        Regex("^备份第 (\\d+) 个围栏缺少 id$") to { m -> "Backup fence ${m.groupValues[1]} is missing id" },
        Regex("^备份第 (\\d+) 个围栏缺少名称$") to { m -> "Backup fence ${m.groupValues[1]} is missing a name" },
        Regex("^备份记录数不一致：声明 (\\d+)，实际 (\\d+)$") to { m ->
            "Backup record count mismatch: declared ${m.groupValues[1]}, actual ${m.groupValues[2]}"
        },
        Regex("^v(\\d+) 备份缺少 recordCount$") to { m -> "v${m.groupValues[1]} backup is missing recordCount" },
        Regex("^v(\\d+) 备份缺少 checksum$") to { m -> "v${m.groupValues[1]} backup is missing checksum" },
        Regex("^不支持更高版本的备份文件（v(\\d+)）$") to { m -> "Unsupported newer backup version (v${m.groupValues[1]})" },
        Regex("^备份 scope 无效：(.+)$") to { m -> "Invalid backup scope: ${m.groupValues[1]}" },
        Regex("^不支持的备份格式：(.+)$") to { m -> "Unsupported backup format: ${m.groupValues[1]}" },

        // Generic counts / units
        Regex("^$NP 条点位$") to { m -> "${m.groupValues[1]} points" },
        Regex("^$NP 条记录$") to { m -> "${m.groupValues[1]} records" },
        Regex("^$NP 条$") to { m -> "${m.groupValues[1]} records" },
        Regex("^$NP 个位置$") to { m -> "${m.groupValues[1]} points" },
        Regex("^$NP 个点位$") to { m -> "${m.groupValues[1]} points" },
        Regex("^$NP 点$") to { m -> "${m.groupValues[1]} points" },
        Regex("^$NP 张照片$") to { m -> "${m.groupValues[1]} photos" },
        Regex("^$NP 次$") to { m -> "${m.groupValues[1]} visits" },
        Regex("^$NP 天$") to { m -> "${m.groupValues[1]} days" },
        Regex("^$NP 个速度区间$") to { m -> "${m.groupValues[1]} speed zones" },
        Regex("^$NP 个文件校验失败$") to { m -> "${m.groupValues[1]} files failed verification" },
        Regex("^$NP 个文件为空$") to { m -> "${m.groupValues[1]} files empty" },
        Regex("^$NP 个文件失败$") to { m -> "${m.groupValues[1]} files failed" },
        Regex("^$NP 个文件未变化或已失败$") to { m -> "${m.groupValues[1]} files unchanged or previously failed" },
        Regex("^已有 $NP 个文件未变化或已失败$") to { m -> "${m.groupValues[1]} files unchanged or previously failed" },
        Regex("^$NP 个文件$") to { m -> "${m.groupValues[1]} files" },
        Regex("^$NP 条重复已跳过$") to { m -> "${m.groupValues[1]} duplicates skipped" },
        Regex("^新增 $NP 条$") to { m -> "${m.groupValues[1]} new" },
        Regex("^新增 $NP 个点$") to { m -> "${m.groupValues[1]} points added" },
        Regex("^成功 (\\d+) 个文件$") to { m -> "${m.groupValues[1]} files succeeded" },
        Regex("^跳过重复 $NP 条$") to { m -> "${m.groupValues[1]} duplicates skipped" },
        Regex("^跳过无法解析记录 $NP 条$") to { m -> "${m.groupValues[1]} unparsable records skipped" },
        Regex("^待备份 $NP 条$") to { m -> "${m.groupValues[1]} pending" },
        Regex("^全部 $NP 条$") to { m -> "All ${m.groupValues[1]} records" },
        Regex("^$NP 条记录$") to { m -> "${m.groupValues[1]} records" },
        Regex("^$NP 米$") to { m -> "${m.groupValues[1]} m" },
        Regex("^$NP 秒$") to { m -> "${m.groupValues[1]} s" },
        Regex("^(\\d+)秒$") to { m -> "${m.groupValues[1]} s" },
        Regex("^(\\d+)米$") to { m -> "${m.groupValues[1]} m" },
        Regex("^$NP 分钟$") to { m -> "${m.groupValues[1]} min" },
        Regex("^(\\d+(?:\\.\\d+)?) km/h 以上$") to { m -> "${m.groupValues[1]} km/h and above" },
        Regex("^间隔≤(.+)分$") to { m -> "Max gap ≤ ${m.groupValues[1]} min" },
        Regex("^距离≤(.+)km$") to { m -> "Distance ≤ ${m.groupValues[1]} km" },
        Regex("^速度≤(.+)km/h$") to { m -> "Speed ≤ ${m.groupValues[1]} km/h" },
        Regex("^每(周[一二三四五六日]) (.+?)（(.+)）$") to { m -> "Every ${translateEnglish(m.groupValues[1])} ${m.groupValues[2]} (${translateEnglish(m.groupValues[3])})" },
        Regex("^每(周[一二三四五六日]) (.+)$") to { m -> "Every ${translateEnglish(m.groupValues[1])} ${translateEnglish(m.groupValues[2])}" },
        Regex("^每天 (.+?)（(.+)）$") to { m -> "Daily ${m.groupValues[1]} (${translateEnglish(m.groupValues[2])})" },
        Regex("^每天 (.+)$") to { m -> "Daily ${translateEnglish(m.groupValues[1])}" },
        Regex("^每月 (\\d+) 日 (.+?)（(.+)）$") to { m -> "Day ${m.groupValues[1]} monthly ${m.groupValues[2]} (${translateEnglish(m.groupValues[3])})" },
        Regex("^每月 (\\d+) 日 (.+)$") to { m -> "Day ${m.groupValues[1]} monthly ${translateEnglish(m.groupValues[2])}" },
        Regex("^(周[一二三四五六日]) (.+)$") to { m -> "${translateEnglish(m.groupValues[1])} ${m.groupValues[2]}" },
        Regex("^自动(导入|备份)未开启$") to { m -> "Auto ${translateEnglish(m.groupValues[1])} is off" },
        Regex("^下次(导入|备份)：(.+)$") to { m -> "Next ${translateEnglish(m.groupValues[1])}: ${m.groupValues[2]}" },
        Regex("^$NP 至 $NP$") to { m -> "${m.groupValues[1]} to ${m.groupValues[2]}" },
        Regex("^(.+) 至 (.+)$") to { m -> "${m.groupValues[1]} to ${m.groupValues[2]}" },

        // Date / time labels used by TimeFilter
        Regex("^(\\d{4})年(\\d{1,2})月(\\d{1,2})日$") to { m ->
            val mo = m.groupValues[2].toInt().coerceIn(1, 12)
            "${MONTHS[mo - 1]} ${m.groupValues[3].toInt()}, ${m.groupValues[1]}"
        },
        Regex("^(\\d{1,2})月(\\d{1,2})日$") to { m ->
            val mo = m.groupValues[1].toInt().coerceIn(1, 12)
            "${MONTHS[mo - 1]} ${m.groupValues[2].toInt()}"
        },
        Regex("^(\\d{4})年(\\d{1,2})月$") to { m ->
            val mo = m.groupValues[2].toInt().coerceIn(1, 12)
            "${MONTHS[mo - 1]} ${m.groupValues[1]}"
        },
        Regex("^(\\d{4})年$") to { m -> m.groupValues[1] },
        Regex("^已导出配置数据：应用设置与 (\\d+) 个地理围栏（回读校验通过）$") to { m ->
            "Exported config data: app settings and ${m.groupValues[1]} geofences (read-back verified)"
        },
        Regex("^已选择云端目录：(.+)$") to { m -> "Cloud folder selected: ${m.groupValues[1]}" },
        Regex("^当前目录：(.+)$") to { m -> "Current folder: ${m.groupValues[1]}" },
        Regex("^读取云端目录失败：(.+)$") to { m -> "Failed to read cloud folder: ${translateEnglish(m.groupValues[1])}" },
        Regex("^WebDAV 连接失败：(.+)$") to { m -> "WebDAV connection failed: ${translateEnglish(m.groupValues[1])}" },
        Regex("^配置数据导出失败：(.+)$") to { m -> "Config export failed: ${translateEnglish(m.groupValues[1])}" },
        Regex("^WebDAV 导入失败：(.+)$") to { m -> "WebDAV import failed: ${translateEnglish(m.groupValues[1])}" },
        Regex("^WebDAV 导出失败：(.+)$") to { m -> "WebDAV export failed: ${translateEnglish(m.groupValues[1])}" },
        Regex("^创建云端目录失败（HTTP (\\d+)）$") to { m -> "Failed to create cloud folder (HTTP ${m.groupValues[1]})" },
        Regex("^创建云端文件失败（HTTP (\\d+)）$") to { m -> "Failed to create cloud file (HTTP ${m.groupValues[1]})" },
        Regex("^上传云端文件失败（HTTP (\\d+)）$") to { m -> "Failed to upload cloud file (HTTP ${m.groupValues[1]})" },
        Regex("^读取云端文件失败（HTTP (\\d+)）$") to { m -> "Failed to read cloud file (HTTP ${m.groupValues[1]})" },
        Regex("^访问云端目录失败（HTTP (\\d+)）$") to { m -> "Failed to access cloud folder (HTTP ${m.groupValues[1]})" },
        Regex("^无法连接 WebDAV 服务器：(.+)$") to { m -> "Cannot reach WebDAV server: ${translateEnglish(m.groupValues[1])}" },
        Regex("^(访问云端目录|上传云端文件|读取云端文件|执行 WebDAV 操作)失败（HTTP (\\d+)）(.*)$") to { m ->
            val action = when (m.groupValues[1]) {
                "访问云端目录" -> "Access cloud folder"
                "上传云端文件" -> "Upload cloud file"
                "读取云端文件" -> "Read cloud file"
                else -> "Perform WebDAV operation"
            }
            action + " failed (HTTP " + m.groupValues[2] + ")" + m.groupValues[3]
        },
        Regex("^(\\d{4}) 年$") to { m -> m.groupValues[1] },
        Regex("^已导出到所选文件夹：(.+)$") to { m -> "Exported to selected folder: ${translateEnglish(m.groupValues[1])}" },
        Regex("^位置数据导出失败：(.+)$") to { m -> "Location data export failed: ${translateEnglish(m.groupValues[1])}" },
        Regex("^位置数据已导出（(.+)），但配置数据导出失败：(.+)$") to { m ->
            "Location data exported (${m.groupValues[1]}), but config data export failed: ${translateEnglish(m.groupValues[2])}"
        },
        Regex("^导出失败：(.+)$") to { m -> "Export failed: ${translateEnglish(m.groupValues[1])}" },
        Regex("^后台自动备份：(.+)$") to { m -> "Background auto-backup: ${translateEnglish(m.groupValues[1])}" },
        Regex("^后台自动备份完成：(\\d+) 条$") to { m -> "Background auto-backup complete: ${m.groupValues[1]} points" },
        Regex("^后台自动备份未完成：(.+)$") to { m -> "Background auto-backup incomplete: ${translateEnglish(m.groupValues[1])}" },
        Regex("^(\\d{1,2})月$") to { m ->
            val mo = m.groupValues[1].toInt().coerceIn(1, 12)
            MONTHS[mo - 1]
        }
    )

    /** Translate a Chinese display string to English; unknown strings fall back safely to the original. */
    fun translateEnglish(text: String): String {
        if (text.isEmpty()) return text
        EN_EXACT[text]?.let { return it }

        for ((regex, build) in patterns) {
            val match = regex.matchEntire(text)
            if (match != null) return build(match)
        }

        // Preserve line structure in previews and stacked messages.
        if ('\n' in text) {
            val parts = text.split('\n')
            val translated = parts.map { translateEnglish(it) }
            if (translated != parts) return translated.joinToString("\n")
        }

        // Full-width parentheses (including nested ones): translate outside and inside separately.
        val open = text.indexOf('（')
        if (open >= 0) {
            var depth = 0
            var close = -1
            for (i in open until text.length) {
                when (text[i]) {
                    '（' -> depth++
                    '）' -> {
                        depth--
                        if (depth == 0) { close = i; break }
                    }
                }
            }
            if (close > open) {
                val before = translateEnglish(text.substring(0, open))
                val inner = translateEnglish(text.substring(open + 1, close))
                val after = translateEnglish(text.substring(close + 1))
                val out = "$before ($inner)$after"
                if (out != text) return out
            }
        }

        // Translate compound strings split by common separators.
        val separators = listOf(
            " · " to " · ",
            "；" to "; ",
            "，" to ", ",
            "：" to ": ",
            "、" to ", "
        )
        for ((sep, outSep) in separators) {
            if (sep in text) {
                val parts = text.split(sep).map { it.trim() }
                val translated = parts.map { translateEnglish(it) }
                if (translated != parts) return translated.joinToString(outSep)
            }
        }
        return text
    }
}
