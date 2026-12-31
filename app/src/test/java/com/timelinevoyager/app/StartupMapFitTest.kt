// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import com.timelinevoyager.app.data.TrackPoint
import com.timelinevoyager.app.domain.planStartupMapFit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class StartupMapFitTest {
    private val currentLat = 29.4637
    private val currentLng = 106.4790
    private val near1 = TrackPoint(lat = 29.4640, lng = 106.4792)
    private val near2 = TrackPoint(lat = 29.4700, lng = 106.4850)
    private val far = TrackPoint(lat = 29.5500, lng = 106.5500)

    @Test fun noNearbyPointsFallsBackToCurrentLocationZoom() {
        val plan = planStartupMapFit(currentLat, currentLng, listOf(far))
        assertNull(plan.bounds)
        assertEquals(0, plan.nearbyCount)
        assertEquals(15.0, plan.fallbackZoom, 0.0001)
    }

    @Test fun nearbyPointsWithinTwoKilometersExpandBoundsWithCurrentLocation() {
        val plan = planStartupMapFit(currentLat, currentLng, listOf(near1, near2, far))
        assertNotNull(plan.bounds)
        assertEquals(2, plan.nearbyCount)
        val bounds = plan.bounds!!
        assertEquals(29.4637, bounds.minLat, 0.000001)
        assertEquals(29.4700, bounds.maxLat, 0.000001)
        assertEquals(106.4790, bounds.minLng, 0.000001)
        assertEquals(106.4850, bounds.maxLng, 0.000001)
    }

    @Test fun radiusCanExcludePointsBeyondChosenDistance() {
        val plan = planStartupMapFit(currentLat, currentLng, listOf(near1, near2), radiusKm = 0.5)
        assertNotNull(plan.bounds)
        assertEquals(1, plan.nearbyCount)
        assertEquals(29.4640, plan.bounds!!.maxLat, 0.000001)
    }
}
