// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.domain

/** GPS 记录服务的显式生命周期状态。 */
enum class TrackingLifecycleState { STOPPED, RUNNING, PAUSED, STOPPING, DESTROYED }

/** 异步定位回调与 Actor 命令使用的生命周期 token。 */
data class LifecycleToken(
    val generation: Long,
    val sessionId: String,
    val requestId: Long = 0L
)

/**
 * 纯生命周期状态机：负责 generation/session 分配和回调 token 校验。
 * 不依赖 Android，便于单元测试。
 */
class TrackingLifecycleGate {
    @Volatile private var _state: TrackingLifecycleState = TrackingLifecycleState.STOPPED
    @Volatile private var _generation: Long = 0L
    @Volatile private var _sessionId: String = ""

    val state: TrackingLifecycleState get() = _state
    val generation: Long get() = _generation
    val sessionId: String get() = _sessionId

    @Synchronized
    fun token(requestId: Long = 0L): LifecycleToken =
        LifecycleToken(generation = _generation, sessionId = _sessionId, requestId = requestId)

    /** 显式 START 或 RESUME：分配新 generation 与新 session。 */
    @Synchronized
    fun startNewSession(sessionId: String): LifecycleToken {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        _generation += 1
        _sessionId = sessionId
        _state = TrackingLifecycleState.RUNNING
        return token()
    }

    /** 进程恢复已有 session：分配新 generation，保留原 session。 */
    @Synchronized
    fun restoreSession(sessionId: String, paused: Boolean): LifecycleToken {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        _generation += 1
        _sessionId = sessionId
        _state = if (paused) TrackingLifecycleState.PAUSED else TrackingLifecycleState.RUNNING
        return token()
    }

    /** RUNNING -> PAUSED；PAUSED 幂等；其他状态返回 false。 */
    @Synchronized
    fun pause(): Boolean {
        if (_state == TrackingLifecycleState.PAUSED) return false
        if (_state != TrackingLifecycleState.RUNNING) return false
        _generation += 1
        _state = TrackingLifecycleState.PAUSED
        return true
    }

    /** PAUSED/STOPPED -> RUNNING（新 session）；RUNNING 由调用方幂等处理，其他返回 null。 */
    @Synchronized
    fun resume(newSessionId: String): LifecycleToken? {
        if (_state != TrackingLifecycleState.PAUSED && _state != TrackingLifecycleState.STOPPED) return null
        require(newSessionId.isNotBlank()) { "sessionId must not be blank" }
        _generation += 1
        _sessionId = newSessionId
        _state = TrackingLifecycleState.RUNNING
        return token()
    }

    /** 任意非 STOPPING/DESTROYED 状态进入 STOPPING，并递增 generation。 */
    @Synchronized
    fun beginStopping(): Long? {
        if (_state == TrackingLifecycleState.STOPPING || _state == TrackingLifecycleState.DESTROYED) return null
        _generation += 1
        _state = TrackingLifecycleState.STOPPING
        return _generation
    }

    /** 只有当前 STOPPING 且 generation 匹配的 barrier 才能完成停止。 */
    @Synchronized
    fun markStopped(stopGeneration: Long): Boolean {
        if (_state != TrackingLifecycleState.STOPPING || _generation != stopGeneration) return false
        _state = TrackingLifecycleState.STOPPED
        return true
    }

    @Synchronized
    fun destroy(): Long {
        _generation += 1
        _state = TrackingLifecycleState.DESTROYED
        return _generation
    }

    /** 只有 RUNNING 且 generation/session 完全匹配的回调才可进入采样写库路径。 */
    @Synchronized
    fun accepts(token: LifecycleToken): Boolean =
        _state == TrackingLifecycleState.RUNNING &&
            _sessionId.isNotEmpty() &&
            token.generation == _generation &&
            token.sessionId == _sessionId

    @Synchronized
    fun accepts(generation: Long, sessionId: String): Boolean =
        _state == TrackingLifecycleState.RUNNING &&
            _sessionId.isNotEmpty() &&
            generation == _generation &&
            sessionId == _sessionId
}
