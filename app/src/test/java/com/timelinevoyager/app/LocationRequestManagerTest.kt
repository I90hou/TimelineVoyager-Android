// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import com.timelinevoyager.app.domain.DelayScheduler
import com.timelinevoyager.app.domain.LocationProviderPolicy
import com.timelinevoyager.app.domain.LocationRequestManager
import com.timelinevoyager.app.domain.PauseLocationPolicy
import com.timelinevoyager.app.domain.WatchdogBackoff
import com.timelinevoyager.app.domain.SingleFixBackend
import com.timelinevoyager.app.domain.SingleFixCancelHandle
import com.timelinevoyager.app.domain.SingleFixRequestToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 阶段 3：单次定位 in-flight 防重、取消、超时、迟到回调隔离，以及 provider 选择策略。 */
class LocationRequestManagerTest {
    private class FakeBackend : SingleFixBackend<String> {
        var calls = 0
        var cancelCount = 0
        var lastCallback: ((String?) -> Unit)? = null
        var error: Throwable? = null

        override fun request(provider: String, callback: (String?) -> Unit): SingleFixCancelHandle {
            calls += 1
            error?.let { throw it }
            lastCallback = callback
            return SingleFixCancelHandle { cancelCount += 1 }
        }
    }

    private class FakeScheduler : DelayScheduler {
        data class Task(val delayMs: Long, val task: () -> Unit, val cancelled: Boolean = false)

        val tasks = ArrayList<() -> Unit>()
        val delays = ArrayList<Long>()
        var cancelCount = 0

        override fun postDelayed(delayMs: Long, task: () -> Unit): SingleFixCancelHandle {
            delays += delayMs
            tasks += task
            return SingleFixCancelHandle { cancelCount += 1 }
        }
    }

    private fun manager(
        backend: FakeBackend,
        scheduler: FakeScheduler,
        duplicates: MutableList<String> = mutableListOf(),
        timeouts: MutableList<SingleFixRequestToken> = mutableListOf(),
        noLocations: MutableList<SingleFixRequestToken> = mutableListOf(),
        errors: MutableList<String> = mutableListOf(),
        timeoutMs: Long = 20_000L
    ): LocationRequestManager<String> = LocationRequestManager(
        backend = backend,
        scheduler = scheduler,
        timeoutMs = timeoutMs,
        onDuplicateRejected = { _, reason -> duplicates += reason },
        onTimeout = { token -> timeouts += token },
        onNoLocation = { token -> noLocations += token },
        onError = { stage, _ -> errors += stage }
    )

    @Test fun duplicateRequestsAreRejectedWhileInFlight() {
        val backend = FakeBackend()
        val scheduler = FakeScheduler()
        val duplicates = mutableListOf<String>()
        val manager = manager(backend, scheduler, duplicates)
        val delivered = mutableListOf<Pair<String, SingleFixRequestToken>>()

        assertTrue(manager.request("gps", 3L, "s1", "first") { location, token -> delivered += location to token })
        assertFalse(manager.request("gps", 3L, "s1", "second") { _, _ -> error("must not deliver") })
        assertFalse(manager.request("fused", 3L, "s1", "third") { _, _ -> error("must not deliver") })

        assertEquals(1, backend.calls)
        assertEquals(listOf("second", "third"), duplicates)
        assertEquals(20_000L, scheduler.delays.single())
        val active = manager.activeToken()
        assertNotNull(active)
        assertEquals(1L, active!!.requestId)
        assertEquals("gps", active.provider)
        assertEquals(3L, active.lifecycleGeneration)
        assertEquals("s1", active.sessionId)

        backend.lastCallback!!.invoke("location-1")
        assertEquals(1, delivered.size)
        assertEquals("location-1", delivered.single().first)
        assertEquals(1L, delivered.single().second.requestId)
        assertFalse(manager.hasInFlight())

        // 旧请求的迟到回调必须忽略，不能污染后续请求。
        backend.lastCallback!!.invoke("late-old")
        assertEquals(1, delivered.size)
        assertTrue(manager.request("network", 4L, "s2", "next") { _, _ -> })
        assertTrue(manager.hasInFlight())
        assertEquals(2L, manager.activeToken()!!.requestId)
    }

