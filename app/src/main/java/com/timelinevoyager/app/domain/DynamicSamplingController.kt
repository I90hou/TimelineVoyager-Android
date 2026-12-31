// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.domain

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.round

/** 与 Android Location 解耦的定位样本，便于纯逻辑单元测试。 */
data class GpsFix(
    val timeMs: Long,
    val lat: Double,
    val lng: Double,
    val accuracyMeters: Double?,
    val speedMps: Double? = null,
    val speedAccuracyMps: Double? = null,
    val altitude: Double? = null,
    val provider: String? = null
)

enum class FixOutcome { ACCEPTED, HELD_SUSPECT, REJECTED }

/** 被拒收、暂缓确认或未决的可疑定位记录，持久化到日志文件供后续排查/重新处理。 */
data class RejectedFixRecord(
    val timeMs: Long,
    val lat: Double,
    val lng: Double,
    val accuracyMeters: Double?,
    val speedMps: Double?,
    val speedAccuracyMps: Double?,
    val status: String,
    val reasons: List<String>,
    val recordedAtMs: Long
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("time", timeMs)
        put("lat", if (lat.isFinite()) lat else null)
        put("lng", if (lng.isFinite()) lng else null)
        put("accuracy", accuracyMeters?.takeIf { it.isFinite() } ?: JSONObject.NULL)
        put("speed", speedMps?.takeIf { it.isFinite() } ?: JSONObject.NULL)
        put("speedAccuracy", speedAccuracyMps?.takeIf { it.isFinite() } ?: JSONObject.NULL)
        put("status", status)
        put("reasons", JSONArray(reasons))
        put("recordedAt", recordedAtMs)
    }
}

data class SpeedObservation(val timeMs: Long, val speedKmh: Double)

/** 可持久化的动态采样运行时快照；服务重启/进程恢复后恢复状态而不重置整条轨迹。 */
data class SamplingRuntimeState(
    val currentZoneIndex: Int = 0,
    val candidateZoneIndex: Int = -1,
    val candidateSamples: Int = 0,
    val candidateSinceMs: Long = 0L,
    val probeUntilMs: Long = 0L,
    val lastSwitchTimeMs: Long = 0L,
    val stationary: Boolean = false,
    val stationarySinceMs: Long = 0L,
    val stationaryAnchorLat: Double? = null,
    val stationaryAnchorLng: Double? = null,
    val stationaryExitCount: Int = 0,
    val stillSinceMs: Long = 0L,
    val stillAnchorLat: Double? = null,
    val stillAnchorLng: Double? = null,
    val stillAnchorAccuracy: Double = 0.0,
    val outsideCount: Int = 0,
    val lastAccepted: GpsFix? = null,
    val lastSavedTimeMs: Long = 0L,
    val lastSavedLat: Double? = null,
    val lastSavedLng: Double? = null,
    val qualityDegraded: Boolean = false,
    val consecutiveQualityRejects: Int = 0,
    val consecutiveGoodFixes: Int = 0,
    val accuracyBaselineMeters: Double = 0.0,
    val recoveryBaselineMeters: Double = 0.0,
    val poorAccuracyStreak: Int = 0,
    val speedHistory: List<SpeedObservation> = emptyList(),
    val pendingSuspect: GpsFix? = null,
    val lastStrategyId: String = ""
)

data class SamplingDecision(
    val outcome: FixOutcome,
    val reasons: List<String> = emptyList(),
    val shouldSave: Boolean = false,
    val strategy: SamplingStrategy,
    val requestStrategy: SamplingStrategy,
    val smoothedSpeedKmh: Double? = null,
    val speedReliable: Boolean = false,
    val zoneIndex: Int = 0,
    val stationary: Boolean = false,
    val qualityDegraded: Boolean = false,
    val strategyChanged: Boolean = false,
    val stationaryChanged: Boolean = false,
    val zoneChanged: Boolean = false,
    val metaJson: String? = null,
    val journalRecords: List<RejectedFixRecord> = emptyList()
)

/**
 * 动态 GPS 采样核心状态机（纯逻辑，无 Android 依赖）：
 * 1. 基础合法性 / 时间戳 / 精度 / 速度精度过滤；
 * 2. 不合理跳点暂缓确认（单点跳点先挂起，下一点一致则拒收，连续同址则确认迁移）；
 * 3. 速度平滑（多普勒速度 + 位移推算回退、中位数平滑）；
 * 4. 静止识别（高于普通低速区间）；
 * 5. 速度区间迟滞 + 连续样本确认 + 探针加速确认；
 * 6. 按实际回调时间与最小距离执行记录门控；
 * 7. 连续质量恶化标记与恢复。
 */
data class FixTransition(
    val state: SamplingRuntimeState,
    val decision: SamplingDecision
)

data class TickTransition(
    val state: SamplingRuntimeState,
    val requestStrategy: SamplingStrategy
)

data class ConfigureTransition(
    val state: SamplingRuntimeState,
    val changed: Boolean
)

data class PendingSuspectDrain(
    val state: SamplingRuntimeState,
    val record: RejectedFixRecord?
)

/**
 * 动态 GPS 采样纯状态转换器（无 Android 依赖、无可变字段）：
 * 输入状态与配置不被原地修改，相同输入总是产生相同结果；数据库、时钟和持久化由调用方负责。
 */
