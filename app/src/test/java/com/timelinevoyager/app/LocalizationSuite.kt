// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.timelinevoyager.app.data.SettingsStore
import com.timelinevoyager.app.i18n.TimelineVoyagerLocale
import com.timelinevoyager.app.i18n.TvStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LocalizationSuite {
    private val cjk = Regex("[\\u4e00-\\u9fff]")

    @Test fun staticUiAndDomainLabelsTranslate() {
        assertEquals("Settings", TvStrings.translateEnglish("设置"))
        assertEquals("Import & Export", TvStrings.translateEnglish("导入导出"))
        assertEquals("Follow system", TvStrings.translateEnglish("跟随系统"))
        assertEquals("Today", TvStrings.translateEnglish("今日"))
        assertEquals("All years", TvStrings.translateEnglish("全部年份"))
        assertEquals("Dec 29", TvStrings.translateEnglish("12月29日"))
        assertEquals("Dec 2026", TvStrings.translateEnglish("2026年12月"))
        assertEquals("Today", TvStrings.translateEnglish("今日"))
        assertEquals("High-speed rail / flights", TvStrings.translateEnglish("高铁飞机"))
        assertEquals("Stationary", TvStrings.translateEnglish("静止"))
    }

    @Test fun dynamicMessagesHaveNoResidualChinese() {
        val samples = listOf(
            "12月",
            "2026年",
            "2026年12月29日",
            "当前缩放等级 10，可上下拖动调整缩放",
            "当前缩放等级 10.5，可上下拖动调整缩放",
            "半径 240 米 · 区内暂停记录",
            "已保存 1,234 个位置",
            "已添加围栏：Home",
            "1,234 条 · 兼容常见 GPS 软件",
            "全部 1,234 条 · 表格工具可直接打开",
            "待备份 12 条 · 仅导出上次 JSON 备份后新增的点位",
            "全部 12 条 · 含类型、分段与元数据，可用于完整恢复",
            "3/16 地级市/区县 · 1,234 点",
            "部分探索 2 · 完全探索 1 · 直接到访 3 个县级单元",
            "导入完成：新增 12 条，跳过重复 3 条，1 个文件校验失败，2 个文件为空",
            "没有新增数据（3 条重复已跳过）",
            "导入完成：新增 12 条，跳过重复 3 条，跳过无法解析记录 4 条（部分导入）",
            "已导出 JSON 完整快照：1,234 条记录，回读校验通过（TimelinevoyagerBackup/TimelineVoyager-backup-20261231-120000-000.json）",
            "已导出 GeoJSON：1,234 条记录（回读校验通过）",
            "完整备份恢复成功：1,234 条点位，原来源/时间/类型/分段/元数据已保留（恢复前数据库已备份）",
            "已恢复空备份并清空本地数据（恢复前数据库已备份）",
            "空备份，将清空当前 1,234 条数据",
            "本地导入失败：尚未选择导入文件夹",
            "GPS 记录已停止 · 已保存 12 个位置",
            "已保存「平衡」固定采样配置，正在应用到当前记录",
            "已保存动态采样配置（4 个速度区间）",
            "静止 · 60秒",
            "高精度 · 5秒",
            "区间 1 · 兜底（不设上限）",
            "区间 1：速度下限必须为数字",
            "第 2 档速度上限必须大于下限",
            "第 1 档与第 2 档之间存在速度区间缺口",
            "每天 08:30",
            "每周一 09:00",
            "下次导入：2026-12-31 08:30",
            "导入计划：每天 08:30（全量）",
            "备份计划：关闭（仍可手动备份）（JSON（仅新增））",
            "计划时间：2026-12-31 08:00:00",
            "执行结果：成功 · 已导出 JSON 完整快照：1 条记录，回读校验通过（TimelinevoyagerBackup/x.json）",
            "导出时间：2026-12-31T08:00:00Z\n记录数：12 条\n类型：track 12\n时间范围：2026-01-01 08:00 ~ 2026-12-31 08:00\n原始备份版本：v3 · full\n完整性：SHA-256 摘要校验通过\n恢复将整体替换本地数据（保留来源、时间、类型、分段与元数据），并在替换前自动备份当前数据库。",
            "校验失败：文件解析失败\n本地数据未修改。",
            "GPX XML 不完整或格式错误：unexpected end",
            "备份记录数不一致：声明 12，实际 10",
            "文件存在 2 条无法解析的记录，不能作为完整快照替换本地数据",
            "文件是合法的空快照；为防误删，已保留本地 12 条旧数据，请手动确认是否清空",
            "增量导入：成功 2 个文件，新增 12 个点位；已有 3 个文件未变化或已失败",
            "无法可靠确定最新文件（缺少有效时间戳），请在“导入位置文件”中手动选择",
            "1 个文件校验失败: bad.gpx: 文件解析失败",
            "My fence · 仅显示",
            "点此调整中心 · 29.50000, 106.50000",
            "常去地点 · 500 米聚类",
            "1 次",
            "1 点 · 45 天",
            "2026 年",
            "亚洲 · 中国及东亚",
            "周六 08:30",
            "GPL-3.0 开源 · 原生分支 · 0.18",
            "TimelineVoyager 原生版",
            "确认 车辆",
            "备份恢复 2026-12-31T12:00:00Z",
            "增量导入未完成：1 个文件失败；失败 fileA：文件解析失败；fileB（与此前失败内容相同，已跳过重试）；fileC：文件解析失败 等 4 项",
            "增量导入：成功 2 个文件，新增 12 个点位；失败 fileA：无法读取文件",
            "（缺少文件名）",
            "3/16 区 · 1,234 点",
            "3/16 县/市 · 1,234 点",
            "3/16 区县 · 1,234 点"
        )
        for (s in samples) {
            val en = TvStrings.translateEnglish(s)
            assertFalse("Unexpected Chinese in: $s -> $en", cjk.containsMatchIn(en))
        }
    }

    @Test fun languagePreferenceDefaultsToSystemAndPersists() {
        val context: Context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("tv_native_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val settings = SettingsStore(context)
        assertEquals(TimelineVoyagerLocale.SYSTEM, settings.appLanguage)
        settings.appLanguage = TimelineVoyagerLocale.EN
        assertEquals(TimelineVoyagerLocale.EN, SettingsStore(context).appLanguage)
        assertEquals(TimelineVoyagerLocale.EN, TimelineVoyagerLocale.resolveTag(context))
        assertEquals("TimelineVoyager", TimelineVoyagerLocale.brand(context))
        settings.appLanguage = TimelineVoyagerLocale.ZH
        assertEquals(TimelineVoyagerLocale.ZH, TimelineVoyagerLocale.resolveTag(context))
        assertEquals("TimelineVoyager", TimelineVoyagerLocale.brand(context))
        settings.appLanguage = TimelineVoyagerLocale.SYSTEM
        assertEquals(TimelineVoyagerLocale.SYSTEM, SettingsStore(context).appLanguage)
        assertTrue(TimelineVoyagerLocale.resolveTag(context) == TimelineVoyagerLocale.ZH || TimelineVoyagerLocale.resolveTag(context) == TimelineVoyagerLocale.EN)
    }
}
