// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.app.Application
import com.timelinevoyager.app.data.TrackPoint
import com.timelinevoyager.app.domain.DynamicSamplingConfig
import com.timelinevoyager.app.domain.DynamicSamplingController
import com.timelinevoyager.app.domain.FixOutcome
import com.timelinevoyager.app.domain.GpsFix
import com.timelinevoyager.app.domain.InitialSamplingTracking
import com.timelinevoyager.app.domain.RejectedFixRecord
import com.timelinevoyager.app.domain.SamplingFixResult
import com.timelinevoyager.app.domain.SamplingGuard
import com.timelinevoyager.app.domain.SamplingPointStore
import com.timelinevoyager.app.domain.SamplingResetResult
import com.timelinevoyager.app.domain.SamplingRuntimeState
import com.timelinevoyager.app.domain.SamplingSessionActor
import com.timelinevoyager.app.domain.SamplingTickResult
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/** 阶段 3：P2-6 pending 时间顺序/Actor 生命周期 guard/reset drain。 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Stage3SamplingSafetySuite {
    private val baseMs = 1_700_000_000_000L
    private val lat0 = 29.5
    private val lng0 = 106.5
    private val engine = DynamicSamplingController()
    private val config = DynamicSamplingConfig()

    private class RecordingStore : SamplingPointStore {
        val calls = AtomicInteger(0)
        val inserted = mutableListOf<TrackPoint>()

        override fun insertIncremental(points: List<TrackPoint>, sourceId: String): Int {
            calls.incrementAndGet()
            inserted.addAll(points)
            return 1
        }
    }

    private fun anchor(): GpsFix = GpsFix(
        timeMs = baseMs,
        lat = lat0,
        lng = lng0,
        accuracyMeters = 8.0,
        speedMps = 5.0 / 3.6,
        speedAccuracyMps = 0.5
    )

    private fun baseState(zoneIndex: Int = 1): SamplingRuntimeState = SamplingRuntimeState(
        currentZoneIndex = zoneIndex,
        lastAccepted = anchor(),
        lastSavedTimeMs = baseMs,
        accuracyBaselineMeters = 8.0,
        consecutiveGoodFixes = 3,
        lastStrategyId = "zone:$zoneIndex"
    )

    private fun gpsFix(index: Int, speedKmh: Double = 5.0, dtSec: Double = 5.0): GpsFix {
        val time = baseMs + (index * dtSec * 1000.0).toLong()
        val distance = (speedKmh / 3.6) * (index * dtSec)
        return GpsFix(
            timeMs = time,
            lat = lat0 + distance / 111_320.0,
            lng = lng0,
            accuracyMeters = 10.0,
            speedMps = speedKmh / 3.6,
            speedAccuracyMps = 0.5
        )
    }

    // ---------------- P2-6 ----------------

    @Test fun p26EarlierFixThanPendingIsRejectedWithoutConfirmingRelocation() {
        val heldState = baseState(zoneIndex = 1)
        val farLat = lat0 + 0.02
        val jump = GpsFix(baseMs + 5_000, farLat, lng0, 10.0, 90.0 / 3.6, 0.5)
        val held = engine.advanceFix(heldState, config, jump, jump.timeMs + 500)
        assertEquals(FixOutcome.HELD_SUSPECT, held.decision.outcome)
        assertEquals(jump, held.state.pendingSuspect)

        val earlier = GpsFix(baseMs + 4_000, farLat + 0.001, lng0, 10.0, 90.0 / 3.6, 0.5)
        val rejected = engine.advanceFix(held.state, config, earlier, earlier.timeMs + 500)
        assertEquals(FixOutcome.REJECTED, rejected.decision.outcome)
        assertTrue(rejected.decision.reasons.contains("non_increasing_time"))
        assertFalse(rejected.decision.shouldSave)
        assertNull(rejected.state.lastAccepted!!.takeIf { it.timeMs > anchor().timeMs })
        assertEquals("时间倒序不得确认或改写 pending", jump, rejected.state.pendingSuspect)
        assertEquals("lastAccepted 必须保持不变", anchor(), rejected.state.lastAccepted)
        assertTrue(rejected.decision.journalRecords.any { it.reasons.contains("non_increasing_time") })
        assertTrue(rejected.decision.journalRecords.none { it.reasons.contains("jump_relocation_initial") })

        // pending 之后的有效同域点仍可正常确认迁移。
        val goodRelocation = GpsFix(baseMs + 10_000, farLat + 0.002, lng0, 10.0, 90.0 / 3.6, 0.5)
        val recovered = engine.advanceFix(rejected.state, config, goodRelocation, goodRelocation.timeMs + 500)
        assertEquals(FixOutcome.ACCEPTED, recovered.decision.outcome)
        assertEquals(goodRelocation, recovered.state.lastAccepted)
        assertNull(recovered.state.pendingSuspect)
    }

    @Test fun p26FixWithSameTimestampAsPendingIsRejected() {
        val heldState = baseState(zoneIndex = 1)
        val farLat = lat0 + 0.02
        val jump = GpsFix(baseMs + 5_000, farLat, lng0, 10.0, 90.0 / 3.6, 0.5)
        val held = engine.advanceFix(heldState, config, jump, jump.timeMs + 500)
        assertEquals(FixOutcome.HELD_SUSPECT, held.decision.outcome)

        val sameTime = GpsFix(baseMs + 5_000, farLat + 0.001, lng0, 10.0, 90.0 / 3.6, 0.5)
        val rejected = engine.advanceFix(held.state, config, sameTime, sameTime.timeMs + 500)
        assertEquals(FixOutcome.REJECTED, rejected.decision.outcome)
        assertTrue(rejected.decision.reasons.contains("non_increasing_time"))
        assertEquals(jump, rejected.state.pendingSuspect)
        assertEquals(anchor(), rejected.state.lastAccepted)
    }

    @Test fun isImplausibleJumpTreatsNonPositiveTimeDeltaAsImplausible() {
        val a = GpsFix(baseMs, lat0, lng0, 10.0, 5.0, 0.5)
        val samePlace = GpsFix(baseMs, lat0, lng0, 10.0, 5.0, 0.5)
        val earlier = GpsFix(baseMs - 1_000, lat0, lng0, 10.0, 5.0, 0.5)
        val laterNear = GpsFix(baseMs + 5_000, lat0 + 0.00001, lng0, 10.0, 5.0, 0.5)
        val laterFar = GpsFix(baseMs + 5_000, lat0 + 0.02, lng0, 10.0, 5.0, 0.5)
        assertTrue("dt == 0 必须视为不可判定跳变，不得返回 false", DynamicSamplingController.isImplausibleJump(a, samePlace))
        assertTrue("dt < 0 必须视为不可判定跳变", DynamicSamplingController.isImplausibleJump(a, earlier))
        assertFalse(DynamicSamplingController.isImplausibleJump(a, laterNear))
        assertTrue(DynamicSamplingController.isImplausibleJump(a, laterFar))
    }

    // ---------------- Actor guard 与 reset drain ----------------

    @Test fun actorRejectsStaleGenerationAndSessionFixAndTick() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = RecordingStore()
        val errors = mutableListOf<String>()
        val actor = SamplingSessionActor(
            initialConfig = config,
            initialState = SamplingRuntimeState(),
            initialSessionId = "s1",
            initialTracking = InitialSamplingTracking(),
            pointStore = store,
            dispatcher = dispatcher,
            initialLifecycleGeneration = 2L,
            onError = { stage, _ -> errors += stage }
        )
        val fix0 = gpsFix(0)
        var staleFixResult: SamplingFixResult? = null
        var validFixResult: SamplingFixResult? = null
        var staleTickSeen = false
        var wrongSessionTickSeen = false
        var validTickResult: SamplingTickResult? = null

        assertTrue(actor.submitFix(fix0, fix0.timeMs + 500, guard = SamplingGuard(1L, "s1")) { staleFixResult = it })
        assertTrue(actor.submitTick(fix0.timeMs + 600, guard = SamplingGuard(2L, "old-session")) { staleTickSeen = true })
        assertTrue(actor.submitFix(fix0, fix0.timeMs + 500, guard = SamplingGuard(2L, "s1")) { validFixResult = it })
        assertTrue(actor.submitTick(fix0.timeMs + 600, guard = SamplingGuard(2L, "other")) { wrongSessionTickSeen = true })
        assertTrue(actor.submitTick(fix0.timeMs + 700, guard = SamplingGuard(2L, "s1")) { validTickResult = it })
        advanceUntilIdle()

        assertNotNull(staleFixResult)
        val staleError = staleFixResult!!.error
        assertNotNull("过期 guard 的 Fix 必须返回错误", staleError)
        assertNull(staleFixResult!!.decision)
        assertFalse(staleFixResult!!.saveAttempted)
        assertFalse(staleFixResult!!.saved)
        assertEquals(0, staleFixResult!!.added)
        assertFalse("过期 Tick 不得执行回调", staleTickSeen)
        assertFalse("错误 session 的 Tick 不得执行回调", wrongSessionTickSeen)

        assertNotNull(validFixResult)
        assertNull(validFixResult!!.error)
        assertTrue(validFixResult!!.saved)
        assertEquals("只有有效 Fix 允许写库", 1, store.calls.get())
        assertEquals(1, store.inserted.size)
        assertEquals("s1", store.inserted.single().segment)
        assertEquals("valid Fix + valid Tick 各产生一次快照", 2L, actor.snapshot().stateVersion)
        assertNotNull(validTickResult)
        assertTrue(validTickResult!!.snapshot.stateVersion >= 2L)
        assertTrue(errors.any { it == "stale_fix_rejected" })
        assertTrue(errors.any { it == "stale_tick_rejected" })

        // syncLifecycle 更新 generation 后旧 generation 被拒绝、新 generation 通过。
        assertTrue(actor.syncLifecycle(3L))
        val fix1 = gpsFix(1)
        // 探测期间 active 仍为 0–3 km/h 档（间隔 300 秒）；使用 350 秒后的有效点验证写库。
        val fix2 = gpsFix(70)
        var staleAfterSync: SamplingFixResult? = null
        var validAfterSync: SamplingFixResult? = null
        assertTrue(actor.submitFix(fix1, fix1.timeMs + 500, guard = SamplingGuard(2L, "s1")) { staleAfterSync = it })
        assertTrue(actor.submitFix(fix2, fix2.timeMs + 500, guard = SamplingGuard(3L, "s1")) { validAfterSync = it })
        advanceUntilIdle()
        assertNotNull(staleAfterSync!!.error)
        assertNotNull(validAfterSync)
        assertNull(validAfterSync!!.error)
        assertEquals(2, store.calls.get())

        // resetSession 携带新 generation/session 后，旧 guard 失效，新 guard 可写库。
        val versionBeforeReset = actor.snapshot().stateVersion
        var resetResult: SamplingResetResult? = null
        assertTrue(
            actor.resetSession(
                sessionId = "s2",
                nowMs = fix2.timeMs + 1_000,
                resetGeofence = true,
                resetStats = true,
                lifecycleGeneration = 4L
            ) { resetResult = it }
        )
        advanceUntilIdle()
        assertEquals("s2", resetResult!!.snapshot.tracking.sessionId)
        assertTrue(resetResult!!.snapshot.stateVersion > versionBeforeReset)
        val fix3 = gpsFix(3)
        var oldGuardAfterReset: SamplingFixResult? = null
        var newGuardAfterReset: SamplingFixResult? = null
        assertTrue(actor.submitFix(fix3, fix3.timeMs + 500, guard = SamplingGuard(3L, "s1")) { oldGuardAfterReset = it })
        assertTrue(actor.submitFix(fix3, fix3.timeMs + 500, guard = SamplingGuard(4L, "s2")) { newGuardAfterReset = it })
        advanceUntilIdle()
        assertNotNull(oldGuardAfterReset!!.error)
        assertNotNull(newGuardAfterReset)
        assertNull(newGuardAfterReset!!.error)
        assertEquals(3, store.calls.get())
        assertEquals("s2", store.inserted.last().segment)
    }

    @Test fun actorResetSessionDrainsPendingSuspectJournalExactlyOnce() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = RecordingStore()
        val journal = mutableListOf<RejectedFixRecord>()
        val pending = GpsFix(baseMs + 5_000, lat0 + 0.02, lng0, 10.0, 90.0 / 3.6, 0.5)
        val initialState = SamplingRuntimeState(
            currentZoneIndex = 1,
            lastAccepted = anchor(),
            pendingSuspect = pending,
            lastStrategyId = "zone:1"
        )
        val actor = SamplingSessionActor(
            initialConfig = config,
            initialState = initialState,
            initialSessionId = "s1",
            initialTracking = InitialSamplingTracking(),
            pointStore = store,
            dispatcher = dispatcher,
            initialLifecycleGeneration = 7L,
            onJournal = { records -> journal += records }
        )
        var firstReset: SamplingResetResult? = null
        assertTrue(
            actor.resetSession(
                sessionId = "s2",
                nowMs = baseMs + 10_000,
                resetGeofence = false,
                resetStats = false,
                lifecycleGeneration = 8L
            ) { firstReset = it }
        )
        advanceUntilIdle()
        assertEquals("reset 必须先 drain pending 并记录一次 journal", 1, journal.size)
        assertTrue(journal.single().reasons.contains("session_ended_before_confirmation"))
        assertEquals(pending.timeMs, journal.single().timeMs)
        assertEquals(pending.lat, journal.single().lat, 0.0)
        assertEquals(pending.lng, journal.single().lng, 0.0)
        assertNull(firstReset!!.snapshot.state.pendingSuspect)
        assertNull(firstReset!!.snapshot.state.lastAccepted)
        assertEquals("s2", firstReset!!.snapshot.tracking.sessionId)

        var secondReset: SamplingResetResult? = null
        assertTrue(
            actor.resetSession(
                sessionId = "s3",
                nowMs = baseMs + 20_000,
                resetGeofence = false,
                resetStats = false,
                lifecycleGeneration = 9L
            ) { secondReset = it }
        )
        advanceUntilIdle()
        assertEquals("pending 已清空后再次 reset 不得重复记录", 1, journal.size)
        assertNull(secondReset!!.snapshot.state.pendingSuspect)
        assertEquals("s3", secondReset!!.snapshot.tracking.sessionId)
        assertEquals("reset 不写点位数据库", 0, store.calls.get())
    }

    @Test fun actorGuardSurvivesGeofenceSegmentRotation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = RecordingStore()
        val actor = SamplingSessionActor(
            initialConfig = config,
            initialState = SamplingRuntimeState(),
            initialSessionId = "lifecycle-s1",
            initialTracking = InitialSamplingTracking(pausedZoneId = "fence-removed"),
            pointStore = store,
            geofencesProvider = { emptyList() },
            segmentFactory = { "gps_tracker:rotated-segment" },
            dispatcher = dispatcher,
            initialLifecycleGeneration = 1L
        )
        val fix0 = gpsFix(0)
        val fix1 = gpsFix(1)
        var first: SamplingFixResult? = null
        var second: SamplingFixResult? = null
        assertTrue(actor.submitFix(fix0, fix0.timeMs + 500, guard = SamplingGuard(1L, "lifecycle-s1")) { first = it })
        advanceUntilIdle()
        assertNull(first!!.error)
        assertEquals("围栏恢复必须轮换 segment", "gps_tracker:rotated-segment", actor.snapshot().tracking.sessionId)
        assertEquals("生命周期 session 不得随围栏 segment 轮换改变", "lifecycle-s1", actor.snapshot().lifecycleSessionId)

        assertTrue(actor.submitFix(fix1, fix1.timeMs + 500, guard = SamplingGuard(1L, "lifecycle-s1")) { second = it })
        advanceUntilIdle()
        assertNull("segment 轮换后旧生命周期 token 仍应有效", second!!.error)
        assertEquals("gps_tracker:rotated-segment", actor.snapshot().tracking.sessionId)
        assertEquals("lifecycle-s1", actor.snapshot().lifecycleSessionId)
    }
}
