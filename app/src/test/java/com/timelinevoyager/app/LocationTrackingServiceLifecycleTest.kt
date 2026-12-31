// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 阶段 3：LocationTrackingService 生命周期状态机与 STOP 清理的 Robolectric 冒烟测试。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LocationTrackingServiceLifecycleTest {
    private lateinit var app: Application
    private lateinit var prefs: android.content.SharedPreferences

    @Before fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        shadowOf(app).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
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

    @Test fun startStopAndDestroyTransitions() {
        val controller = Robolectric.buildService(LocationTrackingService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(startIntent(LocationTrackingService.ACTION_START), 0, 1)
            awaitUntil("START 后进入 RUNNING 并完成 actor reset snapshot") {
                prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false) &&
                    prefs.getString(LocationTrackingService.KEY_STRATEGY_LABEL, null)?.isNotBlank() == true
            }
            val firstSession = prefs.getString(LocationTrackingService.KEY_SESSION, null)
            assertNotNull(firstSession)
            assertTrue(firstSession!!.startsWith("gps_tracker:"))
            assertTrue(prefs.getBoolean(LocationTrackingService.KEY_DESIRED, false))
            assertFalse(prefs.getBoolean(LocationTrackingService.KEY_USER_PAUSED, false))

            // 旧版暂停 action 已移除：即便收到遗留 action 也不得暂停或更换 session。
            service.onStartCommand(startIntent("com.timelinevoyager.app.action.PAUSE_GPS_TRACKING"), 0, 2)
            idleMain()
            assertTrue(prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false))
            assertTrue(prefs.getBoolean(LocationTrackingService.KEY_DESIRED, true))
            assertFalse(prefs.getBoolean(LocationTrackingService.KEY_USER_PAUSED, false))
            assertEquals("旧暂停动作不得更换 session", firstSession, prefs.getString(LocationTrackingService.KEY_SESSION, null))

            // STOP：STOPPING -> barrier drain -> STOPPED，清空 desired/session/sampling 状态。
            service.onStartCommand(startIntent(LocationTrackingService.ACTION_STOP), 0, 3)
            awaitUntil("STOP 完成后清空 session 与 desired") {
                !prefs.getBoolean(LocationTrackingService.KEY_DESIRED, false) &&
                    prefs.getString(LocationTrackingService.KEY_SESSION, null) == null &&
                    !prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false)
            }
            assertNull(prefs.getString(LocationTrackingService.KEY_SESSION, null))
            assertNull(prefs.getString(LocationTrackingService.KEY_SAMPLING_STATE, null))
            assertFalse(prefs.getBoolean(LocationTrackingService.KEY_USER_PAUSED, false))
        } finally {
            controller.destroy()
        }
        idleMain()
        assertFalse("onDestroy 后 active 必须为 false", prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false))
    }

    @Test fun startWithoutPermissionStopsCleanly() {
        shadowOf(app).denyPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        val controller = Robolectric.buildService(LocationTrackingService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(startIntent(LocationTrackingService.ACTION_START), 0, 1)
            awaitUntil("无权限 START 必须清理为未运行") {
                !prefs.getBoolean(LocationTrackingService.KEY_DESIRED, false) &&
                    !prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false)
            }
            assertNull(prefs.getString(LocationTrackingService.KEY_SESSION, null))
            assertNull(prefs.getString(LocationTrackingService.KEY_SAMPLING_STATE, null))
        } finally {
            controller.destroy()
        }
    }

    @Test fun coarseOnlyStartDoesNotRequireFineLocation() {
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        val controller = Robolectric.buildService(LocationTrackingService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(startIntent(LocationTrackingService.ACTION_START), 0, 1)
            awaitUntil("仅 COARSE 权限也能进入 RUNNING") {
                prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false) &&
                    prefs.getString(LocationTrackingService.KEY_SESSION, null).orEmpty().startsWith("gps_tracker:")
            }
            assertTrue(prefs.getBoolean(LocationTrackingService.KEY_DESIRED, false))
            assertFalse(prefs.getBoolean(LocationTrackingService.KEY_USER_PAUSED, false))
            service.onStartCommand(startIntent(LocationTrackingService.ACTION_STOP), 0, 2)
            awaitUntil("仅 COARSE 启动后 STOP 清理完成") {
                !prefs.getBoolean(LocationTrackingService.KEY_DESIRED, false) &&
                    prefs.getString(LocationTrackingService.KEY_SESSION, null) == null
            }
        } finally {
            controller.destroy()
        }
    }

    @Test fun restoreExistingRunningSessionAndLegacyPausedSession() {
        // RUNNING 恢复：保留已有 session，重新分配 generation 后进入 RUNNING 并应用配置。
        prefs.edit()
            .putBoolean(LocationTrackingService.KEY_DESIRED, true)
            .putString(LocationTrackingService.KEY_SESSION, "gps_tracker:restored-running")
            .putBoolean(LocationTrackingService.KEY_USER_PAUSED, false)
            .commit()
        val runningController = Robolectric.buildService(LocationTrackingService::class.java).create()
        val runningService = runningController.get()
        try {
            runningService.onStartCommand(startIntent(LocationTrackingService.ACTION_RESTORE), 0, 1)
            awaitUntil("RESTORE 保留原 session 并进入 RUNNING") {
                prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false) &&
                    prefs.getString(LocationTrackingService.KEY_STRATEGY_LABEL, null)?.isNotBlank() == true &&
                    prefs.getString(LocationTrackingService.KEY_SESSION, null) == "gps_tracker:restored-running"
            }
            assertFalse(prefs.getBoolean(LocationTrackingService.KEY_USER_PAUSED, false))
            runningService.onStartCommand(startIntent(LocationTrackingService.ACTION_STOP), 0, 2)
            awaitUntil("运行中恢复后 STOP 完成") {
                !prefs.getBoolean(LocationTrackingService.KEY_DESIRED, false) &&
                    prefs.getString(LocationTrackingService.KEY_SESSION, null) == null
            }
        } finally {
            runningController.destroy()
        }

        // 旧版本暂停状态恢复：取消人工暂停后必须自动转为 RUNNING，保留原 session 并清除遗留标记。
        prefs.edit()
            .putBoolean(LocationTrackingService.KEY_DESIRED, true)
            .putString(LocationTrackingService.KEY_SESSION, "gps_tracker:restored-paused")
            .putBoolean(LocationTrackingService.KEY_USER_PAUSED, true)
            .putBoolean(LocationTrackingService.KEY_USER_STOPPED, false)
            .commit()
        val pausedController = Robolectric.buildService(LocationTrackingService::class.java).create()
        val pausedService = pausedController.get()
        try {
            pausedService.onStartCommand(startIntent(LocationTrackingService.ACTION_RESTORE), 0, 3)
            awaitUntil("旧 PAUSED 恢复为持续记录") {
                prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false) &&
                    !prefs.getBoolean(LocationTrackingService.KEY_USER_PAUSED, false) &&
                    prefs.getString(LocationTrackingService.KEY_STRATEGY_LABEL, null)?.isNotBlank() == true
            }
            assertEquals("旧暂停恢复不更换 session", "gps_tracker:restored-paused", prefs.getString(LocationTrackingService.KEY_SESSION, null))
            assertTrue(prefs.getBoolean(LocationTrackingService.KEY_DESIRED, false))
            // RECONFIGURE 保持 RUNNING 和同一 session。
            pausedService.onStartCommand(startIntent(LocationTrackingService.ACTION_RECONFIGURE), 0, 4)
            awaitUntil("旧暂停恢复后 RECONFIGURE 保持运行") {
                prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false) &&
                    !prefs.getBoolean(LocationTrackingService.KEY_USER_PAUSED, false) &&
                    prefs.getString(LocationTrackingService.KEY_SESSION, null) == "gps_tracker:restored-paused"
            }
            pausedService.onStartCommand(startIntent(LocationTrackingService.ACTION_STOP), 0, 5)
            awaitUntil("恢复运行后 STOP 完成") {
                !prefs.getBoolean(LocationTrackingService.KEY_DESIRED, false) &&
                    prefs.getString(LocationTrackingService.KEY_SESSION, null) == null &&
                    !prefs.getBoolean(LocationTrackingService.KEY_USER_PAUSED, false)
            }
        } finally {
            pausedController.destroy()
        }
    }
}
