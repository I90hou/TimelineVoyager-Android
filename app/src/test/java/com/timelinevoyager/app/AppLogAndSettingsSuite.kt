// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.timelinevoyager.app.domain.SamplingMode
import com.timelinevoyager.app.data.SettingsStore
import com.timelinevoyager.app.diagnostics.AppLog
import com.timelinevoyager.app.domain.SamplingZones
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** 阶段三补测（A-11）：诊断日志（写入/读取/7 天清理/清除）与设置迁移清理/容错。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppLogAndSettingsSuite {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("tv_native_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        File(context.filesDir, "logs").deleteRecursively()
    }

    private fun initLog() {
        AppLog.init(context)
        // 等待 init 的后台线程写完启动日志，避免与 clearAll/summary 计数竞争
        assertTrue(waitUntil { AppLog.readPreview(context).contains("启动 app=") })
    }

    private fun waitUntil(timeoutMs: Long = 3000L, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (cond()) return true
            Thread.sleep(20)
        }
        return cond()
    }

    // ---------------- AppLog ----------------

    @Test fun appLogWritesReadsRetainsAndClears() {
        initLog()
        AppLog.i("QATest", "marker-info-1")
        AppLog.w("QATest", "marker-warn-2")
        AppLog.e("QATest", "marker-error-3", IllegalStateException("boom"))
        assertTrue("日志应包含刚写入内容", waitUntil { AppLog.readPreview(context).contains("marker-error-3") })
        val preview = AppLog.readPreview(context)
        assertTrue(preview.contains("[INFO] [QATest]"))
        assertTrue(preview.contains("[WARN] [QATest]"))
        assertTrue(preview.contains("marker-info-1"))
        assertTrue(preview.contains("boom"))

        val summary = AppLog.summary(context)
        assertTrue(summary.fileCount >= 1)
        assertTrue(summary.bytes > 0)
        assertTrue(summary.latestTimestamp != null && summary.latestTimestamp!! > 0)
        assertTrue(AppLog.exportFileName().startsWith("TimelineVoyager-logs-"))
        assertTrue(AppLog.exportFileName().endsWith(".txt"))

        // 超过 7 天的旧日志在 summary/readPreview 时被清理
        val old = File(context.filesDir, "logs/tv-2020-01-01.log").apply {
            parentFile?.mkdirs()
            writeText("old")
            setLastModified(System.currentTimeMillis() - 10L * 24 * 3600 * 1000)
        }
        // 无关文件不受影响
        val keep = File(context.filesDir, "logs/keep.txt").apply { writeText("keep") }
        AppLog.summary(context)
        assertFalse("过期日志应清理", old.exists())
        assertTrue("非 tv 日志文件不应被清理", keep.exists())

        // 清除全部 tv 日志
        AppLog.clearAll(context)
        assertEquals(0, AppLog.summary(context).fileCount)
        assertEquals("暂无诊断日志", AppLog.readPreview(context))
        assertTrue(keep.exists())
        keep.delete()

        // 清除后仍可继续写入
        AppLog.i("QATest", "after-clear")
        assertTrue(waitUntil { AppLog.readPreview(context).contains("after-clear") })
    }

    @Test fun appLogPreviewRespectsMaxChars() {
        initLog()
        val filler = "x".repeat(20)
        repeat(10) { AppLog.i("QATest", "chunk-$it-$filler") }
        assertTrue(waitUntil { AppLog.readPreview(context).contains("chunk-9") })
        val preview = AppLog.readPreview(context, maxChars = 300)
        assertTrue("预览长度应受 maxChars 限制（前后格式行略增）: ${preview.length}", preview.length <= 400)
        assertTrue(preview.contains("chunk-9"))
    }

    @Test fun appLogCoordinateRedactionRoundsToTwoDecimals() {
        val redacted = AppLog.redactCoordinate(29.4640508, 106.4796341)
        assertEquals("lat≈29.46 lng≈106.48", redacted)
        assertFalse("脱敏结果不得包含原始精确坐标", redacted.contains("29.4640508"))
        assertFalse(redacted.contains("106.4796341"))
        assertEquals("lat≈-33.87 lng≈151.21", AppLog.redactCoordinate(-33.8688, 151.2093))
        assertEquals("lat≈-0.00 lng≈0.00", AppLog.redactCoordinate(-0.001, 0.001))
        assertEquals("lat≈? lng≈?", AppLog.redactCoordinate(Double.NaN, 106.5))
        assertEquals("lat≈? lng≈?", AppLog.redactCoordinate(29.5, Double.POSITIVE_INFINITY))
        // 日志文本中不应再出现精确经纬度键值格式（由 logFixResult 使用 redactCoordinate 输出）
        val logLine = "Saved point time=1 ${AppLog.redactCoordinate(29.4640508, 106.4796341)} acc=8.0"
        assertFalse(Regex("""lat=29\.4640508|lng=106\.4796341""").containsMatchIn(logLine))
    }

    // ---------------- SettingsStore ----------------

    private fun prefs() = context.getSharedPreferences("tv_native_prefs", Context.MODE_PRIVATE)

    @Test fun settingsStorePurgesRemovedWebDavAndLegacyKeysButKeepsOthers() {
        prefs().edit()
            .putString("last_sync_at", "x")
            .putString("webdav_url", "https://example.invalid")
            .putString("webdav_user", "u")
            .putString("dav_sync_token", "t")
            .putString("dav_upload_state", "s")
            .putString("local_import_uri", "content://old")
            .putString("local_import_name", "old.gpx")
            .putString("local_export_uri", "content://old")
            .putString("local_export_name", "old.json")
            .putString("local_import_folder_uri", "content://folder")
            .putString("gps_profile_id", "precise")
            .putString("app_language", "zh")
            .apply()

        SettingsStore(context) // init → purgeRemovedKeys

        val all = prefs().all
        for (k in listOf(
            "last_sync_at", "webdav_url", "webdav_user", "dav_sync_token", "dav_upload_state",
            "local_import_uri", "local_import_name", "local_export_uri", "local_export_name"
        )) {
            assertFalse("旧键应被清理: $k", all.containsKey(k))
        }
        assertEquals("content://folder", all["local_import_folder_uri"])
        assertEquals("precise", all["gps_profile_id"])
        assertEquals("zh", all["app_language"])
    }

    @Test fun settingsStoreDefaultsValidationAndPersistence() {
        val s = SettingsStore(context)
        assertEquals("system", s.appLanguage)
        assertEquals("metric", s.unitSystem)
        assertEquals("balanced", s.gpsProfileId)
        assertEquals(10, s.gpsIntervalSeconds)
        assertEquals(10, s.gpsMinDistanceMeters)
        assertEquals(100, s.gpsMaxAccuracyMeters)
        assertEquals("dynamic", s.gpsSamplingMode)
        assertFalse(s.gpsHighAccuracyMode)
        assertEquals("h3", s.heatLastMode)
        assertEquals("off", s.localImportFreq)
        assertEquals("08:30", s.localImportTime)
        assertEquals(1, s.localImportMonthDay)
        assertFalse(s.workSchedulerReady)

        // 非法值回退/夹取
        prefs().edit()
            .putString("app_language", "fr")
            .putString("unit_system", "weird")
            .putString("gps_profile_id", "turbo")
            .putString("gps_sampling_mode", "weird")
            .putInt("gps_interval_seconds", 1)
            .putInt("gps_min_distance_meters", -20)
            .putInt("gps_max_accuracy_meters", 99999)
            .putString("gps_zones_json", "{broken")
            .apply()
        val bad = SettingsStore(context)
        assertEquals("system", bad.appLanguage)
        assertEquals("metric", bad.unitSystem)
        assertEquals("balanced", bad.gpsProfileId)
        assertEquals("dynamic", bad.gpsSamplingMode)
        assertEquals(5, bad.gpsIntervalSeconds)
        assertEquals(0, bad.gpsMinDistanceMeters)
        assertEquals(1000, bad.gpsMaxAccuracyMeters)
        assertEquals(SamplingZones.defaults(), bad.gpsZonesJson.let { SamplingZones.fromStored(it) })

        // 高精度与模式映射
        bad.gpsHighAccuracyMode = true
        val cfg = bad.gpsSamplingConfig()
        assertTrue(cfg.highAccuracyMode)
        assertEquals(SamplingMode.DYNAMIC, cfg.mode)
        assertFalse(cfg.fixedPreferGpsProvider)
        bad.gpsSamplingMode = "fixed"
        bad.gpsProfileId = "precise"
        bad.gpsIntervalSeconds = 15
        bad.gpsMinDistanceMeters = 3
        bad.gpsMaxAccuracyMeters = 50
        val fixed = bad.gpsSamplingConfig()
        assertEquals(SamplingMode.FIXED, fixed.mode)
        assertTrue("precise 固定档位优先 GPS", fixed.fixedPreferGpsProvider)
        assertEquals(15, fixed.fixedIntervalSeconds)
        assertEquals(3, fixed.fixedMinDistanceMeters)
        assertEquals(50, fixed.fixedMaxAccuracyMeters)

        // 样式解析
        bad.mapStyleKey = "dark"
        assertEquals("asset://styles/dark/style.json", bad.resolveMapStyleUrl(false))
        bad.mapStyleKey = "bright"
        assertEquals("asset://styles/bright/style.json", bad.resolveMapStyleUrl(true))
        bad.mapStyleKey = "system"
        assertEquals("asset://styles/dark/style.json", bad.resolveMapStyleUrl(true))
        assertEquals("asset://styles/bright/style.json", bad.resolveMapStyleUrl(false))

        // 持久化
        bad.workSchedulerReady = true
        assertEquals(true, SettingsStore(context).workSchedulerReady)
        assertNotEquals("zh", bad.appLanguage)
    }

    @Test fun settingsStoreGpsIntervalsClampAndLanguageAcceptsSupportedValues() {
        val s = SettingsStore(context)
        s.gpsIntervalSeconds = 3000
        assertEquals(300, s.gpsIntervalSeconds)
        s.gpsMinDistanceMeters = 9999
        assertEquals(500, s.gpsMinDistanceMeters)
        s.gpsMaxAccuracyMeters = 1
        assertEquals(10, s.gpsMaxAccuracyMeters)
        s.appLanguage = "en"
        assertEquals("en", s.appLanguage)
        s.appLanguage = "zh"
        assertEquals("zh", s.appLanguage)
        s.appLanguage = "other"
        assertEquals("system", s.appLanguage)
        s.unitSystem = "imperial"
        assertEquals("imperial", s.unitSystem)
        assertEquals("imperial", SettingsStore(context).unitSystem)
        s.localImportMonthDay = 0
        assertEquals(1, s.localImportMonthDay)
        s.localImportMonthDay = 99
        assertEquals(28, s.localImportMonthDay)
    }

    @Test fun todayLogFileNameUsesLocalDatePrefix() {
        initLog()
        AppLog.i("QATest", "today-marker")
        val today = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd", java.util.Locale.US))
        val expected = File(context.filesDir, "logs/tv-$today.log")
        assertTrue("应写入当天 tv-日期.log（期望 $today）", waitUntil { expected.exists() && expected.readText().contains("today-marker") })
    }
}
