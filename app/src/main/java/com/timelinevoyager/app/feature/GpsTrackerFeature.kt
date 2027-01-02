// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.feature

import android.content.Context
import android.content.Intent
import com.timelinevoyager.app.domain.SpeedZone
import kotlinx.coroutines.CoroutineScope

/**
 * GPS TRACK 插件与核心应用之间的最小契约。
 * 核心地图/设置只依赖该接口；GPS TRACK 关闭时 [FeatureRegistry] 返回 null，UI 自动隐藏相关入口。
 */
interface GpsTrackerFeature {
    val trackingActive: Boolean
    val geofencePaused: Boolean
    val providerUnavailable: Boolean
    val hikeHighAccuracyActive: Boolean
    val savedCount: Int
    val lastFixTime: Long
    val samplingLabel: String
    val stationaryDetected: Boolean
    val qualityDegraded: Boolean

    val intervalSeconds: Int
    val minDistanceMeters: Int
    val maxAccuracyMeters: Int
    val profileId: String
    val samplingMode: String
    val zones: List<SpeedZone>

    fun refreshStatus()
    fun onLanguageChanged()
    /** 围栏被增删改/启停后调用：让运行中的定位服务立即重算暂停状态，不等待下一次定位。 */
    fun notifyGeofencesChanged()
    fun ensureOnOpen()
    fun restoreDesired()
    fun onStatusIntent(intent: Intent)
    fun start()
    fun stop()
    fun saveFixedSettings(
        interval: Int,
        distance: Int,
        accuracy: Int,
        profileId: String
    )
    fun saveDynamicSettings(zones: List<SpeedZone>): List<String>
    /** 地图一键入口：未记录时开启徒步高精度记录；记录中则切换当前会话的徒步高精度状态。 */
    fun toggleHighAccuracyHike()
    fun hasBackgroundLocationPermission(): Boolean
    fun hasNotificationPermission(): Boolean
    fun isIgnoringBatteryOptimizations(): Boolean
    fun permissionSummary(): String

    companion object {
        const val STATUS_ACTION = "com.timelinevoyager.app.action.GPS_TRACKING_STATUS"
        const val ACTION_STOP = "com.timelinevoyager.app.action.STOP_GPS_TRACKING"
        const val ACTION_START = "com.timelinevoyager.app.action.START_GPS_TRACKING"
        const val ACTION_RECONFIGURE = "com.timelinevoyager.app.action.RECONFIGURE_GPS_TRACKING"
        const val ACTION_GEOFENCES_CHANGED = "com.timelinevoyager.app.action.GEOFENCES_CHANGED"
        const val ACTION_DEBUG_MARK = "com.timelinevoyager.app.action.DEBUG_MARK_GPS_TRACKING"
        const val ACTION_RESTORE = "com.timelinevoyager.app.action.RESTORE_GPS_TRACKING"
        const val ACTION_START_HIKE = "com.timelinevoyager.app.action.START_HIKE_HIGH_ACCURACY"
        const val ACTION_SET_HIKE = "com.timelinevoyager.app.action.SET_HIKE_HIGH_ACCURACY"
        const val EXTRA_HIKE_ENABLED = "hike_high_accuracy_enabled"

        /** 打开/回到应用时的自动记录决策：用户主动 STOP 后保持停止，恢复已有会话，否则首次自动开始。 */
        fun resolveOpenAction(
            serviceLive: Boolean,
            userStopped: Boolean,
            desired: Boolean,
            hasSession: Boolean
        ): String? = when {
            serviceLive -> null
            userStopped -> null
            desired && hasSession -> ACTION_RESTORE
            else -> ACTION_START
        }
    }
}

/** 插件向核心宿主请求的能力，避免插件直接操作核心状态。 */
interface GpsTrackerHost {
    val context: Context
    val scope: CoroutineScope
    fun showMessage(text: String, ms: Long = 3200)
    fun onCurrentLocation(lat: Double, lng: Double, timeMs: Long, altitude: Double? = null)
    fun onTrackPointSaved()
}
