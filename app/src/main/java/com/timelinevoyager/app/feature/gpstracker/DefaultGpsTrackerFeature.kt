// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.feature.gpstracker

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.timelinevoyager.app.LocationTrackingService
import com.timelinevoyager.app.data.SettingsStore
import com.timelinevoyager.app.diagnostics.AppLog
import com.timelinevoyager.app.domain.SamplingZones
import com.timelinevoyager.app.domain.SpeedZone
import com.timelinevoyager.app.feature.GpsTrackerFeature
import com.timelinevoyager.app.feature.GpsTrackerHost

/**
 * GPS TRACK 的默认实现：封装前台服务启动/恢复、采样配置与状态订阅。
 * 除 [GpsTrackerHost] 暴露的最小回调外，不直接读写核心地图状态。
 */
class DefaultGpsTrackerFeature(
    private val host: GpsTrackerHost
) : GpsTrackerFeature {
    private val context: Context get() = host.context
    private val settings = SettingsStore(context)
    private val prefs: SharedPreferences
        get() = context.getSharedPreferences(LocationTrackingService.STATUS_PREFS, Context.MODE_PRIVATE)

    override var trackingActive by mutableStateOf(false)
        private set
    override var geofencePaused by mutableStateOf(false)
        private set
    override var providerUnavailable by mutableStateOf(false)
        private set
    override var hikeHighAccuracyActive by mutableStateOf(false)
        private set
    override var savedCount by mutableStateOf(0)
        private set
    override var lastFixTime by mutableStateOf(0L)
        private set
    override var samplingLabel by mutableStateOf("")
        private set
    override var stationaryDetected by mutableStateOf(false)
        private set
    override var qualityDegraded by mutableStateOf(false)
        private set

    override var intervalSeconds by mutableStateOf(settings.gpsIntervalSeconds)
        private set
    override var profileId by mutableStateOf(settings.gpsProfileId)
        private set
    override var minDistanceMeters by mutableStateOf(settings.gpsMinDistanceMeters)
        private set
    override var maxAccuracyMeters by mutableStateOf(settings.gpsMaxAccuracyMeters)
        private set
    override var samplingMode by mutableStateOf(settings.gpsSamplingMode)
        private set
    override var zones by mutableStateOf(SamplingZones.fromStored(settings.gpsZonesJson))
        private set

    private var startRequestElapsedMs = 0L

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    override fun hasBackgroundLocationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    override fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    override fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return runCatching { power.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
    }

    override fun permissionSummary(): String {
        val location = when {
            !hasLocationPermission() -> "未授权"
            !hasBackgroundLocationPermission() -> "仅使用期间"
            else -> "始终允许"
        }
        val notify = if (hasNotificationPermission()) "通知已开" else "通知未开"
        val battery = if (isIgnoringBatteryOptimizations()) "电池不受限制" else "受省电限制"
        return "$location · $notify · $battery"
    }

    override fun start() {
        if (!hasLocationPermission()) {
            host.showMessage("需要位置权限才能开始 GPS 记录")
            return
        }
        requestForegroundAction(GpsTrackerFeature.ACTION_START, "正在启动 GPS 记录…")
    }

    override fun stop() {
        startRequestElapsedMs = 0L
        runCatching {
            prefs.edit().putBoolean(LocationTrackingService.KEY_USER_STOPPED, true).apply()
            context.startService(Intent(context, LocationTrackingService::class.java).setAction(GpsTrackerFeature.ACTION_STOP))
        }.onFailure {
            AppLog.e("GpsTracker", "无法停止 GPS 记录服务", it)
            host.showMessage("无法停止 GPS 记录：${it.message ?: "未知错误"}", 4200)
        }
    }

    override fun ensureOnOpen() {
        if (!hasLocationPermission()) return
        if (isServiceLive(prefs)) {
            startRequestElapsedMs = 0L
            return
        }
        val action = GpsTrackerFeature.resolveOpenAction(
            serviceLive = false,
            userStopped = prefs.getBoolean(LocationTrackingService.KEY_USER_STOPPED, false),
            desired = prefs.getBoolean(LocationTrackingService.KEY_DESIRED, false),
            hasSession = !prefs.getString(LocationTrackingService.KEY_SESSION, null).isNullOrBlank()
        ) ?: return
        requestForegroundAction(action)
    }

    override fun restoreDesired() {
        if (!hasLocationPermission()) return
        if (isServiceLive(prefs)) return
        if (!prefs.getBoolean(LocationTrackingService.KEY_DESIRED, false)) return
        if (prefs.getString(LocationTrackingService.KEY_SESSION, null).isNullOrBlank()) return
        requestForegroundAction(GpsTrackerFeature.ACTION_RESTORE)
    }

    private fun isServiceLive(prefs: SharedPreferences): Boolean {
        val heartbeat = prefs.getLong(LocationTrackingService.KEY_HEARTBEAT, 0L)
        return LocationTrackingService.isRunningInProcess &&
            prefs.getBoolean(LocationTrackingService.KEY_ACTIVE, false) && heartbeat > 0L &&
            System.currentTimeMillis() - heartbeat < 90_000L
    }

    private fun requestForegroundAction(action: String, message: String? = null) {
        val now = SystemClock.elapsedRealtime()
        if (startRequestElapsedMs > 0L && now - startRequestElapsedMs in 0 until 4_000L) return
        startRequestElapsedMs = now
        runCatching {
            ContextCompat.startForegroundService(context, Intent(context, LocationTrackingService::class.java).setAction(action))
            message?.let { host.showMessage(it, 3200) }
        }.onFailure {
            startRequestElapsedMs = 0L
            AppLog.e("GpsTracker", "GPS 记录服务启动/恢复失败", it)
            host.showMessage("无法启动 GPS 记录：${it.message ?: "请检查权限与系统设置"}", 4200)
        }
    }

    override fun onLanguageChanged() {
        if (!isServiceLive(prefs)) return
        runCatching {
            context.startService(
                Intent(context, LocationTrackingService::class.java)
                    .setAction(LocationTrackingService.ACTION_LANGUAGE_CHANGED)
            )
        }
    }

    override fun notifyGeofencesChanged() {
        if (!isServiceLive(prefs)) return
        runCatching {
            context.startService(
                Intent(context, LocationTrackingService::class.java)
                    .setAction(GpsTrackerFeature.ACTION_GEOFENCES_CHANGED)
            )
        }.onFailure { AppLog.e("GpsTracker", "通知定位服务同步围栏变化失败", it) }
    }

    override fun refreshStatus() {
        val live = isServiceLive(prefs)
        trackingActive = live
        if (live) startRequestElapsedMs = 0L
        geofencePaused = live && prefs.getString(LocationTrackingService.KEY_PAUSED_ZONE, null) != null
        providerUnavailable = live && prefs.getBoolean(LocationTrackingService.KEY_PROVIDER_UNAVAILABLE, false)
        hikeHighAccuracyActive = live && prefs.getBoolean(LocationTrackingService.KEY_HIKE_HIGH_ACCURACY, false)
        samplingLabel = prefs.getString(LocationTrackingService.KEY_STRATEGY_LABEL, "").orEmpty()
        stationaryDetected = prefs.getBoolean(LocationTrackingService.KEY_STATIONARY, false)
        qualityDegraded = prefs.getBoolean(LocationTrackingService.KEY_QUALITY_DEGRADED, false)
        lastFixTime = prefs.getLong(LocationTrackingService.KEY_LAST_FIX, 0L)
        savedCount = prefs.getInt(LocationTrackingService.KEY_SAVED_COUNT, 0)
        val storedLat = prefs.getString(LocationTrackingService.KEY_CURRENT_LAT, null)?.toDoubleOrNull()
        val storedLng = prefs.getString(LocationTrackingService.KEY_CURRENT_LNG, null)?.toDoubleOrNull()
        val storedAlt = prefs.getString(LocationTrackingService.KEY_CURRENT_ALTITUDE, null)?.toDoubleOrNull()
        if (storedLat != null && storedLng != null) {
            host.onCurrentLocation(
                storedLat,
                storedLng,
                prefs.getLong(LocationTrackingService.KEY_CURRENT_TIME, 0L),
                storedAlt?.takeIf { it.isFinite() }
            )
        }
    }

    override fun onStatusIntent(intent: Intent) {
        val wasActive = trackingActive
        trackingActive = intent.getBooleanExtra(LocationTrackingService.EXTRA_ACTIVE, false)
        if (trackingActive) startRequestElapsedMs = 0L
        geofencePaused = intent.getBooleanExtra(LocationTrackingService.EXTRA_GEOFENCE_PAUSED, false)
        providerUnavailable = intent.getBooleanExtra(LocationTrackingService.EXTRA_PROVIDER_UNAVAILABLE, false)
        hikeHighAccuracyActive = intent.getBooleanExtra(LocationTrackingService.EXTRA_HIKE_HIGH_ACCURACY, false)
        samplingLabel = intent.getStringExtra(LocationTrackingService.EXTRA_STRATEGY_LABEL).orEmpty()
        stationaryDetected = intent.getBooleanExtra(LocationTrackingService.EXTRA_STATIONARY, false)
        qualityDegraded = intent.getBooleanExtra(LocationTrackingService.EXTRA_QUALITY_DEGRADED, false)
        lastFixTime = intent.getLongExtra(LocationTrackingService.EXTRA_LAST_FIX, 0L)
        val previousSavedCount = savedCount
        savedCount = intent.getIntExtra(LocationTrackingService.EXTRA_SAVED_COUNT, 0)
        if (savedCount > previousSavedCount) host.onTrackPointSaved()
        val currentLat = intent.getDoubleExtra(LocationTrackingService.EXTRA_CURRENT_LAT, Double.NaN)
        val currentLng = intent.getDoubleExtra(LocationTrackingService.EXTRA_CURRENT_LNG, Double.NaN)
        if (currentLat.isFinite() && currentLng.isFinite()) {
            val currentAlt = intent.getDoubleExtra(LocationTrackingService.EXTRA_CURRENT_ALTITUDE, Double.NaN)
            host.onCurrentLocation(
                currentLat,
                currentLng,
                intent.getLongExtra(LocationTrackingService.EXTRA_CURRENT_TIME, 0L),
                currentAlt.takeIf { it.isFinite() }
            )
        }
        if (wasActive != trackingActive && !trackingActive) {
            host.showMessage("GPS 记录已停止 · 已保存 $savedCount 个位置", 3200)
        }
    }

    override fun saveFixedSettings(
        interval: Int,
        distance: Int,
        accuracy: Int,
        profileId: String
    ) {
        intervalSeconds = interval.coerceIn(5, 300)
        minDistanceMeters = distance.coerceIn(0, 500)
        maxAccuracyMeters = accuracy.coerceIn(10, 1000)
        this.profileId = profileId
        samplingMode = "fixed"
        settings.gpsSamplingMode = "fixed"
        settings.gpsProfileId = profileId
        settings.gpsIntervalSeconds = intervalSeconds
        settings.gpsMinDistanceMeters = minDistanceMeters
        settings.gpsMaxAccuracyMeters = maxAccuracyMeters
        applyReconfigure("已保存「${profileLabel(profileId)}」固定采样配置")
    }

    override fun saveDynamicSettings(zones: List<SpeedZone>): List<String> {
        val errors = SamplingZones.validate(zones)
        if (errors.isNotEmpty()) return errors
        this.zones = zones
        samplingMode = "dynamic"
        settings.gpsZonesJson = SamplingZones.toJson(zones)
        settings.gpsSamplingMode = "dynamic"
        applyReconfigure("已保存动态采样配置（${zones.size} 个速度区间）")
        return emptyList()
    }

    override fun toggleHighAccuracyHike() {
        if (!hasLocationPermission()) {
            host.showMessage("需要位置权限才能开启徒步高精度记录")
            return
        }
        if (!isServiceLive(prefs)) {
            requestForegroundAction(GpsTrackerFeature.ACTION_START_HIKE, "已开启徒步高精度记录")
            return
        }
        val enable = !prefs.getBoolean(LocationTrackingService.KEY_HIKE_HIGH_ACCURACY, false)
        runCatching {
            context.startService(
                Intent(context, LocationTrackingService::class.java)
                    .setAction(GpsTrackerFeature.ACTION_SET_HIKE)
                    .putExtra(GpsTrackerFeature.EXTRA_HIKE_ENABLED, enable)
            )
            hikeHighAccuracyActive = enable
        }.onFailure {
            AppLog.e("GpsTracker", "切换徒步高精度失败", it)
            host.showMessage("切换徒步高精度失败：${it.message ?: "未知错误"}", 4200)
        }
    }

    private fun applyReconfigure(message: String) {
        if (trackingActive) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, LocationTrackingService::class.java).setAction(GpsTrackerFeature.ACTION_RECONFIGURE)
                )
            }.onFailure { AppLog.e("GpsTracker", "GPS 配置应用失败", it) }
            host.showMessage("$message，正在应用到当前记录", 3200)
        } else host.showMessage(message, 3200)
    }

    private fun profileLabel(id: String) = when (id) {
        "sparse" -> "低频"
        "precise" -> "高精度"
        "custom" -> "自定义"
        else -> "平衡"
    }
}
