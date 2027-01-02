package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.TrackPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.cos

/**
 * 第二阶段 G1–G3：已有停留与缺口前后的同地停留/行程之间复用同一套 C0 条件。
 */
class TimelineStayGapInferenceSuite {
    private val zone = ZoneOffset.UTC
    private val base = 1_767_225_600_000L // 2026-01-01T00:00:00Z
    private val min = 60_000L
    private val defaultSegment = "gps_tracker:test"

    private fun p(
        lat: Double,
        lng: Double,
        t: Long,
        acc: Double? = 10.0,
        segment: String? = defaultSegment
    ) = TrackPoint(lat = lat, lng = lng, time = t, accuracy = acc, kind = KIND_TRACK, segment = segment)

    private fun east(lat: Double, lng: Double, meters: Double): Pair<Double, Double> =
        lat to (lng + meters / (111_195.0 * cos(Math.toRadians(lat))))

    private fun stationary(
        lat: Double,
        lng: Double,
        startMs: Long,
        durationMin: Int,
        segment: String? = defaultSegment
    ): List<TrackPoint> {
        val out = ArrayList<TrackPoint>()
        var s = 0
        while (s <= durationMin * 60) {
            out.add(p(lat, lng, startMs + s * 1000L, 10.0, segment))
            s += 60
        }
        return out
    }

    private fun leftTrip(
        endLat: Double,
        endLng: Double,
        endMs: Long,
        segment: String? = defaultSegment
    ): List<TrackPoint> {
        val behind = east(endLat, endLng, -300.0)
        return listOf(
            p(behind.first, behind.second, endMs - 120_000L, 10.0, segment),
            p(endLat, endLng, endMs - 60_000L, 10.0, segment),
            p(endLat, endLng, endMs, 10.0, segment)
        )
    }

    private fun rightTrip(
        startLat: Double,
        startLng: Double,
        startMs: Long,
        segment: String? = defaultSegment
    ): List<TrackPoint> {
        val far = east(startLat, startLng, 300.0)
        return listOf(
            p(startLat, startLng, startMs, 10.0, segment),
            p(far.first, far.second, startMs + 60_000L, 10.0, segment),
            p(far.first, far.second, startMs + 120_000L, 10.0, segment)
        )
    }

    private fun stayPair(
        gapMs: Long = 30 * min,
        offsetMeters: Double = 41.0,
        rightAccuracy: Double? = 10.0,
        rightSegment: String? = defaultSegment
    ): Pair<List<TrackPoint>, Long> {
        val place = 30.0 to 117.0
        val left = stationary(place.first, place.second, base, 20)
        val leftEnd = left.last().time!!
        val rightPlace = east(place.first, place.second, offsetMeters)
        val rightStart = leftEnd + gapMs
        val right = stationary(rightPlace.first, rightPlace.second, rightStart, 20, rightSegment).toMutableList()
        if (rightAccuracy != 10.0) {
            right[0] = right[0].copy(accuracy = rightAccuracy)
        }
        return (left + right) to leftEnd
    }

    @Test
    fun g1SamePlaceStaysAreMergedIntoInferredStay() {
        val (pts, leftEnd) = stayPair()
        val disabled = TimelineAnalyzer.analyze(
            pts,
            TimelineParams.DEFAULT.copy(inferredStayEnabled = false),
            zone
        )
        val r = TimelineAnalyzer.analyze(pts, TimelineParams.DEFAULT, zone)

        assertEquals(2, disabled.stays.size)
        assertEquals(1, disabled.gaps.size)
        assertEquals(0, disabled.stats.inferredStayCount)

        val stay = r.stays.single()
        assertTrue(stay.inferred)
        assertEquals(TimelineStatus.INCOMPLETE, stay.status)
        assertEquals(TimelineConfidence.LOW, stay.confidence)
        assertEquals(1, r.stats.inferredStayCount)
        assertEquals(1, r.stats.stayCount)
        assertEquals(0, r.gaps.size)
        assertEquals(base, stay.startTime)
        assertEquals(leftEnd + 30 * min + 20 * min, stay.endTime)
        assertEquals("stay-inferred-${stay.startTime}-${stay.endTime}", stay.id)
        assertEquals(1, stay.placeNumber)
        // 保留两侧全部原始点，不制造缺口内合成点。
        val leftPoints = pts.takeWhile { it.time!! <= leftEnd }
        assertEquals(leftPoints, stay.points.take(leftPoints.size))
        assertEquals(pts.size, stay.points.size)
        assertTrue(stay.points.all { it in pts })
    }

