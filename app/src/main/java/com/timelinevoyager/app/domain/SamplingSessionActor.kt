// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.GeofenceZone
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.TrackPoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.util.ArrayDeque
import java.util.Collections
import java.util.UUID

/**
 * 定位点位与采样状态存储接口；实现必须在失败时抛出异常。
 * commitFixState 必须将点位（若有）与 sampling_state 在同一事务提交；
 * 返回 0 表示同来源重复点已存在而非失败，状态仍须已提交。
 */
fun interface SamplingPointStore {
    @Throws(Exception::class)
    fun insertIncremental(points: List<TrackPoint>, sourceId: String): Int

    @Throws(Exception::class)
    fun commitFixState(
        point: TrackPoint?,
        sourceId: String,
        sessionId: String,
        stateJson: String,
        stateVersion: Long,
        nowMs: Long
    ): Int = if (point != null) insertIncremental(listOf(point), sourceId) else 0

    @Throws(Exception::class)
    fun persistSamplingState(
        sourceId: String,
        sessionId: String,
        stateJson: String,
        stateVersion: Long,
        nowMs: Long
    ) {
    }

    @Throws(Exception::class)
    fun clearSamplingState(sourceId: String) {
    }
}

/** 服务启动时从 SharedPreferences 恢复的非采样核心追踪状态。 */
data class InitialSamplingTracking(
    val savedCount: Int = 0,
    val lastFixTimeMs: Long = 0L,
    val pausedZoneId: String? = null
)

/** Service 生命周期 token：Actor 处理 Fix/Tick 前再次校验 generation 与 session。 */
data class SamplingGuard(
    val lifecycleGeneration: Long,
    val sessionId: String
)

/** 由 Actor 独占的追踪会话/围栏暂停状态，快照中只暴露不可变副本。 */
data class SamplingTrackingState(
    val sessionId: String = "",
    val geofence: GeofencePauseState = GeofencePauseState(),
    val savedCount: Int = 0,
    val lastFixTimeMs: Long = 0L
) {
    val geofencePausedZoneId: String? get() = geofence.pausedZoneId
}

/** 一次性发布的不可变采样快照；同一快照内的字段来自同一次状态提交。 */
data class SamplingSnapshot(
    val config: DynamicSamplingConfig,
    val state: SamplingRuntimeState,
    val tracking: SamplingTrackingState,
    val configVersion: Long,
    val stateVersion: Long,
    val activeStrategy: SamplingStrategy,
    val requestStrategy: SamplingStrategy,
    val requestStrategyAtMs: Long,
    val closed: Boolean = false,
    val lifecycleGeneration: Long = 0L,
    val lifecycleSessionId: String = ""
) {
    val sessionId: String get() = tracking.sessionId
    val geofencePausedZoneId: String? get() = tracking.geofencePausedZoneId
}

data class SamplingFixResult(
    val fix: GpsFix,
    val decision: SamplingDecision?,
    val saveAttempted: Boolean,
    val saved: Boolean,
    val added: Int,
    val geofencePaused: Boolean,
    val error: Throwable?,
    val snapshot: SamplingSnapshot
)

data class SamplingTickResult(
    val nowMs: Long,
    val requestStrategy: SamplingStrategy,
    val snapshot: SamplingSnapshot
)

data class SamplingConfigureResult(
    val changed: Boolean,
    val snapshot: SamplingSnapshot
)

data class SamplingDrainResult(
    val record: RejectedFixRecord?,
    val snapshot: SamplingSnapshot
)

data class SamplingResetResult(
    val snapshot: SamplingSnapshot
)

data class SamplingGeofenceSyncResult(
    val resumed: Boolean,
    val snapshot: SamplingSnapshot
)

/**
 * 采样运行时状态的唯一所有者：单消费者命令队列按 FIFO 串行处理 Fix/Tick/Configure/查询/恢复/关闭。
 * Fix 在同一个命令处理中完成“纯计算 -> 门控 -> SQLite 写入 -> 成功后提交内存 -> 发布快照”；
 * 数据库写入失败时不提交本次 Fix 的内存状态，也不推进 lastSaved。
 */
