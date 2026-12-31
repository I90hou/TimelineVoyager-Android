// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import com.timelinevoyager.app.data.TrackPoint
import com.timelinevoyager.app.domain.GeoJsonBuilder
import com.timelinevoyager.app.domain.SamplingZones
import com.timelinevoyager.app.domain.SpeedTrackColors
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SpeedTrackGeoJsonTest {
    private val zones = SamplingZones.defaults()

    private fun p(lat: Double, time: Long, speedMps: Double?) =
        TrackPoint(lat = lat, lng = 106.5, time = time, velocity = speedMps)

    private fun featureColors(json: String): List<String> {
        val arr = JSONObject(json).getJSONArray("features")
        return (0 until arr.length()).map { arr.getJSONObject(it).getJSONObject("properties").getString("color") }
    }

    @Test fun dayViewRunsAreColoredAndSameColorSegmentsAreMerged() {
        // 仅在按天查看时开启速度着色，同色连续段合并为一条 LineString
        val sameRun = listOf(
            p(29.0, 100_000, 20.0),
            p(29.001, 110_000, 20.0),
            p(29.002, 120_000, 20.0),
            p(29.003, 130_000, 20.0)
        )
        val sameJson = GeoJsonBuilder.runsJson(listOf(sameRun), zones, speedColor = true)
        val sameFeatures = JSONObject(sameJson).getJSONArray("features")
        assertEquals(1, sameFeatures.length())
        assertEquals(
            sameFeatures.getJSONObject(0).getJSONObject("geometry").getJSONArray("coordinates").length(),
            4
        )
        assertEquals(SpeedTrackColors.colorForSpeed(zones, 72.0), featureColors(sameJson).single())

        val mixed = listOf(
            p(29.0, 100_000, 0.0),
            p(29.001, 110_000, 0.0),
            p(29.002, 120_000, 20.0),
            p(29.003, 130_000, 20.0),
            p(29.004, 140_000, 20.0)
        )
        val colors = featureColors(GeoJsonBuilder.runsJson(listOf(mixed), zones, speedColor = true))
        assertTrue(colors.size >= 2)
        assertTrue(colors.distinct().size >= 2)
    }

    @Test fun colorChangesWithinWideVehicleZone() {
        val slowVehicle = SpeedTrackColors.colorForSpeed(zones, 10.0)
        val fastVehicle = SpeedTrackColors.colorForSpeed(zones, 70.0)
        assertNotEquals(slowVehicle, fastVehicle)
        assertNotEquals(SpeedTrackColors.colorForSpeed(zones, 3.6), SpeedTrackColors.colorForSpeed(zones, 20.0))
    }

    @Test fun missingVelocityFallsBackToDisplacementAndNoZonesIsPlain() {
        // 约 111m / 10s ≈ 40 km/h，应进入车辆区间
        val run = listOf(
            TrackPoint(lat = 29.0, lng = 106.5, time = 100_000),
            TrackPoint(lat = 29.001, lng = 106.5, time = 110_000)
        )
        val derived = featureColors(GeoJsonBuilder.runsJson(listOf(run), zones, speedColor = true)).single()
        assertEquals(SpeedTrackColors.colorForSpeed(zones, 40.0), derived)
        assertEquals(
            listOf(SpeedTrackColors.BASE),
            featureColors(GeoJsonBuilder.runsJson(listOf(run), emptyList(), speedColor = true))
        )
        assertFalse(GeoJsonBuilder.runsJson(emptyList(), zones, speedColor = true).contains("LineString"))
    }

    @Test fun nonDayDimensionsKeepBaseColorAndSingleFeaturePerRun() {
        val mixed = listOf(
            p(29.0, 100_000, 0.0),
            p(29.001, 110_000, 0.0),
            p(29.002, 120_000, 20.0),
            p(29.003, 130_000, 20.0),
            p(29.004, 140_000, 20.0)
        )
        // 默认 speedColor=false 等价于年度 / 月度 / 全部年份：不按速度拆分，统一基础色
        val json = GeoJsonBuilder.runsJson(listOf(mixed), zones)
        val features = JSONObject(json).getJSONArray("features")
        assertEquals(1, features.length())
        assertEquals(SpeedTrackColors.BASE, featureColors(json).single())
        assertEquals(5, features.getJSONObject(0).getJSONObject("geometry").getJSONArray("coordinates").length())
    }
}
