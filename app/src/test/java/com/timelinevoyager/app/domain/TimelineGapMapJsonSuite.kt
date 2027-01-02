package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.TrackPoint
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 跨缺口行程的地图 GeoJSON：真实定位段保持分类色，缺口段输出灰色 kind=gap 直线。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TimelineGapMapJsonSuite {

    private val p0 = TrackPoint(lat = 29.5600, lng = 106.5500, time = 1_000L)
    private val p1 = TrackPoint(lat = 29.5700, lng = 106.5400, time = 2_000L)
    private val p2 = TrackPoint(lat = 29.6600, lng = 106.4400, time = 1_202_000L)
    private val p3 = TrackPoint(lat = 29.6700, lng = 106.4300, time = 1_203_000L)
    private val gap = TripGap(
        fromTime = p1.time!!,
        toTime = p2.time!!,
        fromLat = p1.lat,
        fromLng = p1.lng,
        toLat = p2.lat,
        toLng = p2.lng
    )

    private fun features(json: String) = JSONObject(json).getJSONArray("features").let { arr ->
        (0 until arr.length()).map { arr.getJSONObject(it) }
    }

    @Test
    fun selectedTripHighlightSplitsColoredRouteAndAddsGrayGap() {
        val color = "#7CD4FD"
        val json = GeoJsonBuilder.timelineTripJson(listOf(p0, p1, p2, p3), color, listOf(gap))
        val fs = features(json)
        assertEquals(5, fs.size) // 2 段分类色路线 + 1 段灰色缺口 + 起终点 2 个小圆点

        val lines = fs.filter { it.getJSONObject("properties").getString("kind") == "line" }
        assertEquals(2, lines.size)
        assertTrue(lines.all { it.getJSONObject("properties").getString("color") == color })
        assertEquals(2, lines[0].getJSONObject("geometry").getJSONArray("coordinates").length())
        assertEquals(2, lines[1].getJSONObject("geometry").getJSONArray("coordinates").length())
        // 两段分类色线分别只包含缺口前后真实定位点，不跨缺口。
        val firstCoords = lines[0].getJSONObject("geometry").getJSONArray("coordinates")
        assertEquals(p0.lng, firstCoords.getJSONArray(0).getDouble(0), 1e-9)
        assertEquals(p1.lng, firstCoords.getJSONArray(1).getDouble(0), 1e-9)
        val secondCoords = lines[1].getJSONObject("geometry").getJSONArray("coordinates")
        assertEquals(p2.lng, secondCoords.getJSONArray(0).getDouble(0), 1e-9)
        assertEquals(p3.lng, secondCoords.getJSONArray(1).getDouble(0), 1e-9)

        val gaps = fs.filter { it.getJSONObject("properties").getString("kind") == "gap" }
        assertEquals(1, gaps.size)
        assertEquals(GeoJsonBuilder.TRIP_GAP_COLOR, gaps[0].getJSONObject("properties").getString("color"))
        val gapCoords = gaps[0].getJSONObject("geometry").getJSONArray("coordinates")
        assertEquals(2, gapCoords.length())
        assertEquals(p1.lng, gapCoords.getJSONArray(0).getDouble(0), 1e-9)
        assertEquals(p1.lat, gapCoords.getJSONArray(0).getDouble(1), 1e-9)
        assertEquals(p2.lng, gapCoords.getJSONArray(1).getDouble(0), 1e-9)
        assertEquals(p2.lat, gapCoords.getJSONArray(1).getDouble(1), 1e-9)

        val points = fs.filter { it.getJSONObject("properties").getString("kind") == "point" }
        assertEquals(2, points.size)
        assertTrue(points.all { it.getJSONObject("properties").getString("color") == color })
    }

    @Test
    fun allDayTripsOverlayUsesTripColorAndGrayGap() {
        val trip = TripEvent(
            id = "t1", tripNumber = 1,
            startLat = p0.lat, startLng = p0.lng, endLat = p3.lat, endLng = p3.lng,
            startTime = p0.time!!, endTime = p3.time!!,
            distanceMeters = 15_000.0, avgSpeedKmh = 75.0,
            route = listOf(p0, p1, p2, p3), quality = TimelinePointQuality(),
            status = TimelineStatus.CONFIRMED, confidence = TimelineConfidence.MEDIUM,
            gaps = listOf(gap)
        )
        val fs = features(GeoJsonBuilder.timelineTripsJson(listOf(trip)))
        assertEquals(3, fs.size) // 2 段分类色路线 + 1 段灰色缺口

        val routeParts = fs.filter {
            val props = it.getJSONObject("properties")
            props.getString("kind") == "trip" && props.getInt("trip") == 1
        }
        assertEquals(2, routeParts.size)
        assertTrue(routeParts.all { it.getJSONObject("properties").getString("color") == TripPalette.hexFor(1) })

        val gaps = fs.filter { it.getJSONObject("properties").getString("kind") == "gap" }
        assertEquals(1, gaps.size)
        assertEquals(GeoJsonBuilder.TRIP_GAP_COLOR, gaps[0].getJSONObject("properties").getString("color"))
        assertEquals(1, gaps[0].getJSONObject("properties").getInt("trip"))
    }

    @Test
    fun routeWithoutGapsKeepsSingleLineFeature() {
        val trip = TripEvent(
            id = "t1", tripNumber = 1,
            startLat = p0.lat, startLng = p0.lng, endLat = p1.lat, endLng = p1.lng,
            startTime = p0.time!!, endTime = p1.time!!,
            distanceMeters = 100.0, avgSpeedKmh = 10.0,
            route = listOf(p0, p1), quality = TimelinePointQuality(),
            status = TimelineStatus.CONFIRMED, confidence = TimelineConfidence.MEDIUM
        )
        val fs = features(GeoJsonBuilder.timelineTripsJson(listOf(trip)))
        assertEquals(1, fs.size)
        assertEquals("trip", fs[0].getJSONObject("properties").getString("kind"))
        assertEquals(2, fs[0].getJSONObject("geometry").getJSONArray("coordinates").length())
    }
}
