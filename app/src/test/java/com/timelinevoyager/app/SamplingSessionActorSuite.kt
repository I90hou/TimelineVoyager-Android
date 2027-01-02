// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.app.Application
import com.timelinevoyager.app.data.TrackPoint
import com.timelinevoyager.app.domain.DynamicSamplingConfig
import com.timelinevoyager.app.domain.DynamicSamplingController
import com.timelinevoyager.app.domain.FixOutcome
import com.timelinevoyager.app.domain.GpsFix
import com.timelinevoyager.app.domain.SamplingConfigureResult
import com.timelinevoyager.app.domain.SamplingFixResult
import com.timelinevoyager.app.domain.SamplingPointStore
import com.timelinevoyager.app.domain.SamplingRuntimeState
import com.timelinevoyager.app.domain.SamplingSessionActor
import com.timelinevoyager.app.domain.SamplingSnapshot
import com.timelinevoyager.app.domain.SamplingStateCodec
import com.timelinevoyager.app.domain.SamplingStrategy
import com.timelinevoyager.app.domain.SamplingTickResult
import com.timelinevoyager.app.domain.SamplingZones
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SamplingSessionActorSuite {
    private val baseMs = 1_700_000_000_000L
    private val lat0 = 29.5
    private val lng0 = 106.5

    private class FakePointStore(
        @Volatile var fail: Throwable? = null,
        @Volatile var result: Int = 1,
        private val onInsert: ((List<TrackPoint>) -> Unit)? = null
    ) : SamplingPointStore {
        val inserted = Collections.synchronizedList(mutableListOf<TrackPoint>())
        val calls = AtomicInteger(0)

        override fun insertIncremental(points: List<TrackPoint>, sourceId: String): Int {
            calls.incrementAndGet()
            onInsert?.invoke(points)
            fail?.let { throw it }
            if (result > 0) inserted.addAll(points)
            return result
        }
    }

    private fun gpsFix(
        index: Int,
        speedKmh: Double = 5.0,
        dtSec: Double = 5.0,
        accuracy: Double = 10.0,
        sameLocation: Boolean = false
    ): GpsFix {
        val time = baseMs + (index * dtSec * 1000.0).toLong()
        val distanceMeters = if (sameLocation) 0.0 else (speedKmh / 3.6) * (index * dtSec)
        val lat = lat0 + distanceMeters / 111_320.0
        return GpsFix(
            timeMs = time,
            lat = lat,
            lng = lng0,
            accuracyMeters = accuracy,
            speedMps = speedKmh / 3.6,
            speedAccuracyMps = 0.5
        )
    }

    private fun changedConfig(): DynamicSamplingConfig {
        val zones = SamplingZones.defaults().mapIndexed { i, z ->
            if (i == 1) z.copy(intervalSeconds = 20) else z
        }
        return DynamicSamplingConfig(zones = zones)
    }

    private fun newActor(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        store: SamplingPointStore = FakePointStore(),
        config: DynamicSamplingConfig = DynamicSamplingConfig(),
        state: SamplingRuntimeState = SamplingRuntimeState(),
        onSnapshot: ((SamplingSnapshot) -> Unit)? = null,
        onFix: ((SamplingFixResult) -> Unit)? = null
    ): SamplingSessionActor = SamplingSessionActor(
        initialConfig = config,
        initialState = state,
        initialSessionId = "gps_tracker:test-session",
        pointStore = store,
        dispatcher = dispatcher,
        onSnapshotCommitted = { snapshot -> onSnapshot?.invoke(snapshot) },
        onFixProcessed = { result -> onFix?.invoke(result) }
    )

    // ---------------- 纯转换器 ----------------

    @Test fun pureControllerDoesNotMutateInputsAndIsDeterministic() {
        val engine = DynamicSamplingController()
        val config = DynamicSamplingConfig()
        val initial = SamplingRuntimeState()
        val fix = gpsFix(0)

        val first = engine.advanceFix(initial, config, fix, fix.timeMs + 500)
        val second = engine.advanceFix(initial, config, fix, fix.timeMs + 500)
        assertEquals("相同输入必须得到相同结果", first, second)
        assertEquals("输入状态不得被原地修改", SamplingRuntimeState(), initial)
        assertEquals(FixOutcome.ACCEPTED, first.decision.outcome)
        assertEquals(fix, first.state.lastAccepted)
        assertEquals(1L, first.state.candidateSamples.toLong())

        val saved = engine.confirmSaved(first.state, fix)
        assertEquals("confirmSaved 不得修改入参", 0L, first.state.lastSavedTimeMs)
        assertEquals(fix.timeMs, saved.lastSavedTimeMs)
        assertEquals(fix.lat, saved.lastSavedLat!!, 0.0)
        assertEquals(fix.lng, saved.lastSavedLng!!, 0.0)

        val tick = engine.advanceTick(first.state, config, fix.timeMs + 500 + DynamicSamplingController.PROBE_WINDOW_MS + 1)
        assertEquals(-1, tick.state.candidateZoneIndex)
        assertEquals("zone:0", tick.requestStrategy.id)

        val drained = engine.drainPending(first.state, fix.timeMs + 10_000)
        assertNull(drained.record)
        assertEquals(first.state, drained.state)
    }

    @Test fun pureConfigureClearsOldCandidateOnlyWhenContentChanges() {
        val engine = DynamicSamplingController()
        val config = DynamicSamplingConfig()
        val fix = gpsFix(0)
        val first = engine.advanceFix(SamplingRuntimeState(), config, fix, fix.timeMs + 500)
        assertTrue(first.state.candidateZoneIndex >= 0)
        assertTrue(first.state.candidateSamples > 0)
        assertTrue(first.state.probeUntilMs > 0L)

        val same = engine.applyConfigure(first.state, config, config, fix.timeMs + 1000)
        assertFalse(same.changed)
        assertEquals(first.state, same.state)

        val changed = engine.applyConfigure(first.state, config, changedConfig(), fix.timeMs + 1000)
        assertTrue(changed.changed)
        assertEquals("实质配置变更必须清除候选档位", -1, changed.state.candidateZoneIndex)
        assertEquals(0, changed.state.candidateSamples)
        assertEquals(0L, changed.state.candidateSinceMs)
        assertEquals(0L, changed.state.probeUntilMs)
        assertEquals("配置变更不得重置当前档位", first.state.currentZoneIndex, changed.state.currentZoneIndex)
        assertEquals("配置变更不得重置保存基准", first.state.lastSavedTimeMs, changed.state.lastSavedTimeMs)
        assertEquals("配置变更不得重置最后接受点", first.state.lastAccepted, changed.state.lastAccepted)
    }

    // ---------------- Actor FIFO / 交错执行 ----------------

    @Test fun savedTrackPointKeepsAltitudeWhenTimelineStatsAreNotDisplayed() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = FakePointStore()
        val actor = newActor(dispatcher, store)
        val fix0 = gpsFix(0).copy(altitude = 258.4)

        assertTrue(actor.submitFix(fix0, fix0.timeMs + 500))
        advanceUntilIdle()

        assertEquals(1, store.inserted.size)
        assertEquals(258.4, store.inserted.single().altitude!!, 0.0001)
    }

    @Test fun actorProcessesFixTickFixInFifoOrder() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = FakePointStore()
        val actor = newActor(dispatcher, store)
        val events = mutableListOf<String>()
        val fixResults = ArrayList<SamplingFixResult>()
        val tickResult = CompletableDeferred<SamplingTickResult>()
        val fix0 = gpsFix(0)
        val fix1 = gpsFix(1)

        assertTrue(actor.submitFix(fix0, fix0.timeMs + 500) {
            events += "fix0"
            fixResults += it
        })
        assertTrue(actor.submitTick(fix0.timeMs + 1000) {
            events += "tick"
            tickResult.complete(it)
        })
        assertTrue(actor.submitFix(fix1, fix1.timeMs + 500) {
            events += "fix1"
            fixResults += it
        })
        advanceUntilIdle()

        assertTrue(tickResult.isCompleted)
        assertEquals(listOf("fix0", "tick", "fix1"), events)
        assertEquals(2, fixResults.size)
        assertEquals(fix1.timeMs, actor.snapshot().state.lastAccepted?.timeMs)
        assertEquals(fix0.timeMs, fixResults[0].snapshot.state.lastAccepted?.timeMs)
        assertTrue(actor.snapshot().stateVersion >= 3L)
    }

    @Test fun fixAndConfigureUseActorOrderAndConfigureClearsOldCandidate() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = FakePointStore()
        val actor = newActor(dispatcher, store)
        val events = mutableListOf<String>()
        val fixResult = CompletableDeferred<SamplingFixResult>()
        val configureResult = CompletableDeferred<SamplingConfigureResult>()
        val fix0 = gpsFix(0)

        assertTrue(actor.submitFix(fix0, fix0.timeMs + 500) {
            events += "fix"
            fixResult.complete(it)
        })
        assertTrue(actor.configure(changedConfig(), fix0.timeMs + 900) {
            events += "configure"
            configureResult.complete(it)
        })
        advanceUntilIdle()

        assertTrue(fixResult.isCompleted)
        assertTrue(configureResult.isCompleted)
        assertEquals(listOf("fix", "configure"), events)
        val applied = configureResult.await()
        assertTrue(applied.changed)
        val snapshot = actor.snapshot()
        assertEquals("Fix 使用的仍是旧配置", "zone:0", fixResult.await().decision!!.strategy.id)
        assertEquals(1L, snapshot.configVersion)
        assertEquals(-1, snapshot.state.candidateZoneIndex)
        assertEquals(0, snapshot.state.candidateSamples)
        assertEquals(0L, snapshot.state.probeUntilMs)
        assertEquals("Configure 不得覆盖 Fix 提交的 lastAccepted", fix0, snapshot.state.lastAccepted)
        assertEquals(fix0.timeMs, snapshot.state.lastSavedTimeMs)
    }

    @Test fun repeatedIdenticalConfigureKeepsCandidateAndChangedConfigureClearsIt() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val actor = newActor(dispatcher, FakePointStore())
        val fix0 = gpsFix(0)
        val snapshots = ArrayList<SamplingSnapshot>()

        assertTrue(actor.submitFix(fix0, fix0.timeMs + 500))
        assertTrue(actor.configure(DynamicSamplingConfig(), fix0.timeMs + 600))
        assertTrue(actor.requestSnapshot { snapshots += it })
        advanceUntilIdle()
        val afterSame = snapshots.last()
        assertEquals("相同配置重复提交不得清空候选", 1, afterSame.state.candidateZoneIndex)
        assertEquals(1, afterSame.state.candidateSamples)
        assertEquals(0L, afterSame.configVersion)

        assertTrue(actor.configure(changedConfig(), fix0.timeMs + 700))
        assertTrue(actor.requestSnapshot { snapshots += it })
        advanceUntilIdle()
        val afterChanged = snapshots.last()
        assertEquals(-1, afterChanged.state.candidateZoneIndex)
        assertEquals(0, afterChanged.state.candidateSamples)
        assertEquals(1L, afterChanged.configVersion)

        assertTrue(actor.configure(changedConfig(), fix0.timeMs + 800))
        assertTrue(actor.requestSnapshot { snapshots += it })
        advanceUntilIdle()
        val afterSameChanged = snapshots.last()
        assertEquals("相同新配置重复提交不增加版本", 1L, afterSameChanged.configVersion)
        assertEquals(afterChanged.state, afterSameChanged.state)
    }

    // ---------------- 数据库失败 / 成功提交 ----------------

    @Test fun actorDbFailureDoesNotCommitMemoryOrLastSaved() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = FakePointStore(fail = IllegalStateException("disk full"))
        val actor = newActor(dispatcher, store)
        val fix0 = gpsFix(0)
        val failed = CompletableDeferred<SamplingFixResult>()

        assertTrue(actor.submitFix(fix0, fix0.timeMs + 500) { failed.complete(it) })
        advanceUntilIdle()

        assertTrue(failed.isCompleted)
        val result = failed.await()
        assertNotNull(result.error)
        assertTrue(result.saveAttempted)
        assertFalse(result.saved)
        assertEquals(0, result.added)
        val snapshotAfterFailure = actor.snapshot()
        assertEquals("DB 失败不得推进快照版本", 0L, snapshotAfterFailure.stateVersion)
        assertNull("DB 失败不得提交 lastAccepted", snapshotAfterFailure.state.lastAccepted)
        assertEquals("DB 失败不得推进 lastSaved", 0L, snapshotAfterFailure.state.lastSavedTimeMs)
        assertEquals(0, snapshotAfterFailure.tracking.savedCount)
        assertEquals("", snapshotAfterFailure.state.lastStrategyId)

        // 失败未提交状态，因此重试同一个 Fix 必须仍可被接受并成功保存。
        store.fail = null
        val retried = CompletableDeferred<SamplingFixResult>()
        assertTrue(actor.submitFix(fix0, fix0.timeMs + 1000) { retried.complete(it) })
        advanceUntilIdle()
        val retryResult = retried.await()
        assertNull(retryResult.error)
        assertTrue(retryResult.saved)
        assertEquals(1, retryResult.added)
        val snapshot = actor.snapshot()
        assertEquals(1L, snapshot.stateVersion)
        assertEquals(fix0, snapshot.state.lastAccepted)
        assertEquals(fix0.timeMs, snapshot.state.lastSavedTimeMs)
        assertEquals(1, snapshot.tracking.savedCount)
    }

    @Test fun actorDbSuccessCommitsLastSavedAndDuplicateRowStillConfirmsSave() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = FakePointStore(result = 0)
        val actor = newActor(dispatcher, store)
        val fix0 = gpsFix(0)
        val result = CompletableDeferred<SamplingFixResult>()

        assertTrue(actor.submitFix(fix0, fix0.timeMs + 500) { result.complete(it) })
        advanceUntilIdle()

        val saved = result.await()
        assertNull(saved.error)
        assertTrue("返回 0 表示重复点已存在，仍视为数据库成功", saved.saved)
        assertEquals(0, saved.added)
        assertEquals(1, store.calls.get())
        val snapshot = actor.snapshot()
        assertEquals(fix0.timeMs, snapshot.state.lastSavedTimeMs)
        assertEquals(fix0.lat, snapshot.state.lastSavedLat!!, 0.0)
        assertEquals(0, snapshot.tracking.savedCount)
        assertEquals(1L, snapshot.stateVersion)
    }

    // ---------------- 真正阻塞 DB：主线程不等待 + 交错不覆盖 ----------------

    @Test
    fun blockedDbWriteDoesNotBlockCallerAndTickConfigureWaitForFixCommit() {
        val storeEntered = CountDownLatch(1)
        val releaseStore = CountDownLatch(1)
        val store = FakePointStore(onInsert = {
            storeEntered.countDown()
            if (!releaseStore.await(3, TimeUnit.SECONDS)) throw IllegalStateException("test latch timeout")
        })
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val actor = newActor(dispatcher, store)
        val order = Collections.synchronizedList(mutableListOf<String>())
        val fixResult = CompletableDeferred<SamplingFixResult>()
        val tickResult = CompletableDeferred<SamplingTickResult>()
        val configureResult = CompletableDeferred<SamplingConfigureResult>()
        val fix0 = gpsFix(0)
        try {
            val begin = System.nanoTime()
            assertTrue(actor.submitFix(fix0, fix0.timeMs + 500) {
                order += "fix"
                fixResult.complete(it)
            })
            val submitElapsedMs = (System.nanoTime() - begin) / 1_000_000.0
            assertTrue("submitFix 不得在调用线程等待数据库，实际耗时 ${submitElapsedMs}ms", submitElapsedMs < 1_000.0)
            assertTrue("数据库写入应已开始", storeEntered.await(2, TimeUnit.SECONDS))

            // 数据库被阻塞期间入队：Tick/Configure 不得插入本次 Fix 的提交过程。
            assertTrue(actor.submitTick(fix0.timeMs + 10_000) {
                order += "tick"
                tickResult.complete(it)
            })
            assertTrue(actor.configure(changedConfig(), fix0.timeMs + 11_000) {
                order += "configure"
                configureResult.complete(it)
            })
            assertFalse("Fix 仍应在数据库写入中", fixResult.isCompleted)
            assertFalse("Tick 不得越过正在写库的 Fix", tickResult.isCompleted)

            releaseStore.countDown()
            val all = runBlocking {
                kotlinx.coroutines.withTimeout(5_000) {
                    Triple(fixResult.await(), tickResult.await(), configureResult.await())
                }
            }
            assertEquals(listOf("fix", "tick", "configure"), order)
            assertEquals(fix0.timeMs, all.first.snapshot.state.lastSavedTimeMs)
            assertEquals(1, all.first.snapshot.tracking.savedCount)
            assertTrue(all.first.saved)
            assertTrue(all.third.changed)
            val finalSnapshot = actor.snapshot()
            assertEquals("Tick/Configure 不得覆盖 Fix 已提交的状态", fix0, finalSnapshot.state.lastAccepted)
            assertEquals(fix0.timeMs, finalSnapshot.state.lastSavedTimeMs)
            assertEquals(1, finalSnapshot.tracking.savedCount)
            assertEquals(1L, finalSnapshot.configVersion)
        } finally {
            releaseStore.countDown()
            actor.shutdown()
            runBlocking { actor.awaitTermination() }
            dispatcher.close()
        }
    }

    @Test
    fun adjacentPendingTicksCoalesceWithoutLosingFixOrLatestTick() {
        val storeEntered = CountDownLatch(1)
        val releaseStore = CountDownLatch(1)
        val store = FakePointStore(onInsert = {
            storeEntered.countDown()
            if (!releaseStore.await(3, TimeUnit.SECONDS)) throw IllegalStateException("test latch timeout")
        })
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val actor = newActor(dispatcher, store)
        val fixResult = CompletableDeferred<SamplingFixResult>()
        val latestTick = CompletableDeferred<SamplingTickResult>()
        val firstTickCalls = AtomicInteger(0)
        val secondTickCalls = AtomicInteger(0)
        val thirdTickCalls = AtomicInteger(0)
        val fix0 = gpsFix(0)
        try {
            assertTrue(actor.submitFix(fix0, fix0.timeMs + 500) { fixResult.complete(it) })
            assertTrue(storeEntered.await(2, TimeUnit.SECONDS))

            assertTrue(actor.submitTick(fix0.timeMs + 10_000) { firstTickCalls.incrementAndGet() })
            assertTrue(actor.submitTick(fix0.timeMs + 20_000) { secondTickCalls.incrementAndGet() })
            assertTrue(actor.submitTick(fix0.timeMs + 30_000) {
                thirdTickCalls.incrementAndGet()
                latestTick.complete(it)
            })
            releaseStore.countDown()
            val (fixOutcome, tickOutcome) = runBlocking {
                kotlinx.coroutines.withTimeout(5_000) { fixResult.await() to latestTick.await() }
            }
            assertTrue(fixOutcome.saved)
            assertEquals(fix0.timeMs + 30_000, tickOutcome.nowMs)
            assertEquals(1, thirdTickCalls.get())
            assertEquals("被合并的 Tick 不应再单独执行", 0, firstTickCalls.get())
            assertEquals("被合并的 Tick 不应再单独执行", 0, secondTickCalls.get())
            assertEquals(fix0.timeMs, actor.snapshot().state.lastAccepted?.timeMs)
        } finally {
            releaseStore.countDown()
            actor.shutdown()
            runBlocking { actor.awaitTermination() }
            dispatcher.close()
        }
    }

    @Test
    fun concurrentFixesAreSerializedWithoutStateOverwrite() {
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val store = FakePointStore()
        val actor = newActor(dispatcher, store)
        val total = 40
        val fixes = (0 until total).map { gpsFix(it, dtSec = 5.0, sameLocation = true) }
        val startLatch = CountDownLatch(1)
        val ready = CountDownLatch(4)
        val done = CountDownLatch(4)
        val threads = (0 until 4).map { worker ->
            Thread {
                ready.countDown()
                startLatch.await(3, TimeUnit.SECONDS)
                for (i in worker until total step 4) {
                    val fix = fixes[i]
                    actor.submitFix(fix, fix.timeMs + 500)
                }
                done.countDown()
            }.also { it.start() }
        }
        try {
            assertTrue(ready.await(2, TimeUnit.SECONDS))
            startLatch.countDown()
            assertTrue(done.await(3, TimeUnit.SECONDS))
            threads.forEach { it.join(2000) }
            actor.shutdown()
            runBlocking { kotlinx.coroutines.withTimeout(5_000) { actor.awaitTermination() } }

            val snapshot = actor.snapshot()
            val expectedMaxTime = fixes.maxOf { it.timeMs }
            assertEquals(expectedMaxTime, snapshot.state.lastAccepted?.timeMs)
            assertEquals(store.inserted.size, snapshot.tracking.savedCount)
            // 40 次 Fix 提交各发布一次快照，Shutdown 再发布一次 closed 快照。
            assertEquals((total + 1).toLong(), snapshot.stateVersion)
            assertTrue(snapshot.closed)
            assertTrue("并发路径已合并为单消费者，不应出现状态损坏", store.calls.get() >= 1)
        } finally {
            startLatch.countDown()
            if (actor.isAcceptingCommands()) actor.shutdown()
            runBlocking { runCatching { kotlinx.coroutines.withTimeout(5_000) { actor.awaitTermination() } } }
            dispatcher.close()
        }
    }

    // ---------------- 快照版本、不可变性和关闭 ----------------

    @Test
    fun snapshotsAreMonotonicConsistentAndDoNotLeakMutableLists() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val snapshots = ArrayList<SamplingSnapshot>()
        val actor = newActor(dispatcher, FakePointStore(), onSnapshot = { snapshots += it })
        val fix0 = gpsFix(0)
        val fix1 = gpsFix(1)

        assertTrue(actor.submitFix(fix0, fix0.timeMs + 500))
        assertTrue(actor.submitFix(fix1, fix1.timeMs + 500))
        assertTrue(actor.configure(changedConfig(), fix1.timeMs + 1000))
        advanceUntilIdle()

        assertEquals(3, snapshots.size)
        assertEquals(listOf(1L, 2L, 3L), snapshots.map { it.stateVersion })
        val engine = DynamicSamplingController()
        snapshots.forEach { snap ->
            assertEquals(snap.activeStrategy, engine.activeStrategy(snap.state, snap.config))
            assertTrue(snap.tracking.lastFixTimeMs >= 0L)
        }
        assertEquals(fix0.timeMs, snapshots[0].state.lastSavedTimeMs)
        assertEquals(fix0.timeMs, snapshots[1].state.lastSavedTimeMs)
        assertEquals(-1, snapshots[2].state.candidateZoneIndex)
        assertEquals(1L, snapshots[2].configVersion)
        assertEquals(fix0.timeMs, snapshots[2].state.lastSavedTimeMs)

        val snapshot = snapshots[0]
        assertTrue(snapshot.state.speedHistory.isNotEmpty())
        assertThrows(UnsupportedOperationException::class.java) {
            @Suppress("UNCHECKED_CAST")
            (snapshot.state.speedHistory as MutableList<Any>).clear()
        }
        assertThrows(UnsupportedOperationException::class.java) {
            @Suppress("UNCHECKED_CAST")
            (snapshot.config.zones as MutableList<Any>).clear()
        }
        assertEquals("外部修改尝试不得污染已发布快照", snapshots[0], snapshot)
    }

    @Test fun requestStrategyAndSnapshotQueriesGoThroughActorOrdering() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val actor = newActor(dispatcher, FakePointStore())
        val fix0 = gpsFix(0)
        val strategy = CompletableDeferred<SamplingStrategy>()
        val snapshotDeferred = CompletableDeferred<SamplingSnapshot>()

        assertTrue(actor.submitFix(fix0, fix0.timeMs + 500))
        assertTrue(actor.requestStrategy(fix0.timeMs + 1000) { strategy.complete(it) })
        assertTrue(actor.requestSnapshot { snapshotDeferred.complete(it) })
        advanceUntilIdle()

        assertTrue(strategy.isCompleted)
        assertTrue(snapshotDeferred.isCompleted)
        assertEquals("probe:1", strategy.await().id)
        assertEquals(fix0.timeMs, snapshotDeferred.await().state.lastAccepted?.timeMs)
    }

    @Test fun shutdownRejectsNewCommandsAfterClose() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val actor = newActor(dispatcher, FakePointStore())
        val fix0 = gpsFix(0)

        assertTrue(actor.submitFix(fix0, fix0.timeMs + 500))
        advanceUntilIdle()
        assertTrue(actor.isAcceptingCommands())

        assertTrue(actor.shutdown())
        advanceUntilIdle()
        assertFalse(actor.isAcceptingCommands())
        assertTrue(actor.snapshot().closed)
        assertFalse("关闭后应拒绝 Fix", actor.submitFix(fix0, fix0.timeMs + 1000))
        assertFalse("关闭后应拒绝 Tick", actor.submitTick(fix0.timeMs + 1000))
        assertFalse("关闭后应拒绝 Configure", actor.configure(changedConfig(), fix0.timeMs + 1000))
        assertFalse("关闭后应拒绝查询", actor.requestStrategy(fix0.timeMs + 1000) {})
        assertEquals(fix0.timeMs, actor.snapshot().state.lastAccepted?.timeMs)
    }

    @Test fun actorGateBFailureDoesNotWriteUntilZoneSwitchThenWritesOnce() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = FakePointStore()
        val seed = gpsFix(0, speedKmh = 90.0, accuracy = 40.0)
        val initial = SamplingRuntimeState(
            currentZoneIndex = 1,
            lastAccepted = seed,
            lastSavedTimeMs = seed.timeMs,
            accuracyBaselineMeters = 8.0,
            consecutiveGoodFixes = 3,
            lastStrategyId = "zone:1"
        )
        val actor = newActor(dispatcher, store, state = initial)
        val results = ArrayList<SamplingFixResult>()

        for (i in 1..3) {
            val gps = gpsFix(i, speedKmh = 90.0, accuracy = 40.0)
            assertTrue(actor.submitFix(gps, gps.timeMs + 500) { results += it })
        }
        advanceUntilIdle()

        assertEquals(3, results.size)
        assertEquals(FixOutcome.REJECTED, results[0].decision!!.outcome)
        assertEquals(FixOutcome.REJECTED, results[1].decision!!.outcome)
        assertEquals(FixOutcome.ACCEPTED, results[2].decision!!.outcome)
        assertEquals("zone:3", results[2].decision!!.strategy.id)
        assertFalse(results[0].saveAttempted)
        assertFalse(results[1].saveAttempted)
        assertTrue(results[2].saved)
        assertEquals("仅第 3 帧写入数据库", 1, store.inserted.size)
        assertEquals("被拒帧不得触发数据库写入", 1, store.calls.get())
        val snapshot = actor.snapshot()
        assertEquals(3, snapshot.state.currentZoneIndex)
        val accepted = gpsFix(3, speedKmh = 90.0, accuracy = 40.0)
        assertEquals(accepted.timeMs, snapshot.state.lastAccepted?.timeMs)
        assertEquals(accepted.timeMs, snapshot.state.lastSavedTimeMs)
    }

    @Test fun restoredStateIsUsedByActorAndCodecRoundTripKeepsState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine = DynamicSamplingController()
        val config = DynamicSamplingConfig()
        val fix0 = gpsFix(0)
        val first = engine.advanceFix(SamplingRuntimeState(), config, fix0, fix0.timeMs + 500)
        val restored = SamplingStateCodec.decode(SamplingStateCodec.encode(first.state))
        val actor = newActor(dispatcher, FakePointStore(), config = config, state = restored)
        val fix1 = gpsFix(1)
        val result = CompletableDeferred<SamplingFixResult>()

        assertTrue(actor.submitFix(fix1, fix1.timeMs + 500) { result.complete(it) })
        advanceUntilIdle()

        val snapshot = actor.snapshot()
        assertEquals(fix1.timeMs, snapshot.state.lastAccepted?.timeMs)
        assertEquals(first.state.currentZoneIndex, restored.currentZoneIndex)
        assertTrue(result.await().decision != null)
    }
}