    @Test
    fun g1DifferentPlacesRemainSeparateStaysAndGap() {
        val (pts, _) = stayPair(offsetMeters = 150.0)
        val r = TimelineAnalyzer.analyze(pts, TimelineParams.DEFAULT, zone)
        assertEquals(2, r.stays.size)
        assertTrue(r.stays.none { it.inferred })
        assertEquals(1, r.gaps.size)
        assertEquals(0, r.stats.inferredStayCount)
    }

    @Test
    fun g1GapOverTwelveHoursDoesNotMergeStays() {
        val (pts, _) = stayPair(gapMs = 12 * 60 * min + 1L)
        val r = TimelineAnalyzer.analyze(pts, TimelineParams.DEFAULT, zone)
        assertEquals(2, r.stays.size)
        assertTrue(r.stays.none { it.inferred })
        assertEquals(1, r.gaps.size)
    }

    @Test
    fun g1UnknownOrPoorBoundaryAccuracyDoesNotMergeStays() {
        val (unknownPts, _) = stayPair(rightAccuracy = null)
        val unknown = TimelineAnalyzer.analyze(unknownPts, TimelineParams.DEFAULT, zone)
        assertEquals(2, unknown.stays.size)
        assertEquals(0, unknown.stats.inferredStayCount)

        val (poorPts, _) = stayPair(rightAccuracy = 60.0)
        val poor = TimelineAnalyzer.analyze(poorPts, TimelineParams.DEFAULT, zone)
        assertEquals(2, poor.stays.size)
        assertEquals(0, poor.stats.inferredStayCount)
    }

    @Test
    fun g1DifferentSegmentsDoNotMergeStays() {
        val (pts, _) = stayPair(rightSegment = "gps_tracker:other")
        val r = TimelineAnalyzer.analyze(pts, TimelineParams.DEFAULT, zone)
        assertEquals(2, r.stays.size)
        assertTrue(r.stays.none { it.inferred })
        assertEquals(1, r.gaps.size)
    }

    @Test
    fun g2StayToTripSamePlaceExtendsStayTailWithoutChangingTrip() {
        val place = 30.0 to 117.0
        val leftStay = stationary(place.first, place.second, base, 20)
        val leftEnd = leftStay.last().time!!
        val rightPlace = east(place.first, place.second, 41.0)
        val rightStart = leftEnd + 30 * min
        val trip = rightTrip(rightPlace.first, rightPlace.second, rightStart)
        val pts = leftStay + trip

        val disabled = TimelineAnalyzer.analyze(
            pts,
            TimelineParams.DEFAULT.copy(inferredStayEnabled = false),
            zone
        )
        val r = TimelineAnalyzer.analyze(pts, TimelineParams.DEFAULT, zone)

        assertEquals(1, disabled.stays.size)
        assertEquals(1, disabled.trips.size)
        assertEquals(1, disabled.gaps.size)

        val stay = r.stays.single()
        val activeTrip = r.trips.single()
        assertTrue(stay.inferred)
        assertEquals(TimelineStatus.INCOMPLETE, stay.status)
        assertEquals(TimelineConfidence.LOW, stay.confidence)
        assertEquals(base, stay.startTime)
        assertEquals(rightStart, stay.endTime)
        assertEquals("stay-inferred-${stay.startTime}-${stay.endTime}", stay.id)
        assertEquals(leftStay.size + 1, stay.points.size)
        assertEquals(leftStay, stay.points.dropLast(1))
        assertSame(activeTrip.route.first(), stay.points.last())
        assertEquals(1, stay.placeNumber)
        assertEquals(0, r.gaps.size)
        assertEquals(1, r.stats.inferredStayCount)
        assertEquals(1, r.stats.stayCount)

        // 行程 route、里程、均速不变。
        assertEquals(disabled.trips.single().route, activeTrip.route)
        assertEquals(disabled.trips.single().distanceMeters, activeTrip.distanceMeters, 0.0)
        assertEquals(disabled.trips.single().estimatedGapDistanceMeters, activeTrip.estimatedGapDistanceMeters, 0.0)
        assertEquals(disabled.trips.single().avgSpeedKmh, activeTrip.avgSpeedKmh, 0.0)
    }

