package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.KIND_GEOFENCE_PAUSE
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.TrackPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.cos

/**
 * 第一阶段 G4：两段最终行程之间的同地缺口推断停留。
 * 全部使用可控合成 GPS 数据，不修改原始点、不改既有行程桥接逻辑。
 */
class TimelineInferredStaySuite {
    private val zone = ZoneOffset.UTC
    private val base = 1_767_225_600_000L // 2026-01-01T00:00:00Z
    private val min = 60_000L
    private val defaultSegment = "gps_tracker:test"

    private fun p(
        lat: Double,
        lng: Double,
        t: Long,
        acc: Double? = 10.0,
        kind: String = KIND_TRACK,
        segment: String? = defaultSegment
    ) = TrackPoint(lat = lat, lng = lng, time = t, accuracy = acc, kind = kind, segment = segment)

    private fun east(lat: Double, lng: Double, meters: Double): Pair<Double, Double> =
        lat to (lng + meters / (111_195.0 * cos(Math.toRadians(lat))))

    /** 一段向地点靠近并结束的短行程；最后一步可设为静止或移动。 */
    private fun leftTrip(
        endLat: Double,
        endLng: Double,
        endMs: Long,
        endStationary: Boolean = true,
        endAccuracy: Double? = 10.0,
        segment: String? = defaultSegment,
        distanceBehind: Double = 300.0
    ): List<TrackPoint> {
        val out = ArrayList<TrackPoint>()
        if (endStationary) {
            val behind = east(endLat, endLng, -distanceBehind)
            out.add(p(behind.first, behind.second, endMs - 120_000L, 10.0, segment = segment))
            out.add(p(endLat, endLng, endMs - 60_000L, 10.0, segment = segment))
            out.add(p(endLat, endLng, endMs, endAccuracy, segment = segment))
        } else {
            val behind = east(endLat, endLng, -distanceBehind)
            val near = east(endLat, endLng, -60.0)
            out.add(p(behind.first, behind.second, endMs - 90_000L, 10.0, segment = segment))
            out.add(p(near.first, near.second, endMs - 30_000L, 10.0, segment = segment))
            out.add(p(endLat, endLng, endMs, endAccuracy, segment = segment))
        }
        return out
    }

    /** 一段从地点出发的短行程；第一步可设为静止或移动。 */
    private fun rightTrip(
        startLat: Double,
        startLng: Double,
        startMs: Long,
        startStationary: Boolean = true,
        startAccuracy: Double? = 10.0,
        segment: String? = defaultSegment,
        distanceAhead: Double = 300.0
    ): List<TrackPoint> {
        val out = ArrayList<TrackPoint>()
        if (startStationary) {
            val far = east(startLat, startLng, distanceAhead)
            out.add(p(startLat, startLng, startMs, startAccuracy, segment = segment))
            out.add(p(startLat, startLng, startMs + 60_000L, 10.0, segment = segment))
            out.add(p(far.first, far.second, startMs + 120_000L, 10.0, segment = segment))
        } else {
            val near = east(startLat, startLng, 60.0)
            val far = east(startLat, startLng, distanceAhead)
            out.add(p(startLat, startLng, startMs, startAccuracy, segment = segment))
            out.add(p(near.first, near.second, startMs + 30_000L, 10.0, segment = segment))
            out.add(p(far.first, far.second, startMs + 90_000L, 10.0, segment = segment))
        }
        return out
    }