class DynamicSamplingController(
    private val detector: StationaryDetector = StationaryDetector()
) {
    fun resetSession(): SamplingRuntimeState = SamplingRuntimeState()

    fun applyConfigure(
        state: SamplingRuntimeState,
        oldConfig: DynamicSamplingConfig,
        newConfig: DynamicSamplingConfig,
        @Suppress("UNUSED_PARAMETER") nowMs: Long
    ): ConfigureTransition {
        if (newConfig == oldConfig) {
            // 配置未变化但候选探针已过期时，仍按传入的 nowMs 清理过期候选。
            val expired = if (state.candidateSamples > 0 && nowMs > state.probeUntilMs) {
                state.copy(candidateZoneIndex = -1, candidateSamples = 0, candidateSinceMs = 0L, probeUntilMs = 0L)
            } else state
            return ConfigureTransition(expired, changed = false)
        }
        val lastIndex = newConfig.safeZones.lastIndex
        var next = state.copy(currentZoneIndex = state.currentZoneIndex.coerceIn(0, lastIndex))
        // 固定档位与徒步高精度会话切换时，旧的静止/探测状态不再适用。
        val resetStationary = newConfig.mode == SamplingMode.FIXED ||
            (newConfig.hikeHighAccuracyMode != oldConfig.hikeHighAccuracyMode)
        if (resetStationary) {
            next = next.copy(
                stationary = false,
                stationarySinceMs = 0L,
                stationaryAnchorLat = null,
                stationaryAnchorLng = null,
                stationaryExitCount = 0,
                stillSinceMs = 0L,
                stillAnchorLat = null,
                stillAnchorLng = null,
                outsideCount = 0,
                candidateZoneIndex = -1,
                candidateSamples = 0,
                candidateSinceMs = 0L,
                probeUntilMs = 0L
            )
        } else {
            // 配置内容发生实质变化：旧配置产生的候选档位和探针窗口不再有效。
            next = next.copy(
                candidateZoneIndex = -1,
                candidateSamples = 0,
                candidateSinceMs = 0L,
                probeUntilMs = 0L
            )
        }
        return ConfigureTransition(next, changed = true)
    }

    /** 当前记录与精度门控使用的稳定策略（探针只改变定位请求，不改变记录策略）。 */
    fun activeStrategy(state: SamplingRuntimeState, config: DynamicSamplingConfig): SamplingStrategy =
        activeStrategyFor(state, config)

    /** 当前应下发给 LocationManager 的请求策略（包含区间确认/静止退出确认时的探针）。 */
    fun requestStrategy(state: SamplingRuntimeState, config: DynamicSamplingConfig, nowMs: Long): SamplingStrategy =
        requestStrategyFor(state, config, nowMs)

    /** 定期检查探针/候选超时，避免请求长期停在探针快采模式。 */
    fun advanceTick(state: SamplingRuntimeState, config: DynamicSamplingConfig, nowMs: Long): TickTransition {
        val next = if (state.candidateSamples > 0 && nowMs > state.probeUntilMs) {
            state.copy(candidateZoneIndex = -1, candidateSamples = 0, candidateSinceMs = 0L, probeUntilMs = 0L)
        } else state
        return TickTransition(next, requestStrategyFor(next, config, nowMs))
    }

    /** 定位成功写入（或确认为已存在重复点）后调用，推进记录门控时间基准。 */
    fun confirmSaved(state: SamplingRuntimeState, fix: GpsFix): SamplingRuntimeState = state.copy(
        lastSavedTimeMs = fix.timeMs,
        lastSavedLat = fix.lat,
        lastSavedLng = fix.lng
    )

    /** 服务停止时把仍未决的可疑点写入日志。 */
    fun drainPending(state: SamplingRuntimeState, nowMs: Long): PendingSuspectDrain {
        val p = state.pendingSuspect ?: return PendingSuspectDrain(state, null)
        val next = state.copy(pendingSuspect = null)
        return PendingSuspectDrain(next, recordOf(p, nowMs, "unresolved_suspect", listOf("session_ended_before_confirmation")))
    }

    fun advanceFix(
        state: SamplingRuntimeState,
        config: DynamicSamplingConfig,
        fix: GpsFix,
        nowMs: Long
    ): FixTransition {
        val zones = config.safeZones
        var next = state.copy(currentZoneIndex = state.currentZoneIndex.coerceIn(0, zones.lastIndex))
        val journal = ArrayList<RejectedFixRecord>()

        // 1) 基础合法性：经纬度、时间戳、单调性
        val basic = basicInvalidReasons(fix, next.lastAccepted, nowMs)
        if (basic.isNotEmpty()) {
            journal += recordOf(fix, nowMs, "rejected", basic)
            return FixTransition(
                next,
                rejectDecision(next, config, nowMs, basic, journal, speedReliable = false, smoothed = null)
            )
        }

        // 1.5) P2-6：pending 与当前 fix 时间倒序时按无效处理，保持 pending 可追踪，绝不确认 relocation。
        val pendingBeforeAccuracy = next.pendingSuspect
        if (pendingBeforeAccuracy != null && fix.timeMs <= pendingBeforeAccuracy.timeMs) {
            val reasons = listOf("non_increasing_time")
            journal += recordOf(fix, nowMs, "rejected", reasons)
            return FixTransition(
                next,
                rejectDecision(next, config, nowMs, reasons, journal, speedReliable = false, smoothed = null)
            )
        }

        // 2) 精度存在性与全局硬上限
        val acc = fix.accuracyMeters
        if (acc == null || !acc.isFinite() || acc <= 0.0) {
            return qualityReject(next, fix, nowMs, listOf("missing_or_invalid_accuracy"), journal, config)
        }
        if (acc > config.maxAccuracyLimit) {
            return qualityReject(next, fix, nowMs, listOf("accuracy_exceeds_max_limit"), journal, config)
        }

        val fixedLike = config.mode == SamplingMode.FIXED || config.hikeHighAccuracyMode

        // 3) Gate A：观察资格门控。失败时只累计质量统计，不推进速度/静止/候选/接受状态。
        val gateARawEstimate = estimateRawSpeed(fix, next.lastAccepted, relocationConfirmed = false)
        val gateARaw = gateARawEstimate?.takeIf { it.reliable }
        val gateAHistory = if (gateARaw != null) {
            updateSpeedHistory(next.speedHistory, fix.timeMs, gateARaw.kmh)
        } else next.speedHistory
        val gateASmoothed = smoothedSpeedKmh(gateAHistory, fix.timeMs)
        // 冲突速度不进入历史、不参与后续切档；仅在 Gate A 评估精度上限时按当前 Doppler 临时估算目标档，
        // 真正的 Gate B 仍按当前实际档位校验（保持原有跳点迁移期间的门控语义）。
        val gateAZoneSpeedKmh = when {
            gateASmoothed != null -> gateASmoothed
            gateARawEstimate?.conflict == true -> gateARawEstimate.kmh
            else -> null
        }
        val gateATargetZone = if (!fixedLike && !next.stationary &&
            gateAZoneSpeedKmh != null && !next.qualityDegraded
        ) {
            targetZoneIndex(zones, next.currentZoneIndex, gateAZoneSpeedKmh)
        } else next.currentZoneIndex
        val gateALimit = if (!fixedLike) {
            var limit = zones[gateATargetZone].maxAccuracyMeters
            if (next.stationary) limit = max(limit, config.stationaryStrategy.maxAccuracyMeters)
            limit
        } else {
            activeStrategyFor(next, config).maxAccuracyMeters
        }
        if (acc > gateALimit) {
            val reason = if (fixedLike) "accuracy_exceeds_strategy_limit" else "accuracy_exceeds_zone_limit"
            return qualityReject(next, fix, nowMs, listOf(reason), journal, config)
        }

        // 4) 不合理跳点：先形成待提交的接受状态草案，只有 Gate B 通过才提交。
        val jumpJournal = ArrayList<RejectedFixRecord>()
        val oldLastAccepted = next.lastAccepted
        var relocationConfirmed = false
        var pendingAfter: GpsFix? = next.pendingSuspect
        if (oldLastAccepted != null) {
            val suspect = isImplausibleJump(oldLastAccepted, fix)
            val pending = next.pendingSuspect
            if (pending != null) {
                when {
                    !isImplausibleJump(pending, fix) -> {
                        // 连续两个点落在同一新位置：确认发生了位置迁移/重新定位。
                        jumpJournal += recordOf(pending, nowMs, "rejected", listOf("jump_relocation_initial"))
                        pendingAfter = null
                        relocationConfirmed = true
                    }
                    !suspect -> {
                        jumpJournal += recordOf(pending, nowMs, "rejected", listOf("jump_glitch"))
                        pendingAfter = null
                    }
                    else -> {
                        jumpJournal += recordOf(pending, nowMs, "rejected", listOf("jump_superseded"))
                        jumpJournal += recordOf(fix, nowMs, "held_suspect", listOf("implausible_jump"))
                        val held = next.copy(pendingSuspect = fix)
                        return FixTransition(
                            held,
                            rejectDecision(
                                held, config, nowMs, listOf("implausible_jump"), journal + jumpJournal,
                                outcome = FixOutcome.HELD_SUSPECT, speedReliable = false, smoothed = null
                            )
                        )
                    }
                }
            }
            if (pending == null && suspect) {
                jumpJournal += recordOf(fix, nowMs, "held_suspect", listOf("implausible_jump"))
                val held = next.copy(pendingSuspect = fix)
                return FixTransition(
                    held,
                    rejectDecision(
                        held, config, nowMs, listOf("implausible_jump"), journal + jumpJournal,
                        outcome = FixOutcome.HELD_SUSPECT, speedReliable = false, smoothed = null
                    )
                )
            }
        }

        // 5) 速度估计与平滑（仅更新 ObservationState）
        // P2-5：缺失 speedAccuracy 的低置信度速度仍可使用；只有与位移真实冲突的速度不进入历史/切档/静止。
        val rawEstimate = estimateRawSpeed(fix, next.lastAccepted, relocationConfirmed)
        val raw = rawEstimate?.takeIf { it.reliable }
        val historyBase = if (relocationConfirmed) emptyList() else next.speedHistory
        val tentativeHistory = if (raw != null) updateSpeedHistory(historyBase, fix.timeMs, raw.kmh) else historyBase
        val smoothed = smoothedSpeedKmh(tentativeHistory, fix.timeMs)
        val speedReliable = raw != null
        val smoothedForDecision = if (speedReliable) smoothed else null
        if (raw != null) next = next.copy(speedHistory = tentativeHistory)

        // 6) 静止识别（动态模式；徒步高精度会话同样识别静止，但静止后仅降频到 30 秒且不参与速度区间切换）
        var enteredStationary = false
        var exitedStationary = false
        var zoneChanged = false
        if (!fixedLike || config.hikeHighAccuracyMode) {
            val detPrev = StationaryDetectorState(
                active = next.stationary,
                sinceMs = next.stationarySinceMs,
                anchorLat = next.stationaryAnchorLat,
                anchorLng = next.stationaryAnchorLng,
                exitCount = next.stationaryExitCount,
                stillSinceMs = next.stillSinceMs,
                stillAnchorLat = next.stillAnchorLat,
                stillAnchorLng = next.stillAnchorLng,
                stillAnchorAccuracy = next.stillAnchorAccuracy,
                outsideCount = next.outsideCount
            )
            val det = detector.update(
                previous = detPrev,
                timeMs = fix.timeMs,
                lat = fix.lat,
                lng = fix.lng,
                accuracyMeters = acc,
                smoothedSpeedKmh = smoothedForDecision,
                speedReliable = speedReliable
            )
            val ds = det.state
            next = next.copy(
                stationary = ds.active,
                stationarySinceMs = ds.sinceMs,
                stationaryAnchorLat = ds.anchorLat,
                stationaryAnchorLng = ds.anchorLng,
                stationaryExitCount = ds.exitCount,
                stillSinceMs = ds.stillSinceMs,
                stillAnchorLat = ds.stillAnchorLat,
                stillAnchorLng = ds.stillAnchorLng,
                stillAnchorAccuracy = ds.stillAnchorAccuracy,
                outsideCount = ds.outsideCount
            )
            enteredStationary = det.entered
            exitedStationary = det.exited
            if (exitedStationary) {
                if (!config.hikeHighAccuracyMode && speedReliable && smoothed != null) {
                    val newZone = SamplingZones.zoneIndexForSpeed(zones, smoothed)
                    if (newZone != next.currentZoneIndex) zoneChanged = true
                    next = next.copy(currentZoneIndex = newZone)
                }
                next = next.copy(
                    candidateZoneIndex = -1, candidateSamples = 0,
                    candidateSinceMs = 0L, probeUntilMs = 0L,
                    lastSwitchTimeMs = nowMs
                )
            }
        } else if (next.stationary || next.stillSinceMs != 0L) {
            next = next.copy(
                stationary = false, stationarySinceMs = 0L, stationaryAnchorLat = null, stationaryAnchorLng = null,
                stationaryExitCount = 0, stillSinceMs = 0L, stillAnchorLat = null, stillAnchorLng = null,
                stillAnchorAccuracy = 0.0, outsideCount = 0
            )
        }

        // 7) 速度区间切换：迟滞 + 连续样本确认；质量恶化期间冻结切档。
        // candidate/probe/lastSwitch 统一使用命令传入的 nowMs，与 Tick/requestStrategy 共用时间基准。
        if (config.mode == SamplingMode.DYNAMIC && !config.hikeHighAccuracyMode && !next.stationary) {
            if (speedReliable && smoothed != null && !next.qualityDegraded) {
                val target = targetZoneIndex(zones, next.currentZoneIndex, smoothed)
                if (target != next.currentZoneIndex) {
                    if (next.candidateZoneIndex == target) {
                        next = next.copy(candidateSamples = next.candidateSamples + 1)
                    } else {
                        next = next.copy(
                            candidateZoneIndex = target,
                            candidateSamples = 1,
                            candidateSinceMs = nowMs,
                            probeUntilMs = nowMs + PROBE_WINDOW_MS
                        )
                    }
                    val elapsed = nowMs - next.candidateSinceMs
                    val sinceSwitch = nowMs - next.lastSwitchTimeMs
                    if (next.candidateSamples >= CONFIRM_SAMPLES && elapsed >= MIN_CONFIRM_MS && sinceSwitch >= MIN_SWITCH_INTERVAL_MS) {
                        next = next.copy(
                            currentZoneIndex = target,
                            candidateZoneIndex = -1, candidateSamples = 0,
                            candidateSinceMs = 0L, probeUntilMs = 0L,
                            lastSwitchTimeMs = nowMs
                        )
                        zoneChanged = true
                    }
                    if (next.candidateSamples > 0 && nowMs <= next.probeUntilMs) {
                        next = next.copy(probeUntilMs = max(next.probeUntilMs, nowMs + PROBE_WINDOW_MS))
                    }
                } else {
                    next = next.copy(candidateZoneIndex = -1, candidateSamples = 0, candidateSinceMs = 0L, probeUntilMs = 0L)
                }
            } else {
                next = next.copy(candidateZoneIndex = -1, candidateSamples = 0, candidateSinceMs = 0L, probeUntilMs = 0L)
            }
        } else if (config.mode == SamplingMode.DYNAMIC) {
            next = next.copy(candidateZoneIndex = -1, candidateSamples = 0, candidateSinceMs = 0L, probeUntilMs = 0L)
        }

        // 8) Gate B：接受/保存资格门控。失败时保留 ObservationState 进展，
        // 但不得更新 lastAccepted / lastSaved、不得确认跳点迁移、不得写数据库。
        val activeAfter = activeStrategyFor(next, config)
        if (acc > activeAfter.maxAccuracyMeters) {
            val rejectedBase = next
                .withAcceptance(state.acceptanceState())
                .withSaveState(state.saveState())
                .copy(lastStrategyId = activeAfter.id)
            return qualityReject(
                rejectedBase, fix, nowMs, listOf("accuracy_exceeds_strategy_limit"), journal, config
            )
        }

        // Gate B 通过：提交接受状态、质量统计与保存决策。
        journal += jumpJournal
        val baseline = next.accuracyBaselineMeters
        val oldDegraded = next.qualityDegraded
        var degraded: Boolean
        var goodFixes: Int
        var poorStreak: Int
        var newBaseline: Double
        var recoveryBaseline: Double
        val suddenlyWorse: Boolean

        if (oldDegraded) {
            // P1-5 渐进恢复：只在 degraded 且本次已通过 Gate A/B 时重估恢复基线。
            val previousRecovery = next.recoveryBaselineMeters
            recoveryBaseline = if (previousRecovery <= 0.0) acc else previousRecovery * 0.7 + acc * 0.3
            val recoveryLimit = max(30.0, recoveryBaseline * 1.5)
            val goodRaw = if (acc <= recoveryLimit) next.consecutiveGoodFixes + 1 else 0
            if (goodRaw >= QUALITY_RECOVERY_SAMPLES) {
                degraded = false
                goodFixes = 0
                poorStreak = 0
                newBaseline = recoveryBaseline
                recoveryBaseline = 0.0
            } else {
                degraded = true
                goodFixes = goodRaw
                poorStreak = 0
                newBaseline = baseline
            }
            suddenlyWorse = false
        } else {
            suddenlyWorse = baseline > 0.0 && next.consecutiveGoodFixes >= 3 &&
                acc > max(20.0, baseline * 2.5)
            val poorStreakRaw = if (suddenlyWorse) next.poorAccuracyStreak + 1 else 0
            degraded = poorStreakRaw >= QUALITY_REJECT_THRESHOLD
            val goodThreshold = if (baseline > 0.0) max(20.0, baseline * 1.8) else acc
            val goodRaw = when {
                suddenlyWorse -> next.consecutiveGoodFixes
                acc <= goodThreshold -> next.consecutiveGoodFixes + 1
                else -> 0
            }
            goodFixes = if (degraded) 0 else goodRaw.coerceAtMost(3)
            poorStreak = if (degraded) poorStreakRaw.coerceAtMost(2) else poorStreakRaw
            recoveryBaseline = 0.0
            newBaseline = when {
                baseline <= 0.0 -> acc
                degraded || suddenlyWorse -> baseline
                else -> baseline * 0.8 + acc * 0.2
            }
        }

        next = next.copy(
            qualityDegraded = degraded,
            consecutiveQualityRejects = 0,
            consecutiveGoodFixes = goodFixes,
            accuracyBaselineMeters = newBaseline,
            recoveryBaselineMeters = recoveryBaseline,
            poorAccuracyStreak = poorStreak,
            lastAccepted = fix,
            pendingSuspect = pendingAfter
        )
        if (next.qualityDegraded) {
            next = next.copy(candidateZoneIndex = -1, candidateSamples = 0, candidateSinceMs = 0L, probeUntilMs = 0L)
        }

        // 9) 记录门控：按实际回调时间与当前策略的最小间隔/距离判定
        val shouldSave = isSaveDue(fix, activeAfter, next)
        val strategyChanged = state.lastStrategyId.isNotEmpty() && state.lastStrategyId != activeAfter.id
        next = next.copy(lastStrategyId = activeAfter.id)

        val flags = ArrayList<String>()
        if (degraded) flags.add("quality_degraded")
        if (suddenlyWorse) flags.add("accuracy_deteriorated")
        if (!speedReliable) flags.add("speed_unavailable")
        if (rawEstimate?.conflict == true) flags.add("speed_conflict")
        if (rawEstimate?.lowConfidence == true) flags.add("speed_accuracy_missing")
        if (enteredStationary) flags.add("stationary_entered")
        if (exitedStationary) flags.add("stationary_exited")
        val meta = metaJson(fix, activeAfter, next, rawEstimate, smoothedForDecision, flags)

        return FixTransition(
            next,
            SamplingDecision(
                outcome = FixOutcome.ACCEPTED,
                reasons = emptyList(),
                shouldSave = shouldSave,
                strategy = activeAfter,
                requestStrategy = requestStrategyFor(next, config, nowMs),
                smoothedSpeedKmh = smoothedForDecision,
                speedReliable = speedReliable,
                zoneIndex = next.currentZoneIndex,
                stationary = next.stationary,
                qualityDegraded = next.qualityDegraded,
                strategyChanged = strategyChanged,
                stationaryChanged = enteredStationary || exitedStationary,
                zoneChanged = zoneChanged,
                metaJson = meta,
                journalRecords = journal
            )
        )
    }

    // ---------------- 状态分组辅助 ----------------

    private data class AcceptanceState(val lastAccepted: GpsFix?, val pendingSuspect: GpsFix?)
    private data class SaveAnchorState(val timeMs: Long, val lat: Double?, val lng: Double?)

    private fun SamplingRuntimeState.acceptanceState(): AcceptanceState =
        AcceptanceState(lastAccepted = lastAccepted, pendingSuspect = pendingSuspect)

    private fun SamplingRuntimeState.saveState(): SaveAnchorState =
        SaveAnchorState(timeMs = lastSavedTimeMs, lat = lastSavedLat, lng = lastSavedLng)

    private fun SamplingRuntimeState.withAcceptance(acceptance: AcceptanceState): SamplingRuntimeState =
        copy(lastAccepted = acceptance.lastAccepted, pendingSuspect = acceptance.pendingSuspect)

    private fun SamplingRuntimeState.withSaveState(save: SaveAnchorState): SamplingRuntimeState =
        copy(lastSavedTimeMs = save.timeMs, lastSavedLat = save.lat, lastSavedLng = save.lng)

    // ---------------- 内部辅助 ----------------

    private data class RawSpeed(
        val kmh: Double,
        val source: String,
        val reliable: Boolean = true,
        val conflict: Boolean = false,
        val lowConfidence: Boolean = false
    )

    private fun basicInvalidReasons(fix: GpsFix, lastAccepted: GpsFix?, nowMs: Long): List<String> {
        val reasons = ArrayList<String>()
        if (!fix.lat.isFinite() || !fix.lng.isFinite() || fix.lat !in -90.0..90.0 || fix.lng !in -180.0..180.0) {
            reasons.add("invalid_coordinates")
        }
        if (fix.timeMs <= 0L) {
            reasons.add("invalid_time")
        } else {
            if (nowMs > 0L && fix.timeMs > nowMs + FUTURE_TOLERANCE_MS) reasons.add("future_timestamp")
            if (nowMs > 0L && nowMs - fix.timeMs > STALE_FIX_MS) reasons.add("stale_timestamp")
        }
        if (lastAccepted != null && fix.timeMs <= lastAccepted.timeMs) {
            reasons.add("non_increasing_time")
        }
        return reasons
    }

    private fun qualityReject(
        base: SamplingRuntimeState,
        fix: GpsFix,
        nowMs: Long,
        reasons: List<String>,
        journal: MutableList<RejectedFixRecord>,
        cfg: DynamicSamplingConfig
    ): FixTransition {
        val rejects = base.consecutiveQualityRejects + 1
        var next = base.copy(
            consecutiveQualityRejects = rejects,
            consecutiveGoodFixes = 0,
            poorAccuracyStreak = 0,
            recoveryBaselineMeters = 0.0
        )
        if (!next.qualityDegraded && rejects >= QUALITY_REJECT_THRESHOLD) {
            next = next.copy(qualityDegraded = true, consecutiveGoodFixes = 0, recoveryBaselineMeters = 0.0)
        }
        if (next.qualityDegraded) {
            next = next.copy(candidateZoneIndex = -1, candidateSamples = 0, candidateSinceMs = 0L, probeUntilMs = 0L)
        }
        journal += recordOf(fix, nowMs, "rejected", reasons)
        return FixTransition(
            next,
            rejectDecision(next, cfg, nowMs, reasons, journal, FixOutcome.REJECTED, false, null)
        )
    }

    private fun rejectDecision(
        snapshot: SamplingRuntimeState,
        cfg: DynamicSamplingConfig,
        nowMs: Long,
        reasons: List<String>,
        journal: List<RejectedFixRecord>,
        outcome: FixOutcome = FixOutcome.REJECTED,
        speedReliable: Boolean,
        smoothed: Double?
    ): SamplingDecision {
        val active = activeStrategyFor(snapshot, cfg)
        return SamplingDecision(
            outcome = outcome,
            reasons = reasons,
            shouldSave = false,
            strategy = active,
            requestStrategy = requestStrategyFor(snapshot, cfg, nowMs),
            smoothedSpeedKmh = smoothed,
            speedReliable = speedReliable,
            zoneIndex = snapshot.currentZoneIndex,
            stationary = snapshot.stationary,
            qualityDegraded = snapshot.qualityDegraded,
            journalRecords = journal
        )
    }

    private fun recordOf(fix: GpsFix, nowMs: Long, status: String, reasons: List<String>): RejectedFixRecord =
        RejectedFixRecord(
            timeMs = fix.timeMs, lat = fix.lat, lng = fix.lng,
            accuracyMeters = fix.accuracyMeters, speedMps = fix.speedMps,
            speedAccuracyMps = fix.speedAccuracyMps, status = status,
            reasons = reasons, recordedAtMs = nowMs
        )

    private fun activeStrategyFor(s: SamplingRuntimeState, cfg: DynamicSamplingConfig): SamplingStrategy {
        val zones = cfg.safeZones
        return when {
            cfg.mode == SamplingMode.FIXED -> cfg.fixedStrategy()
            cfg.hikeHighAccuracyMode -> if (s.stationary) cfg.hikeStationaryStrategy else cfg.highAccuracyStrategy
            s.stationary -> cfg.stationaryStrategy
            else -> cfg.zoneStrategy(s.currentZoneIndex.coerceIn(0, zones.lastIndex))
        }
    }

    private fun requestStrategyFor(s: SamplingRuntimeState, cfg: DynamicSamplingConfig, nowMs: Long): SamplingStrategy {
        val active = activeStrategyFor(s, cfg)
        if (cfg.mode != SamplingMode.DYNAMIC) return active
        if (cfg.hikeHighAccuracyMode) {
            // 徒步高精度静止期间，第一点疑似移动即临时恢复 5 秒高精度确认，确认后回到正常高精度移动档位。
            return if (s.stationary && s.stationaryExitCount > 0) {
                cfg.highAccuracyStrategy.copy(id = "hike_probe", isProbe = true)
            } else active
        }
        val zones = cfg.safeZones
        if (s.stationary) {
            // 静置期间若出现疑似移动样本，短暂提高采样频率确认是否退出静止
            return if (s.stationaryExitCount > 0) {
                probeStrategyFor(active, cfg, s.currentZoneIndex.coerceIn(0, zones.lastIndex))
            } else active
        }
        val cand = s.candidateZoneIndex
        if (cand in zones.indices && s.candidateSamples > 0 && nowMs <= s.probeUntilMs) {
            return probeStrategyFor(active, cfg, cand)
        }
        return active
    }

    private fun probeStrategyFor(active: SamplingStrategy, cfg: DynamicSamplingConfig, targetZone: Int): SamplingStrategy {
        val target = cfg.safeZones[targetZone.coerceIn(0, cfg.safeZones.lastIndex)]
        return SamplingStrategy(
            id = "probe:${targetZone}",
            label = target.label,
            intervalSeconds = PROBE_INTERVAL_SECONDS,
            minDistanceMeters = 0,
            maxAccuracyMeters = max(active.maxAccuracyMeters, target.maxAccuracyMeters),
            preferGpsProvider = active.preferGpsProvider,
            zoneIndex = targetZone,
            isProbe = true
        )
    }

    private fun targetZoneIndex(zones: List<SpeedZone>, currentIndex: Int, speedKmh: Double): Int {
        val current = currentIndex.coerceIn(0, zones.lastIndex)
        val zone = zones[current]
        val up = zone.maxKmh
        if (up != null) {
            val upMargin = max(0.5, up * HYSTERESIS_RATIO)
            if (speedKmh >= up + upMargin) return SamplingZones.zoneIndexForSpeed(zones, speedKmh)
        }
        if (current > 0) {
            val down = zone.minKmh
            val downMargin = max(0.5, down * HYSTERESIS_RATIO)
            if (speedKmh <= down - downMargin) return SamplingZones.zoneIndexForSpeed(zones, speedKmh)
        }
        return current
    }

    private fun estimateRawSpeed(fix: GpsFix, lastAccepted: GpsFix?, relocationConfirmed: Boolean): RawSpeed? {
        val doppler = dopplerSpeedKmh(fix)
        if (doppler != null) {
            val missingSpeedAccuracy = fix.speedAccuracyMps == null
            val derived = if (relocationConfirmed) null else derivedSpeedKmh(fix, lastAccepted)
            // 规则：speedAccuracyMps 缺失只代表精度未知，不拒绝基础有效的 Doppler；
            // 无位移佐证时仍接受并标记低置信度。只有 Doppler 与位移速度真实冲突时才隔离该速度。
            if (derived != null && speedsConflict(doppler, derived)) {
                return RawSpeed(
                    doppler, "doppler", reliable = false, conflict = true, lowConfidence = missingSpeedAccuracy
                )
            }
            return RawSpeed(doppler, "doppler", reliable = true, lowConfidence = missingSpeedAccuracy)
        }
        if (relocationConfirmed) return null
        derivedSpeedKmh(fix, lastAccepted)?.let { return RawSpeed(it, "displacement") }
        return null
    }

    private fun speedsConflict(aKmh: Double, bKmh: Double): Boolean {
        val maxAbs = max(kotlin.math.abs(aKmh), kotlin.math.abs(bKmh))
        return kotlin.math.abs(aKmh - bKmh) > max(5.0, 0.35 * maxAbs)
    }

    private fun updateSpeedHistory(history: List<SpeedObservation>, timeMs: Long, speedKmh: Double): List<SpeedObservation> {
        val base = if (history.isNotEmpty() && timeMs - history.last().timeMs > SPEED_HISTORY_GAP_MS) emptyList() else history
        return (base + SpeedObservation(timeMs, speedKmh)).takeLast(SPEED_HISTORY_MAX)
    }

    private fun smoothedSpeedKmh(history: List<SpeedObservation>, timeMs: Long): Double? {
        val fresh = history.filter { timeMs - it.timeMs in 0..SPEED_HISTORY_GAP_MS }
        if (fresh.isEmpty()) return null
        val recent = fresh.takeLast(3).map { it.speedKmh }.sorted()
        return when (recent.size) {
            1 -> recent[0]
            2 -> (recent[0] + recent[1]) / 2.0
            else -> recent[recent.size / 2]
        }
    }

    private fun isSaveDue(fix: GpsFix, strategy: SamplingStrategy, s: SamplingRuntimeState): Boolean {
        val lastT = s.lastSavedTimeMs
        if (lastT <= 0L) return true
        val elapsed = fix.timeMs - lastT
        if (elapsed <= 0L || elapsed < strategy.intervalMs) return false
        if (strategy.minDistanceMeters > 0) {
            val lat = s.lastSavedLat
            val lng = s.lastSavedLng
            if (lat != null && lng != null) {
                val dist = gpsDistanceMeters(lat, lng, fix.lat, fix.lng)
                if (dist < strategy.minDistanceMeters) return false
            }
        }
        return true
    }

    private fun metaJson(
        fix: GpsFix,
        strategy: SamplingStrategy,
        s: SamplingRuntimeState,
        raw: RawSpeed?,
        smoothedKmh: Double?,
        flags: List<String>
    ): String {
        val gps = JSONObject().apply {
            put("strategy", strategy.id)
            put("strategyLabel", strategy.label)
            put("zoneIndex", s.currentZoneIndex)
            put("stationary", s.stationary)
            put("speedKmh", if (smoothedKmh != null && smoothedKmh.isFinite()) round(smoothedKmh * 10.0) / 10.0 else JSONObject.NULL)
            put("speedSource", raw?.source ?: "unavailable")
            // P2-3：质量是否 degraded 只由状态机 qualityDegraded 决定；flags 仅作诊断标记。
            put("quality", if (s.qualityDegraded) "degraded" else "ok")
            put("flags", JSONArray(flags))
        }
        return JSONObject().put("gpsSampling", gps).toString()
    }

    companion object {
        const val MAX_PLAUSIBLE_SPEED_MPS = 350.0 // 1260 km/h，高于民用航空巡航仍留余量
        const val STALE_FIX_MS = 5 * 60_000L
        const val FUTURE_TOLERANCE_MS = 2 * 60_000L
        const val PROBE_INTERVAL_SECONDS = 3
        const val PROBE_WINDOW_MS = 30_000L
        const val CONFIRM_SAMPLES = 3
        const val MIN_CONFIRM_MS = 3_000L
        const val MIN_SWITCH_INTERVAL_MS = 3_000L
        const val HYSTERESIS_RATIO = 0.10
        const val QUALITY_REJECT_THRESHOLD = 3
        const val QUALITY_RECOVERY_SAMPLES = 3
        const val SPEED_HISTORY_GAP_MS = 60_000L
        const val SPEED_HISTORY_MAX = 5
        const val STATIONARY_REDETECT_MS = 120_000L

        /**
         * 单次重新定位看门狗阈值：静止时固定 120 秒定期复检；普通档位按 2 倍目标间隔 + 30 秒，
         * 且不低于 90 秒；服务刚启动尚未收到任何回调时 30 秒主动探测。
         */
        fun redetectThresholdMs(stationary: Boolean, intervalMs: Long, noCallbackYet: Boolean): Long = when {
            noCallbackYet -> 30_000L
            stationary -> STATIONARY_REDETECT_MS
            else -> maxOf(intervalMs * 2 + 30_000L, 90_000L)
        }

        fun gpsDistanceMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double =
            haversineKm(lat1, lng1, lat2, lng2) * 1000.0

        fun isImplausibleJump(a: GpsFix, b: GpsFix): Boolean {
            val dtMs = b.timeMs - a.timeMs
            // 时间未前进不能视为“非跳变”，避免倒序 pending 被误确认迁移。
            if (dtMs <= 0L) return true
            val dist = gpsDistanceMeters(a.lat, a.lng, b.lat, b.lng)
            val speedMps = dist / (dtMs / 1000.0)
            return speedMps > MAX_PLAUSIBLE_SPEED_MPS
        }

        /**
         * 多普勒速度基础有效性：
         * - speedMps 必须有限、>= 0、<= 350 m/s；
         * - speedAccuracyMps 仅在非空时校验，必须有限、>= 0、<= max(2.5, 25% 速度)；
         * - speedAccuracyMps 缺失时只按 speedMps 判断，视为精度未知而不是无效。
         */
        fun dopplerSpeedKmh(fix: GpsFix): Double? {
            val s = fix.speedMps ?: return null
            if (!s.isFinite() || s < 0.0 || s > MAX_PLAUSIBLE_SPEED_MPS) return null
            val acc = fix.speedAccuracyMps
            if (acc != null) {
                if (!acc.isFinite() || acc < 0.0 || acc > max(2.5, 0.25 * max(s, 1.0))) return null
            }
            return s * 3.6
        }

        /** 位移推算速度：考虑两端定位误差；误差过大时返回 null，避免速度不可靠时乱切档。 */
        fun derivedSpeedKmh(fix: GpsFix, last: GpsFix?): Double? {
            if (last == null) return null
            val dtMs = fix.timeMs - last.timeMs
            if (dtMs < 1_000L || dtMs > 600_000L) return null
            val accA = last.accuracyMeters?.takeIf { it.isFinite() && it > 0.0 } ?: return null
            val accB = fix.accuracyMeters?.takeIf { it.isFinite() && it > 0.0 } ?: return null
            val dist = gpsDistanceMeters(last.lat, last.lng, fix.lat, fix.lng)
            val uncertainty = accA + accB
            val dtSec = dtMs / 1000.0
            val noiseSpeedMps = uncertainty / dtSec
            // P2-5：小位移零速需要同时满足很小的相对距离与低噪声速度，避免把缓慢移动当成可靠 0 速度。
            val zeroTolerance = max(1.5, minOf(accA, accB) * 0.25)
            if (dist <= zeroTolerance) {
                return if (noiseSpeedMps <= 1.5) 0.0 else null
            }
            val derivedMps = dist / dtSec
            if (derivedMps > MAX_PLAUSIBLE_SPEED_MPS) return null
            if (noiseSpeedMps > max(2.5, 0.30 * derivedMps)) return null
            return derivedMps * 3.6
        }
    }
}