    @Test
    fun g2DifferentPlaceDoesNotExtendStayTail() {
        val place = 30.0 to 117.0
        val leftStay = stationary(place.first, place.second, base, 20)
        val leftEnd = leftStay.last().time!!
        val far = east(place.first, place.second, 150.0)
        val trip = rightTrip(far.first, far.second, leftEnd + 30 * min)
        val r = TimelineAnalyzer.analyze(leftStay + trip, TimelineParams.DEFAULT, zone)

        assertEquals(1, r.stays.size)
        assertFalse(r.stays.single().inferred)
        assertEquals(1, r.trips.size)
        assertEquals(1, r.gaps.size)
        assertEquals(0, r.stats.inferredStayCount)
    }

    @Test
    fun g2DifferentSegmentsDoNotExtendStayTail() {
        val place = 30.0 to 117.0
        val leftStay = stationary(place.first, place.second, base, 20)
        val leftEnd = leftStay.last().time!!
        val near = east(place.first, place.second, 41.0)
        val trip = rightTrip(near.first, near.second, leftEnd + 30 * min, segment = "gps_tracker:other")
        val r = TimelineAnalyzer.analyze(leftStay + trip, TimelineParams.DEFAULT, zone)

        assertEquals(1, r.stays.size)
        assertFalse(r.stays.single().inferred)
        assertEquals(1, r.gaps.size)
    }

    @Test
    fun g3TripToStaySamePlaceExtendsStayHeadWithoutChangingTrip() {
        val place = 30.0 to 117.0
        val leftEnd = base + 3 * min
        val trip = leftTrip(place.first, place.second, leftEnd)
        val stayPlace = east(place.first, place.second, 41.0)
        val stayStart = leftEnd + 30 * min
        val rightStay = stationary(stayPlace.first, stayPlace.second, stayStart, 20)
        val pts = trip + rightStay

        val disabled = TimelineAnalyzer.analyze(
            pts,
            TimelineParams.DEFAULT.copy(inferredStayEnabled = false),
            zone
        )
        val r = TimelineAnalyzer.analyze(pts, TimelineParams.DEFAULT, zone)

        assertEquals(1, disabled.trips.size)
        assertEquals(1, disabled.stays.size)
        assertEquals(1, disabled.gaps.size)

        val stay = r.stays.single()
        val activeTrip = r.trips.single()
        assertTrue(stay.inferred)
        assertEquals(TimelineStatus.INCOMPLETE, stay.status)
        assertEquals(TimelineConfidence.LOW, stay.confidence)
        assertEquals(leftEnd, stay.startTime)
        assertEquals(rightStay.last().time, stay.endTime)
        assertEquals("stay-inferred-${stay.startTime}-${stay.endTime}", stay.id)
        assertEquals(rightStay.size + 1, stay.points.size)
        assertSame(activeTrip.route.last(), stay.points.first())
        assertEquals(rightStay, stay.points.drop(1))
        assertEquals(1, stay.placeNumber)
        assertEquals(0, r.gaps.size)
        assertEquals(1, r.stats.inferredStayCount)
        assertEquals(1, r.stats.stayCount)

        assertEquals(disabled.trips.single().route, activeTrip.route)
        assertEquals(disabled.trips.single().distanceMeters, activeTrip.distanceMeters, 0.0)
        assertEquals(disabled.trips.single().avgSpeedKmh, activeTrip.avgSpeedKmh, 0.0)
    }

    @Test
    fun g3DifferentPlaceDoesNotExtendStayHead() {
        val place = 30.0 to 117.0
        val leftEnd = base + 3 * min
        val trip = leftTrip(place.first, place.second, leftEnd)
        val far = east(place.first, place.second, 150.0)
        val rightStay = stationary(far.first, far.second, leftEnd + 30 * min, 20)
        val r = TimelineAnalyzer.analyze(trip + rightStay, TimelineParams.DEFAULT, zone)

        assertEquals(1, r.stays.size)
        assertFalse(r.stays.single().inferred)
        assertEquals(1, r.trips.size)
        assertEquals(1, r.gaps.size)
        assertEquals(0, r.stats.inferredStayCount)
    }