    @Test fun cancelCancelsBackendAndTimeoutAndIgnoresLateCallback() {
        val backend = FakeBackend()
        val scheduler = FakeScheduler()
        val timeouts = mutableListOf<SingleFixRequestToken>()
        val noLocations = mutableListOf<SingleFixRequestToken>()
        val manager = manager(backend, scheduler, timeouts = timeouts, noLocations = noLocations)
        var deliveries = 0
        assertTrue(manager.request("gps", 1L, "s1", "watchdog") { _, _ -> deliveries++ })

        val cancelled = manager.cancel()
        assertNotNull(cancelled)
        assertEquals(1L, cancelled!!.requestId)
        assertEquals(1, scheduler.cancelCount)
        assertEquals("cancel should cancel backend handle", 1, backend.cancelCount)
        assertFalse(manager.hasInFlight())

        backend.lastCallback!!.invoke("late")
        scheduler.tasks.single()()
        assertEquals(0, deliveries)
        assertTrue(timeouts.isEmpty())
        assertTrue(noLocations.isEmpty())
        assertNull(manager.cancel())
    }

    @Test fun timeoutCancelsHandleClearsRequestAndReportsWithoutDeliveringBusinessLocation() {
        val backend = FakeBackend()
        val scheduler = FakeScheduler()
        val timeouts = mutableListOf<SingleFixRequestToken>()
        val errors = mutableListOf<String>()
        val manager = manager(backend, scheduler, timeouts = timeouts, errors = errors)
        var deliveries = 0
        assertTrue(manager.request("fused", 5L, "s1", "start") { _, _ -> deliveries++ })
        assertTrue(manager.hasInFlight())

        scheduler.tasks.single()()
        assertEquals(0, deliveries)
        assertEquals(1, timeouts.size)
        assertEquals(1L, timeouts.single().requestId)
        assertEquals("start", timeouts.single().reason)
        assertFalse(manager.hasInFlight())
        assertEquals("超时必须取消底层定位请求", 1, backend.cancelCount)
        assertTrue(errors.isEmpty())

        // 超时后的迟到定位直接忽略。
        backend.lastCallback!!.invoke("late-after-timeout")
        assertEquals(0, deliveries)
    }

    @Test fun staleTimeoutTaskDoesNotAffectNewerRequest() {
        val backend = FakeBackend()
        val scheduler = FakeScheduler()
        val timeouts = mutableListOf<SingleFixRequestToken>()
        val manager = manager(backend, scheduler, timeouts = timeouts)

        assertTrue(manager.request("gps", 1L, "s1", "first") { _, _ -> })
        val firstTimeoutTask = scheduler.tasks[0]
        assertNotNull(manager.cancel())
        assertTrue(manager.request("gps", 2L, "s1", "second") { _, _ -> })
        assertEquals(2L, manager.activeToken()!!.requestId)

        // 旧请求的 timeout 回调即使晚到，也不能清理新请求。
        firstTimeoutTask()
        assertTrue(timeouts.isEmpty())
        assertTrue(manager.hasInFlight())
        assertEquals(2L, manager.activeToken()!!.requestId)

        scheduler.tasks[1]()
        assertEquals(1, timeouts.size)
        assertEquals(2L, timeouts.single().requestId)
        assertFalse(manager.hasInFlight())
    }

    @Test fun nullLocationClearsInFlightAndDoesNotInvokeBusinessCallback() {
        val backend = FakeBackend()
        val scheduler = FakeScheduler()
        val noLocations = mutableListOf<SingleFixRequestToken>()
        val manager = manager(backend, scheduler, noLocations = noLocations)
        var deliveries = 0
        assertTrue(manager.request("gps", 1L, "s1", "watchdog") { _, _ -> deliveries++ })

        backend.lastCallback!!.invoke(null)
        assertEquals(0, deliveries)
        assertEquals(1, noLocations.size)
        assertEquals(1L, noLocations.single().requestId)
        assertFalse(manager.hasInFlight())
        assertEquals(1, scheduler.cancelCount)
        assertEquals(1, backend.cancelCount)

        backend.lastCallback!!.invoke("late")
        assertEquals(0, deliveries)
    }

