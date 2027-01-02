package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.TrackPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/**
 * 停留事后合并回归：同地点因 GPS 漂移越过 50 米锚点被拆成多段时合并为一次停留；
 * 真实移动、真实行程或定位缺口分隔的停留不合并。
 */
class TimelineStayMergeSuite {
    private val zone = ZoneOffset.UTC
    private val base = 1_767_225_600_000L // 2026-01-01T00:00:00Z
    private val min = 60_000L
    private val metersPerDegLat = 111_195.0

    private fun p(
        lat: Double,
        lng: Double,
        t: Long,
        velocity: Double? = 0.0,
        accuracy: Double = 8.0
    ) = TrackPoint(
        lat = lat,
        lng = lng,
        time = t,
        accuracy = accuracy,
        velocity = velocity,
        kind = KIND_TRACK
    )

    private fun north(lat: Double, meters: Double): Double = lat + meters / metersPerDegLat

    private fun stationaryNorth(
        lat: Double,
        lng: Double,
        meters: Double,
        startMs: Long,
        durationMin: Int,
        velocity: Double? = 0.0
    ): List<TrackPoint> {
        val out = ArrayList<TrackPoint>()
        val targetLat = north(lat, meters)
        for (m in 0..durationMin) {
            out.add(p(targetLat, lng, startMs + m * min, velocity))
        }
        return out
    }

    @Test
    fun driftingSamePlaceClustersAreMergedIntoOneStay() {
        val lat = 30.0
        val lng = 117.0
        val a = stationaryNorth(lat, lng, 0.0, base, 16)
        val bStart = a.last().time!! + 66_000L
        val b = stationaryNorth(lat, lng, 60.0, bStart, 16)
        val cStart = b.last().time!! + 66_000L
        val c = stationaryNorth(lat, lng, 120.0, cStart, 16)
        val pts = a + b + c

        val r = TimelineAnalyzer.analyze(pts, zone = zone)

        assertEquals("同地点漂移簇应合并为一次停留", 1, r.stays.size)
        assertEquals(0, r.trips.size)
        val stay = r.stays.single()
        assertEquals(1, stay.placeNumber)
        assertEquals(a.first().time, stay.startTime)
        assertEquals(c.last().time, stay.endTime)
        assertEquals(pts.size, stay.points.size)
    }

    @Test
    fun samePlaceStaysSeparatedByLongGapAreNotMerged() {
        val lat = 30.0
        val lng = 117.0
        val a = stationaryNorth(lat, lng, 0.0, base, 20)
        val bStart = a.last().time!! + 20 * min
        val b = stationaryNorth(lat, lng, 40.0, bStart, 20)

        val r = TimelineAnalyzer.analyze(a + b, zone = zone)

        assertEquals("定位缺口两侧不应事后合并", 2, r.stays.size)
        assertEquals(1, r.gaps.size)
        assertTrue(r.trips.isEmpty())
    }

    @Test
    fun samePlaceStaysWithRealExcursionAreNotMerged() {
        val lat = 30.0
        val lng = 117.0
        val a = stationaryNorth(lat, lng, 0.0, base, 20)
        val excursionTime = a.last().time!! + 30_000L
        val excursion = p(north(lat, 150.0), lng, excursionTime, velocity = 0.0)
        val bStart = excursionTime + 60_000L
        val b = stationaryNorth(lat, lng, 80.0, bStart, 20)

        val r = TimelineAnalyzer.analyze(a + excursion + b, zone = zone)

        assertEquals("中间存在超过 100 米真实偏移的停留不应合并", 2, r.stays.size)
        assertEquals(1, r.stays[0].placeNumber)
        assertEquals(1, r.stays[1].placeNumber)
    }

    @Test
    fun samePlaceStaysWithMovingBridgeAreNotMerged() {
        val lat = 30.0
        val lng = 117.0
        val a = stationaryNorth(lat, lng, 0.0, base, 20)
        val t1 = a.last().time!! + 60_000L
        val t2 = t1 + 60_000L
        val bStart = t2 + 60_000L
        val movingBridge = listOf(
            p(north(lat, 35.0), lng, t1, velocity = 1.5),
            p(north(lat, 80.0), lng, t2, velocity = 1.5)
        )
        val b = stationaryNorth(lat, lng, 90.0, bStart, 20)

        val r = TimelineAnalyzer.analyze(a + movingBridge + b, zone = zone)

        assertEquals("中间有明确行走速度证据时不应合并", 2, r.stays.size)
        assertEquals(1, r.stays[0].placeNumber)
        assertEquals(1, r.stays[1].placeNumber)
    }
}
