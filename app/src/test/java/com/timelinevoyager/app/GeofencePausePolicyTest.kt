// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import com.timelinevoyager.app.data.GeofenceZone
import com.timelinevoyager.app.domain.GeofencePausePolicy
import com.timelinevoyager.app.domain.GeofencePauseState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GeofencePausePolicyTest {
    private val zone = GeofenceZone("fence", "Home", 35.0, 120.0, 100, true, true, 1L)

    @Test fun confirmsEntryAfterTwoInsideFixes() {
        val first = GeofencePausePolicy.update(GeofencePauseState(), listOf(zone), 35.0, 120.0, 5f)
        assertFalse(first.shouldPause)
        assertEquals(1, first.state.pendingZoneFixes)
        val second = GeofencePausePolicy.update(first.state, listOf(zone), 35.0, 120.0, 5f)
        assertTrue(second.shouldPause)
        assertEquals(zone, second.didEnter)
        assertEquals(zone.id, second.state.pausedZoneId)
    }

    @Test fun confirmsDepartureAfterTwoOutsideFixes() {
        val paused = GeofencePauseState(pausedZoneId = zone.id)
        val first = GeofencePausePolicy.update(paused, listOf(zone), 35.01, 120.0, 5f)
        assertTrue(first.shouldPause)
        assertFalse(first.didResume)
        val second = GeofencePausePolicy.update(first.state, listOf(zone), 35.01, 120.0, 5f)
        assertFalse(second.shouldPause)
        assertTrue(second.didResume)
        assertEquals("Home", second.departedName)
        assertEquals(null, second.state.pausedZoneId)
    }

    @Test fun removedOrDisabledFenceResumesImmediately() {
        val paused = GeofencePauseState(pausedZoneId = zone.id)
        val result = GeofencePausePolicy.update(paused, emptyList(), 35.0, 120.0, 5f)
        assertTrue(result.didResume)
        assertFalse(result.shouldPause)

        val disabled = GeofencePausePolicy.reconcile(paused, listOf(zone.copy(enabled = false)))
        assertTrue(disabled.didResume)
        assertFalse(disabled.shouldPause)
        assertEquals(null, disabled.state.pausedZoneId)
        val pauseOff = GeofencePausePolicy.reconcile(paused, listOf(zone.copy(pauseRecording = false)))
        assertTrue(pauseOff.didResume)
        assertFalse(pauseOff.shouldPause)
    }
}
