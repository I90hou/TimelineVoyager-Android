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
        val json = GeoJsonBuilder.timelineTripJson(route)
        assertTrue(json.contains("\"type\":\"LineString\""))
        val expected = "\"coordinates\":[[106.55,29.56],[106.54,29.57],[106.53,29.58]]"
        assertTrue("实际 JSON: $json", json.contains(expected))
        assertFalse(json.contains("\"type\":\"Point\""))
    }

    @Test
    fun tripHighlightFallsBackToEmptyForInsufficientRoute() {
        assertEquals(GeoJsonBuilder.EMPTY, GeoJsonBuilder.timelineTripJson(emptyList()))
        assertEquals(GeoJsonBuilder.EMPTY, GeoJsonBuilder.timelineTripJson(listOf(TrackPoint(lat = 29.56, lng = 106.55))))
    }
}
