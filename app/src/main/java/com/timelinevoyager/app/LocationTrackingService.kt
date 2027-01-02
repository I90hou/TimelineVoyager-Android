// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.Manifest
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.timelinevoyager.app.BuildConfig
import com.timelinevoyager.app.data.DataOperationLock
import com.timelinevoyager.app.feature.GpsTrackerFeature
import com.timelinevoyager.app.data.PointDatabase
import com.timelinevoyager.app.data.SettingsStore
import com.timelinevoyager.app.data.TrackPoint
import com.timelinevoyager.app.diagnostics.AppLog
import com.timelinevoyager.app.domain.DynamicSamplingController
import com.timelinevoyager.app.domain.FixOutcome
import com.timelinevoyager.app.domain.GeofencePauseHistory
import com.timelinevoyager.app.domain.GpsFix
import com.timelinevoyager.app.domain.InitialSamplingTracking
import com.timelinevoyager.app.domain.LifecycleToken
import com.timelinevoyager.app.domain.LocationProviderPolicy
import com.timelinevoyager.app.domain.LiveRequestPolicy
import com.timelinevoyager.app.domain.PauseLocationPolicy
import com.timelinevoyager.app.domain.WatchdogBackoff
import com.timelinevoyager.app.domain.LocationRequestManager
import com.timelinevoyager.app.domain.RejectedFixRecord
import com.timelinevoyager.app.domain.SamplingFixResult
import com.timelinevoyager.app.domain.SamplingGuard
import com.timelinevoyager.app.domain.SamplingPointStore
import com.timelinevoyager.app.domain.SamplingRuntimeState
import com.timelinevoyager.app.domain.SamplingSessionActor
import com.timelinevoyager.app.domain.SamplingSnapshot
import com.timelinevoyager.app.domain.SamplingStateCodec
import com.timelinevoyager.app.domain.SamplingStrategy
import com.timelinevoyager.app.domain.TrackingLifecycleGate
import com.timelinevoyager.app.domain.TrackingLifecycleState
import com.timelinevoyager.app.i18n.TimelineVoyagerLocale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID

/** 用户主动启动的前台 GPS 记录服务：动态速度区间采样 + 静止识别 + 异常过滤。 */
class LocationTrackingService : Service() {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lifecycle = TrackingLifecycleGate()
    private lateinit var locationManager: LocationManager
    private lateinit var database: PointDatabase
    private lateinit var sampling: SamplingSessionActor
    private lateinit var singleFixRequests: LocationRequestManager<Location>
    private var listener: LocationListener? = null
    private var heartbeatJob: Job? = null
    private var lastPersistedPausedZoneId: String? = null
    private var pendingWatchdogRunnable: Runnable? = null
    @Volatile private var currentLat: Double? = null
    @Volatile private var currentLng: Double? = null
    @Volatile private var currentAltitude: Double? = null
    @Volatile private var currentFixTime = 0L
    @Volatile private var destroyed = false
    @Volatile private var samplingClearedForStop = false
    @Volatile private var providerUnavailable = false
    private var providerReceiverRegistered = false
    @Volatile private var lastCallbackAtMs = 0L
    @Volatile private var listenerSinceMs = 0L
    @Volatile private var lastSingleFixAtMs = 0L
    private var watchdogFailureStreak = 0
    private var lastNotificationState: String? = null

    private data class RequestParams(
        val provider: String,
        val intervalMs: Long,
        val minDistanceMeters: Float,
        val preferGpsProvider: Boolean,
        val highAccuracy: Boolean
    )

    @Volatile private var currentRequest: RequestParams? = null

