// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import com.timelinevoyager.app.domain.LifecycleToken
import com.timelinevoyager.app.domain.TrackingLifecycleGate
import com.timelinevoyager.app.domain.TrackingLifecycleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 阶段 3：显式生命周期状态机与 generation/session token 校验。 */
class TrackingLifecycleTest {
    @Test fun initialStoppedRejectsTokensAndMutationTransitions() {
        val gate = TrackingLifecycleGate()
        assertEquals(TrackingLifecycleState.STOPPED, gate.state)
        assertEquals(0L, gate.generation)
        assertEquals("", gate.sessionId)
        assertFalse(gate.accepts(gate.token()))
        assertFalse(gate.pause())
        assertEquals(0L, gate.token().generation)
        assertEquals("", gate.token().sessionId)
    }

    @Test fun resumeFromStoppedStartsNewSession() {
        val gate = TrackingLifecycleGate()
        val token = gate.resume("s0")!!
        assertEquals(TrackingLifecycleState.RUNNING, gate.state)
        assertEquals(1L, gate.generation)
        assertEquals("s0", token.sessionId)
        assertTrue(gate.accepts(token))
    }

    @Test fun startNewSessionIncrementsGenerationAndPublishesToken() {
        val gate = TrackingLifecycleGate()
        val token = gate.startNewSession("session-a")
        assertEquals(TrackingLifecycleState.RUNNING, gate.state)
        assertEquals(1L, gate.generation)
        assertEquals("session-a", gate.sessionId)
        assertEquals(LifecycleToken(1L, "session-a", 0L), token)
        assertTrue(gate.accepts(token))
        assertTrue(gate.accepts(1L, "session-a"))
        assertFalse(gate.accepts(token.copy(generation = 0L)))
        assertFalse(gate.accepts(token.copy(sessionId = "other")))
        assertTrue("requestId 不参与生命周期 token 校验", gate.accepts(token.copy(requestId = 42L)))
    }

    @Test fun blankSessionIsRejected() {
        val gate = TrackingLifecycleGate()
        assertThrows(IllegalArgumentException::class.java) { gate.startNewSession(" ") }
        assertThrows(IllegalArgumentException::class.java) { gate.restoreSession("", paused = false) }
        assertThrows(IllegalArgumentException::class.java) { gate.resume("\t") }
        assertEquals(TrackingLifecycleState.STOPPED, gate.state)
        assertEquals(0L, gate.generation)
    }

    @Test fun pauseIncrementsGenerationOnceAndRejectsOldToken() {
        val gate = TrackingLifecycleGate()
        val running = gate.startNewSession("session-a")
        assertTrue(gate.pause())
        assertEquals(TrackingLifecycleState.PAUSED, gate.state)
        assertEquals(2L, gate.generation)
        assertFalse("旧 RUNNING token 必须失效", gate.accepts(running))
        assertFalse("PAUSED 状态不接受定位/采样 token", gate.accepts(gate.token()))
        assertFalse("PAUSED 幂等且不递增 generation", gate.pause())
        assertEquals(2L, gate.generation)
        assertEquals(TrackingLifecycleState.PAUSED, gate.state)
    }

    @Test fun resumeAllocatesNewSessionAndGeneration() {
        val gate = TrackingLifecycleGate()
        val old = gate.startNewSession("session-a")
        assertTrue(gate.pause())
        val resumed = gate.resume("session-b")!!
        assertEquals(TrackingLifecycleState.RUNNING, gate.state)
        assertEquals(3L, gate.generation)
        assertEquals("session-b", resumed.sessionId)
        assertFalse(gate.accepts(old))
        assertTrue(gate.accepts(resumed))
        assertNull("RUNNING 状态 resume 由调用方幂等处理，返回 null", gate.resume("session-c"))
        assertTrue(gate.accepts(resumed))
        assertEquals(3L, gate.generation)
    }

    @Test fun restoreSessionHonorsPausedState() {
        val gate = TrackingLifecycleGate()
        val paused = gate.restoreSession("stored-session", paused = true)
        assertEquals(TrackingLifecycleState.PAUSED, gate.state)
        assertEquals(1L, gate.generation)
        assertEquals("stored-session", paused.sessionId)
        assertFalse(gate.accepts(paused))

        val running = gate.restoreSession("stored-session", paused = false)
        assertEquals(TrackingLifecycleState.RUNNING, gate.state)
        assertEquals(2L, gate.generation)
        assertTrue(gate.accepts(running))
        assertEquals("stored-session", running.sessionId)
    }

    @Test fun beginStoppingIncrementsGenerationAndOnlyMatchingBarrierStops() {
        val gate = TrackingLifecycleGate()
        val running = gate.startNewSession("session-a")
        val stopGeneration = gate.beginStopping()!!
        assertEquals(2L, stopGeneration)
        assertEquals(TrackingLifecycleState.STOPPING, gate.state)
        assertFalse(gate.accepts(running))
        assertFalse(gate.accepts(gate.token()))
        assertNull("重复 beginStopping 不得再次推进 generation", gate.beginStopping())
        assertFalse("generation 不匹配的 barrier 不得完成停止", gate.markStopped(1L))
        assertEquals(TrackingLifecycleState.STOPPING, gate.state)
        assertTrue(gate.markStopped(stopGeneration))
        assertEquals(TrackingLifecycleState.STOPPED, gate.state)
        assertFalse("重复 markStopped 幂等失败", gate.markStopped(stopGeneration))
    }

    @Test fun beginStoppingFromStoppedPausedAndRunning() {
        val gate = TrackingLifecycleGate()
        assertEquals(1L, gate.beginStopping())
        assertTrue(gate.markStopped(1L))
        assertEquals(TrackingLifecycleState.STOPPED, gate.state)

        gate.startNewSession("session-a")
        assertTrue(gate.pause())
        val pausedStop = gate.beginStopping()!!
        assertEquals(4L, pausedStop)
        assertTrue(gate.markStopped(pausedStop))
        assertEquals(TrackingLifecycleState.STOPPED, gate.state)
    }

    @Test fun destroyWinsFromAnyStateAndBlocksFurtherTransitions() {
        val gate = TrackingLifecycleGate()
        val running = gate.startNewSession("session-a")
        val destroyGen = gate.destroy()
        assertEquals(2L, destroyGen)
        assertEquals(TrackingLifecycleState.DESTROYED, gate.state)
        assertFalse(gate.accepts(running))
        assertNull(gate.beginStopping())
        assertFalse(gate.pause())
        assertNull(gate.resume("session-b"))
        assertFalse(gate.markStopped(destroyGen))
        assertEquals(3L, gate.destroy())
        assertEquals(3L, gate.generation)
        assertEquals(TrackingLifecycleState.DESTROYED, gate.state)
    }
}