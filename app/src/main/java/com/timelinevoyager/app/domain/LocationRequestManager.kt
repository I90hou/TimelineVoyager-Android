// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.domain

/** 单次定位后端抽象：生产环境由 LocationManager 实现，测试使用 fake。 */
fun interface SingleFixBackend<T> {
    fun request(provider: String, callback: (T?) -> Unit): SingleFixCancelHandle
}

fun interface SingleFixCancelHandle {
    fun cancel()
}

/** 单次定位超时调度抽象。 */
fun interface DelayScheduler {
    fun postDelayed(delayMs: Long, task: () -> Unit): SingleFixCancelHandle
}

data class SingleFixRequestToken(
    val requestId: Long,
    val lifecycleGeneration: Long,
    val sessionId: String,
    val provider: String,
    val reason: String
)

/**
 * 单次定位请求管理器：同一时刻只允许一个 in-flight 请求，保存取消句柄并管理超时。
 * 只有当前 requestId 的回调才会交付；取消/超时/旧请求的迟到回调一律丢弃。
 */
class LocationRequestManager<T>(
    private val backend: SingleFixBackend<T>,
    private val scheduler: DelayScheduler,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val onDuplicateRejected: (SingleFixRequestToken, String) -> Unit = { _, _ -> },
    private val onTimeout: (SingleFixRequestToken) -> Unit = {},
    private val onNoLocation: (SingleFixRequestToken) -> Unit = {},
    private val onError: (String, Throwable) -> Unit = { _, _ -> }
) {
    private data class ActiveRequest<T>(
        val token: SingleFixRequestToken,
        val callback: (T, SingleFixRequestToken) -> Unit,
        var timeoutHandle: SingleFixCancelHandle? = null,
        var cancelHandle: SingleFixCancelHandle? = null
    )

    private val lock = Any()
    private var nextRequestId = 0L
    private var active: ActiveRequest<T>? = null

    fun hasInFlight(): Boolean = synchronized(lock) { active != null }

    fun activeToken(): SingleFixRequestToken? = synchronized(lock) { active?.token }

    fun request(
        provider: String,
        lifecycleGeneration: Long,
        sessionId: String,
        reason: String,
        callback: (T, SingleFixRequestToken) -> Unit
    ): Boolean {
        val entry: ActiveRequest<T>
        val duplicate: SingleFixRequestToken?
        synchronized(lock) {
            val current = active
            if (current != null) {
                duplicate = current.token
                entry = current
            } else {
                duplicate = null
                val id = nextRequestId + 1
                nextRequestId = id
                val token = SingleFixRequestToken(
                    requestId = id,
                    lifecycleGeneration = lifecycleGeneration,
                    sessionId = sessionId,
                    provider = provider,
                    reason = reason
                )
                entry = ActiveRequest(token, callback)
                active = entry
            }
        }
        if (duplicate != null) {
            runCatching { onDuplicateRejected(duplicate, reason) }
                .onFailure { onError("single_fix_duplicate_callback", it) }
            return false
        }

        val requestId = entry.token.requestId
        val timeoutHandle = try {
            scheduler.postDelayed(timeoutMs) { handleTimeout(requestId) }
        } catch (t: Throwable) {
            clearIfActive(requestId, cancelHandles = false)
            onError("single_fix_schedule_timeout_failed", t)
            return false
        }
        synchronized(lock) {
            if (active?.token?.requestId == requestId) entry.timeoutHandle = timeoutHandle
            else timeoutHandle.cancel()
        }

        val handle = try {
            backend.request(provider) { location -> deliver(requestId, location) }
        } catch (t: Throwable) {
            val removed = clearIfActive(requestId, cancelHandles = true)
            if (removed == null) timeoutHandle.cancel()
            onError("single_fix_request_failed", t)
            return false
        }
        synchronized(lock) {
            if (active?.token?.requestId == requestId) entry.cancelHandle = handle
            else handle.cancel()
        }
        return true
    }

    /** 取消当前 in-flight 请求；回调不会触发。 */
    fun cancel(): SingleFixRequestToken? {
        val entry: ActiveRequest<T>
        synchronized(lock) {
            entry = active ?: return null
            active = null
        }
        runCatching { entry.timeoutHandle?.cancel() }
        runCatching { entry.cancelHandle?.cancel() }
        return entry.token
    }

    private fun deliver(requestId: Long, location: T?) {
        val entry: ActiveRequest<T>
        synchronized(lock) {
            val current = active ?: return
            if (current.token.requestId != requestId) return
            entry = current
            active = null
        }
        runCatching { entry.timeoutHandle?.cancel() }
        runCatching { entry.cancelHandle?.cancel() }
        if (location == null) {
            runCatching { onNoLocation(entry.token) }
                .onFailure { onError("single_fix_no_location_callback", it) }
        } else {
            runCatching { entry.callback(location, entry.token) }
                .onFailure { onError("single_fix_callback", it) }
        }
    }

    private fun handleTimeout(requestId: Long) {
        val entry = clearIfActive(requestId, cancelHandles = true) ?: return
        runCatching { onTimeout(entry.token) }
            .onFailure { onError("single_fix_timeout_callback", it) }
    }

    private fun clearIfActive(requestId: Long, cancelHandles: Boolean): ActiveRequest<T>? {
        val entry: ActiveRequest<T>
        synchronized(lock) {
            val current = active ?: return null
            if (current.token.requestId != requestId) return null
            entry = current
            active = null
        }
        if (cancelHandles) {
            runCatching { entry.timeoutHandle?.cancel() }
            runCatching { entry.cancelHandle?.cancel() }
        }
        return entry
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 20_000L
    }
}