class SamplingSessionActor(
    initialConfig: DynamicSamplingConfig = DynamicSamplingConfig(),
    initialState: SamplingRuntimeState = SamplingRuntimeState(),
    initialSessionId: String = "",
    initialTracking: InitialSamplingTracking = InitialSamplingTracking(),
    private val pointStore: SamplingPointStore,
    private val sourceId: String = "gps_tracker",
    private val engine: DynamicSamplingController = DynamicSamplingController(),
    private val geofencesProvider: () -> List<GeofenceZone> = { emptyList() },
    private val segmentFactory: () -> String = { "gps_tracker:${UUID.randomUUID()}" },
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    initialLifecycleGeneration: Long = 0L,
    private val onSnapshotCommitted: (SamplingSnapshot) -> Unit = {},
    private val onFixProcessed: (SamplingFixResult) -> Unit = { _ -> },
    private val onJournal: (List<RejectedFixRecord>) -> Unit = {},
    private val onError: (String, Throwable) -> Unit = { _, _ -> }
) {
    private sealed interface Command {
        data class Fix(
            val fix: GpsFix,
            val nowMs: Long,
            val guard: SamplingGuard?,
            val onResult: ((SamplingFixResult) -> Unit)?
        ) : Command
        data class Tick(
            val nowMs: Long,
            val guard: SamplingGuard?,
            val onResult: ((SamplingTickResult) -> Unit)?
        ) : Command
        data class Configure(
            val config: DynamicSamplingConfig,
            val nowMs: Long,
            val onResult: ((SamplingConfigureResult) -> Unit)?
        ) : Command
        data class RequestStrategy(val nowMs: Long, val onResult: (SamplingStrategy) -> Unit) : Command
        data class RequestSnapshot(val onResult: (SamplingSnapshot) -> Unit) : Command
        data class ResetSession(
            val sessionId: String,
            val nowMs: Long,
            val resetGeofence: Boolean,
            val resetStats: Boolean,
            val lifecycleGeneration: Long?,
            val onResult: ((SamplingResetResult) -> Unit)?
        ) : Command
        data class SyncGeofences(
            val nowMs: Long,
            val onResult: ((SamplingGeofenceSyncResult) -> Unit)?
        ) : Command
        data class SyncLifecycle(val lifecycleGeneration: Long) : Command
        data class DrainPendingSuspect(
            val nowMs: Long,
            val onResult: ((SamplingDrainResult) -> Unit)?
        ) : Command
        data class Restore(
            val state: SamplingRuntimeState,
            val config: DynamicSamplingConfig,
            val sessionId: String,
            val nowMs: Long,
            val onResult: ((SamplingResetResult) -> Unit)?
        ) : Command
        data class ClearPersistedState(
            val onResult: (() -> Unit)?
        ) : Command
        data object Shutdown : Command
    }

    private val lock = Any()
    private val queue = ArrayDeque<Command>()
    private val signal = Channel<Unit>(Channel.CONFLATED)
    private val termination = CompletableDeferred<Unit>()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    @Volatile private var accepting = true
    @Volatile private var closed = false
    private var config: DynamicSamplingConfig = initialConfig
    private var state: SamplingRuntimeState = initialState
    private var tracking: SamplingTrackingState = SamplingTrackingState(
        sessionId = initialSessionId,
        geofence = GeofencePauseState(pausedZoneId = initialTracking.pausedZoneId),
        savedCount = initialTracking.savedCount,
        lastFixTimeMs = initialTracking.lastFixTimeMs
    )
    private var configVersion: Long = 0L
    private var stateVersion: Long = 0L
    @Volatile private var lifecycleGeneration: Long = initialLifecycleGeneration
    @Volatile private var lifecycleSessionId: String = initialSessionId

    @Volatile private var publishedSnapshot: SamplingSnapshot = buildSnapshot(0L)

    init {
        scope.launch { runLoop() }
    }

    fun snapshot(): SamplingSnapshot = publishedSnapshot

    fun isAcceptingCommands(): Boolean = accepting

    fun submitFix(
        fix: GpsFix,
        nowMs: Long,
        guard: SamplingGuard? = null,
        onResult: ((SamplingFixResult) -> Unit)? = null
    ): Boolean = enqueue(Command.Fix(fix, nowMs, guard, onResult))

    fun submitTick(
        nowMs: Long,
        guard: SamplingGuard? = null,
        onResult: ((SamplingTickResult) -> Unit)? = null
    ): Boolean = enqueue(Command.Tick(nowMs, guard, onResult))

    fun configure(
        config: DynamicSamplingConfig,
        nowMs: Long,
        onResult: ((SamplingConfigureResult) -> Unit)? = null
    ): Boolean = enqueue(Command.Configure(config, nowMs, onResult))

    fun requestStrategy(nowMs: Long, onResult: (SamplingStrategy) -> Unit): Boolean =
        enqueue(Command.RequestStrategy(nowMs, onResult))

    fun requestSnapshot(onResult: (SamplingSnapshot) -> Unit): Boolean =
        enqueue(Command.RequestSnapshot(onResult))

    fun resetSession(
        sessionId: String,
        nowMs: Long,
        resetGeofence: Boolean = true,
        resetStats: Boolean = false,
        lifecycleGeneration: Long? = null,
        onResult: ((SamplingResetResult) -> Unit)? = null
    ): Boolean = enqueue(
        Command.ResetSession(
            sessionId, nowMs, resetGeofence, resetStats, lifecycleGeneration, onResult
        )
    )

    /** 围栏被删除/禁用/修改后立即核对暂停状态，不依赖下一次定位点。 */
    fun syncGeofences(
        nowMs: Long,
        onResult: ((SamplingGeofenceSyncResult) -> Unit)? = null
    ): Boolean = enqueue(Command.SyncGeofences(nowMs, onResult))

    /** 仅同步生命周期 generation（PAUSE/STOP 等不重置采样状态），按 Actor FIFO 生效。 */
    fun syncLifecycle(lifecycleGeneration: Long): Boolean =
        enqueue(Command.SyncLifecycle(lifecycleGeneration))

    fun drainPendingSuspect(nowMs: Long, onResult: ((SamplingDrainResult) -> Unit)? = null): Boolean =
        enqueue(Command.DrainPendingSuspect(nowMs, onResult))

    fun restore(
        state: SamplingRuntimeState,
        config: DynamicSamplingConfig,
        sessionId: String,
        nowMs: Long,
        onResult: ((SamplingResetResult) -> Unit)? = null
    ): Boolean = enqueue(Command.Restore(state, config, sessionId, nowMs, onResult))

    fun clearPersistedState(onResult: (() -> Unit)? = null): Boolean =
        enqueue(Command.ClearPersistedState(onResult))

    /** 请求关闭：立即拒绝后续新命令，已入队命令仍按 FIFO 处理完后退出。 */
    fun shutdown(): Boolean {
        val accepted = synchronized(lock) {
            if (!accepting) false else {
                accepting = false
                queue.addLast(Command.Shutdown)
                true
            }
        }
        if (accepted) signal.trySend(Unit)
        return accepted
    }

    suspend fun awaitTermination() {
        termination.await()
    }

    private fun enqueue(command: Command): Boolean {
        val accepted = synchronized(lock) {
            if (!accepting) return false
            val tail = queue.peekLast()
            if (command is Command.Tick && tail is Command.Tick && tail.guard == command.guard) {
                // 只合并同 guard 且紧邻的待处理 Tick，不跨越 Fix/Configure/Reset/Shutdown。
                val previous = queue.removeLast() as Command.Tick
                queue.addLast(
                    Command.Tick(
                        nowMs = maxOf(previous.nowMs, command.nowMs),
                        guard = command.guard,
                        onResult = command.onResult ?: previous.onResult
                    )
                )
            } else {
                queue.addLast(command)
            }
            true
        }
        if (accepted) signal.trySend(Unit)
        return accepted
    }

    private suspend fun runLoop() {
        while (true) {
            val command = nextCommand() ?: break
            val keepRunning = process(command)
            if (!keepRunning) break
        }
    }

    private suspend fun nextCommand(): Command? {
        while (true) {
            synchronized(lock) { queue.pollFirst() }?.let { return it }
            val received = signal.receiveCatching()
            if (received.isClosed && synchronized(lock) { queue.isEmpty() }) return null
            synchronized(lock) { queue.pollFirst() }?.let { return it }
        }
    }

    private fun process(command: Command): Boolean = when (command) {
        is Command.Fix -> { handleFix(command); true }
        is Command.Tick -> { handleTick(command); true }
        is Command.Configure -> { handleConfigure(command); true }
        is Command.RequestStrategy -> {
            val strategy = engine.requestStrategy(state, config, command.nowMs)
            safeCallback("requestStrategy") { command.onResult(strategy) }
            true
        }
        is Command.RequestSnapshot -> {
            safeCallback("requestSnapshot") { command.onResult(publishedSnapshot) }
            true
        }
        is Command.ResetSession -> { handleReset(command); true }
        is Command.SyncGeofences -> { handleSyncGeofences(command); true }
        is Command.SyncLifecycle -> {
            lifecycleGeneration = command.lifecycleGeneration
            true
        }
        is Command.DrainPendingSuspect -> { handleDrainPending(command); true }
        is Command.Restore -> { handleRestore(command); true }
        is Command.ClearPersistedState -> { handleClearPersistedState(command); true }
        Command.Shutdown -> {
            closed = true
            val snapshot = publishSnapshot(0L)
            termination.complete(Unit)
            signal.close()
            false
        }
    }

    private fun handleFix(command: Command.Fix) {
        val guard = command.guard
        if (guard != null && !guardMatches(guard)) {
            val error = IllegalStateException(
                "stale_fix_rejected: guard=${guard.lifecycleGeneration}/${guard.sessionId} " +
                    "current=$lifecycleGeneration/$lifecycleSessionId"
            )
            safeError("stale_fix_rejected", error)
            safeCallback("fix_onResult") {
                command.onResult?.invoke(
                    SamplingFixResult(
                        fix = command.fix,
                        decision = null,
                        saveAttempted = false,
                        saved = false,
                        added = 0,
                        geofencePaused = false,
                        error = error,
                        snapshot = publishedSnapshot
                    )
                )
            }
            return
        }
        val transition = engine.advanceFix(state, config, command.fix, command.nowMs)
        val decision = transition.decision
        var nextState = transition.state
        var nextTracking = tracking
        var saveAttempted = false
        var saved = false
        var added = 0
        var geofencePaused = false
        var statePersisted = false

        if (decision.outcome == FixOutcome.ACCEPTED) {
            val gate = evaluateSaveGate(command.fix, command.nowMs)
            geofencePaused = gate.geofencePaused
            nextTracking = gate.tracking.copy(lastFixTimeMs = command.fix.timeMs)

            if (decision.shouldSave && !geofencePaused) {
                saveAttempted = true
                val point = TrackPoint(
                    lat = command.fix.lat,
                    lng = command.fix.lng,
                    time = command.fix.timeMs,
                    accuracy = command.fix.accuracyMeters,
                    altitude = command.fix.altitude,
                    velocity = command.fix.speedMps,
                    kind = KIND_TRACK,
                    segment = nextTracking.sessionId,
                    meta = decision.metaJson
                )
                val afterSaveState = engine.confirmSaved(nextState, command.fix)
                val nextVersion = stateVersion + 1
                try {
                    // P1-6：点位与 postState 在同一 SQLite 事务提交，成功后才提交内存状态。
                    val rowCount = pointStore.commitFixState(
                        point = point,
                        sourceId = sourceId,
                        sessionId = lifecycleSessionId,
                        stateJson = SamplingStateCodec.encode(afterSaveState),
                        stateVersion = nextVersion,
                        nowMs = command.nowMs
                    )
                    if (rowCount < 0) throw IllegalStateException("点位写入返回非法结果: $rowCount")
                    saved = true
                    added = rowCount
                    nextState = afterSaveState
                    nextTracking = nextTracking.copy(savedCount = nextTracking.savedCount + rowCount)
                    statePersisted = true
                } catch (t: Throwable) {
                    // 数据库失败：不提交本次 Fix 的采样状态、门控状态、session 或 lastSaved。
                    val result = SamplingFixResult(
                        fix = command.fix,
                        decision = decision,
                        saveAttempted = true,
                        saved = false,
                        added = 0,
                        geofencePaused = geofencePaused,
                        error = t,
                        snapshot = publishedSnapshot
                    )
                    notifyJournal(decision.journalRecords)
                    notifyFix(result)
                    safeCallback("fix_onResult") { command.onResult?.invoke(result) }
                    safeError("fix_db_write_failed", t)
                    return
                }
            }
        }

        if (!statePersisted && nextState != state) {
            val nextVersion = stateVersion + 1
            try {
                pointStore.persistSamplingState(
                    sourceId = sourceId,
                    sessionId = lifecycleSessionId,
                    stateJson = SamplingStateCodec.encode(nextState),
                    stateVersion = nextVersion,
                    nowMs = command.nowMs
                )
            } catch (t: Throwable) {
                val result = SamplingFixResult(
                    fix = command.fix,
                    decision = decision,
                    saveAttempted = saveAttempted,
                    saved = false,
                    added = 0,
                    geofencePaused = geofencePaused,
                    error = t,
                    snapshot = publishedSnapshot
                )
                notifyJournal(decision.journalRecords)
                notifyFix(result)
                safeCallback("fix_onResult") { command.onResult?.invoke(result) }
                safeError("fix_state_write_failed", t)
                return
            }
        }

        state = nextState
        tracking = nextTracking
        val snapshot = publishSnapshot(command.nowMs)
        val result = SamplingFixResult(
            fix = command.fix,
            decision = decision,
            saveAttempted = saveAttempted,
            saved = saved,
            added = added,
            geofencePaused = geofencePaused,
            error = null,
            snapshot = snapshot
        )
        notifyJournal(decision.journalRecords)
        notifyFix(result)
        safeCallback("fix_onResult") { command.onResult?.invoke(result) }
    }

    private fun handleTick(command: Command.Tick) {
        val guard = command.guard
        if (guard != null && !guardMatches(guard)) {
            safeError(
                "stale_tick_rejected",
                IllegalStateException("guard=${guard.lifecycleGeneration}/${guard.sessionId} current=$lifecycleGeneration/$lifecycleSessionId")
            )
            return
        }
        val transition = engine.advanceTick(state, config, command.nowMs)
        if (transition.state != state) {
            try {
                pointStore.persistSamplingState(
                    sourceId = sourceId,
                    sessionId = lifecycleSessionId,
                    stateJson = SamplingStateCodec.encode(transition.state),
                    stateVersion = stateVersion + 1,
                    nowMs = command.nowMs
                )
            } catch (t: Throwable) {
                safeError("tick_state_write_failed", t)
                return
            }
        }
        state = transition.state
        val snapshot = publishSnapshot(command.nowMs, requestOverride = transition.requestStrategy)
        val result = SamplingTickResult(command.nowMs, transition.requestStrategy, snapshot)
        safeCallback("tick_onResult") { command.onResult?.invoke(result) }
    }

    private fun handleConfigure(command: Command.Configure) {
        val changed = command.config != config
        val transition = engine.applyConfigure(state, config, command.config, command.nowMs)
        if (transition.state != state) {
            try {
                pointStore.persistSamplingState(
                    sourceId = sourceId,
                    sessionId = lifecycleSessionId,
                    stateJson = SamplingStateCodec.encode(transition.state),
                    stateVersion = stateVersion + 1,
                    nowMs = command.nowMs
                )
            } catch (t: Throwable) {
                safeError("configure_state_write_failed", t)
                return
            }
        }
        config = command.config
        state = transition.state
        if (changed) configVersion += 1
        val snapshot = publishSnapshot(command.nowMs)
        val result = SamplingConfigureResult(changed, snapshot)
        safeCallback("configure_onResult") { command.onResult?.invoke(result) }
    }

    private fun handleReset(command: Command.ResetSession) {
        // P2-6：所有 session 重置路径统一 drain 未决可疑点，再清空旧采样状态。
        val drained = engine.drainPending(state, command.nowMs)
        drained.record?.let { notifyJournal(listOf(it)) }
        val resetState = engine.resetSession()
        try {
            pointStore.persistSamplingState(
                sourceId = sourceId,
                sessionId = command.sessionId,
                stateJson = SamplingStateCodec.encode(resetState),
                stateVersion = stateVersion + 1,
                nowMs = command.nowMs
            )
        } catch (t: Throwable) {
            safeError("reset_state_write_failed", t)
        }
        state = resetState
        command.lifecycleGeneration?.let { lifecycleGeneration = it }
        lifecycleSessionId = command.sessionId
        var nextTracking = tracking.copy(sessionId = command.sessionId)
        if (command.resetGeofence) {
            nextTracking = nextTracking.copy(geofence = GeofencePauseState())
        }
        if (command.resetStats) {
            nextTracking = nextTracking.copy(savedCount = 0, lastFixTimeMs = 0L)
        }
        tracking = nextTracking
        val snapshot = publishSnapshot(command.nowMs)
        val result = SamplingResetResult(snapshot)
        safeCallback("reset_onResult") { command.onResult?.invoke(result) }
    }

    private fun handleSyncGeofences(command: Command.SyncGeofences) {
        val zones = runCatching { geofencesProvider() }.getOrElse { t ->
            safeError("geofence_read_failed", t)
            emptyList()
        }
        val reconciled = GeofencePausePolicy.reconcile(tracking.geofence, zones)
        val resumed = reconciled.didResume
        if (reconciled.state != tracking.geofence) {
            var nextTracking = tracking.copy(geofence = reconciled.state)
            if (resumed) nextTracking = nextTracking.copy(sessionId = segmentFactory())
            tracking = nextTracking
            val snapshot = publishSnapshot(command.nowMs)
            safeCallback("sync_geofences_onResult") {
                command.onResult?.invoke(SamplingGeofenceSyncResult(resumed, snapshot))
            }
        } else {
            safeCallback("sync_geofences_onResult") {
                command.onResult?.invoke(SamplingGeofenceSyncResult(false, publishedSnapshot))
            }
        }
    }

    private fun handleDrainPending(command: Command.DrainPendingSuspect) {
        val drained = engine.drainPending(state, command.nowMs)
        if (drained.state != state) {
            try {
                pointStore.persistSamplingState(
                    sourceId = sourceId,
                    sessionId = lifecycleSessionId,
                    stateJson = SamplingStateCodec.encode(drained.state),
                    stateVersion = stateVersion + 1,
                    nowMs = command.nowMs
                )
            } catch (t: Throwable) {
                safeError("drain_state_write_failed", t)
            }
        }
        state = drained.state
        val snapshot = if (drained.record != null) publishSnapshot(command.nowMs) else publishedSnapshot
        val result = SamplingDrainResult(drained.record, snapshot)
        safeCallback("drain_onResult") { command.onResult?.invoke(result) }
    }

    private fun handleClearPersistedState(command: Command.ClearPersistedState) {
        try {
            pointStore.clearSamplingState(sourceId)
        } catch (t: Throwable) {
            safeError("clear_persisted_state_failed", t)
        } finally {
            safeCallback("clear_persisted_onResult") { command.onResult?.invoke() }
        }
    }

    private fun handleRestore(command: Command.Restore) {
        val changed = command.config != config
        config = command.config
        state = command.state
        lifecycleSessionId = command.sessionId
        tracking = tracking.copy(sessionId = command.sessionId)
        if (changed) configVersion += 1
        val snapshot = publishSnapshot(command.nowMs)
        val result = SamplingResetResult(snapshot)
        safeCallback("restore_onResult") { command.onResult?.invoke(result) }
    }

    private data class SaveGateEvaluation(
        val tracking: SamplingTrackingState,
        val geofencePaused: Boolean
    )

    private fun evaluateSaveGate(fix: GpsFix, nowMs: Long): SaveGateEvaluation {
        val zones = runCatching { geofencesProvider() }.getOrElse { t ->
            safeError("geofence_read_failed", t)
            emptyList()
        }
        val wasPaused = tracking.geofence.pausedZoneId != null
        val geofenceResult = GeofencePausePolicy.update(
            previous = tracking.geofence,
            zones = zones,
            latitude = fix.lat,
            longitude = fix.lng,
            accuracyMeters = fix.accuracyMeters?.toFloat()
        )
        var nextTracking = tracking.copy(geofence = geofenceResult.state)
        val geofencePaused = geofenceResult.shouldPause
        // 离开围栏暂停后切一次新段。
        if (wasPaused && !geofencePaused) {
            nextTracking = nextTracking.copy(sessionId = segmentFactory())
        }
        return SaveGateEvaluation(nextTracking, geofencePaused)
    }

    private fun publishSnapshot(nowMs: Long, requestOverride: SamplingStrategy? = null): SamplingSnapshot {
        stateVersion += 1
        val snapshot = buildSnapshot(nowMs, requestOverride)
        publishedSnapshot = snapshot
        safeCallback("onSnapshotCommitted") { onSnapshotCommitted(snapshot) }
        return snapshot
    }

    private fun buildSnapshot(nowMs: Long, requestOverride: SamplingStrategy? = null): SamplingSnapshot {
        val safeState = state.copy(
            speedHistory = Collections.unmodifiableList(ArrayList(state.speedHistory))
        )
        val safeConfig = config.copy(
            zones = Collections.unmodifiableList(ArrayList(config.zones))
        )
        return SamplingSnapshot(
            config = safeConfig,
            state = safeState,
            tracking = tracking,
            configVersion = configVersion,
            stateVersion = stateVersion,
            activeStrategy = engine.activeStrategy(safeState, safeConfig),
            requestStrategy = requestOverride ?: engine.requestStrategy(safeState, safeConfig, nowMs),
            requestStrategyAtMs = nowMs,
            closed = closed,
            lifecycleGeneration = lifecycleGeneration,
            lifecycleSessionId = lifecycleSessionId
        )
    }

    private fun notifyJournal(records: List<RejectedFixRecord>) {
        if (records.isEmpty()) return
        safeCallback("onJournal") { onJournal(records) }
    }

    private fun notifyFix(result: SamplingFixResult) {
        safeCallback("onFixProcessed") { onFixProcessed(result) }
    }

    private fun safeCallback(stage: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            safeError("callback_$stage", t)
        }
    }

    private fun guardMatches(guard: SamplingGuard): Boolean =
        guard.lifecycleGeneration == lifecycleGeneration && guard.sessionId == lifecycleSessionId

    private fun safeError(stage: String, t: Throwable) {
        try {
            onError(stage, t)
        } catch (_: Throwable) {
            // 回调自身异常不能终止 Actor。
        }
    }
}