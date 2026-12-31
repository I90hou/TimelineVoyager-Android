// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.app.Application
import com.timelinevoyager.app.domain.DynamicSamplingConfig
import com.timelinevoyager.app.domain.DynamicSamplingController
import com.timelinevoyager.app.domain.FixOutcome
import com.timelinevoyager.app.domain.GpsFix
import com.timelinevoyager.app.domain.SamplingDecision
import com.timelinevoyager.app.domain.SamplingRuntimeState
import com.timelinevoyager.app.domain.SpeedObservation
import com.timelinevoyager.app.domain.StationaryDetector
import com.timelinevoyager.app.domain.StationaryDetectorState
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

/** 阶段 5：P2-3 元数据质量、P2-4 静止识别、P2-5 速度可靠性修复测试。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Stage5SamplingReliabilitySuite {
    private val baseMs = 1_700_000_000_000L
    private val lat0 = 29.5
    private val lng0 = 106.5
    private val engine = DynamicSamplingController()
    private val config = DynamicSamplingConfig()

    private fun gps(
        timeMs: Long,
        lat: Double,
        lng: Double,
        accuracy: Double = 10.0,
        speedMps: Double? = null,
        speedAccuracyMps: Double? = 0.5
    ): GpsFix = GpsFix(
        timeMs = timeMs, lat = lat, lng = lng, accuracyMeters = accuracy,
        speedMps = speedMps, speedAccuracyMps = if (speedMps != null) speedAccuracyMps else null
    )

    private fun moveFix(
        timeMs: Long,
        metersNorth: Double,
        lng: Double = lng0,
        accuracy: Double = 10.0,
        speedMps: Double? = null,
        speedAccuracyMps: Double? = 0.5
    ): GpsFix = gps(timeMs, lat0 + metersNorth / 111_320.0, lng, accuracy, speedMps, speedAccuracyMps)

    private fun gpsSampling(decision: SamplingDecision): JSONObject =
        JSONObject(decision.metaJson!!).getJSONObject("gpsSampling")

    private fun flags(decision: SamplingDecision): List<String> {
        val arr = gpsSampling(decision).optJSONArray("flags") ?: return emptyList()
        return (0 until arr.length()).map { arr.getString(it) }
    }

    private class Stepper(private val engine: DynamicSamplingController, private val config: DynamicSamplingConfig) {
        var state = SamplingRuntimeState()
        val decisions = ArrayList<SamplingDecision>()

        fun step(fix: GpsFix): SamplingDecision {
            val tr = engine.advanceFix(state, config, fix, fix.timeMs + 500)
            val d = tr.decision
            var next = tr.state
            if (d.outcome == FixOutcome.ACCEPTED && d.shouldSave) next = engine.confirmSaved(next, fix)
            state = next
            decisions.add(d)
            return d
        }
    }

    // ---------------- P2-3 元数据质量 ----------------

    @Test fun p23StationaryAndSpeedFlagsDoNotMarkMetadataDegraded() {
        val stepper = Stepper(engine, config)
        var entered: SamplingDecision? = null
        var exited: SamplingDecision? = null
        for (i in 0..12) {
            val d = stepper.step(moveFix(baseMs + i * 30_000L, 0.0, speedMps = 0.0))
            if (flags(d).contains("stationary_entered")) entered = d
        }
        assertNotNull("应检测到进入静止", entered)
        val enterMeta = gpsSampling(entered!!)
        assertEquals("静止进入只是 flags 标记，quality 必须为 ok", "ok", enterMeta.getString("quality"))
        assertTrue(flags(entered!!).contains("stationary_entered"))

        // 退出静止：连续 5km/h 移动
        var lastTime = stepper.state.lastAccepted!!.timeMs
        var moved = 0.0
        repeat(6) {
            lastTime += 5_000L
            moved += (5.0 / 3.6) * 5.0
            val d = stepper.step(moveFix(lastTime, moved, speedMps = 5.0 / 3.6))
            if (flags(d).contains("stationary_exited")) exited = d
        }
        assertNotNull("应检测到退出静止", exited)
        assertEquals("ok", gpsSampling(exited!!).getString("quality"))
        assertTrue(flags(exited!!).contains("stationary_exited"))

        // speed_unavailable 同样不得把 quality 标为 degraded
        val noSpeedState = SamplingRuntimeState()
        val noSpeedFix = moveFix(baseMs + 1_000L, 0.0, accuracy = 50.0, speedMps = null)
        val noSpeed = engine.advanceFix(noSpeedState, config, noSpeedFix, noSpeedFix.timeMs + 500).decision
        assertEquals(FixOutcome.ACCEPTED, noSpeed.outcome)
        assertFalse(noSpeed.speedReliable)
        assertTrue(flags(noSpeed).contains("speed_unavailable"))
        assertEquals("ok", gpsSampling(noSpeed).getString("quality"))

        // 只有状态机 qualityDegraded=true 时 quality 才是 degraded
        val degradedState = SamplingRuntimeState(currentZoneIndex = 0, qualityDegraded = true)
        val degradedFix = moveFix(baseMs + 2_000L, 0.0, speedMps = 0.0)
        val degraded = engine.advanceFix(degradedState, config, degradedFix, degradedFix.timeMs + 500).decision
        assertEquals(FixOutcome.ACCEPTED, degraded.outcome)
        assertEquals("degraded", gpsSampling(degraded).getString("quality"))
    }

    // ---------------- P2-4 静止识别 ----------------

    @Test fun p24StationaryWithoutSpeedRequiresLongerWindowAndTighterTolerance() {
        val detector = StationaryDetector()
        var state = StationaryDetectorState()
        var enteredAt: Long? = null
        for (i in 0..9) {
            val t = baseMs + i * 30_000L
            val r = detector.update(state, t, lat0, lng0, 10.0, null, speedReliable = false)
            state = r.state
            if (r.entered) enteredAt = t
        }
        assertEquals("无速度时应等待 240 秒而非 120 秒", baseMs + 240_000L, enteredAt)
        assertTrue(state.active)
    }

    @Test fun p24LargeDisplacementExitsStationaryImmediatelyWithoutWaitingSecondSample() {
        val detector = StationaryDetector()
        var state = StationaryDetectorState()
        for (i in 0..4) {
            state = detector.update(state, baseMs + i * 30_000L, lat0, lng0, 10.0, 0.0, speedReliable = true).state
        }
        assertTrue(state.active)
        val farLat = lat0 + 231.0 / 111_320.0
        val departed = detector.update(state, baseMs + 300_000L, farLat, lng0, 4.8, null, speedReliable = false)
        assertTrue("231m 极大位移应单点退出静止", departed.exited)
        assertFalse(departed.state.active)

        var state2 = StationaryDetectorState()
        for (i in 0..4) {
            state2 = detector.update(state2, baseMs + i * 30_000L, lat0, lng0, 10.0, 0.0, speedReliable = true).state
        }
        val moderate = detector.update(state2, baseMs + 300_000L, lat0 + 60.0 / 111_320.0, lng0, 10.0, null, speedReliable = false)
        assertFalse("普通单点偏移仍等待第二次确认", moderate.exited)
        assertTrue(moderate.state.active)
    }

    @Test fun p24OneKmhMovementWithoutSpeedNeverEntersStationary() {
        for (accuracy in listOf(10.0, 50.0)) {
            val detector = StationaryDetector()
            var state = StationaryDetectorState()
            var entered = false
            for (i in 0..40) { // 20 分钟，每 30 秒一点
                val elapsedSec = i * 30.0
                val t = baseMs + (elapsedSec * 1000.0).toLong()
                val dist = (1.0 / 3.6) * elapsedSec
                val lat = lat0 + dist / 111_320.0
                val r = detector.update(state, t, lat, lng0, accuracy, null, speedReliable = false)
                state = r.state
                if (r.entered) entered = true
            }
            assertFalse("速度不可用且 1km/h 移动 20 分钟不得误入静止 (accuracy=$accuracy)", entered)
            assertFalse(state.active)
        }
    }

    @Test fun p24ControllerSlowMovementWithoutSpeedKeepsSpeedFlagAndNeverStationary() {
        val stepper = Stepper(engine, config)
        var last: SamplingDecision? = null
        for (i in 0..40) { // 20 分钟，每 30 秒 1km/h 移动
            val elapsedSec = i * 30.0
            val dist = (1.0 / 3.6) * elapsedSec
            val fix = moveFix(
                baseMs + (elapsedSec * 1000.0).toLong(),
                dist,
                accuracy = 50.0,
                speedMps = null
            )
            last = stepper.step(fix)
            assertFalse("第 $i 个点不得进入静止", last.stationary)
            assertEquals(FixOutcome.ACCEPTED, last.outcome)
            assertFalse(last.speedReliable)
            assertTrue("无速度必须保留 speed_unavailable 标记", flags(last).contains("speed_unavailable"))
            assertEquals("ok", gpsSampling(last).getString("quality"))
        }
        assertNotNull(last)
        assertFalse(stepper.state.stationary)
    }

    // ---------------- P2-5 速度可靠性 ----------------

    @Test fun p25ConflictingDopplerIsUnusableForSwitchingAndDoesNotPolluteHistory() {
        val initial = SamplingRuntimeState(
            currentZoneIndex = 1,
            lastAccepted = moveFix(baseMs, 0.0, speedMps = 5.0 / 3.6),
            speedHistory = listOf(SpeedObservation(baseMs, 5.0)),
            accuracyBaselineMeters = 10.0,
            consecutiveGoodFixes = 3,
            lastStrategyId = "zone:1"
        )
        var state = initial
        val badHistory = initial.speedHistory
        var moved = 0.0
        for (i in 1..4) {
            val t = baseMs + i * 5_000L
            moved += 5.0 // 实际约 3.6km/h，但 Doppler 报 90km/h，明显冲突
            val fix = moveFix(t, moved, accuracy = 2.0, speedMps = 25.0, speedAccuracyMps = 0.5)
            val tr = engine.advanceFix(state, config, fix, t + 500)
            val d = tr.decision
            assertEquals(FixOutcome.ACCEPTED, d.outcome)
            assertFalse("冲突速度不得视为可靠", d.speedReliable)
            assertNull(d.smoothedSpeedKmh)
            assertEquals("冲突速度不得切档", 1, d.zoneIndex)
            assertEquals(1, tr.state.currentZoneIndex)
            assertEquals(-1, tr.state.candidateZoneIndex)
            assertEquals("冲突速度不得污染速度历史", badHistory, tr.state.speedHistory)
            val meta = gpsSampling(d)
            val f = flags(d)
            assertTrue("应标记 speed_conflict", f.contains("speed_conflict"))
            assertTrue("应标记 speed_unavailable", f.contains("speed_unavailable"))
            assertEquals("诊断 flags 不得把 quality 标成 degraded", "ok", meta.getString("quality"))
            state = tr.state
        }
    }

    @Test fun p25ValidDopplerWithAccuracyIsAcceptedIntoHistorySwitchingAndStationary() {
        // 基础：无位移参照时有效 Doppler + 有效 speedAccuracy 直接接受并进入历史。
        val single = moveFix(baseMs, 0.0, accuracy = 10.0, speedMps = 5.0, speedAccuracyMps = 0.5)
        val singleTr = engine.advanceFix(SamplingRuntimeState(), config, single, single.timeMs + 500)
        val singleDecision = singleTr.decision
        assertEquals(FixOutcome.ACCEPTED, singleDecision.outcome)
        assertTrue(singleDecision.speedReliable)
        assertEquals(18.0, singleDecision.smoothedSpeedKmh!!, 0.2)
        assertEquals(listOf(SpeedObservation(single.timeMs, 18.0)), singleTr.state.speedHistory)
        assertFalse(flags(singleDecision).contains("speed_unavailable"))
        assertFalse(flags(singleDecision).contains("speed_accuracy_missing"))
        assertEquals("doppler", gpsSampling(singleDecision).getString("speedSource"))
        assertEquals("ok", gpsSampling(singleDecision).getString("quality"))

        // 连续有效 Doppler（18km/h）驱动 0–3 → 8–30 档位切换。
        var state = SamplingRuntimeState()
        var switched: SamplingDecision? = null
        for (i in 0..4) {
            val t = baseMs + i * 1_000L
            val fix = moveFix(t, 0.0, accuracy = 10.0, speedMps = 5.0, speedAccuracyMps = 0.5)
            val tr = engine.advanceFix(state, config, fix, t + 500)
            state = tr.state
            if (tr.decision.zoneChanged) switched = tr.decision
            assertEquals(FixOutcome.ACCEPTED, tr.decision.outcome)
            assertTrue(tr.decision.speedReliable)
        }
        assertNotNull("有效 Doppler 应参与切档", switched)
        assertEquals(2, state.currentZoneIndex)
        assertEquals(5, state.speedHistory.size)

        // 静止：有效 0 速度 Doppler 在正常 120 秒窗口进入静止并标记 stationary。
        var stillState = SamplingRuntimeState()
        var entered: SamplingDecision? = null
        for (i in 0..4) {
            val t = baseMs + i * 30_000L
            val fix = moveFix(t, 0.0, accuracy = 10.0, speedMps = 0.0, speedAccuracyMps = 0.5)
            val tr = engine.advanceFix(stillState, config, fix, t + 500)
            stillState = tr.state
            if (tr.decision.stationaryChanged && tr.decision.stationary) entered = tr.decision
        }
        assertNotNull("有效 0 速度 Doppler 应在 120 秒进入静止", entered)
        assertTrue(entered!!.stationary)
        assertTrue(flags(entered!!).contains("stationary_entered"))
        assertFalse(flags(entered!!).contains("speed_unavailable"))
    }

    @Test fun p25DopplerWithoutSpeedAccuracyIsAcceptedWithoutDisplacementCorroboration() {
        // 无位移佐证（首个点/极短间隔导致 derivedSpeedKmh=null）时，有效 Doppler 仍进入历史并驱动切档。
        var state = SamplingRuntimeState()
        val firstFix = moveFix(baseMs, 0.0, accuracy = 10.0, speedMps = 5.0, speedAccuracyMps = null)
        val firstTr = engine.advanceFix(state, config, firstFix, firstFix.timeMs + 500)
        val first = firstTr.decision
        assertEquals(FixOutcome.ACCEPTED, first.outcome)
        assertTrue("speedAccuracy 缺失且无位移佐证时基础速度仍应接受", first.speedReliable)
        assertEquals(18.0, first.smoothedSpeedKmh!!, 0.2)
        assertEquals(listOf(SpeedObservation(firstFix.timeMs, 18.0)), firstTr.state.speedHistory)
        assertFalse(flags(first).contains("speed_unavailable"))
        assertTrue("应仅作低置信度诊断标记", flags(first).contains("speed_accuracy_missing"))
        assertEquals("ok", gpsSampling(first).getString("quality"))
        state = firstTr.state

        var switched: SamplingDecision? = null
        for (i in 1..4) {
            val t = baseMs + i * 1_000L
            val fix = moveFix(t, 0.0, accuracy = 10.0, speedMps = 5.0, speedAccuracyMps = null)
            val tr = engine.advanceFix(state, config, fix, t + 500)
            state = tr.state
            assertTrue("无位移佐证也不能把缺失 speedAccuracy 当成速度不可用", tr.decision.speedReliable)
            assertFalse(flags(tr.decision).contains("speed_unavailable"))
            assertTrue(flags(tr.decision).contains("speed_accuracy_missing"))
            if (tr.decision.zoneChanged) switched = tr.decision
        }
        assertNotNull("缺失 speedAccuracy 的低置信度速度仍应参与切档", switched)
        assertEquals(2, state.currentZoneIndex)
        assertTrue(state.speedHistory.any { kotlin.math.abs(it.speedKmh - 18.0) < 0.2 })
    }

    @Test fun p25DopplerWithoutSpeedAccuracyStillDrivesStationaryDetection() {
        // 每 1 秒、精度 10m 时 derivedSpeedKmh 因噪声过大返回 null；缺失 speedAccuracy 的 0 速度仍应按已知速度 120 秒进入静止。
        var state = SamplingRuntimeState()
        var enteredAt: Long? = null
        for (i in 0..120) {
            val t = baseMs + i * 1_000L
            val fix = moveFix(t, 0.0, accuracy = 10.0, speedMps = 0.0, speedAccuracyMps = null)
            val tr = engine.advanceFix(state, config, fix, t + 500)
            state = tr.state
            if (tr.decision.stationaryChanged && tr.decision.stationary) enteredAt = t
            assertTrue("零速度 Doppler 缺失 speedAccuracy 仍应可靠", tr.decision.speedReliable)
            assertFalse(flags(tr.decision).contains("speed_unavailable"))
            assertTrue(flags(tr.decision).contains("speed_accuracy_missing"))
        }
        assertEquals("速度已知时应在 120 秒进入静止，而不是退回 240 秒无速度窗口", baseMs + 120_000L, enteredAt)
        assertTrue(state.stationary)
        assertEquals(0.0, state.speedHistory.last().speedKmh, 0.0)
    }

    @Test fun p25DopplerWithoutSpeedAccuracyUsesExistingConflictRuleWithDisplacement() {
        // 位移与 Doppler 一致：接受为低置信度可用速度。
        var consistentState = SamplingRuntimeState()
        val firstFix = moveFix(baseMs, 0.0, accuracy = 2.0, speedMps = 5.0, speedAccuracyMps = null)
        val firstTr = engine.advanceFix(consistentState, config, firstFix, firstFix.timeMs + 500)
        consistentState = firstTr.state
        assertTrue(firstTr.decision.speedReliable)
        assertTrue(flags(firstTr.decision).contains("speed_accuracy_missing"))

        val secondFix = moveFix(baseMs + 5_000L, 25.0, accuracy = 2.0, speedMps = 5.0, speedAccuracyMps = null)
        val secondTr = engine.advanceFix(consistentState, config, secondFix, secondFix.timeMs + 500)
        val second = secondTr.decision
        assertEquals(FixOutcome.ACCEPTED, second.outcome)
        assertTrue("Doppler 与位移一致时应接受", second.speedReliable)
        assertFalse(flags(second).contains("speed_unavailable"))
        assertTrue(flags(second).contains("speed_accuracy_missing"))
        assertEquals(18.0, secondTr.state.speedHistory.last().speedKmh, 0.2)

        // 位移与 Doppler 真正冲突：必须隔离，不能污染历史或错误切档。
        val initial = SamplingRuntimeState(
            currentZoneIndex = 1,
            lastAccepted = moveFix(baseMs, 0.0, accuracy = 2.0, speedMps = 5.0 / 3.6),
            speedHistory = listOf(SpeedObservation(baseMs, 5.0)),
            accuracyBaselineMeters = 10.0,
            consecutiveGoodFixes = 3,
            lastStrategyId = "zone:1"
        )
        val badHistory = initial.speedHistory
        val conflictFix = moveFix(
            baseMs + 5_000L, 5.0, accuracy = 2.0, speedMps = 25.0, speedAccuracyMps = null
        )
        val conflictTr = engine.advanceFix(initial, config, conflictFix, conflictFix.timeMs + 500)
        val conflict = conflictTr.decision
        assertEquals(FixOutcome.ACCEPTED, conflict.outcome)
        assertFalse("真实冲突速度不得视为可靠", conflict.speedReliable)
        assertNull(conflict.smoothedSpeedKmh)
        assertEquals(1, conflict.zoneIndex)
        assertEquals(1, conflictTr.state.currentZoneIndex)
        assertEquals(-1, conflictTr.state.candidateZoneIndex)
        assertEquals("真实冲突不得污染速度历史", badHistory, conflictTr.state.speedHistory)
        assertTrue(flags(conflict).contains("speed_conflict"))
        assertTrue(flags(conflict).contains("speed_unavailable"))
        assertTrue(flags(conflict).contains("speed_accuracy_missing"))
        assertEquals("ok", gpsSampling(conflict).getString("quality"))
    }

    @Test fun p25InvalidDopplerSpeedOrAccuracyIsRejectedFromHistory() {
        val invalidFixes = listOf(
            "speed>350" to moveFix(baseMs, 0.0, speedMps = 350.1, speedAccuracyMps = 0.5),
            "speed<0" to moveFix(baseMs, 0.0, speedMps = -0.1, speedAccuracyMps = 0.5),
            "speed=NaN" to moveFix(baseMs, 0.0, speedMps = Double.NaN, speedAccuracyMps = 0.5),
            "speed=+Inf" to moveFix(baseMs, 0.0, speedMps = Double.POSITIVE_INFINITY, speedAccuracyMps = 0.5),
            "speed=-Inf" to moveFix(baseMs, 0.0, speedMps = Double.NEGATIVE_INFINITY, speedAccuracyMps = 0.5),
            "acc<0" to moveFix(baseMs, 0.0, speedMps = 5.0, speedAccuracyMps = -0.1),
            "acc=NaN" to moveFix(baseMs, 0.0, speedMps = 5.0, speedAccuracyMps = Double.NaN),
            "acc=+Inf" to moveFix(baseMs, 0.0, speedMps = 5.0, speedAccuracyMps = Double.POSITIVE_INFINITY),
            "acc=exceeds max(2.5,25%)" to moveFix(baseMs, 0.0, speedMps = 5.0, speedAccuracyMps = 2.51)
        )
        for ((label, fix) in invalidFixes) {
            val tr = engine.advanceFix(SamplingRuntimeState(), config, fix, fix.timeMs + 500)
            val d = tr.decision
            assertEquals("$label 仍应作为定位点接受", FixOutcome.ACCEPTED, d.outcome)
            assertFalse("$label 的速度不得视为可靠", d.speedReliable)
            assertNull("$label 不得产生平滑速度", d.smoothedSpeedKmh)
            assertTrue("$label 不得进入速度历史", tr.state.speedHistory.isEmpty())
            assertTrue("$label 应标记 speed_unavailable", flags(d).contains("speed_unavailable"))
            assertFalse("$label 是基础速度无效，不是精度未知", flags(d).contains("speed_accuracy_missing"))
            assertFalse("$label 不应伪装成冲突", flags(d).contains("speed_conflict"))
            assertEquals("unavailable", gpsSampling(d).getString("speedSource"))
            assertEquals("ok", gpsSampling(d).getString("quality"))
        }

        // 边界合法值：350m/s 与允许的最大 speedAccuracy 应接受。
        val boundary = moveFix(
            baseMs, 0.0, speedMps = 350.0, speedAccuracyMps = 87.5
        )
        val boundaryTr = engine.advanceFix(SamplingRuntimeState(), config, boundary, boundary.timeMs + 500)
        assertTrue("边界值 350m/s 与 87.5m/s 精度上限应接受", boundaryTr.decision.speedReliable)
        assertEquals(1260.0, boundaryTr.state.speedHistory.single().speedKmh, 0.01)
    }

    @Test fun p25SmallDisplacementZeroSpeedIsTightened() {
        // 旧逻辑：acc=2m、dt=2s、dist=8m 会因 dist<=max(8, uncertainty*0.5) 且 noise<=2.5 被判为 0 速度。
        val last = gps(baseMs, lat0, lng0, accuracy = 2.0)
        val moving = gps(baseMs + 2_000L, lat0 + 8.0 / 111_320.0, lng0, accuracy = 2.0)
        val movingKmh = DynamicSamplingController.derivedSpeedKmh(moving, last)
        assertNotNull(movingKmh)
        assertTrue("8m/2s 不应被判为 0 速度，实际=$movingKmh", movingKmh!! > 10.0)

        // 真正静止在极小位移与低噪声下仍可判为可靠 0 速度
        val stillLast = gps(baseMs, lat0, lng0, accuracy = 4.0)
        val stillFix = gps(baseMs + 10_000L, lat0, lng0, accuracy = 4.0)
        val still = DynamicSamplingController.derivedSpeedKmh(stillFix, stillLast)
        assertNotNull(still)
        assertEquals(0.0, still!!, 0.0)

        // 1km/h 慢速移动在 10m 精度 30s 间隔下不应被压成 0
        val slowLast = gps(baseMs, lat0, lng0, accuracy = 10.0)
        val slowFix = gps(baseMs + 30_000L, lat0 + (1.0 / 3.6 * 30.0) / 111_320.0, lng0, accuracy = 10.0)
        val slow = DynamicSamplingController.derivedSpeedKmh(slowFix, slowLast)
        assertNotNull(slow)
        assertTrue("1km/h 位移应得到非零速度，实际=$slow", slow!! > 0.5)
    }
}