    private fun scenario(
        gapMs: Long = 98 * min + 24_000L,
        offsetMeters: Double = 41.0,
        leftEndMs: Long = base + 3 * min,
        leftStationary: Boolean = true,
        rightStationary: Boolean = true,
        leftBoundaryAccuracy: Double? = 10.0,
        rightBoundaryAccuracy: Double? = 10.0,
        leftSegment: String? = defaultSegment,
        rightSegment: String? = defaultSegment,
        includeRightTrip: Boolean = true,
        tripDistance: Double = 300.0
    ): List<TrackPoint> {
        val place = 30.0 to 117.0
        val rightStart = east(place.first, place.second, offsetMeters)
        val left = leftTrip(
            place.first, place.second, leftEndMs,
            endStationary = leftStationary,
            endAccuracy = leftBoundaryAccuracy,
            segment = leftSegment,
            distanceBehind = tripDistance
        )
        val rightStartMs = leftEndMs + gapMs
        val right = if (includeRightTrip) {
            rightTrip(
                rightStart.first, rightStart.second, rightStartMs,
                startStationary = rightStationary,
                startAccuracy = rightBoundaryAccuracy,
                segment = rightSegment,
                distanceAhead = tripDistance
            )
        } else {
            listOf(p(rightStart.first, rightStart.second, rightStartMs, rightBoundaryAccuracy, segment = rightSegment))
        }
        return left + right
    }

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
            out.add(p(lat, lng, startMs + s * 1000L, 10.0, segment = segment))
            s += 60
        }
        return out
    }

    @Test
    fun leftBoundaryStationaryRightMovingInfersStay() {
        val pts = scenario(leftStationary = true, rightStationary = false)
        val r = TimelineAnalyzer.analyze(pts, zone = zone)

        assertEquals(2, r.trips.size)
        val stay = r.stays.single()
        assertTrue(stay.inferred)
        assertEquals(TimelineStatus.INCOMPLETE, stay.status)
        assertEquals(TimelineConfidence.LOW, stay.confidence)
        assertEquals(StayBoundaryRestEvidence.LEFT, stay.boundaryRestEvidence)
        assertEquals(base + 3 * min, stay.startTime)
        assertEquals(base + 3 * min + 98 * min + 24_000L, stay.endTime)
        assertEquals(98 * min + 24_000L, stay.durationMs)
        assertEquals("stay-inferred-${stay.startTime}-${stay.endTime}", stay.id)
        assertEquals(1, stay.placeNumber)
        assertEquals(1, r.stats.stayCount)
        assertEquals(1, r.stats.inferredStayCount)
        assertEquals(0, r.stats.gapCount)
        assertTrue(r.gaps.isEmpty())
    }

    @Test
    fun leftMovingRightBoundaryStationaryInfersStay() {
        val r = TimelineAnalyzer.analyze(
            scenario(leftStationary = false, rightStationary = true),
            zone = zone
        )
        val stay = r.stays.single()
        assertTrue(stay.inferred)
        assertEquals(StayBoundaryRestEvidence.RIGHT, stay.boundaryRestEvidence)
        assertEquals(1, r.stats.inferredStayCount)
    }

    @Test
    fun bothBoundariesStationaryInfersStayWithBothEvidence() {
        val r = TimelineAnalyzer.analyze(
            scenario(leftStationary = true, rightStationary = true),
            zone = zone
        )
        val stay = r.stays.single()
        assertTrue(stay.inferred)
        assertEquals(StayBoundaryRestEvidence.BOTH, stay.boundaryRestEvidence)
    }

    @Test
    fun bothBoundariesMovingDoesNotInferStay() {
        val r = TimelineAnalyzer.analyze(
            scenario(leftStationary = false, rightStationary = false),
            zone = zone
        )
        assertEquals(0, r.stays.size)
        assertEquals(0, r.stats.inferredStayCount)
        assertEquals(1, r.gaps.size)
        assertEquals(2, r.trips.size)
    }

    @Test
    fun singlePointBoundaryDoesNotInferStay() {
        val r = TimelineAnalyzer.analyze(
            scenario(includeRightTrip = false),
            zone = zone
        )
        assertEquals(0, r.stays.size)
        assertEquals(0, r.stats.inferredStayCount)
        assertEquals(1, r.gaps.size)
        assertEquals(1, r.trips.size)
    }

    @Test
    fun unknownBoundaryAccuracyDoesNotInferStay() {
        val r = TimelineAnalyzer.analyze(
            scenario(leftBoundaryAccuracy = null),
            zone = zone
        )
        assertEquals(0, r.stays.size)
        assertEquals(0, r.stats.inferredStayCount)
        assertEquals(2, r.trips.size)
        assertEquals(1, r.gaps.size)
    }

    @Test
    fun boundaryAccuracyOverThresholdDoesNotInferStay() {
        val r = TimelineAnalyzer.analyze(
            scenario(rightBoundaryAccuracy = 60.0),
            zone = zone
        )
        assertEquals(0, r.stays.size)
        assertEquals(0, r.stats.inferredStayCount)
        assertEquals(2, r.trips.size)
        assertEquals(1, r.gaps.size)
    }

    @Test
    fun samePlaceBoundaryNinetyNineMetersInfersStay() {
        val r = TimelineAnalyzer.analyze(scenario(offsetMeters = 99.0), zone = zone)
        assertEquals(1, r.stays.size)
        assertTrue(r.stays.single().inferred)
    }

    @Test
    fun samePlaceBoundaryOneHundredOneMetersDoesNotInferStay() {
        val r = TimelineAnalyzer.analyze(scenario(offsetMeters = 101.0), zone = zone)
        assertEquals(0, r.stays.size)
        assertEquals(1, r.gaps.size)
        assertEquals(2, r.trips.size)
    }

    @Test
    fun fifteenMinuteGapInfersStay() {
        val r = TimelineAnalyzer.analyze(scenario(gapMs = 15 * min), zone = zone)
        assertEquals(1, r.stays.size)
        assertTrue(r.stays.single().inferred)
    }

    @Test
    fun twelveHourGapInfersStayButOneMillisecondOverDoesNot() {
        val atLimit = TimelineAnalyzer.analyze(scenario(gapMs = 12 * 60 * min), zone = zone)
        assertEquals(1, atLimit.stays.size)
        assertTrue(atLimit.stays.single().inferred)

        val overLimit = TimelineAnalyzer.analyze(scenario(gapMs = 12 * 60 * min + 1L), zone = zone)
        assertEquals(0, overLimit.stays.size)
        assertEquals(1, overLimit.gaps.size)
        assertEquals(2, overLimit.trips.size)
    }

    @Test
    fun inferredStayDoesNotChangeTripMetricsOrRoutes() {
        val pts = scenario(leftStationary = true, rightStationary = false, tripDistance = 2300.0)
        val disabled = TimelineAnalyzer.analyze(
            pts,
            TimelineParams.DEFAULT.copy(inferredStayEnabled = false),
            zone
        )
        val active = TimelineAnalyzer.analyze(pts, TimelineParams.DEFAULT, zone)

        assertEquals(0, disabled.stays.size)
        assertEquals(1, disabled.gaps.size)
        assertEquals(2, disabled.trips.size)
        assertEquals(0, disabled.stats.inferredStayCount)

        val stay = active.stays.single()
        assertTrue(stay.inferred)
        assertEquals(2, active.trips.size)
        assertEquals(0, active.gaps.size)
        for (i in 0..1) {
            val before = disabled.trips[i]
            val after = active.trips[i]
            assertEquals(before.id, after.id)
            assertEquals(before.distanceMeters, after.distanceMeters, 0.0)
            assertEquals(before.estimatedGapDistanceMeters, after.estimatedGapDistanceMeters, 0.0)
            assertEquals(before.avgSpeedKmh, after.avgSpeedKmh, 0.0)
            assertEquals(before.route, after.route)
        }
        // 推断停留只引用边界原始点，不修改行程点列表。
        assertSame(active.trips[0].route.last(), stay.points[0])
        assertSame(active.trips[1].route.first(), stay.points[1])
        assertEquals(1, active.stats.inferredStayCount)
        assertEquals(1, active.stats.stayCount)
    }

    @Test
    fun repeatedAnalysisProducesSameInferredEventAndIdentity() {
        val pts = scenario()
        val a = TimelineAnalyzer.analyze(pts, zone = zone)
        val b = TimelineAnalyzer.analyze(pts, zone = zone)
        assertEquals(a.events.map { it.id }, b.events.map { it.id })
        assertEquals(a.stays.single().id, b.stays.single().id)
        assertEquals(a.stays.single().startTime, b.stays.single().startTime)
        assertEquals(a.stays.single().endTime, b.stays.single().endTime)
        assertEquals(a.stays.single().inferred, b.stays.single().inferred)
    }

    @Test
    fun crossMidnightInferredStayUsesStableIdentityOnBothDays() {
        val day1Start = LocalDate.of(2027, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli()
        val day2Start = day1Start + 24 * 60 * min
        val day3Start = day2Start + 24 * 60 * min
        val leftEnd = day1Start + 22 * 60 * min // 22:00
        val rightStart = day2Start + 6 * 60 * min // 次日 06:00，缺口 8 小时
        val pts = scenario(gapMs = rightStart - leftEnd, leftEndMs = leftEnd)

        val d1 = TimelineAnalyzer.analyzeDay(pts, day1Start, day2Start, zone = zone)
        val d2 = TimelineAnalyzer.analyzeDay(pts, day2Start, day3Start, zone = zone)

        assertEquals(12 * 60 * min, TimelineAnalyzer.dayContextBufferMs(TimelineParams.DEFAULT))
        val s1 = d1.stays.single()
        val s2 = d2.stays.single()
        assertTrue(s1.inferred)
        assertTrue(s2.inferred)
        assertEquals(s1.id, s2.id)
        assertEquals("stay-inferred-$leftEnd-$rightStart", s1.id)
        assertEquals(leftEnd, s1.startTime)
        assertEquals(day2Start, s1.endTime)
        assertEquals(2 * 60 * min, s1.durationMs)
        assertEquals(day2Start, s2.startTime)
        assertEquals(rightStart, s2.endTime)
        assertEquals(6 * 60 * min, s2.durationMs)
        assertEquals(1, s1.placeNumber)
        assertEquals(1, s2.placeNumber)
        assertEquals(2, s1.points.size)
        assertEquals(2, s2.points.size)
        assertEquals(1, d1.stats.inferredStayCount)
        assertEquals(1, d2.stats.inferredStayCount)
    }

    @Test
    fun geofencePauseBetweenTripsIsNotSwallowedByInference() {
        val place = 30.0 to 117.0
        val leftEnd = base + 3 * min
        val left = leftTrip(place.first, place.second, leftEnd)
        val pauseStart = leftEnd + 20 * min
        val pauseEnd = leftEnd + 60 * min
        val pauseSegment = "geofence-pause:z1:$pauseStart"
        val pause = listOf(
            p(place.first, place.second, pauseStart, 10.0, KIND_GEOFENCE_PAUSE, pauseSegment),
            p(place.first, place.second, pauseEnd, 10.0, KIND_GEOFENCE_PAUSE, pauseSegment)
        )
        val rightStart = leftEnd + 90 * min
        val rightPlace = east(place.first, place.second, 41.0)
        val right = rightTrip(rightPlace.first, rightPlace.second, rightStart)
        val r = TimelineAnalyzer.analyze(left + pause + right, zone = zone)

        assertEquals(0, r.stats.inferredStayCount)
        assertTrue(r.stays.none { it.inferred })
        assertEquals(1, r.stays.size)
        assertEquals(TimelineStatus.CONFIRMED, r.stays.single().status)
        assertEquals(40 * min, r.stays.single().durationMs)
        assertEquals(2, r.trips.size)
        assertEquals(2, r.gaps.size)
    }

    @Test
    fun differentRecordSegmentsDoNotInferStay() {
        val r = TimelineAnalyzer.analyze(
            scenario(leftSegment = "gps_tracker:a", rightSegment = "gps_tracker:b"),
            zone = zone
        )
        assertEquals(0, r.stays.size)
        assertEquals(0, r.stats.inferredStayCount)
        assertEquals(1, r.gaps.size)
    }

    @Test
    fun emptySegmentDoesNotInferStay() {
        val r = TimelineAnalyzer.analyze(
            scenario(leftSegment = null, rightSegment = null),
            zone = zone
        )
        assertEquals(0, r.stays.size)
        assertEquals(0, r.stats.inferredStayCount)
        assertEquals(1, r.gaps.size)
    }

    @Test
    fun disablingInferenceRestoresLegacyEventsAndStats() {
        val pts = scenario(leftStationary = true, rightStationary = true)
        val legacy = TimelineAnalyzer.analyze(
            pts,
            TimelineParams.DEFAULT.copy(inferredStayEnabled = false),
            zone
        )
        assertEquals(0, legacy.stays.size)
        assertEquals(2, legacy.trips.size)
        assertEquals(1, legacy.gaps.size)
        assertEquals(0, legacy.stats.stayCount)
        assertEquals(0, legacy.stats.inferredStayCount)
        assertEquals(1, legacy.stats.gapCount)
        assertTrue(legacy.events.none { it is StayEvent })
        assertTrue(legacy.events.any { it.id == "gap-${legacy.gaps.single().startTime}-${legacy.gaps.single().endTime}" })
    }

    @Test
    fun disablingInferenceDoesNotChangeExistingTunnelBridging() {
        val a = 30.0 to 117.0
        val entry = east(a.first, a.second, 2_000.0)
        val exit = east(entry.first, entry.second, 10_000.0)
        val dest = east(exit.first, exit.second, 2_000.0)
        val leg1Mid = east(a.first, a.second, 1_000.0)
        val leg2Mid = east(exit.first, exit.second, 1_000.0)
        val leg1End = base + 60_000L
        val leg2Start = leg1End + 20 * min
        val leg2End = leg2Start + 60_000L
        val pts = listOf(
            p(a.first, a.second, base),
            p(leg1Mid.first, leg1Mid.second, base + 30_000L),
            p(entry.first, entry.second, leg1End),
            p(exit.first, exit.second, leg2Start),
            p(leg2Mid.first, leg2Mid.second, leg2Start + 30_000L),
            p(dest.first, dest.second, leg2End)
        )

        val enabled = TimelineAnalyzer.analyze(pts, TimelineParams.DEFAULT, zone)
        val disabled = TimelineAnalyzer.analyze(
            pts,
            TimelineParams.DEFAULT.copy(inferredStayEnabled = false),
            zone
        )

        for (r in listOf(enabled, disabled)) {
            assertEquals(0, r.stays.size)
            assertEquals(1, r.trips.size)
            assertEquals(1, r.trips.single().gaps.size)
            assertEquals(1, r.stats.bridgedGapCount)
            assertEquals(0, r.stats.inferredStayCount)
            assertTrue(r.gaps.isEmpty())
        }
        assertEquals(enabled.trips.single().distanceMeters, disabled.trips.single().distanceMeters, 0.0)
        assertEquals(enabled.trips.single().estimatedGapDistanceMeters, disabled.trips.single().estimatedGapDistanceMeters, 0.0)
        assertEquals(enabled.trips.single().avgSpeedKmh, disabled.trips.single().avgSpeedKmh, 0.0)
        assertEquals(enabled.trips.single().route, disabled.trips.single().route)
    }

    @Test
    fun realWorldPatternResolvesSamePlaceStaysAndTripGap() {
        val place = 30.0 to 117.0
        val stay1 = stationary(place.first, place.second, base, 20)
        val stay2Start = base + 10 * 60 * min + 23 * min
        val stay2 = stationary(place.first, place.second, stay2Start, 60)
        val trip1End = base + 14 * 60 * min + 42 * min
        val trip1 = leftTrip(
            place.first, place.second, trip1End,
            endStationary = true,
            segment = defaultSegment,
            distanceBehind = 2300.0
        )
        val gapMs = 98 * min + 24_000L
        val rightStart = east(place.first, place.second, 41.0)
        val trip2 = rightTrip(
            rightStart.first, rightStart.second, trip1End + gapMs,
            startStationary = true,
            segment = defaultSegment,
            distanceAhead = 2300.0
        )
        val pts = stay1 + stay2 + trip1 + trip2
        val r = TimelineAnalyzer.analyze(pts, zone = zone)

        // G1：00:00 与 10:23 两段同地确认停留跨 10 小时缺口合并为推断停留。
        // G2 不延续处理已被 G1 消费的停留；G4：两段行程之间 98 分钟同地缺口另成推断停留。
        assertEquals(2, r.stays.size)
        assertEquals(2, r.stays.count { it.inferred })
        assertEquals(0, r.stays.count { !it.inferred })
        assertEquals(2, r.trips.size)
        assertEquals(2, r.stats.inferredStayCount)
        assertEquals(2, r.stats.stayCount)
        val g1Stay = r.stays.first { it.startTime == base }
        assertEquals(stay2.last().time, g1Stay.endTime)
        val g4Stay = r.stays.single { it.startTime == trip1End }
        assertEquals(trip1End + gapMs, g4Stay.endTime)
        assertEquals(StayBoundaryRestEvidence.BOTH, g4Stay.boundaryRestEvidence)
    }
}
