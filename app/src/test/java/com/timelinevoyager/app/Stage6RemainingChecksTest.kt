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
import com.timelinevoyager.app.data.GeofenceZone
import com.timelinevoyager.app.data.PointRepository
import com.timelinevoyager.app.data.PointDatabase
import com.timelinevoyager.app.data.TrackPoint
import com.timelinevoyager.app.domain.GpsFix
import com.timelinevoyager.app.domain.InitialSamplingTracking
import com.timelinevoyager.app.domain.SamplingFixResult
import com.timelinevoyager.app.domain.SamplingGeofenceSyncResult
import com.timelinevoyager.app.domain.SamplingPointStore
import com.timelinevoyager.app.domain.SamplingSnapshot
import com.timelinevoyager.app.domain.SamplingSessionActor
import com.timelinevoyager.app.ui.TvAppState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Collections

/** 阶段 6 第 1–3 项：STOP 语义、围栏暂停协调、后台定位权限/请求生命周期。 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Stage6RemainingChecksTest {
    private lateinit var app: Application
    private lateinit var prefs: android.content.SharedPreferences
    private val baseMs = 1_700_000_000_000L
    private val lat0 = 29.5
    private val lng0 = 106.5

    @Before fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        shadowOf(app).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        app.deleteDatabase(PointDatabase.DB_NAME)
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

    /**
     * ShadowLocationManager 会把启动时的单次定位也计入监听器列表：
     * 正常运行时为 1 个持续监听 + 1 个启动单次定位（共 2），停止/无请求时为 0。
     */
    private fun locationListenerCount(): Int {
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return shadowOf(lm).locationUpdateListeners.size
    }

    // ---------------- 第 1 项：主动 STOP 与重新打开状态语义 ----------------

    @Test fun openDecisionHonorsUserStopAndRestoresOrStarts() {
        assertEquals(null, TvAppState.resolveGpsOpenAction(serviceLive = true, userStopped = false, desired = true, hasSession = true))
        assertEquals(null, TvAppState.resolveGpsOpenAction(serviceLive = false, userStopped = true, desired = false, hasSession = false))
        assertEquals(
            LocationTrackingService.ACTION_RESTORE,
            TvAppState.resolveGpsOpenAction(serviceLive = false, userStopped = false, desired = true, hasSession = true)
        )
        assertEquals(
            LocationTrackingService.ACTION_START,
            TvAppState.resolveGpsOpenAction(serviceLive = false, userStopped = false, desired = false, hasSession = false)
        )
    }

    @Test fun userStopPersistsAndReopenDoesNotAutoStartUntilExplicitStart() {
        val controller = Robolectric.buildService(LocationTrackingService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(startIntent(LocationTrackingService.ACTION_START), 0, 1)
            awaitUntil("START 进入 RUNNING") {
                prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false) &&
                    prefs.getString(LocationTrackingService.KEY_SESSION, null).orEmpty().startsWith("gps_tracker:")
            }
            val firstSession = prefs.getString(LocationTrackingService.KEY_SESSION, null)
            assertFalse(prefs.getBoolean(LocationTrackingService.KEY_USER_STOPPED, false))

            service.onStartCommand(startIntent(LocationTrackingService.ACTION_STOP), 0, 2)
            awaitUntil("STOP 完成并记录用户主动停止标记") {
                !prefs.getBoolean(LocationTrackingService.KEY_DESIRED, false) &&
                    prefs.getString(LocationTrackingService.KEY_SESSION, null) == null &&
                    prefs.getBoolean(LocationTrackingService.KEY_USER_STOPPED, false)
            }
            assertTrue(prefs.getBoolean(LocationTrackingService.KEY_USER_STOPPED, true))
            assertNull(prefs.getString(LocationTrackingService.KEY_SESSION, null))
            assertEquals(0, locationListenerCount())

            // 即使存在残留 desired/session，只要用户主动停止标记在，RESTORE/系统重启也不得自动恢复。
            prefs.edit()
                .putBoolean(LocationTrackingService.KEY_DESIRED, true)
                .putString(LocationTrackingService.KEY_SESSION, "gps_tracker:stale-stopped")
                .commit()
            service.onStartCommand(startIntent(LocationTrackingService.ACTION_RESTORE), 0, 3)
            idleMain()
            Thread.sleep(80)
            idleMain()
            assertFalse(prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false))
            assertEquals("gps_tracker:stale-stopped", prefs.getString(LocationTrackingService.KEY_SESSION, null))
            assertTrue(prefs.getBoolean(LocationTrackingService.KEY_USER_STOPPED, false))
            assertEquals(0, locationListenerCount())
            prefs.edit().remove(LocationTrackingService.KEY_SESSION).putBoolean(LocationTrackingService.KEY_DESIRED, false).commit()

            // 用户明确点击开始：清除停止标记并新建 session。
            service.onStartCommand(startIntent(LocationTrackingService.ACTION_START), 0, 4)
            awaitUntil("显式 START 新建 session 并运行") {
                prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false) &&
                    prefs.getString(LocationTrackingService.KEY_SESSION, null).orEmpty().startsWith("gps_tracker:") &&
                    !prefs.getBoolean(LocationTrackingService.KEY_USER_STOPPED, false)
            }
            assertNotEquals(firstSession, prefs.getString(LocationTrackingService.KEY_SESSION, null))
            awaitUntil("新会话注册单个主监听与启动单次定位") { locationListenerCount() == 2 }
        } finally {
            controller.destroy()
        }
    }

    // ---------------- 第 2 项：围栏暂停与解除恢复 ----------------

    private class FakeStore : SamplingPointStore {
        val inserted = Collections.synchronizedList(mutableListOf<TrackPoint>())
        override fun insertIncremental(points: List<TrackPoint>, sourceId: String): Int {
            inserted.addAll(points)
            return points.size
        }
    }

    private fun fix(tMs: Long, lat: Double, lng: Double, speedMps: Double): GpsFix = GpsFix(
        timeMs = tMs,
        lat = lat,
        lng = lng,
        accuracyMeters = 5.0,
        speedMps = speedMps,
        speedAccuracyMps = 0.3
    )

    private suspend fun SamplingSessionActor.awaitFix(fix: GpsFix): SamplingFixResult {
        val deferred = CompletableDeferred<SamplingFixResult>()
        assertTrue(submitFix(fix, fix.timeMs + 500) { deferred.complete(it) })
        return deferred.await()
    }

    @Test fun geofencePauseResumesAndStartsNewSegmentAfterLeaving() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val zone = GeofenceZone("fence", "Home", lat0, lng0, 100, true, true, 1L)
        var zones: List<GeofenceZone> = listOf(zone)
        val actor = SamplingSessionActor(
            initialSessionId = "gps_tracker:initial",
            pointStore = FakeStore(),
            geofencesProvider = { zones },
            segmentFactory = { "gps_tracker:resumed" },
            dispatcher = dispatcher
        )
        try {
            actor.awaitFix(fix(baseMs, lat0, lng0, 3.0))
            advanceUntilIdle()
            val entered = actor.awaitFix(fix(baseMs + 5_000L, lat0, lng0, 3.0))
            advanceUntilIdle()
            assertTrue("第二次围栏内定位应进入围栏暂停", entered.geofencePaused)
            assertFalse(entered.saved)
            val pausedSession = actor.snapshot().tracking.sessionId
            zones = emptyList()
            val left = actor.awaitFix(fix(baseMs + 10_000L, lat0 + 30.0 / 111_320.0, lng0, 3.0))
            advanceUntilIdle()
            assertFalse("离开并删除围栏后应解除暂停", left.geofencePaused)
            assertNotEquals("解除围栏暂停后应切新段", pausedSession, actor.snapshot().tracking.sessionId)
            var savedAfterResume = false
            var t = baseMs + 15_000L
            var lat = lat0 + 60.0 / 111_320.0
            repeat(6) {
                val result = actor.awaitFix(fix(t, lat, lng0, 3.0))
                advanceUntilIdle()
                if (result.saved && !result.geofencePaused) savedAfterResume = true
                t += 5_000L
                lat += 10.0 / 111_320.0
            }
            assertTrue("解除暂停后应恢复正常保存", savedAfterResume)
        } finally {
            actor.shutdown()
            advanceUntilIdle()
        }
    }

    @Test fun deleteGeofenceWhilePausedSyncsWithoutWaitingForNextFix() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val zone = GeofenceZone("fence", "Home", lat0, lng0, 100, true, true, 1L)
        var zones: List<GeofenceZone> = listOf(zone)
        val committed = mutableListOf<SamplingSnapshot>()
        val actor = SamplingSessionActor(
            initialSessionId = "gps_tracker:initial",
            pointStore = FakeStore(),
            geofencesProvider = { zones },
            segmentFactory = { "gps_tracker:resumed-no-fix" },
            dispatcher = dispatcher,
            onSnapshotCommitted = { committed += it }
        )
        try {
            actor.awaitFix(fix(baseMs, lat0, lng0, 3.0))
            advanceUntilIdle()
            val entered = actor.awaitFix(fix(baseMs + 5_000L, lat0, lng0, 3.0))
            advanceUntilIdle()
            assertTrue("第二次围栏内定位应进入围栏暂停", entered.geofencePaused)
            val pausedSession = actor.snapshot().tracking.sessionId
            assertTrue(committed.last().geofencePausedZoneId != null)

            // 删除围栏后不再提交任何定位，只发围栏变化同步命令。
            zones = emptyList()
            val deferred = CompletableDeferred<SamplingGeofenceSyncResult>()
            assertTrue(actor.syncGeofences(baseMs + 6_000L) { deferred.complete(it) })
            val synced = deferred.await()
            advanceUntilIdle()
            assertTrue("删除暂停围栏后应立即恢复", synced.resumed)
            assertNull("同步快照不得再携带失效暂停围栏", synced.snapshot.geofencePausedZoneId)
            assertNotEquals("恢复后应切换新段", pausedSession, synced.snapshot.tracking.sessionId)
            assertNull("持久化快照回调也应收到已清除的暂停状态", committed.last().geofencePausedZoneId)
        } finally {
            actor.shutdown()
            advanceUntilIdle()
        }
    }

    @Test fun geofenceChangedActionClearsPersistedPauseWithoutLocationFix() {
        prefs.edit()
            .putBoolean(LocationTrackingService.KEY_DESIRED, true)
            .putBoolean(LocationTrackingService.KEY_USER_STOPPED, false)
            .putString(LocationTrackingService.KEY_SESSION, "gps_tracker:old")
            .putString(LocationTrackingService.KEY_PAUSED_ZONE, "fence")
            .commit()
        val controller = Robolectric.buildService(LocationTrackingService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(startIntent(LocationTrackingService.ACTION_RESTORE), 0, 1)
            awaitUntil("RESTORE 进入 RUNNING 且保留原围栏暂停") {
                prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false) &&
                    prefs.getString(LocationTrackingService.KEY_PAUSED_ZONE, null) == "fence"
            }
            // 数据库中已无该围栏；发围栏变化指令后，无需任何定位回调即应解除暂停并广播。
            service.onStartCommand(startIntent(LocationTrackingService.ACTION_GEOFENCES_CHANGED), 0, 2)
            awaitUntil("围栏变化指令清除持久化暂停并广播未暂停") {
                val broadcasts = shadowOf(app).broadcastIntents.filter { it.action == LocationTrackingService.ACTION_STATUS }
                val last = broadcasts.lastOrNull()
                last != null && !last.getBooleanExtra(LocationTrackingService.EXTRA_GEOFENCE_PAUSED, true)
            }
            assertNull(prefs.getString(LocationTrackingService.KEY_PAUSED_ZONE, null))
        } finally {
            controller.destroy()
        }
    }

    // ---------------- 第 3 项：后台定位权限、请求重建与旧回调生命周期 ----------------

    @Test fun permissionRevocationStopsServiceAndRegrantRebuildsSingleRequest() {
        val controller = Robolectric.buildService(LocationTrackingService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(startIntent(LocationTrackingService.ACTION_START), 0, 1)
            awaitUntil("START 进入 RUNNING 并注册定位请求") {
                prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false) && locationListenerCount() == 2
            }
            val firstSession = prefs.getString(LocationTrackingService.KEY_SESSION, null)

            // 模拟系统权限被撤销后触发定位状态变化回调：服务必须停止并清理会话，不残留“假运行”状态。
            shadowOf(app).denyPermissions(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
            app.sendBroadcast(Intent(LocationManager.PROVIDERS_CHANGED_ACTION))
            awaitUntil("权限撤销后服务停止并清理会话") {
                !prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false) &&
                    !prefs.getBoolean(LocationTrackingService.KEY_DESIRED, false) &&
                    prefs.getString(LocationTrackingService.KEY_SESSION, null) == null &&
                    locationListenerCount() == 0
            }
            assertFalse("权限丢失不是用户主动 STOP，不得写入用户停止标记", prefs.getBoolean(LocationTrackingService.KEY_USER_STOPPED, false))

            // 重新授权后模拟回到应用自动开始：必须建立新会话并只注册一个定位请求。
            shadowOf(app).grantPermissions(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
            service.onStartCommand(startIntent(LocationTrackingService.ACTION_START), 0, 2)
            awaitUntil("重新授权后重建定位请求") {
                prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false) &&
                    prefs.getString(LocationTrackingService.KEY_SESSION, null)?.startsWith("gps_tracker:") == true &&
                    locationListenerCount() == 2
            }
            assertNotEquals(firstSession, prefs.getString(LocationTrackingService.KEY_SESSION, null))
        } finally {
            controller.destroy()
        }
    }

    @Test fun staleListenerCallbackFromStoppedSessionCannotPolluteNewSession() {
        val controller = Robolectric.buildService(LocationTrackingService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(startIntent(LocationTrackingService.ACTION_START), 0, 1)
            awaitUntil("旧会话启动并注册监听") {
                prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false) && locationListenerCount() == 2
            }
            val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val oldListener = shadowOf(lm).locationUpdateListeners.first()
            val oldSession = prefs.getString(LocationTrackingService.KEY_SESSION, null)

            service.onStartCommand(startIntent(LocationTrackingService.ACTION_STOP), 0, 2)
            awaitUntil("旧会话停止完成") {
                !prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false) &&
                    prefs.getString(LocationTrackingService.KEY_SESSION, null) == null &&
                    locationListenerCount() == 0
            }
            service.onStartCommand(startIntent(LocationTrackingService.ACTION_START), 0, 3)
            awaitUntil("新会话启动并注册监听") {
                prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false) &&
                    prefs.getString(LocationTrackingService.KEY_SESSION, null).orEmpty().startsWith("gps_tracker:") &&
                    prefs.getString(LocationTrackingService.KEY_SESSION, null) != oldSession &&
                    locationListenerCount() == 2
            }
            val newSession = prefs.getString(LocationTrackingService.KEY_SESSION, null)

            // 旧监听器迟到回调（旧 generation/session token）不得污染新会话。
            val staleLocation = Location(LocationManager.GPS_PROVIDER).apply {
                latitude = lat0
                longitude = lng0
                time = System.currentTimeMillis()
                accuracy = 5f
                speed = 0f
            }
            oldListener.onLocationChanged(staleLocation)
            idleMain()
            Thread.sleep(100)
            idleMain()
            assertTrue("旧生命周期回调不得写入轨迹", PointRepository(app).loadAll().isEmpty())
            assertEquals(newSession, prefs.getString(LocationTrackingService.KEY_SESSION, null))
        } finally {
            controller.destroy()
        }
    }

    @Test fun processRecoveryRestoresSessionWithoutDuplicateLocationRequest() {
        prefs.edit()
            .putBoolean(LocationTrackingService.KEY_DESIRED, true)
            .putString(LocationTrackingService.KEY_SESSION, "gps_tracker:process-recovery")
            .commit()
        val firstController = Robolectric.buildService(LocationTrackingService::class.java).create()
        val firstService = firstController.get()
        try {
            firstService.onStartCommand(startIntent(LocationTrackingService.ACTION_RESTORE), 0, 1)
            awaitUntil("首次恢复建立单一监听") {
                prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false) && locationListenerCount() == 2
            }
        } finally {
            firstController.destroy()
        }
        idleMain()
        assertEquals("旧服务销毁后必须移除定位监听", 0, locationListenerCount())
        assertTrue("销毁不清除 desired/session", prefs.getBoolean(LocationTrackingService.KEY_DESIRED, false))
        assertEquals("gps_tracker:process-recovery", prefs.getString(LocationTrackingService.KEY_SESSION, null))

        assertEquals("gps_tracker:process-recovery", prefs.getString(LocationTrackingService.KEY_SESSION, null))
        val secondController = Robolectric.buildService(LocationTrackingService::class.java).create()
        val secondService = secondController.get()
        try {
            secondService.onStartCommand(startIntent(LocationTrackingService.ACTION_RESTORE), 0, 2)
            awaitUntil("进程恢复后保留原 session 且不重复注册监听") {
                prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false) &&
                    prefs.getString(LocationTrackingService.KEY_SESSION, null) == "gps_tracker:process-recovery" &&
                    locationListenerCount() == 2
            }
        } finally {
            secondController.destroy()
        }
    }

    @Test fun missingBackgroundPermissionOnlyStopsWhenAppNotForeground() {
        assertTrue(LocationTrackingService.shouldStopForMissingBackgroundPermission(false, false))
        assertFalse(LocationTrackingService.shouldStopForMissingBackgroundPermission(false, true))
        assertFalse(LocationTrackingService.shouldStopForMissingBackgroundPermission(true, false))
        assertFalse(LocationTrackingService.shouldStopForMissingBackgroundPermission(true, true))
    }
}