/** 运行时状态 JSON 编解码；损坏时安全回退到初始状态，不影响服务启动。 */
object SamplingStateCodec {
    fun encode(s: SamplingRuntimeState): String = JSONObject().apply {
        put("v", 1)
        put("zone", s.currentZoneIndex)
        put("candidateZone", s.candidateZoneIndex)
        put("candidateSamples", s.candidateSamples)
        put("candidateSince", s.candidateSinceMs)
        put("probeUntil", s.probeUntilMs)
        put("lastSwitch", s.lastSwitchTimeMs)
        put("stationary", s.stationary)
        put("stationarySince", s.stationarySinceMs)
        put("stationaryAnchorLat", s.stationaryAnchorLat ?: JSONObject.NULL)
        put("stationaryAnchorLng", s.stationaryAnchorLng ?: JSONObject.NULL)
        put("stationaryExitCount", s.stationaryExitCount)
        put("stillSince", s.stillSinceMs)
        put("stillAnchorLat", s.stillAnchorLat ?: JSONObject.NULL)
        put("stillAnchorLng", s.stillAnchorLng ?: JSONObject.NULL)
        put("stillAnchorAccuracy", s.stillAnchorAccuracy)
        put("outsideCount", s.outsideCount)
        put("lastAccepted", s.lastAccepted?.let { fixToJson(it) } ?: JSONObject.NULL)
        put("lastSavedTime", s.lastSavedTimeMs)
        put("lastSavedLat", s.lastSavedLat ?: JSONObject.NULL)
        put("lastSavedLng", s.lastSavedLng ?: JSONObject.NULL)
        put("qualityDegraded", s.qualityDegraded)
        put("qualityRejects", s.consecutiveQualityRejects)
        put("goodFixes", s.consecutiveGoodFixes)
        put("baseline", s.accuracyBaselineMeters)
        put("recoveryBaseline", s.recoveryBaselineMeters)
        put("poorStreak", s.poorAccuracyStreak)
        val hist = JSONArray()
        s.speedHistory.forEach { hist.put(JSONArray().put(it.timeMs).put(it.speedKmh)) }
        put("speedHistory", hist)
        put("pending", s.pendingSuspect?.let { fixToJson(it) } ?: JSONObject.NULL)
        put("lastStrategy", s.lastStrategyId)
    }.toString()

