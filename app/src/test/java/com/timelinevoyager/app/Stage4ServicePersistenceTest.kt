// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.timelinevoyager.app.data.PointDatabase
import com.timelinevoyager.app.domain.GpsFix
import com.timelinevoyager.app.domain.SamplingRuntimeState
import com.timelinevoyager.app.domain.SamplingStateCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/** 阶段 4：LocationTrackingService 从 SQLite 权威恢复、旧快照迁移与 STOP 清理。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Stage4ServicePersistenceTest {
    private lateinit var app: Application
    private lateinit var prefs: android.content.SharedPreferences
    private val baseMs = 1_700_000_000_000L

    @Before fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        shadowOf(app).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        app.deleteDatabase(PointDatabase.DB_NAME)
        app.getSharedPreferences("tv_native_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = app.getSharedPreferences(LocationTrackingService.STATUS_PREFS, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    private fun idleMain() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun awaitUntil(description: String, timeoutMs: Long = 4_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            idleMain()
            if (condition()) return
            Thread.sleep(15)
        }
        idleMain()
        assertTrue("等待超时: $description", condition())
    }

    private fun startIntent(action: String): Intent =
        Intent(app, LocationTrackingService::class.java).setAction(action)

    private fun seedDbRow(sessionId: String, state: SamplingRuntimeState, version: Long = 3L) {
        val db = PointDatabase(app)
        try {
            db.updateSamplingState(
                sessionId = sessionId,
                stateJson = SamplingStateCodec.encode(state),
                stateVersion = version,
                nowMs = baseMs,
                sourceId = "gps_tracker"
            )
        } finally {
            db.close()
        }
    }

    private fun readDbRow(): com.timelinevoyager.app.data.SamplingStateRecord? {
        val db = PointDatabase(app)
        try {
            return db.readSamplingState("gps_tracker")
        } finally {
            db.close()
        }
    }

    private fun state(
        lastSavedMs: Long,
        lastAccepted: GpsFix? = null,
        pending: GpsFix? = null,
        zone: Int = 1
    ): SamplingRuntimeState = SamplingRuntimeState(
        currentZoneIndex = zone,
        lastAccepted = lastAccepted,
        lastSavedTimeMs = lastSavedMs,
        lastSavedLat = if (lastSavedMs > 0) 29.5 else null,
        lastSavedLng = if (lastSavedMs > 0) 106.5 else null,
        accuracyBaselineMeters = 10.0,
        consecutiveGoodFixes = 3,
        pendingSuspect = pending,
        lastStrategyId = "zone:$zone"
    )

    private fun decodePrefState(): SamplingRuntimeState? {
        val raw = prefs.getString(LocationTrackingService.KEY_SAMPLING_STATE, null) ?: return null
        return SamplingStateCodec.decode(raw)
    }

    private fun destroy(controller: ServiceController<LocationTrackingService>) {
        runCatching { controller.destroy() }
        idleMain()
    }

    private fun journalFile() = java.io.File(app.filesDir, "gps_tracker/rejected_fixes.jsonl")

    @Test fun restoreUsesSqliteStateInsteadOfStalePrefsSnapshot() {
        val dbState = state(lastSavedMs = 222_222L)
        val stalePrefsState = state(lastSavedMs = 111_111L)
        seedDbRow("db-s1", dbState)
        prefs.edit()
            .putString(LocationTrackingService.KEY_SESSION, "db-s1")
            .putBoolean(LocationTrackingService.KEY_DESIRED, true)
            .putBoolean(LocationTrackingService.KEY_USER_PAUSED, false)
            .putString(LocationTrackingService.KEY_SAMPLING_STATE, SamplingStateCodec.encode(stalePrefsState))
            .commit()

        val controller = Robolectric.buildService(LocationTrackingService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(Intent(app, LocationTrackingService::class.java), 0, 1)
            awaitUntil("从 SQLite 恢复并发布快照缓存") {
                decodePrefState()?.lastSavedTimeMs == 222_222L &&
                    prefs.getString(LocationTrackingService.KEY_STRATEGY_LABEL, null)?.isNotBlank() == true
            }
            assertEquals(222_222L, decodePrefState()!!.lastSavedTimeMs)
        } finally {
            destroy(controller)
        }
    }

    @Test fun legacyPrefsSnapshotIsMigratedToSqliteOnceOnRestore() {
        val legacyState = state(lastSavedMs = 333_333L)
        prefs.edit()
            .putString(LocationTrackingService.KEY_SESSION, "legacy-s1")
            .putBoolean(LocationTrackingService.KEY_DESIRED, true)
            .putBoolean(LocationTrackingService.KEY_USER_PAUSED, false)
            .putString(LocationTrackingService.KEY_SAMPLING_STATE, SamplingStateCodec.encode(legacyState))
            .commit()

        val controller = Robolectric.buildService(LocationTrackingService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(Intent(app, LocationTrackingService::class.java), 0, 1)
            awaitUntil("旧 prefs 快照恢复并发布") {
                decodePrefState()?.lastSavedTimeMs == 333_333L &&
                    prefs.getString(LocationTrackingService.KEY_STRATEGY_LABEL, null)?.isNotBlank() == true
            }
        } finally {
            destroy(controller)
        }
        val migrated = readDbRow()
        assertNotNull("旧 KEY_SAMPLING_STATE 必须迁移写入 sampling_state", migrated)
        assertEquals("legacy-s1", migrated!!.sessionId)
        assertEquals(333_333L, SamplingStateCodec.decode(migrated.stateJson).lastSavedTimeMs)
    }

    @Test fun startDoesNotRestoreOldSnapshotAndWritesFreshSessionRow() {
        seedDbRow("old-session", state(lastSavedMs = 444_444L))
        prefs.edit()
            .putString(LocationTrackingService.KEY_SESSION, "old-session")
            .putBoolean(LocationTrackingService.KEY_DESIRED, false)
            .putString(LocationTrackingService.KEY_SAMPLING_STATE, SamplingStateCodec.encode(state(lastSavedMs = 444_444L)))
            .commit()

        val controller = Robolectric.buildService(LocationTrackingService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(startIntent(LocationTrackingService.ACTION_START), 0, 1)
            awaitUntil("START 建立全新 session 并发布空状态") {
                val session = prefs.getString(LocationTrackingService.KEY_SESSION, null)
                prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false) &&
                    session != null && session != "old-session" &&
                    decodePrefState()?.lastSavedTimeMs == 0L
            }
            val newSession = prefs.getString(LocationTrackingService.KEY_SESSION, null)!!
            val prefState = decodePrefState()!!
            assertEquals(0L, prefState.lastSavedTimeMs)
            assertNull(prefState.lastAccepted)
            idleMain()
        } finally {
            destroy(controller)
        }
        val row = readDbRow()!!
        val newSession = prefs.getString(LocationTrackingService.KEY_SESSION, null)
        // STOP/destroy 未调用时行仍属于新 session；若测试框架触发了 clearIntent 则行为由 STOP 测试覆盖。
        if (row.sessionId != "old-session" && newSession != null) {
            assertEquals(newSession, row.sessionId)
            val decoded = SamplingStateCodec.decode(row.stateJson)
            assertEquals(0L, decoded.lastSavedTimeMs)
            assertNull(decoded.lastAccepted)
        } else {
            assertFalse("不得保留旧 session 状态行", row.sessionId == "old-session")
        }
    }

    @Test fun legacyPausedRestoreContinuesSameSessionAndPreservesSamplingState() {
        val accepted = GpsFix(baseMs, 29.5, 106.5, 10.0, 5.0 / 3.6, 0.5)
        seedDbRow("s1", state(lastSavedMs = 555_555L, lastAccepted = accepted))
        prefs.edit()
            .putString(LocationTrackingService.KEY_SESSION, "s1")
            .putBoolean(LocationTrackingService.KEY_DESIRED, true)
            .putBoolean(LocationTrackingService.KEY_USER_PAUSED, true)
            .putString(LocationTrackingService.KEY_SAMPLING_STATE, SamplingStateCodec.encode(state(lastSavedMs = 555_555L, lastAccepted = accepted)))
            .commit()

        val controller = Robolectric.buildService(LocationTrackingService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(Intent(app, LocationTrackingService::class.java), 0, 1)
            awaitUntil("旧暂停状态恢复为持续记录并保留原 session") {
                prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false) &&
                    !prefs.getBoolean(LocationTrackingService.KEY_USER_PAUSED, false) &&
                    prefs.getString(LocationTrackingService.KEY_SESSION, null) == "s1" &&
                    prefs.getString(LocationTrackingService.KEY_STRATEGY_LABEL, null)?.isNotBlank() == true
            }
            assertEquals("s1", prefs.getString(LocationTrackingService.KEY_SESSION, null))
            assertEquals(555_555L, decodePrefState()?.lastSavedTimeMs)
            assertEquals(accepted, decodePrefState()?.lastAccepted)
            idleMain()
        } finally {
            destroy(controller)
        }
        val row = readDbRow()
        assertNotNull(row)
        assertEquals("s1", row!!.sessionId)
        assertEquals(555_555L, SamplingStateCodec.decode(row.stateJson).lastSavedTimeMs)
        assertEquals(accepted, SamplingStateCodec.decode(row.stateJson).lastAccepted)
    }

    @Test fun stopDrainsPendingAndClearsSamplingStateRow() {
        journalFile().delete()
        val accepted = GpsFix(baseMs, 29.5, 106.5, 10.0, 5.0 / 3.6, 0.5)
        val pending = GpsFix(baseMs + 5_000, 29.52, 106.5, 10.0, 25.0, 0.5)
        seedDbRow("stop-s1", state(lastSavedMs = 666_666L, lastAccepted = accepted, pending = pending))
        prefs.edit()
            .putString(LocationTrackingService.KEY_SESSION, "stop-s1")
            .putBoolean(LocationTrackingService.KEY_DESIRED, true)
            .putBoolean(LocationTrackingService.KEY_USER_PAUSED, false)
            .putString(LocationTrackingService.KEY_SAMPLING_STATE, SamplingStateCodec.encode(state(lastSavedMs = 666_666L, lastAccepted = accepted, pending = pending)))
            .commit()

        val controller = Robolectric.buildService(LocationTrackingService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(Intent(app, LocationTrackingService::class.java), 0, 1)
            awaitUntil("恢复待停止会话") {
                decodePrefState()?.lastSavedTimeMs == 666_666L &&
                    prefs.getString(LocationTrackingService.KEY_STRATEGY_LABEL, null)?.isNotBlank() == true
            }
            service.onStartCommand(startIntent(LocationTrackingService.ACTION_STOP), 0, 2)
            awaitUntil("STOP 完成 prefs 清理") {
                !prefs.getBoolean(LocationTrackingService.KEY_DESIRED, false) &&
                    prefs.getString(LocationTrackingService.KEY_SESSION, null) == null
            }
            idleMain()
        } finally {
            destroy(controller)
        }
        assertNull("STOP 必须删除 sampling_state 行，不残留 pending 状态", readDbRow())
        val journal = journalFile()
        assertTrue("存在未确认 pending 时 STOP 必须写入诊断日志", journal.exists() && journal.length() > 0)
        val lines = journal.readLines().filter { it.isNotBlank() }
        assertEquals("STOP 只应丢弃并记录当前最新 pending 一次", 1, lines.size)
        val record = org.json.JSONObject(lines.single())
        assertEquals("unresolved_suspect", record.getString("status"))
        assertEquals(pending.timeMs, record.getLong("time"))
        val reasons = record.getJSONArray("reasons")
        assertTrue((0 until reasons.length()).any { reasons.getString(it) == "session_ended_before_confirmation" })
    }

    @Test fun stopWithoutPendingClearsStateWithoutDrainRecord() {
        journalFile().delete()
        seedDbRow("stop-no-pending", state(lastSavedMs = 777_777L))
        prefs.edit()
            .putString(LocationTrackingService.KEY_SESSION, "stop-no-pending")
            .putBoolean(LocationTrackingService.KEY_DESIRED, true)
            .putBoolean(LocationTrackingService.KEY_USER_PAUSED, false)
            .putString(LocationTrackingService.KEY_SAMPLING_STATE, SamplingStateCodec.encode(state(lastSavedMs = 777_777L)))
            .commit()

        val controller = Robolectric.buildService(LocationTrackingService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(Intent(app, LocationTrackingService::class.java), 0, 1)
            awaitUntil("恢复无 pending 会话") {
                decodePrefState()?.lastSavedTimeMs == 777_777L &&
                    prefs.getString(LocationTrackingService.KEY_STRATEGY_LABEL, null)?.isNotBlank() == true
            }
            service.onStartCommand(startIntent(LocationTrackingService.ACTION_STOP), 0, 2)
            awaitUntil("STOP 清理") {
                !prefs.getBoolean(LocationTrackingService.KEY_DESIRED, false) &&
                    prefs.getString(LocationTrackingService.KEY_SESSION, null) == null
            }
            idleMain()
        } finally {
            destroy(controller)
        }
        assertNull("无 pending 时 STOP 也必须清理 sampling_state 行", readDbRow())
        val journal = journalFile()
        if (journal.exists()) {
            val text = journal.readText()
            assertFalse("无 pending 不得写入 unresolved 记录", text.contains("unresolved_suspect"))
            assertFalse(text.contains("session_ended_before_confirmation"))
        }
    }

    @Test fun rejectedLocationDoesNotMoveCurrentMarker() {
        val controller = Robolectric.buildService(LocationTrackingService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(startIntent(LocationTrackingService.ACTION_START), 0, 1)
            awaitUntil("START 后进入运行并注册定位监听") {
                prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false) &&
                    prefs.getString(LocationTrackingService.KEY_SESSION, null)?.startsWith("gps_tracker:") == true
            }
            val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val shadowLm = shadowOf(lm)
            val acceptedTime = System.currentTimeMillis() - 2_000L
            val accepted = location(acceptedTime, 29.5, 106.5, accuracy = 5f)
            shadowLm.simulateLocation(accepted)
            awaitUntil("接受点更新当前位置") {
                prefs.getString(LocationTrackingService.KEY_CURRENT_LAT, null)?.toDoubleOrNull() == 29.5 &&
                    decodePrefState()?.lastAccepted?.timeMs == acceptedTime
            }
            val rejectsBefore = decodePrefState()?.consecutiveQualityRejects ?: 0
            val dbCount = readDbCount()

            // 高精度误差超限，被 Gate B 拒绝；旧实现会在采样前直接改 current 坐标。
            val rejectedTime = acceptedTime + 1_000L
            shadowLm.simulateLocation(location(rejectedTime, 29.5009, 106.5009, accuracy = 500f))
            awaitUntil("被拒绝定位已处理") {
                (decodePrefState()?.consecutiveQualityRejects ?: -1) > rejectsBefore
            }

            assertEquals("拒绝点不得移动 currentLat", 29.5, prefs.getString(LocationTrackingService.KEY_CURRENT_LAT, null)!!.toDouble(), 0.0)
            assertEquals("拒绝点不得移动 currentLng", 106.5, prefs.getString(LocationTrackingService.KEY_CURRENT_LNG, null)!!.toDouble(), 0.0)
            assertEquals("拒绝点不得推进 current_time", acceptedTime, prefs.getLong(LocationTrackingService.KEY_CURRENT_TIME, 0L))
            assertEquals("拒绝点不得落盘点位", dbCount, readDbCount())
        } finally {
            destroy(controller)
        }
    }

    private fun location(timeMs: Long, lat: Double, lng: Double, accuracy: Float): Location =
        Location(LocationManager.GPS_PROVIDER).apply {
            time = timeMs
            elapsedRealtimeNanos = timeMs * 1_000_000L
            latitude = lat
            longitude = lng
            this.accuracy = accuracy
            speed = 0f
            speedAccuracyMetersPerSecond = 0.5f
        }

    private fun readDbCount(): Int {
        val db = PointDatabase(app)
        try {
            return db.count()
        } finally {
            db.close()
        }
    }

    @Test fun stopThenStartCreatesFreshSessionAndDoesNotRestoreOldState() {
        journalFile().delete()
        val accepted = GpsFix(baseMs, 29.5, 106.5, 10.0, 5.0 / 3.6, 0.5)
        val pending = GpsFix(baseMs + 5_000, 29.52, 106.5, 10.0, 25.0, 0.5)
        val oldState = state(lastSavedMs = 888_888L, lastAccepted = accepted, pending = pending)
        seedDbRow("stop-then-start", oldState)
        prefs.edit()
            .putString(LocationTrackingService.KEY_SESSION, "stop-then-start")
            .putBoolean(LocationTrackingService.KEY_DESIRED, true)
            .putBoolean(LocationTrackingService.KEY_USER_PAUSED, false)
            .putString(LocationTrackingService.KEY_SAMPLING_STATE, SamplingStateCodec.encode(oldState))
            .commit()

        val controller = Robolectric.buildService(LocationTrackingService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(Intent(app, LocationTrackingService::class.java), 0, 1)
            awaitUntil("恢复旧会话") { decodePrefState()?.lastSavedTimeMs == 888_888L }
            service.onStartCommand(startIntent(LocationTrackingService.ACTION_STOP), 0, 2)
            awaitUntil("STOP 清理旧 session") {
                !prefs.getBoolean(LocationTrackingService.KEY_DESIRED, false) &&
                    prefs.getString(LocationTrackingService.KEY_SESSION, null) == null
            }
            idleMain()
            assertNull("STOP 后旧采样状态行必须删除", readDbRow())

            service.onStartCommand(startIntent(LocationTrackingService.ACTION_START), 0, 3)
            awaitUntil("STOP 后 START 建立全新 session") {
                val session = prefs.getString(LocationTrackingService.KEY_SESSION, null)
                prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false) &&
                    session != null && session != "stop-then-start" &&
                    decodePrefState()?.lastSavedTimeMs == 0L
            }
            val newSession = prefs.getString(LocationTrackingService.KEY_SESSION, null)!!
            assertNotEquals("stop-then-start", newSession)
            val newState = decodePrefState()!!
            assertNull("旧 pending 不得在 START 后恢复", newState.pendingSuspect)
            assertNull("旧 lastAccepted 不得在 START 后恢复", newState.lastAccepted)
            assertEquals(0L, newState.lastSavedTimeMs)
            val row = readDbRow()!!
            assertEquals("START 必须用新 session 覆盖旧状态行", newSession, row.sessionId)
            val decoded = SamplingStateCodec.decode(row.stateJson)
            assertNull(decoded.pendingSuspect)
            assertNull(decoded.lastAccepted)
            assertEquals(0L, decoded.lastSavedTimeMs)
        } finally {
            destroy(controller)
        }
    }
}