/** 定位提供者选择策略：只返回系统已启用的 provider，不回退 disabled provider。 */
object LocationProviderPolicy {
    const val GPS = "gps"
    const val FUSED = "fused"
    const val NETWORK = "network"

    fun candidates(preferGps: Boolean, hasFineLocation: Boolean, fusedSupported: Boolean): List<String> {
        val list = ArrayList<String>(3)
        if (preferGps) {
            if (hasFineLocation) list.add(GPS)
            if (fusedSupported) list.add(FUSED)
            list.add(NETWORK)
        } else {
            if (fusedSupported) list.add(FUSED)
            if (hasFineLocation) list.add(GPS)
            list.add(NETWORK)
        }
        return list
    }

    fun choose(
        preferGps: Boolean,
        hasFineLocation: Boolean,
        fusedSupported: Boolean,
        isAvailable: (String) -> Boolean,
        isEnabled: (String) -> Boolean
    ): String? = candidates(preferGps, hasFineLocation, fusedSupported).firstOrNull { provider ->
        runCatching { isAvailable(provider) && isEnabled(provider) }.getOrDefault(false)
    }
}

/**
 * 界面实时显示与轨迹落库解耦：
 * 应用在前台可见时用较短间隔获取 fused 定位，仅用于刷新“当前位置”标记；
 * 后台时恢复速度档位间隔，落库仍完全由采样 Actor 按速度档位/距离/静止门控决定。
 */
object LiveRequestPolicy {
    const val FOREGROUND_LIVE_INTERVAL_MS = 5_000L

    fun requestIntervalMs(strategyIntervalMs: Long, appInForeground: Boolean): Long {
        val base = strategyIntervalMs.coerceAtLeast(1_000L)
        return if (appInForeground) minOf(base, FOREGROUND_LIVE_INTERVAL_MS) else base
    }

    fun requestMinDistanceMeters(strategyMinDistanceMeters: Float, appInForeground: Boolean): Float =
        if (appInForeground) 0f else strategyMinDistanceMeters.coerceAtLeast(0f)
}

/**
 * 围栏暂停期间的退出检测策略：用高精度稀疏定位确认离开围栏（暂停期间仍不落库）。
 * 后台固定 60 秒，回到前台缩短为 5 秒实时刷新；watchdog 在长时间无回调时主动单次高精度探测，
 * 避免系统对低功耗请求延迟投递导致一直无法发现离开围栏。
 */
object PauseLocationPolicy {
    const val INTERVAL_MS = 60_000L
    const val WATCHDOG_SILENCE_MS = 90_000L
    const val WATCHDOG_RETRY_MS = 90_000L
    const val MIN_DISTANCE_METERS = 0f

    fun intervalMs(strategyIntervalMs: Long, appInForeground: Boolean, geofencePaused: Boolean): Long = when {
        geofencePaused && appInForeground -> LiveRequestPolicy.FOREGROUND_LIVE_INTERVAL_MS
        geofencePaused -> INTERVAL_MS
        else -> LiveRequestPolicy.requestIntervalMs(strategyIntervalMs, appInForeground)
    }

    fun minDistanceMeters(strategyMinDistanceMeters: Float, appInForeground: Boolean, geofencePaused: Boolean): Float =
        if (geofencePaused) MIN_DISTANCE_METERS
        else LiveRequestPolicy.requestMinDistanceMeters(strategyMinDistanceMeters, appInForeground)

    fun preferGpsProvider(strategyPreferGps: Boolean, geofencePaused: Boolean): Boolean =
        if (geofencePaused) false else strategyPreferGps

    /** 暂停期间也必须保持高精度，系统才会真正启动 GNSS/fused 定位流来确认离开围栏。 */
    fun useHighAccuracy(geofencePaused: Boolean): Boolean = true
}

/** watchdog 连续失败退避：首次 2 分钟，随后 5 分钟，多次失败封顶 10 分钟。 */
object WatchdogBackoff {
    const val FIRST_MS = 120_000L
    const val SECOND_MS = 300_000L
    const val MAX_MS = 600_000L

    fun probeGapMs(baseGapMs: Long, failureStreak: Int): Long = when {
        failureStreak <= 0 -> baseGapMs
        failureStreak == 1 -> maxOf(baseGapMs, FIRST_MS)
        failureStreak == 2 -> maxOf(baseGapMs, SECOND_MS)
        else -> maxOf(baseGapMs, MAX_MS)
    }
}