    fun decode(raw: String?): SamplingRuntimeState {
        if (raw.isNullOrBlank()) return SamplingRuntimeState()
        return runCatching {
            val o = JSONObject(raw)
            val hist = ArrayList<SpeedObservation>()
            o.optJSONArray("speedHistory")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val pair = arr.optJSONArray(i) ?: continue
                    if (pair.length() >= 2) hist.add(SpeedObservation(pair.getLong(0), pair.getDouble(1)))
                }
            }
            SamplingRuntimeState(
                currentZoneIndex = o.optInt("zone", 0),
                candidateZoneIndex = o.optInt("candidateZone", -1),
                candidateSamples = o.optInt("candidateSamples", 0),
                candidateSinceMs = o.optLong("candidateSince", 0L),
                probeUntilMs = o.optLong("probeUntil", 0L),
                lastSwitchTimeMs = o.optLong("lastSwitch", 0L),
                stationary = o.optBoolean("stationary", false),
                stationarySinceMs = o.optLong("stationarySince", 0L),
                stationaryAnchorLat = optDoubleOrNull(o, "stationaryAnchorLat"),
                stationaryAnchorLng = optDoubleOrNull(o, "stationaryAnchorLng"),
                stationaryExitCount = o.optInt("stationaryExitCount", 0),
                stillSinceMs = o.optLong("stillSince", 0L),
                stillAnchorLat = optDoubleOrNull(o, "stillAnchorLat"),
                stillAnchorLng = optDoubleOrNull(o, "stillAnchorLng"),
                stillAnchorAccuracy = o.optDouble("stillAnchorAccuracy", 0.0),
                outsideCount = o.optInt("outsideCount", 0),
                lastAccepted = o.optJSONObject("lastAccepted")?.let { fixFromJson(it) },
                lastSavedTimeMs = o.optLong("lastSavedTime", 0L),
                lastSavedLat = optDoubleOrNull(o, "lastSavedLat"),
                lastSavedLng = optDoubleOrNull(o, "lastSavedLng"),
                qualityDegraded = o.optBoolean("qualityDegraded", false),
                consecutiveQualityRejects = o.optInt("qualityRejects", 0),
                consecutiveGoodFixes = o.optInt("goodFixes", 0),
                accuracyBaselineMeters = o.optDouble("baseline", 0.0).takeIf { it.isFinite() } ?: 0.0,
                recoveryBaselineMeters = o.optDouble("recoveryBaseline", 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
                poorAccuracyStreak = o.optInt("poorStreak", 0),
                speedHistory = hist,
                pendingSuspect = o.optJSONObject("pending")?.let { fixFromJson(it) },
                lastStrategyId = o.optString("lastStrategy", "")
            )
        }.getOrDefault(SamplingRuntimeState())
    }

    private fun fixToJson(f: GpsFix): JSONObject = JSONObject().apply {
        put("t", f.timeMs); put("lat", f.lat); put("lng", f.lng)
        put("acc", f.accuracyMeters ?: JSONObject.NULL)
        put("spd", f.speedMps ?: JSONObject.NULL)
        put("spdAcc", f.speedAccuracyMps ?: JSONObject.NULL)
        put("alt", f.altitude ?: JSONObject.NULL)
        put("provider", f.provider ?: JSONObject.NULL)
    }

    private fun fixFromJson(o: JSONObject): GpsFix? {
        val t = o.optLong("t", 0L)
        val lat = o.optDouble("lat", Double.NaN)
        val lng = o.optDouble("lng", Double.NaN)
        if (!lat.isFinite() || !lng.isFinite()) return null
        return GpsFix(
            timeMs = t, lat = lat, lng = lng,
            accuracyMeters = optDoubleOrNull(o, "acc"),
            speedMps = optDoubleOrNull(o, "spd"),
            speedAccuracyMps = optDoubleOrNull(o, "spdAcc"),
            altitude = optDoubleOrNull(o, "alt"),
            provider = if (o.isNull("provider")) null else o.optString("provider")
        )
    }

    private fun optDoubleOrNull(o: JSONObject, key: String): Double? {
        if (!o.has(key) || o.isNull(key)) return null
        val v = o.optDouble(key, Double.NaN)
        return if (v.isFinite()) v else null
    }
}