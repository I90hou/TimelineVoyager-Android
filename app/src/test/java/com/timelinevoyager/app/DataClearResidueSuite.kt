// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.timelinevoyager.app.data.GeofenceZone
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.PointRepository
import com.timelinevoyager.app.data.TrackPoint
import com.timelinevoyager.app.diagnostics.AppLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * 回归 A-01：“清除本机数据”必须同时清理数据库之外仍含位置信息的应用私有残留
 * （首屏快照、被拒定位日志、数据库备份、诊断日志），且不删除无关文件。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DataClearResidueSuite {
    private lateinit var context: Context
    private lateinit var repo: PointRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("tv_native.db")
        context.getSharedPreferences("tv_native_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.filesDir.listFiles()
            ?.filter { it.name == "gps_tracker" || it.name == "db_backups" || it.name == "logs" || it.name == "startup_scene_v1.bin" }
            ?.forEach { it.deleteRecursively() }
        repo = PointRepository(context)
    }

    @After
    fun tearDown() {
        context.deleteDatabase("tv_native.db")
    }

    private fun write(name: String, text: String = "x"): File =
        File(context.filesDir, name).apply {
            parentFile?.mkdirs()
            writeText(text)
        }

    @Test fun clearAllRemovesLocationBearingResidueAndKeepsUnrelatedFiles() {
        // 准备数据库数据
        repo.merge(
            listOf(TrackPoint(29.5, 106.5, 1_700_000_000_000L, null, 5.0, 300.0, 1.5, KIND_TRACK, "seg1", null)),
            label = "测试数据"
        )
        repo.db.upsertGeofence(GeofenceZone("g1", "家", 29.5, 106.5, 150))
        assertEquals(1, repo.countAll())
        assertEquals(1, repo.db.geofences().size)
        assertTrue(repo.datasetUpdatedAt() > 0L)

        // 准备各类遗留文件
        val scene = write("startup_scene_v1.bin", "{\"coordinates\":[106.5,29.5]}")
        val sceneTmp = write("startup_scene_v1.bin.tmp", "partial")
        val rejected = write("gps_tracker/rejected_fixes.jsonl", "{\"lat\":29.5,\"lng\":106.5}")
        val rejectedRot = write("gps_tracker/rejected_fixes.1.jsonl", "{\"lat\":29.5,\"lng\":106.5}")
        val dbBackup = write("db_backups/tv_native.db-pre-v7.db", "db-copy")
        val dbBackupSha = write("db_backups/tv_native.db-pre-v7.db.sha256", "abc")
        val logDay = write("logs/tv-2026-12-31.log", "Saved point lat=29.5 lng=106.5")
        val unrelatedInFiles = write("keep-me.txt", "用户无关文件")
        val unrelatedInLogs = write("logs/other.txt", "非 tv 日志文件")
        val external = File(context.cacheDir, "saf-export-placeholder.txt").apply { writeText("用户已导出文件") }

        repo.clearAll()

        assertEquals(0, repo.countAll())
        assertTrue(repo.db.geofences().isEmpty())
        assertEquals(0L, repo.datasetUpdatedAt())
        for (f in listOf(scene, sceneTmp, rejected, rejectedRot, dbBackup, dbBackupSha, logDay)) {
            assertFalse("应删除残留 ${f.name}", f.exists())
        }
        assertFalse("gps_tracker 目录应清理", File(context.filesDir, "gps_tracker").exists())
        assertFalse("db_backups 目录应清理", File(context.filesDir, "db_backups").exists())
        assertTrue("无关文件应保留", unrelatedInFiles.exists())
        assertTrue("非 tv 日志应保留", unrelatedInLogs.exists())
        assertTrue("应用外导出文件应保留", external.exists())

        external.delete()
        unrelatedInFiles.delete()
        unrelatedInLogs.delete()
    }

    @Test fun appLogClearAllOnlyDeletesTvLogFiles() {
        val today = write("logs/tv-2026-12-31.log", "line")
        val rotated = write("logs/tv-2026-12-31.1.log", "line")
        val other = write("logs/notes.txt", "keep")
        val outside = write("logs-keep.log", "keep-outside")

        AppLog.clearAll(context)

        assertFalse(today.exists())
        assertFalse(rotated.exists())
        assertTrue(other.exists())
        assertTrue(outside.exists())
        other.delete()
        outside.delete()
    }
}
