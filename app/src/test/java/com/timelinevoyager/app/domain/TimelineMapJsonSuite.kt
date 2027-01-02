package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.TrackPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 时间轴地图高亮 GeoJSON 生成测试（纯函数，不依赖 MapLibre 渲染）。 */
class TimelineMapJsonSuite {

    @Test
    fun stayHighlightUsesLngLatPointOrder() {
        val json = GeoJsonBuilder.timelineStayJson(lat = 29.5634, lng = 106.5516)
        assertTrue(json.contains("\"type\":\"Point\""))
        assertTrue(json.contains("\"coordinates\":[106.5516,29.5634]"))
    }

    @Test
    fun tripHighlightKeepsWholeRouteAndOrder() {
        val route = listOf(
            TrackPoint(lat = 29.5600, lng = 106.5500, time = 1000),
            TrackPoint(lat = 29.5700, lng = 106.5400, time = 2000),
            TrackPoint(lat = 29.5800, lng = 106.5300, time = 3000)
        )
        val json = GeoJsonBuilder.timelineTripJson(route, "#7CD4FD")
        assertTrue(json.contains("\"type\":\"LineString\""))
        val expected = "\"coordinates\":[[106.55,29.56],[106.54,29.57],[106.53,29.58]]"
        assertTrue("实际 JSON: $json", json.contains(expected))
        // 只保留起终点两个小圆点，且标记 kind=line 的路线不会被圆点图层渲染成顶点大圆点
        assertTrue(json.contains("\"kind\":\"line\""))
        assertTrue(json.contains("\"kind\":\"point\""))
        assertTrue(json.contains("\"color\":\"#7CD4FD\""))
        assertEquals(2, Regex("\\\"kind\\\":\\\"point\\\"").findAll(json).count())
    }

    @Test
    fun timelineTripsUseDistinctCategoryColors() {
        val route = listOf(
            TrackPoint(lat = 29.5600, lng = 106.5500, time = 1000),
            TrackPoint(lat = 29.5700, lng = 106.5400, time = 2000)
        )
        fun trip(n: Int) = TripEvent(
            id = "t$n", tripNumber = n, startLat = 29.56, startLng = 106.55, endLat = 29.57, endLng = 106.54,
            startTime = 1000, endTime = 2000, distanceMeters = 100.0, avgSpeedKmh = 10.0, route = route,
            quality = TimelinePointQuality(), status = TimelineStatus.CONFIRMED, confidence = TimelineConfidence.MEDIUM
        )
        val json = GeoJsonBuilder.timelineTripsJson(listOf(trip(1), trip(2)))
        assertTrue(json.contains("\"color\":\"${TripPalette.hexFor(1)}\""))
        assertTrue(json.contains("\"color\":\"${TripPalette.hexFor(2)}\""))
        assertTrue(TripPalette.hexFor(1) != TripPalette.hexFor(2))
    }

    @Test
    fun tripHighlightFallsBackToEmptyForInsufficientRoute() {
        assertEquals(GeoJsonBuilder.EMPTY, GeoJsonBuilder.timelineTripJson(emptyList()))
        assertEquals(GeoJsonBuilder.EMPTY, GeoJsonBuilder.timelineTripJson(listOf(TrackPoint(lat = 29.56, lng = 106.55))))
    }
}
