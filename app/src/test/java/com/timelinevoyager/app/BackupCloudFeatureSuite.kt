// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.timelinevoyager.app.data.ConfigBackup
import com.timelinevoyager.app.data.GeofenceZone
import com.timelinevoyager.app.data.PointRepository
import com.timelinevoyager.app.data.SettingsStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackupCloudFeatureSuite {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("tv_native.db")
        context.getSharedPreferences("tv_native_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun configBackupExcludesCredentialsAndLocationData() {
        val settings = SettingsStore(context)
        settings.appLanguage = "en"
        settings.unitSystem = "imperial"
        settings.webDavUrl = "http://dav.example.test/private"
        settings.webDavUsername = "alice"
        settings.webDavPassword = "s3cret-pass"
        settings.webDavExportFolderPath = "/TimelineVoyager/export"
        val fence = GeofenceZone("g1", "公司", 29.5, 106.5, 200, true, true, 1_700_000_000_000L)
        val json = ConfigBackup.build(settings, listOf(fence))
        val text = json.toString()
        assertTrue(ConfigBackup.verify(json))
        assertEquals(ConfigBackup.FORMAT, json.getString("format"))
        assertEquals(1, ConfigBackup.geofenceCount(json))
        assertEquals("en", json.getJSONObject("app").getString("language"))
        assertEquals("imperial", json.getJSONObject("app").getString("unitSystem"))
        assertFalse("配置导出不应包含 WebDAV 密码", text.contains("s3cret-pass"))
        assertFalse("配置导出不应包含 WebDAV 用户名", text.contains("alice"))
        assertFalse("配置导出不应包含 WebDAV 地址", text.contains("dav.example.test"))
        assertFalse("配置导出不应包含云端目录", text.contains("/TimelineVoyager/export"))
        assertFalse("配置导出不应包含位置记录", json.has("points"))
        // 不含位置点：只保留围栏经纬度所属的 geofences 数组，不出现任何顶层 points 字段
        assertEquals(setOf("format", "version", "exportedAt", "app", "tracking", "lineRules", "geofences"), json.keys().asSequence().toSet())
    }

    @Test fun configExportWritesIndependentJsonAndPassesReadbackVerification() {
        val repo = PointRepository(context)
        val out = ByteArrayOutputStream()
        val uri = Uri.parse("content://test/timetrek-config.json")
        val shadow = shadowOf(context.contentResolver)
        shadow.registerOutputStream(uri, out)
        shadow.registerInputStream(uri, object : InputStream() {
            private var delegate: ByteArrayInputStream? = null
            private fun ensure(): ByteArrayInputStream {
                return delegate ?: ByteArrayInputStream(out.toByteArray()).also { delegate = it }
            }
            override fun read(): Int = ensure().read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = ensure().read(b, off, len)
        })
        val res = LocalAutoSync.exportConfigToUri(context, repo, uri)
        assertTrue(res.message, res.ok)
        assertTrue(res.message.contains("已导出配置数据"))
        val parsed = JSONObject(out.toString("UTF-8"))
        assertTrue(ConfigBackup.verify(parsed))
    }

    @Test fun webDavScheduleRequiresServerAndCloudFolder() {
        val settings = SettingsStore(context)
        settings.localExportBackend = "webdav"
        settings.localExportFreq = "daily"
        settings.localExportTime = "03:30"
        assertFalse(WorkScheduler.hasTarget(settings, WorkScheduler.DIRECTION_EXPORT))
        assertEquals(0L, WorkScheduler.nextTrigger(settings, WorkScheduler.DIRECTION_EXPORT, 1_767_000_000_000L))

        settings.webDavUrl = "https://dav.example.test/"
        assertFalse("缺少云端目录时不应视为可执行", WorkScheduler.hasTarget(settings, WorkScheduler.DIRECTION_EXPORT))

        settings.webDavExportFolderPath = "/TimelineVoyager/export"
        assertTrue(WorkScheduler.hasTarget(settings, WorkScheduler.DIRECTION_EXPORT))
        assertTrue(WorkScheduler.nextTrigger(settings, WorkScheduler.DIRECTION_EXPORT, 1_767_000_000_000L) > 1_767_000_000_000L)
        assertEquals("WebDAV 云端", WorkScheduler.backendLabel(settings, WorkScheduler.DIRECTION_EXPORT))

        settings.localExportBackend = "local"
        assertEquals("本地文件夹", WorkScheduler.backendLabel(settings, WorkScheduler.DIRECTION_EXPORT))
        assertFalse(WorkScheduler.hasTarget(settings, WorkScheduler.DIRECTION_EXPORT))

        settings.localImportBackend = "webdav"
        settings.webDavImportFolderPath = "/TimelineVoyager/import"
        assertTrue(WorkScheduler.hasTarget(settings, WorkScheduler.DIRECTION_IMPORT))
    }
}
