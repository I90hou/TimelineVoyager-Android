// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.TrackPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackMotionPolicySuite {
    private val base = 1_700_000_000_000L

    private fun pt(lat: Double, time: Long) = TrackPoint(lat, 106.5, time, segment = "s1")

    @Test fun highSpeedStepIsNotImmediatelyTreatedAsDriftWhenContinued() {
        val a = pt(29.5, base)
        val b = pt(29.5 + 0.00437, base + 5_000L) // ~486m/5s = 350km/h
        val c = pt(29.5 + 2 * 0.00437, base + 10_000L)
        assertFalse(TrackMotionPolicy.isDriftMiddle(a, b, c))

        val planeA = pt(29.5, base)
        val planeB = pt(29.5 + 0.01124, base + 5_000L) // ~1.25km/5s = 900km/h
        val planeC = pt(29.5 + 2 * 0.01124, base + 10_000L)
        assertFalse(TrackMotionPolicy.isDriftMiddle(planeA, planeB, planeC))
    }

    @Test fun driftSpikeIsDroppedOnlyAfterNextStepFailsToContinue() {
        val a = pt(29.5, base)
        val spike = pt(29.527, base + 30_000L) // ~3km/30s = 360km/h
        val back = pt(29.5, base + 60_000L)
        assertTrue(TrackMotionPolicy.isDriftCandidate(TrackMotionPolicy.step(a, spike)!!))
        assertTrue(TrackMotionPolicy.isDriftMiddle(a, spike, back))

        val filtered = TrackMotionPolicy.filterDrift(listOf(a, spike, back))
        assertEquals(listOf(a, back), filtered)

        // 末尾高速点没有下一步可确认：不误删
        assertEquals(listOf(a, spike), TrackMotionPolicy.filterDrift(listOf(a, spike)))
    }

    @Test fun tailwindCruiseAbove950IsPlausibleWhenConsistent() {
        val a = pt(29.5, base)
        val b = pt(29.5 + 0.01249, base + 5_000L) // ~1.39km/5s ≈ 1000km/h
        val c = pt(29.5 + 2 * 0.01249, base + 10_000L)
        assertTrue(TrackMotionPolicy.step(a, b)!!.speedKmh in 950.0..1200.0)
        assertFalse(TrackMotionPolicy.isDriftMiddle(a, b, c))

        val impossible = pt(29.5 + 0.2, base + 5_000L) // >1200km/h
        assertTrue(TrackMotionPolicy.isExtreme(TrackMotionPolicy.step(a, impossible)!!))
    }
}