    @Test fun synchronousBackendCallbackLeavesNoStaleInFlightAndCancelsReturnedHandle() {
        val scheduler = FakeScheduler()
        var deliveries = 0
        var deliveredToken: SingleFixRequestToken? = null
        var cancelCount = 0
        val syncBackend = object : SingleFixBackend<String> {
            override fun request(provider: String, callback: (String?) -> Unit): SingleFixCancelHandle {
                callback("sync-location")
                return SingleFixCancelHandle { cancelCount += 1 }
            }
        }
        val manager = LocationRequestManager(syncBackend, scheduler)
        assertTrue(manager.request("gps", 2L, "s2", "sync") { _, token ->
            deliveries += 1
            deliveredToken = token
        })
        assertEquals(1, deliveries)
        assertEquals(2L, deliveredToken!!.lifecycleGeneration)
        assertEquals("s2", deliveredToken!!.sessionId)
        assertFalse(manager.hasInFlight())
        assertEquals("同步回调后返回的 handle 必须立即取消", 1, cancelCount)
        assertTrue(scheduler.cancelCount >= 1)
    }

    @Test fun schedulerFailureCleansInFlightWithoutCallingBackend() {
        val backend = FakeBackend()
        val errors = mutableListOf<String>()
        val failingScheduler = object : DelayScheduler {
            override fun postDelayed(delayMs: Long, task: () -> Unit): SingleFixCancelHandle =
                throw IllegalStateException("looper unavailable")
        }
        val manager = manager(backend, FakeScheduler(), errors = errors)
        val failing = LocationRequestManager(
            backend = backend,
            scheduler = failingScheduler,
            onError = { stage, _ -> errors += stage }
        )
        assertFalse(failing.request("gps", 1L, "s1", "request") { _, _ -> })
        assertEquals(0, backend.calls)
        assertFalse(failing.hasInFlight())
        assertTrue(errors.any { it == "single_fix_schedule_timeout_failed" })
        assertNotNull(manager)
    }

    @Test fun backendFailureClearsInFlightAndCancelsTimeout() {
        val backend = FakeBackend().apply { error = SecurityException("no permission") }
        val scheduler = FakeScheduler()
        val errors = mutableListOf<String>()
        val manager = manager(backend, scheduler, errors = errors)
        assertFalse(manager.request("gps", 1L, "s1", "request") { _, _ -> })
        assertFalse(manager.hasInFlight())
        assertTrue(errors.any { it == "single_fix_request_failed" })
        assertEquals(1, scheduler.cancelCount)
    }

    // ---------------- LocationProviderPolicy ----------------

    @Test fun providerCandidatesOrderRespectsPreferencePermissionAndFusedSupport() {
        assertEquals(
            listOf("gps", "fused", "network"),
            LocationProviderPolicy.candidates(preferGps = true, hasFineLocation = true, fusedSupported = true)
        )
        assertEquals(
            listOf("fused", "network"),
            LocationProviderPolicy.candidates(preferGps = true, hasFineLocation = false, fusedSupported = true)
        )
        assertEquals(
            listOf("gps", "network"),
            LocationProviderPolicy.candidates(preferGps = true, hasFineLocation = true, fusedSupported = false)
        )
        assertEquals(
            listOf("fused", "gps", "network"),
            LocationProviderPolicy.candidates(preferGps = false, hasFineLocation = true, fusedSupported = true)
        )
        assertEquals(
            listOf("gps", "network"),
            LocationProviderPolicy.candidates(preferGps = false, hasFineLocation = true, fusedSupported = false)
        )
        assertEquals(
            listOf("network"),
            LocationProviderPolicy.candidates(preferGps = false, hasFineLocation = false, fusedSupported = false)
        )
    }

