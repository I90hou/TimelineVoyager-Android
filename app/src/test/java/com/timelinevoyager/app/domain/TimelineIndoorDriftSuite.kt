package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.KIND_GEOFENCE_PAUSE
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.TrackPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import kotlin.math.cos

/** 室内弱信号单点往返漂移剔除：最小范围验证，不改变真实移动行程。 */
class TimelineIndoorDriftSuite {
    private val base = 1_767_225_600_000L // 2026-01-01T00:00:00Z
    private val min = 60_000L
    private val seg = "gps_tracker:test"
    private val lat0 = 29.3286
    private val lng0 = 107.7577

    private fun point(
        eastMeters: Double,
        northMeters: Double,
        t: Long,
        velocity: Double? = 0.0,
        accuracy: Double? = 15.0,
        kind: String = KIND_TRACK,
        segment: String? = seg
    ): TrackPoint {
        val lat = lat0 + northMeters / 111_195.0
        val lng = lng0 + eastMeters / (111_195.0 * cos(Math.toRadians(lat0)))
        return TrackPoint(lat = lat, lng = lng, time = t, accuracy = accuracy, velocity = velocity, kind = kind, segment = segment)
    }

    @Test
    fun indoorSinglePointDriftIsRemovedAndStayRestored() {
        val pts = listOf(
            point(0.0, 0.0, base),
            point(3.0, 2.0, base + 2 * min),
            point(0.0, 0.0, base + 4 * min),
            point(106.0, 0.0, base + 6 * min), // 单点跳出 106m
            point(2.0, 0.0, base + 8 * min),
            point(0.0, 1.0, base + 10 * min),
            point(1.0, 0.0, base + 12 * min),
            point(0.0, 72.0, base + 14 * min), // 单点跳出 72m
            point(3.0, 1.0, base + 16 * min),
            point(0.0, 0.0, base + 18 * min)
        )
        val result = TimelineAnalyzer.analyze(pts, TimelineParams.DEFAULT, ZoneOffset.UTC)
        assertEquals(2, result.stats.outlierCount)
        assertTrue("室内漂移不应生成行程", result.trips.isEmpty())
        assertEquals(1, result.stays.size)
        assertEquals(18 * min, result.stays.single().endTime - result.stays.single().startTime)
    }

    @Test
    fun slowContinuousWalkingIsNotRemovedEvenWithLowVelocity() {
        val pts = (0..10).map { i -> point(i * 30.0, 0.0, base + i * min, velocity = 0.5) }
        val result = TimelineAnalyzer.analyze(pts, TimelineParams.DEFAULT, ZoneOffset.UTC)
        assertEquals(0, result.stats.outlierCount)
        assertEquals(1, result.trips.size)
        assertEquals(300.0, result.trips.single().distanceMeters, 1.0)
    }

    @Test
    fun movingSharpTurnWithVelocityEvidenceIsNotRemoved() {
        val pts = listOf(
            point(0.0, 0.0, base, velocity = 1.4),
            point(80.0, 0.0, base + min, velocity = 1.4),
            point(10.0, 0.0, base + 2 * min, velocity = 1.4),
            point(160.0, 0.0, base + 3 * min, velocity = 1.4),
            point(240.0, 0.0, base + 4 * min, velocity = 1.4),
            point(320.0, 0.0, base + 5 * min, velocity = 1.4)
        )
        val result = TimelineAnalyzer.analyze(pts, TimelineParams.DEFAULT, ZoneOffset.UTC)
        assertEquals(0, result.stats.outlierCount)
        assertEquals(1, result.trips.size)
    }

    @Test
    fun unknownVelocityIsKeptConservatively() {
        val pts = listOf(
            point(0.0, 0.0, base, velocity = null),
            point(3.0, 2.0, base + 2 * min, velocity = null),
            point(0.0, 0.0, base + 4 * min, velocity = null),
            point(106.0, 0.0, base + 6 * min, velocity = null),
            point(2.0, 0.0, base + 8 * min, velocity = null),
            point(0.0, 1.0, base + 10 * min, velocity = null),
            point(1.0, 0.0, base + 12 * min, velocity = null),
            point(0.0, 0.0, base + 14 * min, velocity = null)
        )
        val result = TimelineAnalyzer.analyze(pts, TimelineParams.DEFAULT, ZoneOffset.UTC)
        assertEquals(0, result.stats.outlierCount)
        assertEquals(1, result.trips.size)
    }

    @Test
    fun pausePointOrGapCrossingIsNotRemoved() {
        val pause = listOf(
            point(0.0, 0.0, base),
            point(0.0, 0.0, base + min),
            point(110.0, 0.0, base + 2 * min, kind = KIND_GEOFENCE_PAUSE),
            point(0.0, 0.0, base + 3 * min),
            point(0.0, 0.0, base + 4 * min)
        )
        val pauseResult = TimelineAnalyzer.analyze(pause, TimelineParams.DEFAULT, ZoneOffset.UTC)
        assertEquals(0, pauseResult.stats.outlierCount)

        val crossGap = listOf(
            point(0.0, 0.0, base),
            point(0.0, 0.0, base + min),
            point(110.0, 0.0, base + 30 * min),
            point(0.0, 0.0, base + 31 * min),
            point(0.0, 0.0, base + 32 * min)
        )
        val gapResult = TimelineAnalyzer.analyze(crossGap, TimelineParams.DEFAULT, ZoneOffset.UTC)
        assertEquals(0, gapResult.stats.outlierCount)
    }
}