    private val providerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            AppLog.i("GpsTracker", "系统定位状态变化: ${intent?.action}")
            mainHandler.post {
                if (destroyed) return@post
                val state = lifecycle.state
                if (state == TrackingLifecycleState.STOPPED ||
                    state == TrackingLifecycleState.STOPPING ||
                    state == TrackingLifecycleState.DESTROYED
                ) return@post
                if (!hasLocationPermission()) {
                    beginStop(clearIntent = true, reason = "permission_lost")
                    return@post
                }
                if (state != TrackingLifecycleState.RUNNING) return@post
                val token = lifecycle.token()
                sampling.requestStrategy(System.currentTimeMillis()) { strategy ->
                    mainHandler.post {
                        if (destroyed || !lifecycle.accepts(token)) return@post
                        if (!hasLocationPermission()) {
                            beginStop(clearIntent = true, reason = "permission_lost")
                            return@post
                        }
                        applyRequest(force = true, strategy = strategy, token = token)
                        publishStatus(active = true)
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunningInProcess = true
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        database = PointDatabase(applicationContext)
        val prefs = getSharedPreferences(STATUS_PREFS, Context.MODE_PRIVATE)
        lastPersistedPausedZoneId = prefs.getString(KEY_PAUSED_ZONE, null)
        val settings = SettingsStore(this)
        currentLat = if (prefs.contains(KEY_CURRENT_LAT)) prefs.getString(KEY_CURRENT_LAT, null)?.toDoubleOrNull() else null
        currentLng = if (prefs.contains(KEY_CURRENT_LNG)) prefs.getString(KEY_CURRENT_LNG, null)?.toDoubleOrNull() else null
        currentAltitude = if (prefs.contains(KEY_CURRENT_ALTITUDE)) prefs.getString(KEY_CURRENT_ALTITUDE, null)?.toDoubleOrNull() else null
        currentFixTime = prefs.getLong(KEY_CURRENT_TIME, 0L)
        val restoredSession = prefs.getString(KEY_SESSION, "").orEmpty()
        val restored: SamplingRuntimeState = restoreSamplingState(prefs, restoredSession)
        val initialTracking = InitialSamplingTracking(
            savedCount = prefs.getInt(KEY_SAVED_COUNT, 0),
            lastFixTimeMs = prefs.getLong(KEY_LAST_FIX, 0L),
            pausedZoneId = prefs.getString(KEY_PAUSED_ZONE, null)
        )
        sampling = SamplingSessionActor(
            initialConfig = settings.gpsSamplingConfig(),
            initialState = restored,
            initialSessionId = prefs.getString(KEY_SESSION, "").orEmpty(),
            initialTracking = initialTracking,
            pointStore = object : SamplingPointStore {
                override fun insertIncremental(points: List<TrackPoint>, sourceId: String): Int =
                    DataOperationLock.withLock { database.insertIncremental(points, sourceId) }

                override fun commitFixState(
                    point: TrackPoint?,
                    sourceId: String,
                    sessionId: String,
                    stateJson: String,
                    stateVersion: Long,
                    nowMs: Long
                ): Int = if (point == null) {
                    DataOperationLock.withLock {
                        database.updateSamplingState(sessionId, stateJson, stateVersion, nowMs, sourceId)
                    }
                    0
                } else {
                    DataOperationLock.withLock {
                        database.insertGpsPointAndSamplingState(
                            point, sourceId, sessionId, stateJson, stateVersion, nowMs
                        ).added
                    }
                }

                override fun persistSamplingState(
                    sourceId: String,
                    sessionId: String,
                    stateJson: String,
                    stateVersion: Long,
                    nowMs: Long
                ) {
                    DataOperationLock.withLock {
                        database.updateSamplingState(sessionId, stateJson, stateVersion, nowMs, sourceId)
                    }
                }

                override fun clearSamplingState(sourceId: String) {
                    DataOperationLock.withLock { database.clearSamplingState(sourceId) }
                }
            },
            sourceId = SOURCE_ID,
            geofencesProvider = {
                DataOperationLock.withLock {
                    database.geofences().filter { it.enabled && it.pauseRecording }
                }
            },
            dispatcher = Dispatchers.IO,
            onSnapshotCommitted = { snapshot -> persistSnapshot(snapshot) },
            onFixProcessed = { result ->
                logFixResult(result)
                mainHandler.post {
                    if (destroyed) return@post
                    val state = lifecycle.state
                    if (state == TrackingLifecycleState.RUNNING) {
                        val snapshot = result.snapshot
                        if (result.error == null &&
                            result.decision?.outcome == FixOutcome.ACCEPTED &&
                            snapshot.lifecycleGeneration == lifecycle.generation &&
                            snapshot.lifecycleSessionId == lifecycle.sessionId
                        ) {
                            currentLat = result.fix.lat
                            currentLng = result.fix.lng
                            currentAltitude = result.fix.altitude?.takeIf { it.isFinite() }
                            currentFixTime = result.fix.timeMs
                        }
                        publishStatus(active = true)
                    }
                }
            },
            onJournal = { records -> appendJournal(records) },
            onError = { stage, t -> AppLog.e("GpsTracker", "采样 Actor 错误 ($stage)", t) }
        )
        singleFixRequests = LocationRequestManager(
            backend = AndroidSingleFixBackend(locationManager, ContextCompat.getMainExecutor(this)),
            scheduler = HandlerDelayScheduler(mainHandler),
            timeoutMs = SINGLE_FIX_TIMEOUT_MS,
            onDuplicateRejected = { active, reason ->
                AppLog.i("GpsTracker", "单次定位请求已在进行中，忽略 reason=$reason active=${active.reason}")
            },
            onTimeout = { token ->
                AppLog.w("GpsTracker", "单次定位超时 request=${token.requestId} reason=${token.reason} provider=${token.provider}")
                if (token.reason == "watchdog") watchdogFailureStreak = (watchdogFailureStreak + 1).coerceAtMost(3)
            },
            onNoLocation = { token ->
                AppLog.w("GpsTracker", "Single fix (${token.reason}) returned no location request=${token.requestId}")
                if (token.reason == "watchdog") watchdogFailureStreak = (watchdogFailureStreak + 1).coerceAtMost(3)
            },
            onError = { stage, t -> AppLog.e("GpsTracker", "单次定位管理错误 ($stage)", t) }
        )
        sampling.configure(
            settings.gpsSamplingConfig(),
            System.currentTimeMillis()
        )
        registerProviderReceiver()
        createNotificationChannel()
    }

    /**
     * P1-6 启动恢复：优先读取 SQLite sampling_state 权威行（session 必须与 KEY_SESSION 匹配）；
     * 没有匹配行但存在旧版 KEY_SAMPLING_STATE 时，校验后一次性迁移写入 sampling_state；
     * 解码失败安全回退初始状态并记日志。KEY_SESSION 为空时 START/RESUME 一律从初始状态开始。
     */
    private fun restoreSamplingState(
        prefs: android.content.SharedPreferences,
        restoredSession: String
    ): SamplingRuntimeState {
        if (restoredSession.isBlank()) return SamplingRuntimeState()
        val record = runCatching {
            DataOperationLock.withLock { database.readSamplingState(SOURCE_ID) }
        }.onFailure { AppLog.e("GpsTracker", "读取 sampling_state 失败，回退初始采样状态", it) }.getOrNull()
        if (record != null && record.sessionId == restoredSession) {
            return decodePersistedState(record.stateJson, stage = "sqlite")
        }
        val legacyJson = prefs.getString(KEY_SAMPLING_STATE, null)
        if (!legacyJson.isNullOrBlank()) {
            val legacyState = runCatching {
                org.json.JSONObject(legacyJson)
                SamplingStateCodec.decode(legacyJson)
            }.onFailure { AppLog.e("GpsTracker", "旧版采样状态 JSON 解码失败，回退初始状态", it) }.getOrNull()
            if (legacyState != null) {
                val nextVersion = (record?.stateVersion ?: 0L) + 1L
                runCatching {
                    DataOperationLock.withLock {
                        database.updateSamplingState(
                            sessionId = restoredSession,
                            stateJson = legacyJson,
                            stateVersion = nextVersion,
                            nowMs = System.currentTimeMillis(),
                            sourceId = SOURCE_ID
                        )
                    }
                }.onFailure { AppLog.e("GpsTracker", "迁移旧版采样状态到 SQLite 失败", it) }
                return legacyState
            }
        }
        if (record != null) {
            AppLog.w("GpsTracker", "sampling_state session 与 KEY_SESSION 不一致，忽略旧行")
        }
        return SamplingRuntimeState()
    }

    private fun decodePersistedState(raw: String?, stage: String): SamplingRuntimeState {
        if (raw.isNullOrBlank()) return SamplingRuntimeState()
        return runCatching {
            org.json.JSONObject(raw)
            SamplingStateCodec.decode(raw)
        }.getOrElse {
            AppLog.e("GpsTracker", "采样状态 JSON 解码失败 ($stage)，回退初始状态", it)
            SamplingRuntimeState()
        }
    }

    private fun registerProviderReceiver() {
        if (providerReceiverRegistered) return
        runCatching {
            val filter = IntentFilter().apply {
                addAction(LocationManager.PROVIDERS_CHANGED_ACTION)
                addAction(LocationManager.MODE_CHANGED_ACTION)
            }
            ContextCompat.registerReceiver(this, providerReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            providerReceiverRegistered = true
        }.onFailure { AppLog.w("GpsTracker", "注册定位状态接收器失败", it) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action != ACTION_STOP) samplingClearedForStop = false
        return when (action) {
            ACTION_STOP -> {
                getSharedPreferences(STATUS_PREFS, Context.MODE_PRIVATE).edit()
                    .putBoolean(KEY_USER_STOPPED, true)
                    .apply()
                beginStop(clearIntent = true, reason = "user_stop")
                START_NOT_STICKY
            }
            ACTION_RECONFIGURE -> handleReconfigure()
            ACTION_GEOFENCES_CHANGED -> handleGeofencesChanged()
            ACTION_SET_HIKE -> handleSetHike(intent)
            ACTION_LANGUAGE_CHANGED -> handleLanguageChanged()
            ACTION_DEBUG_MARK -> handleDebugMark()
            ACTION_START -> handleStart(hikeHighAccuracy = false)
            ACTION_START_HIKE -> handleStart(hikeHighAccuracy = true)
            else -> handleRestoreOrReconfigure(isReconfigure = false)
        }
    }

    private fun newSessionId(): String = "gps_tracker:${UUID.randomUUID()}"

    private fun handleStart(hikeHighAccuracy: Boolean): Int {
        if (!hasLocationPermission()) {
            beginStop(clearIntent = true, reason = "permission_lost")
            return START_NOT_STICKY
        }
        val state = lifecycle.state
        if (state == TrackingLifecycleState.STOPPING || state == TrackingLifecycleState.DESTROYED) {
            return START_NOT_STICKY
        }
        // 徒步高精度是会话级状态：普通开始默认关闭，地图一键入口开始时置为开启。
        getSharedPreferences(STATUS_PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_HIKE_HIGH_ACCURACY, hikeHighAccuracy)
            .apply()
        startForegroundCompat(buildNotification())
        cancelSingleFix("start_new_session")
        cancelPendingWatchdog()
        removeListener()
        val newSession = newSessionId()
        val token = lifecycle.startNewSession(newSession)
        clearRuntimeCoordinates()
        applyNewSession(
            token = token,
            resetGeofence = true,
            resetStats = true,
            clearCurrentLocation = true,
            reason = "start"
        )
        return START_STICKY
    }

    /** Debug 包专用：通知栏“测试标记”写入一条带当前采样上下文的日志，不改变记录状态。 */
    private fun handleDebugMark(): Int {
        if (!BuildConfig.DEBUG) {
            return if (lifecycle.state == TrackingLifecycleState.RUNNING) START_STICKY else START_NOT_STICKY
        }
        val snap = sampling.snapshot()
        AppLog.i(
            "TestMarker",
            "用户点击测试标记 state=${lifecycle.state} session=${lifecycle.sessionId} " +
                "lastFix=${snap.tracking.lastFixTimeMs} saved=${snap.tracking.savedCount} " +
                "geofencePaused=${snap.geofencePausedZoneId ?: "-"} " +
                "strategy=${snap.activeStrategy.summary} currentLat=${currentLat ?: "null"} currentLng=${currentLng ?: "null"}"
        )
        mainHandler.post { Toast.makeText(applicationContext, "已写入测试标记", Toast.LENGTH_SHORT).show() }
        if (lifecycle.state == TrackingLifecycleState.RUNNING) {
            publishStatus(active = true)
            return START_STICKY
        }
        return START_NOT_STICKY
    }

    private fun handleSetHike(intent: Intent?): Int {
        val enabled = intent?.getBooleanExtra(EXTRA_HIKE_ENABLED, false) ?: false
        val state = lifecycle.state
        if (state == TrackingLifecycleState.STOPPED || state == TrackingLifecycleState.STOPPING || state == TrackingLifecycleState.DESTROYED) {
            if (enabled) return handleStart(hikeHighAccuracy = true)
            stopSelf()
            return START_NOT_STICKY
        }
        getSharedPreferences(STATUS_PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_HIKE_HIGH_ACCURACY, enabled)
            .apply()
        if (state == TrackingLifecycleState.RUNNING) {
            applyConfiguration(token = lifecycle.token(), reason = "hike_toggle")
        }
        return START_STICKY
    }

    /** 围栏被删除/禁用/修改后立即解除失效暂停并恢复常规定位策略，不依赖下一次定位点。 */
    private fun handleGeofencesChanged(): Int {
        val state = lifecycle.state
        if (state != TrackingLifecycleState.RUNNING) {
            return if (state == TrackingLifecycleState.STOPPED ||
                state == TrackingLifecycleState.STOPPING ||
                state == TrackingLifecycleState.DESTROYED
            ) START_NOT_STICKY else START_STICKY
        }
        val token = lifecycle.token()
        val enqueued = sampling.syncGeofences(System.currentTimeMillis()) { result ->
            mainHandler.post {
                if (destroyed || lifecycle.state != TrackingLifecycleState.RUNNING || !lifecycle.accepts(token)) return@post
                applyRequest(force = true, strategy = result.snapshot.requestStrategy, token = token)
                publishStatus(active = true)
            }
        }
        if (!enqueued) return START_NOT_STICKY
        return START_STICKY
    }

    private fun handleReconfigure(): Int {
        val prefs = getSharedPreferences(STATUS_PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_DESIRED, false)) {
            stopSelf()
            return START_NOT_STICKY
        }
        return handleRestoreOrReconfigure(isReconfigure = true)
    }

    private fun handleRestoreOrReconfigure(isReconfigure: Boolean): Int {
        val prefs = getSharedPreferences(STATUS_PREFS, Context.MODE_PRIVATE)
        if (!hasLocationPermission()) {
            beginStop(clearIntent = true, reason = "permission_lost")
            return START_NOT_STICKY
        }
        val state = lifecycle.state
        if (state == TrackingLifecycleState.STOPPING || state == TrackingLifecycleState.DESTROYED) {
            return START_NOT_STICKY
        }
        if (state == TrackingLifecycleState.STOPPED &&
            (prefs.getBoolean(KEY_USER_STOPPED, false) ||
                (!prefs.getBoolean(KEY_DESIRED, false) && !isReconfigure))
        ) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundCompat(buildNotification())
        if (state == TrackingLifecycleState.STOPPED) {
            samplingClearedForStop = false
            val storedSession = prefs.getString(KEY_SESSION, "").orEmpty()
            if (storedSession.isBlank()) {
                prefs.edit().putBoolean(KEY_HIKE_HIGH_ACCURACY, false).apply()
                val newSession = newSessionId()
                val token = lifecycle.startNewSession(newSession)
                clearRuntimeCoordinates()
                applyNewSession(
                    token = token,
                    resetGeofence = true,
                    resetStats = true,
                    clearCurrentLocation = true,
                    reason = if (isReconfigure) "reconfigure_restore" else "restore_new_session"
                )
                return START_STICKY
            }
            // 人工暂停已取消：旧版本遗留的 user_paused 状态在恢复时直接转为持续记录，保留原 session。
            val token = lifecycle.restoreSession(storedSession, paused = false)
            sampling.syncLifecycle(token.generation)
            prefs.edit()
                .putBoolean(KEY_DESIRED, true)
                .putBoolean(KEY_USER_PAUSED, false)
                .putBoolean(KEY_USER_STOPPED, false)
                .apply()
            applyConfiguration(token = token, reason = if (isReconfigure) "reconfigure_restore" else "restore")
            return START_STICKY
        }
        if (state == TrackingLifecycleState.RUNNING) {
            if (isReconfigure) {
                applyConfiguration(token = lifecycle.token(), reason = "reconfigure")
            } else {
                // 重复 RESTORE 等价于应用当前配置，不重置 session。
                applyConfiguration(token = lifecycle.token(), reason = "restore_existing")
            }
            return START_STICKY
        }
        return START_NOT_STICKY
    }

    private fun applyNewSession(
        token: LifecycleToken,
        resetGeofence: Boolean,
        resetStats: Boolean,
        clearCurrentLocation: Boolean,
        reason: String
    ) {
        samplingClearedForStop = false
        val prefs = getSharedPreferences(STATUS_PREFS, Context.MODE_PRIVATE)
        val edit = prefs.edit()
        updatePauseHistory(prefs, edit, null)
        edit
            .putBoolean(KEY_DESIRED, true)
            .putBoolean(KEY_USER_PAUSED, false)
            .putBoolean(KEY_USER_STOPPED, false)
            .putString(KEY_SESSION, token.sessionId)
            .remove(KEY_SAMPLING_STATE)
            .remove(KEY_STRATEGY_LABEL)
            .remove(KEY_STATIONARY)
            .remove(KEY_QUALITY_DEGRADED)
            .remove(KEY_PAUSED_ZONE)
            .putBoolean(KEY_PROVIDER_UNAVAILABLE, false)
        if (resetStats) {
            edit.putInt(KEY_SAVED_COUNT, 0).putLong(KEY_LAST_FIX, 0L)
        }
        if (clearCurrentLocation) {
            edit.remove(KEY_CURRENT_LAT).remove(KEY_CURRENT_LNG).remove(KEY_CURRENT_ALTITUDE).remove(KEY_CURRENT_TIME)
        }
        edit.apply()
        val enqueued = sampling.resetSession(
            sessionId = token.sessionId,
            nowMs = System.currentTimeMillis(),
            resetGeofence = resetGeofence,
            resetStats = resetStats,
            lifecycleGeneration = token.generation
        )
        if (!enqueued) {
            beginStop(clearIntent = true, reason = "actor_closed")
            return
        }
        applyConfiguration(token = token, reason = reason)
        publishStatus(active = true)
        ensureHeartbeat()
    }

    private fun applyConfiguration(token: LifecycleToken, reason: String, applyToRequest: Boolean = true) {
        val settings = SettingsStore(this)
        val enqueued = sampling.configure(
            settings.gpsSamplingConfig().copy(hikeHighAccuracyMode = isHikeHighAccuracyActive()),
            System.currentTimeMillis()
        ) { applied ->
            mainHandler.post {
                if (destroyed) return@post
                if (lifecycle.state == TrackingLifecycleState.RUNNING && lifecycle.accepts(token)) {
                    if (applyToRequest) {
                        val hadListener = listener != null
                        applyRequest(force = false, strategy = applied.snapshot.requestStrategy, token = token)
                        if (!hadListener && listener != null) requestSingleFix("service_start", token)
                    }
                    publishStatus(active = true)
                }
            }
        }
        if (!enqueued) {
            beginStop(clearIntent = true, reason = "actor_closed")
            return
        }
        AppLog.i("GpsTracker", "GPS configuration applied reason=$reason session=${token.sessionId}")
        startForegroundCompat(buildNotification())
        publishStatus(active = true)
        ensureHeartbeat()
    }

    private fun ensureHeartbeat() {
        if (heartbeatJob?.isActive == true) return
        heartbeatJob = ioScope.launch {
            while (true) {
                delay(HEARTBEAT_INTERVAL_MS)
                val state = lifecycle.state
                if (state == TrackingLifecycleState.STOPPED ||
                    state == TrackingLifecycleState.STOPPING ||
                    state == TrackingLifecycleState.DESTROYED
                ) return@launch
                if (!hasLocationPermission()) {
                    AppLog.w("GpsTracker", "定位权限已被撤销，停止 GPS 记录")
                    mainHandler.post {
                        if (!destroyed) beginStop(clearIntent = true, reason = "permission_lost")
                    }
                    return@launch
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    shouldStopForMissingBackgroundPermission(
                        hasBackgroundLocationPermission = hasBackgroundLocationPermission(),
                        appInForeground = isAppInForeground()
                    )
                ) {
                    AppLog.w("GpsTracker", "后台定位权限缺失且应用已不在前台，停止 GPS 记录")
                    mainHandler.post {
                        if (!destroyed) beginStop(clearIntent = true, reason = "background_permission_lost")
                    }
                    return@launch
                }
                val token = lifecycle.token()
                if (state != TrackingLifecycleState.RUNNING) continue
                val now = System.currentTimeMillis()
                val guard = SamplingGuard(token.generation, token.sessionId)
                val enqueued = sampling.submitTick(now, guard = guard) { tick ->
                    mainHandler.post {
                        if (destroyed || !lifecycle.accepts(token)) return@post
                        if (!hasLocationPermission()) {
                            beginStop(clearIntent = true, reason = "permission_lost")
                            return@post
                        }
                        applyRequest(force = false, strategy = tick.requestStrategy, token = token)
                        maybeRedetect(now, token)
                        publishStatus(active = true)
                    }
                }
                if (!enqueued) return@launch
            }
        }
    }

    /** 长时间无回调或静止期间定期单次重新定位，防止定位流静默锁死；围栏暂停期间同样需要探测以发现离开围栏。 */
    private fun maybeRedetect(now: Long, token: LifecycleToken) {
        if (lifecycle.state != TrackingLifecycleState.RUNNING || !lifecycle.accepts(token)) return
        val snapshot = sampling.snapshot()
        val geofencePaused = snapshot.geofencePausedZoneId != null
        val req = currentRequest ?: return
        val lastActivity = maxOf(lastCallbackAtMs, listenerSinceMs)
        if (lastActivity <= 0L) return
        val silence = now - lastActivity
        val stationary = snapshot.state.stationary
        val threshold = if (geofencePaused) {
            PauseLocationPolicy.WATCHDOG_SILENCE_MS
        } else {
            DynamicSamplingController.redetectThresholdMs(
                stationary = stationary,
                intervalMs = req.intervalMs,
                noCallbackYet = lastCallbackAtMs <= 0L
            )
        }
        val baseProbeGap = minOf(threshold, STATIONARY_REDETECT_MS)
        val probeGap = if (geofencePaused) {
            PauseLocationPolicy.WATCHDOG_RETRY_MS
        } else {
            WatchdogBackoff.probeGapMs(baseProbeGap, watchdogFailureStreak)
        }
        if (silence >= threshold && now - lastSingleFixAtMs >= probeGap) {
            AppLog.i("GpsTracker", "定位静默 ${silence}ms（阈值 ${threshold}ms，静止=${stationary}，围栏暂停=${geofencePaused}），触发单次重新检测")
            cancelPendingWatchdog()
            val runnable = Runnable {
                pendingWatchdogRunnable = null
                if (destroyed || !lifecycle.accepts(token)) return@Runnable
                requestSingleFix("watchdog", token)
            }
            pendingWatchdogRunnable = runnable
            mainHandler.post(runnable)
        }
    }

    private fun cancelPendingWatchdog() {
        pendingWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingWatchdogRunnable = null
    }

    private fun cancelSingleFix(reason: String) {
        val cancelled = singleFixRequests.cancel()
        if (cancelled != null) {
            AppLog.i("GpsTracker", "取消单次定位 request=${cancelled.requestId} reason=$reason")
        }
    }

    private fun removeListener() {
        listener?.let { runCatching { locationManager.removeUpdates(it) } }
        listener = null
        currentRequest = null
        listenerSinceMs = 0L
    }

    private fun chooseProvider(preferGps: Boolean): String? {
        val fusedSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching { locationManager.allProviders.contains(LocationManager.FUSED_PROVIDER) }.getOrDefault(false)
        val hasFine = hasFineLocationPermission()
        return LocationProviderPolicy.choose(
            preferGps = preferGps,
            hasFineLocation = hasFine,
            fusedSupported = fusedSupported,
            isAvailable = { provider -> runCatching { locationManager.allProviders.contains(provider) }.getOrDefault(false) },
            isEnabled = { provider -> runCatching { locationManager.isProviderEnabled(provider) }.getOrDefault(false) }
        )
    }

    private fun desiredRequest(strategy: SamplingStrategy): RequestParams? {
        val geofencePaused = sampling.snapshot().geofencePausedZoneId != null
        val preferGps = PauseLocationPolicy.preferGpsProvider(strategy.preferGpsProvider, geofencePaused)
        val provider = chooseProvider(preferGps) ?: return null
        // 前台可见时缩短定位回调间隔，让当前位置标记及时移动；是否落库仍由采样 Actor 的速度档位门控。
        // 围栏暂停时保持高精度以确认真实启动 GNSS/fused：后台 60 秒稀疏确认，回到前台临时缩短为 5 秒。
        val appInForeground = isAppInForeground()
        return RequestParams(
            provider = provider,
            intervalMs = PauseLocationPolicy.intervalMs(strategy.intervalMs, appInForeground, geofencePaused),
            minDistanceMeters = PauseLocationPolicy.minDistanceMeters(strategy.minDistanceMeters.toFloat(), appInForeground, geofencePaused),
            preferGpsProvider = preferGps,
            highAccuracy = PauseLocationPolicy.useHighAccuracy(geofencePaused)
        )
    }

    /** 只有 provider / interval / minDistance 确实变化时才重新注册定位监听。 */
    private fun applyRequest(force: Boolean, strategy: SamplingStrategy, token: LifecycleToken? = null) {
        if (lifecycle.state != TrackingLifecycleState.RUNNING) return
        if (token != null && !lifecycle.accepts(token)) return
        if (!hasLocationPermission()) {
            beginStop(clearIntent = true, reason = "permission_lost")
            return
        }
        val desired = desiredRequest(strategy)
        if (desired == null) {
            if (!providerUnavailable) {
                providerUnavailable = true
                AppLog.w("GpsTracker", "没有可用的定位提供者，等待系统定位恢复")
            }
            removeListener()
            getSharedPreferences(STATUS_PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_PROVIDER_UNAVAILABLE, true).apply()
            return
        }
        if (!force && listener != null && desired == currentRequest) return
        listener?.let { runCatching { locationManager.removeUpdates(it) } }
        listener = null
        val listenerToken = lifecycle.token()
        val newListener = LocationListener { location -> onLocation(location, listenerToken, "listener") }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val request = LocationRequest.Builder(desired.intervalMs.coerceAtLeast(0L))
                    .setQuality(if (desired.highAccuracy) LocationRequest.QUALITY_HIGH_ACCURACY else LocationRequest.QUALITY_BALANCED_POWER_ACCURACY)
                    .setMinUpdateDistanceMeters(desired.minDistanceMeters.coerceAtLeast(0f))
                    // 不额外限流系统投递；真正落点仍由采样 Actor 的间隔/距离闸门把关。
                    .setMinUpdateIntervalMillis(0L)
                    .build()
                locationManager.requestLocationUpdates(
                    desired.provider, request, ContextCompat.getMainExecutor(this), newListener
                )
            } else {
                locationManager.requestLocationUpdates(
                    desired.provider, desired.intervalMs, desired.minDistanceMeters, newListener, Looper.getMainLooper()
                )
            }
            listener = newListener
            currentRequest = desired
            listenerSinceMs = System.currentTimeMillis()
            watchdogFailureStreak = 0
            providerUnavailable = false
            getSharedPreferences(STATUS_PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_PROVIDER_UNAVAILABLE, false).apply()
            val quality = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (desired.highAccuracy) "high_accuracy" else "balanced"
            } else "legacy"
            AppLog.i("GpsTracker", "Location request updated provider=${desired.provider} quality=$quality interval=${desired.intervalMs}ms distance=${desired.minDistanceMeters}m live=${isAppInForeground()} strategy=${strategy.id} label=${strategy.summary}")
        } catch (se: SecurityException) {
            AppLog.e("GpsTracker", "定位权限已丢失", se)
            removeListener()
            beginStop(clearIntent = true, reason = "permission_lost")
        } catch (t: Throwable) {
            AppLog.e("GpsTracker", "注册定位请求失败", t)
            removeListener()
            providerUnavailable = true
            getSharedPreferences(STATUS_PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_PROVIDER_UNAVAILABLE, true).apply()
        }
    }

    private fun onLocation(location: Location, token: LifecycleToken, source: String) {
        if (!lifecycle.accepts(token)) {
            AppLog.i("GpsTracker", "丢弃过期定位回调 source=$source generation=${token.generation} session=${token.sessionId} state=${lifecycle.state}")
            return
        }
        if (!hasLocationPermission()) {
            beginStop(clearIntent = true, reason = "permission_lost")
            return
        }
        val now = System.currentTimeMillis()
        lastCallbackAtMs = now
        watchdogFailureStreak = 0
        val fix = GpsFix(
            timeMs = location.time,
            lat = location.latitude,
            lng = location.longitude,
            accuracyMeters = if (location.hasAccuracy()) location.accuracy.toDouble() else null,
            speedMps = if (location.hasSpeed()) location.speed.toDouble() else null,
            speedAccuracyMps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && location.hasSpeedAccuracy()) {
                location.speedAccuracyMetersPerSecond.toDouble()
            } else null,
            altitude = if (location.hasAltitude()) location.altitude else null,
            provider = location.provider
        )
        // 当前位置只由采样器 ACCEPTED 的结果在 onFixProcessed 中更新；
        // 被 Gate A/B 拒绝或重复时间戳的定位不得移动界面标记。
        val guard = SamplingGuard(token.generation, token.sessionId)
        if (!sampling.submitFix(fix, now, guard = guard)) {
            AppLog.w("GpsTracker", "采样 Actor 已关闭，忽略定位 time=${fix.timeMs}")
        }
    }

    private fun logFixResult(result: SamplingFixResult) {
        val decision = result.decision
        result.error?.let {
            AppLog.e("GpsTracker", "Failed to save GPS location time=${result.fix.timeMs}", it)
            return
        }
        if (decision == null) return
        if (decision.outcome == FixOutcome.ACCEPTED) {
            if (result.saved) {
                AppLog.i("GpsTracker", "Saved point time=${result.fix.timeMs} ${AppLog.redactCoordinate(result.fix.lat, result.fix.lng)} acc=${result.fix.accuracyMeters} speedKmh=${decision.smoothedSpeedKmh} strategy=${decision.strategy.id} zone=${decision.zoneIndex} stationary=${decision.stationary} degraded=${decision.qualityDegraded}")
            } else if (decision.shouldSave && result.geofencePaused) {
                AppLog.i("GpsTracker", "Save suppressed by pause geofence=${result.geofencePaused} time=${result.fix.timeMs}")
            }
        } else {
            AppLog.i("GpsTracker", "Fix ${decision.outcome} reasons=${decision.reasons} time=${result.fix.timeMs} acc=${result.fix.accuracyMeters} speed=${result.fix.speedMps} speedAcc=${result.fix.speedAccuracyMps}")
        }
    }

    private fun persistSnapshot(snapshot: SamplingSnapshot) {
        if (destroyed || samplingClearedForStop) return
        val expectedSession = lifecycle.sessionId
        val expectedGeneration = lifecycle.generation
        if (expectedSession.isEmpty() ||
            snapshot.lifecycleSessionId != expectedSession ||
            snapshot.lifecycleGeneration != expectedGeneration
        ) return
        val prefs = getSharedPreferences(STATUS_PREFS, Context.MODE_PRIVATE)
        val tracking = snapshot.tracking
        val edit = prefs.edit()
            .putString(KEY_SAMPLING_STATE, SamplingStateCodec.encode(snapshot.state))
            .putString(KEY_STRATEGY_LABEL, snapshot.activeStrategy.summary)
            .putBoolean(KEY_STATIONARY, snapshot.state.stationary)
            .putBoolean(KEY_QUALITY_DEGRADED, snapshot.state.qualityDegraded)
            .putLong(KEY_LAST_FIX, tracking.lastFixTimeMs)
            .putInt(KEY_SAVED_COUNT, tracking.savedCount)
            .putString(KEY_SESSION, snapshot.lifecycleSessionId)
        val zoneId = tracking.geofencePausedZoneId
        updatePauseHistory(prefs, edit, zoneId)
        if (zoneId != null) edit.putString(KEY_PAUSED_ZONE, zoneId) else edit.remove(KEY_PAUSED_ZONE)
        if (snapshot.state.lastSavedTimeMs > 0L && snapshot.state.lastSavedLat != null && snapshot.state.lastSavedLng != null) {
            edit.putString(KEY_LAST_SAVED_LAT, snapshot.state.lastSavedLat.toString())
                .putString(KEY_LAST_SAVED_LNG, snapshot.state.lastSavedLng.toString())
                .putLong(KEY_LAST_SAVED_TIME, snapshot.state.lastSavedTimeMs)
        }
        edit.apply()
    }

    /** 围栏暂停开始/结束时记录时间段，供时间轴把它当作普通停留地点展示。 */
    private fun updatePauseHistory(
        prefs: android.content.SharedPreferences,
        edit: android.content.SharedPreferences.Editor,
        newZoneId: String?
    ) {
        val previousZoneId = lastPersistedPausedZoneId
        if (newZoneId == previousZoneId) return
        val now = System.currentTimeMillis()
        val raw = prefs.getString(KEY_GEOFENCE_PAUSE_PERIODS, null)
        val updated = when {
            newZoneId != null -> {
                val zone = runCatching {
                    DataOperationLock.withLock { database.geofences().firstOrNull { it.id == newZoneId } }
                }.getOrNull()
                if (zone != null) GeofencePauseHistory.open(raw, zone, now) else null
            }
            previousZoneId != null -> GeofencePauseHistory.close(raw, now)
            else -> null
        }
        if (updated != null) edit.putString(KEY_GEOFENCE_PAUSE_PERIODS, updated)
        lastPersistedPausedZoneId = newZoneId
    }

    private fun appendJournal(records: List<RejectedFixRecord>) {
        if (records.isEmpty()) return
        try {
            val dir = File(filesDir, "gps_tracker").apply { if (!exists()) mkdirs() }
            val file = File(dir, "rejected_fixes.jsonl")
            if (file.exists() && file.length() > MAX_JOURNAL_BYTES) {
                val rotated = File(dir, "rejected_fixes.1.jsonl")
                if (rotated.exists()) rotated.delete()
                runCatching { file.renameTo(rotated) }
            }
            val text = records.joinToString(separator = "") { it.toJson().toString() + "\n" }
            file.appendText(text)
        } catch (t: Throwable) {
            AppLog.e("GpsTracker", "写入异常定位日志失败", t)
        }
    }

    /** 请求一次即时定位：仅在开始记录、定位静默看门狗或静止定期复检时调用。 */
    private fun requestSingleFix(reason: String, token: LifecycleToken) {
        if (!lifecycle.accepts(token)) return
        if (!hasLocationPermission()) {
            beginStop(clearIntent = true, reason = "permission_lost")
            return
        }
        val snapshot = sampling.snapshot()
        val geofencePaused = snapshot.geofencePausedZoneId != null
        val strategy = snapshot.requestStrategy
        // 围栏暂停时看门狗改用 GPS 单次定位，绕过 fused 对低功耗请求的延迟投递，确保能确认离开围栏。
        val provider = if (reason == "watchdog" && geofencePaused) {
            chooseProvider(preferGps = true) ?: currentRequest?.provider ?: chooseProvider(strategy.preferGpsProvider)
        } else {
            currentRequest?.provider ?: chooseProvider(strategy.preferGpsProvider)
        } ?: return
        val now = System.currentTimeMillis()
        val started = singleFixRequests.request(
            provider = provider,
            lifecycleGeneration = token.generation,
            sessionId = token.sessionId,
            reason = reason
        ) { location, requestToken ->
            val locationToken = LifecycleToken(
                generation = requestToken.lifecycleGeneration,
                sessionId = requestToken.sessionId,
                requestId = requestToken.requestId
            )
            AppLog.i("GpsTracker", "Single fix (${requestToken.reason}) provider=${location.provider} ageMs=${(System.currentTimeMillis() - location.time).coerceAtLeast(0L)}")
            onLocation(location, locationToken, "single:${requestToken.reason}")
        }
        if (started) lastSingleFixAtMs = now
    }

    private fun isHikeHighAccuracyActive(): Boolean =
        getSharedPreferences(STATUS_PREFS, Context.MODE_PRIVATE).getBoolean(KEY_HIKE_HIGH_ACCURACY, false)

    private fun notificationStateKey(): String {
        val snap = sampling.snapshot()
        return when {
            providerUnavailable -> "unavailable"
            // 地理围栏优先级最高：围栏暂停期间即使徒步高精度会话开启，通知仍显示暂停中。
            snap.geofencePausedZoneId != null -> "paused"
            isHikeHighAccuracyActive() -> "hike"
            else -> "recording"
        }
    }

    private fun buildNotification(): Notification {
        val brand = TimelineVoyagerLocale.brand(this)
        val stateText = when (notificationStateKey()) {
            "unavailable" -> TimelineVoyagerLocale.tr(this, "等待定位服务", "Waiting for location")
            "paused" -> TimelineVoyagerLocale.tr(this, "暂停中", "Paused")
            "hike" -> TimelineVoyagerLocale.tr(this, "高精度记录中", "High-accuracy recording")
            else -> TimelineVoyagerLocale.tr(this, "记录中", "Recording")
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("$brand $stateText")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setNumber(0)
            .setBadgeIconType(NotificationCompat.BADGE_ICON_NONE)
            .setShowWhen(false)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun handleLanguageChanged(): Int {
        createNotificationChannel()
        if (destroyed || lifecycle.state != TrackingLifecycleState.RUNNING) return START_STICKY
        lastNotificationState = notificationStateKey()
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
        return START_STICKY
    }

    /**
     * 通知在“记录中 / 暂停中 / 等待定位服务”状态切换时刷新；
     * 处于围栏暂停期间由心跳强制重发同一持续通知（setOnlyAlertOnce + 静默通道），
     * 即使系统或桌面误清理了通知也会自动恢复，确保暂停时仍能确认服务存活。
     */
    private fun refreshNotification(force: Boolean = false) {
        if (destroyed || lifecycle.state != TrackingLifecycleState.RUNNING) return
        val state = notificationStateKey()
        if (!force && state == lastNotificationState) return
        lastNotificationState = state
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else startForeground(NOTIFICATION_ID, notification)
        lastNotificationState = notificationStateKey()
    }

    private fun hasFineLocationPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun hasLocationPermission() =
        hasFineLocationPermission() ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun hasBackgroundLocationPermission() =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** 只有应用进程确实不再处于前台（无可见 Activity）且缺少后台定位权限时才停止，避免前台可用时误停。 */
    private fun isAppInForeground(): Boolean {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return true
        val importance = runCatching {
            am.runningAppProcesses?.firstOrNull { it.pid == android.os.Process.myPid() }?.importance
        }.getOrNull() ?: return true
        return importance < ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val name = "${TimelineVoyagerLocale.brand(this)} ${TimelineVoyagerLocale.tr(this, "位置记录", "Location tracking")}"
            val channel = NotificationChannel(CHANNEL_ID, name, NotificationManager.IMPORTANCE_LOW).apply {
                description = TimelineVoyagerLocale.tr(this@LocationTrackingService, "GPS 位置记录状态", "GPS location tracking status")
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            // 旧渠道曾带角标能力，升级后尽力移除；删除失败不能影响定位服务启动。
            runCatching {
                if (nm.getNotificationChannel(LEGACY_CHANNEL_ID) != null) {
                    nm.deleteNotificationChannel(LEGACY_CHANNEL_ID)
                }
            }
            // 前台服务运行期间系统禁止删除正在使用的通知渠道；同 ID 重新 create 即可更新渠道名称。
            nm.createNotificationChannel(channel)
        }
    }

    private fun publishStatus(active: Boolean, includeSampling: Boolean = true) {
        val snap = sampling.snapshot()
        val prefs = getSharedPreferences(STATUS_PREFS, Context.MODE_PRIVATE)
        val edit = prefs.edit()
            .putBoolean(KEY_ACTIVE, active)
            .putBoolean(KEY_USER_PAUSED, false)
            .putLong(KEY_HEARTBEAT, if (active) System.currentTimeMillis() else 0L)
            .putLong(KEY_LAST_FIX, snap.tracking.lastFixTimeMs)
            .putInt(KEY_SAVED_COUNT, snap.tracking.savedCount)
            .putBoolean(KEY_PROVIDER_UNAVAILABLE, active && providerUnavailable)
        if (includeSampling) {
            edit.putString(KEY_STRATEGY_LABEL, snap.activeStrategy.summary)
                .putBoolean(KEY_STATIONARY, snap.state.stationary)
                .putBoolean(KEY_QUALITY_DEGRADED, snap.state.qualityDegraded)
        } else {
            edit.remove(KEY_STRATEGY_LABEL).remove(KEY_STATIONARY).remove(KEY_QUALITY_DEGRADED)
        }
        if (currentLat != null && currentLng != null) {
            edit.putString(KEY_CURRENT_LAT, currentLat.toString())
                .putString(KEY_CURRENT_LNG, currentLng.toString())
                .putLong(KEY_CURRENT_TIME, currentFixTime)
            if (currentAltitude != null) edit.putString(KEY_CURRENT_ALTITUDE, currentAltitude.toString())
            else edit.remove(KEY_CURRENT_ALTITUDE)
        }
        edit.apply()
        val strategyLabel = if (includeSampling) snap.activeStrategy.summary else ""
        val stationary = includeSampling && snap.state.stationary
        val qualityDegraded = includeSampling && snap.state.qualityDegraded
        val geofencePaused = includeSampling && snap.geofencePausedZoneId != null
        sendBroadcast(Intent(ACTION_STATUS).setPackage(packageName).apply {
            putExtra(EXTRA_ACTIVE, active)
            putExtra(EXTRA_LAST_FIX, snap.tracking.lastFixTimeMs)
            putExtra(EXTRA_SAVED_COUNT, snap.tracking.savedCount)
            putExtra(EXTRA_CURRENT_LAT, currentLat ?: Double.NaN)
            putExtra(EXTRA_CURRENT_LNG, currentLng ?: Double.NaN)
            putExtra(EXTRA_CURRENT_ALTITUDE, currentAltitude ?: Double.NaN)
            putExtra(EXTRA_CURRENT_TIME, currentFixTime)
            putExtra(EXTRA_LAST_SAVED_LAT, prefs.getString(KEY_LAST_SAVED_LAT, null)?.toDoubleOrNull() ?: Double.NaN)
            putExtra(EXTRA_LAST_SAVED_LNG, prefs.getString(KEY_LAST_SAVED_LNG, null)?.toDoubleOrNull() ?: Double.NaN)
            putExtra(EXTRA_LAST_SAVED_TIME, prefs.getLong(KEY_LAST_SAVED_TIME, 0L))
            putExtra(EXTRA_PAUSED, false)
            putExtra(EXTRA_GEOFENCE_PAUSED, geofencePaused)
            putExtra(EXTRA_HIKE_HIGH_ACCURACY, active && isHikeHighAccuracyActive())
            putExtra(EXTRA_STRATEGY_LABEL, strategyLabel)
            putExtra(EXTRA_STATIONARY, stationary)
            putExtra(EXTRA_QUALITY_DEGRADED, qualityDegraded)
            putExtra(EXTRA_PROVIDER_UNAVAILABLE, active && providerUnavailable)
        })
        if (active) refreshNotification(force = geofencePaused)
    }

    private fun clearRuntimeCoordinates() {
        currentLat = null
        currentLng = null
        currentAltitude = null
        currentFixTime = 0L
        lastCallbackAtMs = 0L
        lastSingleFixAtMs = 0L
        watchdogFailureStreak = 0
    }

    /** 统一停止入口：STOP/权限丢失后的迟到回调与 watchdog 均由 generation/state 拒绝。 */
    private fun beginStop(clearIntent: Boolean, reason: String) {
        val stopGeneration = lifecycle.beginStopping() ?: return
        AppLog.i("GpsTracker", "GPS tracking stopping reason=$reason generation=$stopGeneration clearIntent=$clearIntent")
        cancelSingleFix("stop:$reason")
        cancelPendingWatchdog()
        heartbeatJob?.cancel()
        heartbeatJob = null
        removeListener()
        if (clearIntent) {
            samplingClearedForStop = true
            getSharedPreferences(STATUS_PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_DESIRED, false)
                .putBoolean(KEY_ACTIVE, false)
                .apply()
        }
        publishStatus(active = false, includeSampling = !clearIntent)
        val syncEnqueued = sampling.syncLifecycle(stopGeneration)
        val drainEnqueued = if (syncEnqueued) {
            sampling.drainPendingSuspect(System.currentTimeMillis()) { drained ->
                drained.record?.let { record ->
                    AppLog.i("GpsTracker", "Discarded unresolved pending suspect before confirmation time=${record.timeMs} ${AppLog.redactCoordinate(record.lat, record.lng)} reasons=${record.reasons}")
                    appendJournal(listOf(record))
                }
                if (clearIntent) {
                    val clearEnqueued = sampling.clearPersistedState {
                        mainHandler.post { finishStop(stopGeneration, clearIntent) }
                    }
                    if (!clearEnqueued) mainHandler.post { finishStop(stopGeneration, clearIntent) }
                } else {
                    mainHandler.post { finishStop(stopGeneration, clearIntent) }
                }
            }
        } else false
        if (!drainEnqueued) {
            mainHandler.post { finishStop(stopGeneration, clearIntent) }
        }
    }

    private fun finishStop(stopGeneration: Long, clearIntent: Boolean) {
        if (destroyed) return
        if (!lifecycle.markStopped(stopGeneration)) return
        stopTracking(clearIntent)
        stopSelf()
    }

    private fun stopTracking(clearIntent: Boolean) {
        removeListener()
        cancelPendingWatchdog()
        cancelSingleFix("stop_tracking")
        heartbeatJob?.cancel()
        heartbeatJob = null
        if (clearIntent) {
            samplingClearedForStop = true
            val prefs = getSharedPreferences(STATUS_PREFS, Context.MODE_PRIVATE)
            val edit = prefs.edit()
            updatePauseHistory(prefs, edit, null)
            edit.putBoolean(KEY_DESIRED, false).putBoolean(KEY_USER_PAUSED, false)
                .putBoolean(KEY_PROVIDER_UNAVAILABLE, false)
                .remove(KEY_SESSION).remove(KEY_PAUSED_ZONE).remove(KEY_HIKE_HIGH_ACCURACY)
                .remove(KEY_SAMPLING_STATE).remove(KEY_STRATEGY_LABEL).remove(KEY_STATIONARY).remove(KEY_QUALITY_DEGRADED)
                .apply()
        }
        publishStatus(active = false, includeSampling = !clearIntent)
        AppLog.i("GpsTracker", "GPS tracking stopped")
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        lifecycle.destroy()
        destroyed = true
        cancelSingleFix("destroy")
        cancelPendingWatchdog()
        removeListener()
        heartbeatJob?.cancel()
        heartbeatJob = null
        if (providerReceiverRegistered) {
            runCatching { unregisterReceiver(providerReceiver) }
            providerReceiverRegistered = false
        }
        val actorTerminated = if (::sampling.isInitialized) {
            sampling.shutdown()
            runBlocking {
                withTimeoutOrNull(ACTOR_DESTROY_TIMEOUT_MS) {
                    sampling.awaitTermination()
                    true
                } ?: false
            }
        } else true
        if (::database.isInitialized) {
            if (actorTerminated) {
                runCatching { database.close() }
            } else {
                AppLog.w("GpsTracker", "采样 Actor 关闭超时，跳过数据库关闭以避免并发写入期间破坏连接")
            }
        }
        if (::sampling.isInitialized) {
            runCatching { publishStatus(active = false, includeSampling = !samplingClearedForStop) }
        }
        ioScope.cancel()
        isRunningInProcess = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        /** 当前进程内服务是否真的存活；仅凭 heartbeat/active 判断会在强制停止后 90 秒内误判为在线。 */
        @Volatile var isRunningInProcess: Boolean = false
            private set
        const val ACTION_STOP = GpsTrackerFeature.ACTION_STOP
        const val ACTION_STATUS = GpsTrackerFeature.STATUS_ACTION
        const val EXTRA_ACTIVE = "active"
        const val EXTRA_LAST_FIX = "last_fix"
        const val EXTRA_SAVED_COUNT = "saved_count"
        const val EXTRA_PAUSED = "paused"
        const val EXTRA_GEOFENCE_PAUSED = "geofence_paused"
        const val EXTRA_HIKE_HIGH_ACCURACY = "hike_high_accuracy"
        const val EXTRA_CURRENT_LAT = "current_lat"
        const val EXTRA_CURRENT_LNG = "current_lng"
        const val EXTRA_CURRENT_ALTITUDE = "current_altitude"
        const val EXTRA_CURRENT_TIME = "current_time"
        const val EXTRA_LAST_SAVED_LAT = "last_saved_lat"
        const val EXTRA_LAST_SAVED_LNG = "last_saved_lng"
        const val EXTRA_LAST_SAVED_TIME = "last_saved_time"
        const val EXTRA_STRATEGY_LABEL = "strategy_label"
        const val EXTRA_STATIONARY = "stationary_detected"
        const val EXTRA_QUALITY_DEGRADED = "quality_degraded"
        const val EXTRA_PROVIDER_UNAVAILABLE = "provider_unavailable"
        const val STATUS_PREFS = "gps_tracker_state"
        const val KEY_ACTIVE = "active"
        const val KEY_LAST_FIX = "last_fix"
        const val KEY_SAVED_COUNT = "saved_count"
        const val KEY_DESIRED = "desired"
        const val KEY_SESSION = "session_segment"
        const val KEY_HEARTBEAT = "service_heartbeat"
        const val KEY_PAUSED_ZONE = "paused_geofence_id"
        const val KEY_GEOFENCE_PAUSE_PERIODS = "geofence_pause_periods"
        /** 徒步高精度会话开关（仅当前记录会话有效，停止记录时清除）。 */
        const val KEY_HIKE_HIGH_ACCURACY = "hike_high_accuracy_active"
        /** 仅用于兼容旧版本遗留的暂停标记；恢复时自动转为持续记录并清除。 */
        const val KEY_USER_PAUSED = "user_paused"
        /** 用户主动点击停止后的持久标记：重新打开应用/权限回调不得自动开始新记录，仅显式 START 清除。 */
        const val KEY_USER_STOPPED = "user_stopped"
        const val KEY_CURRENT_LAT = "current_lat"
        const val KEY_CURRENT_LNG = "current_lng"
        const val KEY_CURRENT_ALTITUDE = "current_altitude"
        const val KEY_CURRENT_TIME = "current_time"
        const val KEY_LAST_SAVED_LAT = "last_saved_lat"
        const val KEY_LAST_SAVED_LNG = "last_saved_lng"
        const val KEY_LAST_SAVED_TIME = "last_saved_time"
        const val KEY_SAMPLING_STATE = "sampling_state_json"
        const val KEY_STRATEGY_LABEL = "sampling_strategy_label"
        const val KEY_STATIONARY = "sampling_stationary"
        const val KEY_QUALITY_DEGRADED = "sampling_quality_degraded"
        const val KEY_PROVIDER_UNAVAILABLE = "provider_unavailable"
        const val ACTION_START = GpsTrackerFeature.ACTION_START
        const val ACTION_START_HIKE = GpsTrackerFeature.ACTION_START_HIKE
        const val ACTION_SET_HIKE = GpsTrackerFeature.ACTION_SET_HIKE
        const val EXTRA_HIKE_ENABLED = GpsTrackerFeature.EXTRA_HIKE_ENABLED
        const val ACTION_RECONFIGURE = GpsTrackerFeature.ACTION_RECONFIGURE
        const val ACTION_GEOFENCES_CHANGED = GpsTrackerFeature.ACTION_GEOFENCES_CHANGED
        const val ACTION_LANGUAGE_CHANGED = "com.timelinevoyager.app.action.LANGUAGE_CHANGED"
        const val ACTION_DEBUG_MARK = GpsTrackerFeature.ACTION_DEBUG_MARK
        const val ACTION_RESTORE = GpsTrackerFeature.ACTION_RESTORE
        private const val CHANNEL_ID = "gps_tracking_v2"
        private const val LEGACY_CHANNEL_ID = "gps_tracking"
        private const val NOTIFICATION_ID = 7812
        private const val SOURCE_ID = "gps_tracker"
        internal fun shouldStopForMissingBackgroundPermission(
            hasBackgroundLocationPermission: Boolean,
            appInForeground: Boolean
        ): Boolean = !hasBackgroundLocationPermission && !appInForeground

        private const val HEARTBEAT_INTERVAL_MS = 15_000L
        private const val STATIONARY_REDETECT_MS = 120_000L
        private const val SINGLE_FIX_TIMEOUT_MS = 30_000L
        private const val MAX_JOURNAL_BYTES = 512_000L
        private const val ACTOR_DESTROY_TIMEOUT_MS = 2_500L
    }
}