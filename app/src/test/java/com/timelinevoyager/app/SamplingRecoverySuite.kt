// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.app.Application
import com.timelinevoyager.app.domain.DynamicSamplingConfig
import com.timelinevoyager.app.domain.DynamicSamplingController
import com.timelinevoyager.app.domain.FixOutcome
import com.timelinevoyager.app.domain.GpsFix
import com.timelinevoyager.app.domain.SamplingDecision
import com.timelinevoyager.app.domain.SamplingMode
import com.timelinevoyager.app.domain.SamplingRuntimeState
import com.timelinevoyager.app.domain.SamplingStateCodec
import com.timelinevoyager.app.domain.SpeedObservation
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 阶段 2 行为测试：P1-1 Gate A/B 状态分组、P1-5 渐进恢复、P2-2 候选/探针时间基准。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SamplingRecoverySuite {
    private val baseMs = 1_700_000_000_000L
    private val lat0 = 29.5
    private val lng0 = 106.5
    private val engine = DynamicSamplingController()
    private val config = DynamicSamplingConfig()

    private fun fix(
        offsetSec: Double,
        speedKmh: Double = 5.0,
        accuracy: Double? = 10.0,
        doppler: Boolean = true
    ): GpsFix {
        val time = baseMs + (offsetSec * 1000.0).toLong()
        return GpsFix(
            timeMs = time,
            lat = lat0,
            lng = lng0,
            accuracyMeters = accuracy,
            speedMps = if (doppler) speedKmh / 3.6 else null,
            speedAccuracyMps = if (doppler) 0.5 else null
        )
    }

    private fun anchor(accuracy: Double = 8.0): GpsFix = GpsFix(
        timeMs = baseMs,
        lat = lat0,
        lng = lng0,
        accuracyMeters = accuracy,
        speedMps = 5.0 / 3.6,
        speedAccuracyMps = 0.5
    )

    private fun baseState(
        zoneIndex: Int = 1,
        accuracyBaseline: Double = 8.0,
        stationary: Boolean = false
    ): SamplingRuntimeState = SamplingRuntimeState(
        currentZoneIndex = zoneIndex,
        stationary = stationary,
        stationarySinceMs = if (stationary) baseMs - 200_000L else 0L,
        stationaryAnchorLat = if (stationary) lat0 else null,
        stationaryAnchorLng = if (stationary) lng0 else null,
        lastAccepted = anchor(),
        lastSavedTimeMs = baseMs,
        accuracyBaselineMeters = accuracyBaseline,
        consecutiveGoodFixes = 3,
        lastStrategyId = if (stationary) "stationary" else "zone:$zoneIndex"
    )

    private fun step(
        state: SamplingRuntimeState,
        gpsFix: GpsFix,
        cfg: DynamicSamplingConfig = config,
        nowMs: Long = gpsFix.timeMs + 500,
        confirmSave: Boolean = true
    ): Pair<SamplingRuntimeState, SamplingDecision> {
        val transition = engine.advanceFix(state, cfg, gpsFix, nowMs)
        val decision = transition.decision
        val committed = if (confirmSave && decision.outcome == FixOutcome.ACCEPTED && decision.shouldSave) {
            engine.confirmSaved(transition.state, gpsFix)
        } else transition.state
        return committed to decision
    }

    private fun degradedState(baseline: Double = 8.0, badAccuracy: Double = 100.0): Pair<SamplingRuntimeState, Double> {
        var state = baseState(accuracyBaseline = baseline)
        var offset = 5.0
        repeat(3) {
            val gps = fix(offset, speedKmh = 5.0, accuracy = badAccuracy)
            val (next, decision) = step(state, gps, confirmSave = false)
            assertEquals(FixOutcome.REJECTED, decision.outcome)
            state = next
            offset += 5.0
        }
        assertTrue("连续质量拒收后应进入 degraded", state.qualityDegraded)
        return state to offset
    }

    // ---------------- P1-1 Gate A / Gate B ----------------

    @Test fun p11Zone1ToZone3KeepsObservationAndSavesOnlyAfterSwitch() {
        var state = baseState(zoneIndex = 1)
        val decisions = ArrayList<SamplingDecision>()
        val saved = ArrayList<GpsFix>()
        var acceptedAt = -1
        for (i in 1..3) {
            val gps = fix(i * 5.0, speedKmh = 90.0, accuracy = 40.0)
            val transition = engine.advanceFix(state, config, gps, gps.timeMs + 500)
            decisions += transition.decision
            state = transition.state
            if (transition.decision.outcome == FixOutcome.ACCEPTED && transition.decision.shouldSave) {
                saved += gps
                state = engine.confirmSaved(state, gps)
            }
            if (i <= 2) {
                assertEquals("Gate B 未通过前不得接受", FixOutcome.REJECTED, transition.decision.outcome)
                assertTrue(transition.decision.reasons.contains("accuracy_exceeds_strategy_limit"))
                assertEquals(i, state.candidateZoneIndex.takeIf { it == 3 }?.let { state.candidateSamples } ?: -1)
                assertEquals("Gate B 失败不得更新 lastAccepted", anchor().timeMs, state.lastAccepted!!.timeMs)
                assertEquals("Gate B 失败不得更新 lastSaved", baseMs, state.lastSavedTimeMs)
            }
            if (i == 3) acceptedAt = i
        }
        assertEquals("第 3 帧切档后才接受", 3, acceptedAt)
        assertEquals(FixOutcome.ACCEPTED, decisions[2].outcome)
        assertEquals("zone:3", decisions[2].strategy.id)
        assertEquals(3, state.currentZoneIndex)
        assertEquals("仅第 3 帧后写入", 1, saved.size)
        assertEquals(fix(15.0, speedKmh = 90.0, accuracy = 40.0).timeMs, state.lastSavedTimeMs)
        assertTrue(decisions[0].reasons.contains("accuracy_exceeds_strategy_limit"))
        assertTrue("Gate B 失败时速度观察仍应推进", state.speedHistory.isNotEmpty())
    }

    @Test fun p11GlobalAccuracyLimitDoesNotPolluteObservation() {
        val initial = baseState(zoneIndex = 1).copy(
            speedHistory = listOf(SpeedObservation(baseMs, 5.0)),
            lastAccepted = anchor()
        )
        val gps = fix(5.0, speedKmh = 90.0, accuracy = 55.0)
        val (after, decision) = step(initial, gps, confirmSave = false)
        assertEquals(FixOutcome.REJECTED, decision.outcome)
        assertTrue(decision.reasons.contains("accuracy_exceeds_max_limit"))
        assertEquals("全局硬上限失败不得推进速度历史", initial.speedHistory, after.speedHistory)
        assertEquals(-1, after.candidateZoneIndex)
        assertEquals(0, after.candidateSamples)
        assertEquals(initial.lastAccepted, after.lastAccepted)
        assertEquals(initial.lastSavedTimeMs, after.lastSavedTimeMs)
        assertEquals(initial.stationary, after.stationary)
        assertFalse(decision.shouldSave)
    }

    @Test fun p11StationaryExitGateBFailureKeepsObservationAndCanRecover() {
        var state = baseState(zoneIndex = 0, stationary = true)
        val first = fix(5.0, speedKmh = 5.0, accuracy = 40.0)
        val (s1, d1) = step(state, first)
        assertEquals("静止期间第一帧退出计数可接受", FixOutcome.ACCEPTED, d1.outcome)
        assertTrue("第一帧仍处于 stationary", s1.stationary)
        val firstAcceptedTime = s1.lastAccepted!!.timeMs
        assertEquals(first.timeMs, firstAcceptedTime)
        val savedBefore = s1.lastSavedTimeMs

        val second = fix(10.0, speedKmh = 5.0, accuracy = 40.0)
        val transition2 = engine.advanceFix(s1, config, second, second.timeMs + 500)
        val d2 = transition2.decision
        state = transition2.state
        assertEquals("第二帧退出静止但 Gate B 失败", FixOutcome.REJECTED, d2.outcome)
        assertTrue(d2.reasons.contains("accuracy_exceeds_strategy_limit"))
        assertFalse("ObservationState 应提交退出静止", state.stationary)
        assertEquals("ObservationState 应提交新档位", 1, state.currentZoneIndex)
        assertEquals("不得更新 lastAccepted", firstAcceptedTime, state.lastAccepted!!.timeMs)
        assertEquals("不得更新 lastSaved", savedBefore, state.lastSavedTimeMs)
        assertEquals(0, state.candidateSamples)
        assertFalse(d2.shouldSave)

        // 40m 在 zone:1 目标上限 30m 之外：Gate A 纯拒收，不得把 stationary 锁回 true
        val third = fix(15.0, speedKmh = 5.0, accuracy = 40.0)
        val (s3, d3) = step(state, third, confirmSave = false)
        assertEquals(FixOutcome.REJECTED, d3.outcome)
        assertTrue(d3.reasons.contains("accuracy_exceeds_zone_limit"))
        assertFalse("Gate A 失败后仍保持已提交的退出状态", s3.stationary)
        assertEquals(1, s3.currentZoneIndex)
        assertEquals(firstAcceptedTime, s3.lastAccepted!!.timeMs)

        val fourth = fix(20.0, speedKmh = 5.0, accuracy = 25.0)
        val (s4, d4) = step(s3, fourth)
        assertEquals("精度恢复后可重新 accepted", FixOutcome.ACCEPTED, d4.outcome)
        assertEquals("zone:1", d4.strategy.id)
        assertEquals(fourth.timeMs, s4.lastAccepted!!.timeMs)
    }

    @Test fun p11StationaryExitToHighSpeedZoneAllowsAcceptAndSave() {
        var state = baseState(zoneIndex = 0, stationary = true)
        val first = fix(5.0, speedKmh = 90.0, accuracy = 40.0)
        val (s1, d1) = step(state, first, confirmSave = false)
        assertEquals(FixOutcome.ACCEPTED, d1.outcome)
        assertTrue(s1.stationary)

        val second = fix(10.0, speedKmh = 90.0, accuracy = 40.0)
        val (s2, d2) = step(s1, second)
        assertEquals(FixOutcome.ACCEPTED, d2.outcome)
        assertEquals("zone:3", d2.strategy.id)
        assertFalse(s2.stationary)
        assertEquals(3, s2.currentZoneIndex)
        assertTrue("40m <= zone:3 50m，退出确认后应允许保存", d2.shouldSave)
        assertEquals(second.timeMs, s2.lastSavedTimeMs)
    }

    @Test fun p11Zone1Accuracy40RejectsWithoutPollutingThenRecovers() {
        var state = baseState(zoneIndex = 1)
        val initialHistory = state.speedHistory
        val initialStillSince = state.stillSinceMs
        val initialAccepted = state.lastAccepted
        repeat(10) { i ->
            val gps = fix((i + 1) * 5.0, speedKmh = 5.0, accuracy = 40.0)
            val (next, decision) = step(state, gps, confirmSave = false)
            assertEquals(FixOutcome.REJECTED, decision.outcome)
            assertTrue(decision.reasons.contains("accuracy_exceeds_zone_limit"))
            assertFalse(decision.shouldSave)
            state = next
        }
        assertEquals("Gate A 失败不得污染速度历史", initialHistory, state.speedHistory)
        assertEquals("Gate A 失败不得推进静止候选窗口", initialStillSince, state.stillSinceMs)
        assertEquals("Gate A 失败不得更新 lastAccepted", initialAccepted, state.lastAccepted)

        val recovered = fix(60.0, speedKmh = 5.0, accuracy = 30.0)
        val (s2, d2) = step(state, recovered)
        assertEquals(FixOutcome.ACCEPTED, d2.outcome)
        assertEquals(recovered, s2.lastAccepted)
    }

    @Test fun p11FixedAndHighAccuracyModesPreserveStrategyLimits() {
        val fixedConfig = DynamicSamplingConfig(
            mode = SamplingMode.FIXED,
            fixedMaxAccuracyMeters = 50,
            fixedIntervalSeconds = 10
        )
        val dFixedOk = engine.advanceFix(baseState(), fixedConfig, fix(5.0, accuracy = 50.0), baseMs + 5_500).decision
        assertEquals(FixOutcome.ACCEPTED, dFixedOk.outcome)
        assertEquals("fixed:balanced", dFixedOk.strategy.id)
        val dFixedTooWide = engine.advanceFix(baseState(), fixedConfig, fix(5.0, accuracy = 51.0), baseMs + 5_500).decision
        assertEquals(FixOutcome.REJECTED, dFixedTooWide.outcome)
        assertTrue(dFixedTooWide.reasons.contains("accuracy_exceeds_max_limit"))

        val highConfig = DynamicSamplingConfig(hikeHighAccuracyMode = true)
        val dHighOk = engine.advanceFix(baseState(), highConfig, fix(5.0, accuracy = 50.0), baseMs + 5_500).decision
        assertEquals(FixOutcome.ACCEPTED, dHighOk.outcome)
        assertEquals("high_accuracy", dHighOk.strategy.id)
        val dHighTooWide = engine.advanceFix(baseState(), highConfig, fix(5.0, accuracy = 51.0), baseMs + 5_500).decision
        assertEquals(FixOutcome.REJECTED, dHighTooWide.outcome)
    }

    @Test fun p11UnavailableSpeedDoesNotSwitchHighZone() {
        val initial = baseState(zoneIndex = 0).copy(
            lastAccepted = anchor(),
            currentZoneIndex = 0,
            lastStrategyId = "zone:0"
        )
        val gps = fix(5.0, speedKmh = 5.0, accuracy = 40.0, doppler = false)
        val (state, decision) = step(initial, gps, confirmSave = false)
        assertEquals(FixOutcome.ACCEPTED, decision.outcome)
        assertEquals(0, state.currentZoneIndex)
        assertEquals(-1, state.candidateZoneIndex)
        assertEquals("Doppler 不可用且位移推算不可靠时不得错误切高速档", "zone:0", decision.strategy.id)
    }

    @Test fun p11GateBFailureDoesNotConfirmPendingRelocation() {
        var state = baseState(zoneIndex = 1)
        val farLat = lat0 + 0.02
        val jump1 = GpsFix(baseMs + 5_000, farLat, lng0, 10.0, 90.0 / 3.6, 0.5)
        val held = engine.advanceFix(state, config, jump1, jump1.timeMs + 500)
        assertEquals(FixOutcome.HELD_SUSPECT, held.decision.outcome)
        assertEquals(jump1, held.state.pendingSuspect)
        state = held.state

        // 与 pending 一致的新位置，40m 通过 Gate A（目标 zone:4 50m）但当前 zone:1 的 Gate B 失败
        val relocation = GpsFix(baseMs + 10_000, farLat + 0.001, lng0, 40.0, 90.0 / 3.6, 0.5)
        val failed = engine.advanceFix(state, config, relocation, relocation.timeMs + 500)
        assertEquals(FixOutcome.REJECTED, failed.decision.outcome)
        assertTrue(failed.decision.reasons.contains("accuracy_exceeds_strategy_limit"))
        assertEquals("Gate B 失败不得确认迁移", anchor().timeMs, failed.state.lastAccepted!!.timeMs)
        assertEquals("pending 必须保留以便后续追踪", jump1, failed.state.pendingSuspect)
        assertTrue(failed.decision.journalRecords.none { it.reasons.contains("jump_relocation_initial") })
        assertFalse(failed.decision.shouldSave)

        // 同一新位置精度恢复后，仍可确认迁移并从 pending 恢复
        val goodRelocation = GpsFix(baseMs + 15_000, farLat + 0.002, lng0, 10.0, 90.0 / 3.6, 0.5)
        val recovered = engine.advanceFix(failed.state, config, goodRelocation, goodRelocation.timeMs + 500)
        assertEquals(FixOutcome.ACCEPTED, recovered.decision.outcome)
        assertEquals(goodRelocation, recovered.state.lastAccepted)
        assertNull(recovered.state.pendingSuspect)
        assertTrue(recovered.decision.journalRecords.any { it.reasons.contains("jump_relocation_initial") })
    }

    // ---------------- P1-5 渐进恢复 ----------------

    @Test fun p15ProgressiveRecoveryFromBaseline8At25To29() {
        val (degraded, nextOffset) = degradedState(baseline = 8.0)
        var state = degraded
        var offset = nextOffset

        val r1 = fix(offset, accuracy = 25.0)
        val (s1, d1) = step(state, r1, confirmSave = false)
        assertEquals(FixOutcome.ACCEPTED, d1.outcome)
        assertTrue(s1.qualityDegraded)
        assertEquals(25.0, s1.recoveryBaselineMeters, 1e-9)
        assertEquals(1, s1.consecutiveGoodFixes)
        assertEquals("恢复期间不覆盖原 baseline", 8.0, s1.accuracyBaselineMeters, 1e-9)
        state = s1; offset += 5.0

        val r2 = fix(offset, accuracy = 28.0)
        val (s2, d2) = step(state, r2, confirmSave = false)
        assertEquals(FixOutcome.ACCEPTED, d2.outcome)
        assertTrue(s2.qualityDegraded)
        assertEquals(25.0 * 0.7 + 28.0 * 0.3, s2.recoveryBaselineMeters, 1e-9)
        assertEquals(2, s2.consecutiveGoodFixes)
        state = s2; offset += 5.0

        val r3 = fix(offset, accuracy = 29.0)
        val (s3, d3) = step(state, r3, confirmSave = false)
        assertEquals(FixOutcome.ACCEPTED, d3.outcome)
        assertFalse("第 3 个合格恢复样本后解除 degraded", s3.qualityDegraded)
        val expectedBaseline = (25.0 * 0.7 + 28.0 * 0.3) * 0.7 + 29.0 * 0.3
        assertEquals(expectedBaseline, s3.accuracyBaselineMeters, 1e-9)
        assertEquals(0.0, s3.recoveryBaselineMeters, 1e-9)
        assertEquals(0, s3.consecutiveGoodFixes)
        assertEquals(0, s3.consecutiveQualityRejects)
        assertFalse(d3.qualityDegraded)
        assertNotNull(s3.lastAccepted)
    }

    @Test fun p15RecoveryFromBaseline10With20_25_24() {
        val (degraded, nextOffset) = degradedState(baseline = 10.0, badAccuracy = 80.0)
        var state = degraded
        var offset = nextOffset
        val accs = listOf(20.0, 25.0, 24.0)
        for ((idx, acc) in accs.withIndex()) {
            val gps = fix(offset, accuracy = acc)
            val (next, decision) = step(state, gps, confirmSave = false)
            assertEquals(FixOutcome.ACCEPTED, decision.outcome)
            state = next
            offset += 5.0
            if (idx < 2) assertTrue(state.qualityDegraded) else assertFalse(state.qualityDegraded)
        }
        val expected = ((20.0 * 0.7 + 25.0 * 0.3) * 0.7) + 24.0 * 0.3
        assertEquals(expected, state.accuracyBaselineMeters, 1e-9)
        assertTrue("不应被固定 20m 阈值卡死，恢复后 baseline 接近当前环境", state.accuracyBaselineMeters > 20.0)
    }

    @Test fun p15Alternating29And31DoesNotRecoverOrFlap() {
        val (degraded, nextOffset) = degradedState(baseline = 8.0)
        var state = degraded
        var offset = nextOffset
        var everRecovered = false
        repeat(100) { i ->
            val acc = if (i % 2 == 0) 29.0 else 31.0
            val gps = fix(offset, accuracy = acc)
            val (next, decision) = step(state, gps, confirmSave = false)
            state = next
            offset += 5.0
            if (i % 2 == 0) {
                assertEquals(FixOutcome.ACCEPTED, decision.outcome)
            } else {
                assertEquals(FixOutcome.REJECTED, decision.outcome)
                assertTrue(decision.reasons.contains("accuracy_exceeds_zone_limit"))
            }
            if (!state.qualityDegraded) everRecovered = true
        }
        assertFalse("29/31 交替不应产生错误恢复", everRecovered)
        assertTrue(state.qualityDegraded)
        assertEquals(0, state.consecutiveGoodFixes)
        assertEquals(0.0, state.recoveryBaselineMeters, 1e-9)
    }

    @Test fun p15Sustained100mStaysDegradedAndNeverSaves() {
        val (degraded, nextOffset) = degradedState(baseline = 8.0, badAccuracy = 100.0)
        var state = degraded
        var offset = nextOffset
        repeat(100) {
            val gps = fix(offset, accuracy = 100.0)
            val (next, decision) = step(state, gps, confirmSave = false)
            assertEquals(FixOutcome.REJECTED, decision.outcome)
            assertTrue(decision.reasons.contains("accuracy_exceeds_max_limit"))
            assertFalse(decision.shouldSave)
            state = next
            offset += 5.0
        }
        assertTrue(state.qualityDegraded)
        assertEquals(0, state.consecutiveGoodFixes)
        assertEquals(0.0, state.recoveryBaselineMeters, 1e-9)
        assertEquals(anchor(), state.lastAccepted)
        assertEquals(baseMs, state.lastSavedTimeMs)
    }

    @Test fun p15RecoveryPeriodAccuracy40IsRejectedAndDoesNotRecover() {
        val (degraded, nextOffset) = degradedState(baseline = 8.0)
        val gps = fix(nextOffset, accuracy = 40.0)
        val (state, decision) = step(degraded, gps, confirmSave = false)
        assertEquals(FixOutcome.REJECTED, decision.outcome)
        assertTrue(decision.reasons.contains("accuracy_exceeds_zone_limit"))
        assertTrue(state.qualityDegraded)
        assertEquals(0, state.consecutiveGoodFixes)
        assertEquals(0.0, state.recoveryBaselineMeters, 1e-9)
        assertEquals(anchor(), state.lastAccepted)
        assertFalse(decision.shouldSave)
    }

    @Test fun p15RecoveryThenCanAccumulateCandidatesAndSwitchHighZone() {
        val (degraded, nextOffset) = degradedState(baseline = 8.0)
        var state = degraded
        var offset = nextOffset
        for (acc in listOf(25.0, 28.0, 29.0)) {
            val gps = fix(offset, accuracy = acc)
            state = step(state, gps, confirmSave = false).first
            offset += 5.0
        }
        assertFalse(state.qualityDegraded)
        repeat(8) {
            val gps = fix(offset, speedKmh = 50.0, accuracy = 10.0)
            val (next, decision) = step(state, gps)
            state = next
            offset += 5.0
            assertEquals(FixOutcome.ACCEPTED, decision.outcome)
        }
        assertEquals("恢复后应可重新累计候选并切换到车辆档", 2, state.currentZoneIndex)
        assertEquals("zone:2", state.lastStrategyId)
    }

    @Test fun p15Sustained25To30AfterRecoveryStaysNonDegraded() {
        val (degraded, nextOffset) = degradedState(baseline = 8.0)
        var state = degraded
        var offset = nextOffset
        repeat(100) { i ->
            val acc = if (i % 2 == 0) 25.0 else 30.0
            val gps = fix(offset, accuracy = acc)
            state = step(state, gps, confirmSave = false).first
            offset += 5.0
        }
        assertFalse("长期 25–30m 合格样本后不应重新恶化", state.qualityDegraded)
        assertTrue(state.accuracyBaselineMeters in 24.0..30.5)
    }

    @Test fun p15CodecBackwardCompatibleAndRoundTripsRecoveryBaseline() {
        val state = baseState().copy(
            qualityDegraded = true,
            recoveryBaselineMeters = 27.4,
            consecutiveGoodFixes = 2,
            accuracyBaselineMeters = 8.0
        )
        val encoded = SamplingStateCodec.encode(state)
        val obj = JSONObject(encoded)
        assertTrue(obj.has("recoveryBaseline"))
        val roundTrip = SamplingStateCodec.decode(encoded)
        assertEquals(27.4, roundTrip.recoveryBaselineMeters, 1e-9)
        assertEquals(state.qualityDegraded, roundTrip.qualityDegraded)
        assertEquals(state.consecutiveGoodFixes, roundTrip.consecutiveGoodFixes)

        val legacy = JSONObject(encoded).apply { remove("recoveryBaseline") }.toString()
        val decodedLegacy = SamplingStateCodec.decode(legacy)
        assertEquals("旧 JSON 缺少 recoveryBaseline 时默认 0", 0.0, decodedLegacy.recoveryBaselineMeters, 0.0)
        assertEquals(8.0, decodedLegacy.accuracyBaselineMeters, 1e-9)
    }

    // ---------------- P2-2 时间基准统一 ----------------

    @Test fun p22CandidateAndProbeTimestampsUseCommandNowMs() {
        val gps = fix(5.0, speedKmh = 5.0, accuracy = 10.0)
        val nowMs = gps.timeMs + 12_345L
        val state = engine.advanceFix(SamplingRuntimeState(), config, gps, nowMs).state
        assertTrue(state.candidateSamples > 0)
        assertEquals(nowMs, state.candidateSinceMs)
        assertEquals(nowMs + DynamicSamplingController.PROBE_WINDOW_MS, state.probeUntilMs)
        assertTrue(engine.requestStrategy(state, config, state.probeUntilMs).isProbe)
        assertFalse(engine.requestStrategy(state, config, state.probeUntilMs + 1).isProbe)
        val tick = engine.advanceTick(state, config, state.probeUntilMs + 1)
        assertEquals(-1, tick.state.candidateZoneIndex)
        assertEquals(0, tick.state.candidateSamples)
    }

    @Test fun p22SameConfigureUsesNowMsToExpireCandidate() {
        val gps = fix(5.0, speedKmh = 5.0, accuracy = 10.0)
        val nowMs = gps.timeMs + 500
        val first = engine.advanceFix(SamplingRuntimeState(), config, gps, nowMs).state
        assertTrue(first.candidateSamples > 0)
        val within = engine.applyConfigure(first, config, config, first.probeUntilMs)
        assertFalse(within.changed)
        assertEquals("探针窗口内重复相同配置不得清空候选", first.candidateSamples, within.state.candidateSamples)
        assertEquals(first.probeUntilMs, within.state.probeUntilMs)
        val expired = engine.applyConfigure(first, config, config, first.probeUntilMs + 1)
        assertFalse(expired.changed)
        assertEquals(-1, expired.state.candidateZoneIndex)
        assertEquals(0, expired.state.candidateSamples)
        assertEquals(0L, expired.state.candidateSinceMs)
        assertEquals(0L, expired.state.probeUntilMs)
    }
}