    @Test fun providerChooseSkipsUnavailableAndDisabledProvidersWithoutFallbackToDisabled() {
        fun choose(
            preferGps: Boolean,
            fine: Boolean,
            fused: Boolean,
            available: Set<String>,
            enabled: Set<String>
        ): String? = LocationProviderPolicy.choose(
            preferGps = preferGps,
            hasFineLocation = fine,
            fusedSupported = fused,
            isAvailable = { it in available },
            isEnabled = { it in enabled }
        )

        assertEquals(
            "gps",
            choose(true, true, true, setOf("gps", "fused", "network"), setOf("gps", "fused", "network"))
        )
        assertEquals(
            "fused",
            choose(true, true, true, setOf("gps", "fused", "network"), setOf("fused", "network"))
        )
        assertEquals(
            "fused",
            choose(false, true, true, setOf("gps", "fused", "network"), setOf("gps", "fused"))
        )
        assertEquals(
            "network",
            choose(true, true, true, setOf("gps", "fused", "network"), setOf("network"))
        )
        assertEquals(
            "network",
            choose(true, true, true, setOf("fused", "network"), setOf("gps", "network"))
        )
        assertEquals(
            "fused",
            choose(true, false, true, setOf("gps", "fused", "network"), setOf("gps", "fused", "network"))
        )
        assertEquals(
            "network",
            choose(true, false, false, setOf("gps", "network"), setOf("gps", "network"))
        )
        assertEquals(
            "fused",
            choose(true, true, true, setOf("fused", "network"), setOf("fused", "network"))
        )
        assertNull("全部 disabled 时不得回退任意 provider", choose(true, true, true, setOf("gps", "fused", "network"), emptySet()))
        assertNull("全部 unavailable 时返回 null", choose(true, true, true, emptySet(), setOf("gps", "fused", "network")))
    }

    @Test fun providerChooseSwallowsProviderQueryExceptionsAndTriesNextCandidate() {
        val chosen = LocationProviderPolicy.choose(
            preferGps = true,
            hasFineLocation = true,
            fusedSupported = true,
            isAvailable = { provider ->
                if (provider == "gps") throw IllegalStateException("provider dead")
                true
            },
            isEnabled = { provider ->
                if (provider == "fused") throw SecurityException("denied")
                true
            }
        )
        assertEquals("network", chosen)
    }

    @Test fun timeoutDelayCanBeCustomizedAndRequestIdsAreMonotonic() {
        val backend = FakeBackend()
        val scheduler = FakeScheduler()
        val manager = manager(backend, scheduler, timeoutMs = 1234L)
        assertTrue(manager.request("gps", 1L, "s1", "a") { _, _ -> })
        manager.cancel()
        assertTrue(manager.request("gps", 1L, "s1", "b") { _, _ -> })
        assertEquals(listOf(1234L, 1234L), scheduler.delays)
        assertEquals(2L, manager.activeToken()!!.requestId)
    }
    @Test fun pausePolicyUsesHighAccuracySparseAndForegroundShortening() {
        assertTrue(PauseLocationPolicy.useHighAccuracy(false))
        assertTrue(PauseLocationPolicy.useHighAccuracy(true))
        assertEquals(5_000L, PauseLocationPolicy.intervalMs(5_000L, appInForeground = true, geofencePaused = true))
        assertEquals(60_000L, PauseLocationPolicy.intervalMs(30_000L, appInForeground = false, geofencePaused = true))
        assertEquals(30_000L, PauseLocationPolicy.intervalMs(30_000L, appInForeground = false, geofencePaused = false))
        assertEquals(5_000L, PauseLocationPolicy.intervalMs(30_000L, appInForeground = true, geofencePaused = false))
        assertEquals(0f, PauseLocationPolicy.minDistanceMeters(30f, appInForeground = false, geofencePaused = true))
        assertEquals(30f, PauseLocationPolicy.minDistanceMeters(30f, appInForeground = false, geofencePaused = false))
        assertFalse(PauseLocationPolicy.preferGpsProvider(true, geofencePaused = true))
        assertTrue(PauseLocationPolicy.preferGpsProvider(true, geofencePaused = false))
        assertEquals(90_000L, PauseLocationPolicy.WATCHDOG_SILENCE_MS)
        assertEquals(90_000L, PauseLocationPolicy.WATCHDOG_RETRY_MS)
    }

    @Test fun watchdogBackoffExtendsCooldownWithCap() {
        assertEquals(90_000L, WatchdogBackoff.probeGapMs(baseGapMs = 90_000L, failureStreak = 0))
        assertEquals(120_000L, WatchdogBackoff.probeGapMs(baseGapMs = 90_000L, failureStreak = 1))
        assertEquals(300_000L, WatchdogBackoff.probeGapMs(baseGapMs = 90_000L, failureStreak = 2))
        assertEquals(600_000L, WatchdogBackoff.probeGapMs(baseGapMs = 90_000L, failureStreak = 3))
        assertEquals(600_000L, WatchdogBackoff.probeGapMs(baseGapMs = 90_000L, failureStreak = 9))
        assertEquals(180_000L, WatchdogBackoff.probeGapMs(baseGapMs = 180_000L, failureStreak = 1))
    }

}