    @Test
    fun g14SharedMiddleStayDoesNotChainAcrossSecondGap() {
        val place = 30.0 to 117.0
        val s1 = stationary(place.first, place.second, base, 20)
        val s1End = s1.last().time!!
        val s2Start = s1End + 30 * min
        val s2 = stationary(place.first, place.second, s2Start, 20)
        val s2End = s2.last().time!!
        val s3Start = s2End + 30 * min
        val s3 = stationary(place.first, place.second, s3Start, 20)
        val pts = s1 + s2 + s3

        val r = TimelineAnalyzer.analyze(pts, TimelineParams.DEFAULT, zone)
        assertEquals(2, r.stays.size)
        assertEquals(1, r.stays.count { it.inferred })
        assertEquals(1, r.stays.count { !it.inferred })
        assertTrue(r.stays.any { it.inferred && it.startTime == base && it.endTime == s2End })
        assertTrue(r.stays.any { !it.inferred && it.startTime == s3Start })
        assertEquals(1, r.gaps.size)
        assertEquals(s2End, r.gaps.single().startTime)
        assertEquals(s3Start, r.gaps.single().endTime)

        val again = TimelineAnalyzer.analyze(pts, TimelineParams.DEFAULT, zone)
        assertEquals(r.events.map { it.id }, again.events.map { it.id })
        assertEquals(r.stays.map { it.id }, again.stays.map { it.id })
    }

    @Test
    fun g1MergedStayAcrossMidnightKeepsStableIdentityOnBothDays() {
        val day1Start = LocalDate.of(2027, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli()
        val day2Start = day1Start + 24 * 60 * min
        val day3Start = day2Start + 24 * 60 * min
        val stay1Start = day1Start + 22 * 60 * min // 22:00-22:20
        val s1 = stationary(30.0, 117.0, stay1Start, 20)
        val s1End = s1.last().time!!
        val s2Start = s1End + 2 * 60 * min // 次日 00:20 开始，跨午夜缺口 2 小时
        val s2 = stationary(30.0, 117.0, s2Start, 20)
        val pts = s1 + s2

        val d1 = TimelineAnalyzer.analyzeDay(pts, day1Start, day2Start, zone = zone)
        val d2 = TimelineAnalyzer.analyzeDay(pts, day2Start, day3Start, zone = zone)
        val a = d1.stays.single()
        val b = d2.stays.single()
        assertTrue(a.inferred)
        assertTrue(b.inferred)
        assertEquals(a.id, b.id)
        assertEquals("stay-inferred-${s1.first().time}-${s2.last().time}", a.id)
        assertEquals(s1.first().time, a.startTime)
        assertEquals(day2Start, a.endTime)
        assertEquals(day2Start, b.startTime)
        assertEquals(s2.last().time, b.endTime)
        assertEquals(1, a.placeNumber)
        assertEquals(1, b.placeNumber)
        assertEquals(1, d1.stats.inferredStayCount)
        assertEquals(1, d2.stats.inferredStayCount)
    }

    @Test
    fun disablingInferenceRestoresG1ToG3LegacyBehavior() {
        val place = 30.0 to 117.0
        val left = stationary(place.first, place.second, base, 20)
        val leftEnd = left.last().time!!
        val rightStart = leftEnd + 30 * min
        val right = stationary(place.first, place.second, rightStart, 20)
        val pts = left + right
        val r = TimelineAnalyzer.analyze(
            pts,
            TimelineParams.DEFAULT.copy(inferredStayEnabled = false),
            zone
        )
        assertEquals(2, r.stays.size)
        assertTrue(r.stays.none { it.inferred })
        assertEquals(1, r.gaps.size)
        assertEquals(0, r.stats.inferredStayCount)
        assertEquals(2, r.stats.stayCount)
        assertEquals(1, r.stats.gapCount)
    }
}
