package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.KIND_GEOFENCE_PAUSE
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.TrackPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import kotlin.math.cos
import kotlin.math.sin

/**
 * 隧道/弱信号场景时间轴回归：跨缺口行程续接与弱定位低速蠕行不误判停留。
 * 全部为可控合成数据，不依赖真实定位与系统服务。
 */
class TunnelTimelineSuite {
    private val zone = ZoneOffset.UTC
    private val base = 1_767_225_600_000L
    private val min = 60_000L

    private fun p(
        lat: Double,
        lng: Double,
        t: Long,
        acc: Double? = 10.0,
        kind: String = KIND_TRACK,
        velocity: Double? = null
    ) = TrackPoint(lat = lat, lng = lng, time = t, accuracy = acc, velocity = velocity, kind = kind)

    private fun east(lat: Double, lng: Double, meters: Double): Pair<Double, Double> =
        lat to (lng + meters / (111_195.0 * cos(Math.toRadians(lat))))

    private fun stationary(
        lat: Double,
        lng: Double,
        startMs: Long,
        durationMin: Int,
        intervalSec: Int = 60,
        jitterMeters: Double = 0.0,
        accuracy: Double? = 10.0,
        velocity: Double? = null
    ): List<TrackPoint> {
        val out = ArrayList<TrackPoint>()
        val total = durationMin * 60
        var s = 0
        while (s <= total) {
            val angle = s * 1.7
            val dLat = if (jitterMeters == 0.0) 0.0 else jitterMeters * sin(angle) / 111_195.0
            val dLng = if (jitterMeters == 0.0) 0.0 else jitterMeters * cos(angle) / (111_195.0 * cos(Math.toRadians(lat)))
            out.add(p(lat + dLat, lng + dLng, startMs + s * 1000L, accuracy, velocity = velocity))
            s += intervalSec
        }
        return out
    }

    private fun move(
        lat0: Double,
        lng0: Double,
        lat1: Double,
        lng1: Double,
        startMs: Long,
        endMs: Long,
        stepSec: Int = 30,
        accuracy: Double? = 10.0
    ): List<TrackPoint> {
        val out = ArrayList<TrackPoint>()
        val total = endMs - startMs
        val n = maxOf(1, (total / (stepSec * 1000L)).toInt())
        for (i in 0..n) {
            val t = startMs + total * i / n
            val f = i.toDouble() / n
            out.add(p(lat0 + (lat1 - lat0) * f, lng0 + (lng1 - lng0) * f, t, accuracy))
        }
        return out
    }

    /**
     * 家停留 30 分钟 → 行驶 2 km 到隧道口 → 隧道内无定位（隧道长 [tunnelMeters]，缺口 [gapMin] 分钟）
     * → 出隧道后再行驶 2 km → 办公室停留 20 分钟。
     */
    private fun driveThroughTunnel(
        gapMin: Int,
        tunnelMeters: Double = 10_000.0,
        slowBoundaryBeforeGap: Boolean = false
    ): List<TrackPoint> = driveThroughTunnelGapMs(gapMin * min, tunnelMeters, slowBoundaryBeforeGap)

    private fun driveThroughTunnelGapMs(
        gapMs: Long,
        tunnelMeters: Double = 10_000.0,
        slowBoundaryBeforeGap: Boolean = false
    ): List<TrackPoint> {
        val home = stationary(30.0, 117.0, base, 30)
        val a = home.last().let { it.lat to it.lng }
        val entry = east(a.first, a.second, 2_000.0)
        val exit = east(entry.first, entry.second, tunnelMeters)
        val dest = east(exit.first, exit.second, 2_000.0)
        val leg1Start = base + 30 * min + 30_000L
        val leg1End = leg1Start + 90_000L
        val leg1 = move(a.first, a.second, entry.first, entry.second, leg1Start, leg1End, stepSec = 30).toMutableList()
        if (slowBoundaryBeforeGap) {
            // 隧道口堵车：追加两个相距 3 米、间隔 30 秒的蠕行点，使缺口前最后一步不再属于移动状态。
            val creep1 = east(entry.first, entry.second, 1.0)
            val creep2 = east(entry.first, entry.second, 4.0)
            leg1.add(p(creep1.first, creep1.second, leg1End + 30_000L))
            leg1.add(p(creep2.first, creep2.second, leg1End + 60_000L))
        }
        val gapStart = leg1.last().time!!
        val leg2Start = gapStart + gapMs
        val leg2End = leg2Start + 90_000L
        val leg2 = move(exit.first, exit.second, dest.first, dest.second, leg2Start, leg2End, stepSec = 30)
        val office = stationary(dest.first, dest.second, leg2End + 30_000L, 20)
        return home + leg1 + leg2 + office
    }

    // ---------------- 跨缺口续接 ----------------

    @Test
    fun tenKmTunnelWithDelayedReacquireBridgesIntoOneTrip() {
        val pts = driveThroughTunnel(gapMin = 20) // 10 km 隧道 + 延迟重定位，总缺口 20 分钟
        val r = TimelineAnalyzer.analyze(pts, zone = zone)

        assertEquals(2, r.stays.size)
        assertEquals(1, r.trips.size)
        val trip = r.trips.single()
        assertEquals(TimelineStatus.CONFIRMED, trip.status)
        assertEquals(1, trip.gaps.size)
        assertEquals(20 * min, trip.gaps.single().durationMs)
        // 家/办公室停留会各吸收一个同位置边界点：正式里程只含缺口前后约 2.7 km 记录路段；
        // 10 km 隧道缺口弦长只进入估算字段，不混入正式里程。
        assertTrue("正式里程不应包含缺口弦长，实际 ${trip.distanceMeters}", trip.distanceMeters in 2_500.0..2_800.0)
        assertEquals("缺口直线距离应单独估算", 10_000.0, trip.estimatedGapDistanceMeters, 100.0)
        assertTrue("记录路段均速应只按记录时段计算，实际 ${trip.avgSpeedKmh}", trip.avgSpeedKmh in 70.0..90.0)
        assertEquals(1, r.stats.bridgedGapCount)
        assertEquals(0, r.stats.gapCount)
        assertTrue("已续接的缺口不再拆成两段或生成 GapEvent", r.gaps.isEmpty())
        assertTrue(trip.route.zipWithNext().all { (a, b) -> (a.time ?: 0L) <= (b.time ?: 0L) })
    }

    @Test
    fun fortyFiveMinuteGapStillBridgesWithinLimit() {
        val r = TimelineAnalyzer.analyze(driveThroughTunnel(gapMin = 45), zone = zone)
        assertEquals(2, r.stays.size)
        assertEquals(1, r.trips.size)
        val trip = r.trips.single()
        val gap = trip.gaps.single()
        assertEquals(45 * min, gap.durationMs)
        assertEquals(10_000.0, trip.estimatedGapDistanceMeters, 100.0)
        assertTrue("记录路段均速不应被 45 分钟缺口时间稀释，实际 ${trip.avgSpeedKmh}", trip.avgSpeedKmh in 70.0..90.0)
        assertEquals(1, r.stats.bridgedGapCount)
        assertTrue(r.gaps.isEmpty())
    }

    @Test
    fun gapJustUnderSixtyMinutesBridges() {
        val gapMs = 59 * min + 59_000L
        val r = TimelineAnalyzer.analyze(driveThroughTunnelGapMs(gapMs), zone = zone)
        assertEquals(1, r.trips.size)
        assertEquals(gapMs, r.trips.single().gaps.single().durationMs)
        assertEquals(1, r.stats.bridgedGapCount)
        assertTrue(r.gaps.isEmpty())
    }

    @Test
    fun gapExactlySixtyMinutesBridgesInclusiveLimit() {
        val gapMs = 60 * min
        val r = TimelineAnalyzer.analyze(driveThroughTunnelGapMs(gapMs), zone = zone)
        assertEquals(1, r.trips.size)
        assertEquals(gapMs, r.trips.single().gaps.single().durationMs)
        assertEquals(1, r.stats.bridgedGapCount)
        assertTrue(r.gaps.isEmpty())
    }

    @Test
    fun gapOneMillisecondOverSixtyMinutesDoesNotBridge() {
        val gapMs = 60 * min + 1L
        val r = TimelineAnalyzer.analyze(driveThroughTunnelGapMs(gapMs), zone = zone)
        assertEquals(2, r.trips.size)
        assertTrue(r.trips.all { it.gaps.isEmpty() })
        assertTrue(r.trips.all { it.estimatedGapDistanceMeters == 0.0 })
        assertEquals(1, r.gaps.size)
        assertEquals(gapMs, r.gaps.single().durationMs)
        assertEquals(0, r.stats.bridgedGapCount)
    }

    @Test
    fun gapOverSixtyMinutesSplitsIntoTwoTrips() {
        val r = TimelineAnalyzer.analyze(driveThroughTunnel(gapMin = 65), zone = zone)
        assertEquals(2, r.stays.size)
        assertEquals(2, r.trips.size)
        assertTrue(r.trips.all { it.gaps.isEmpty() })
        val gap = r.gaps.single()
        assertEquals(65 * min, gap.durationMs)
        assertEquals(0, r.stats.bridgedGapCount)
        assertEquals(1, r.stats.gapCount)
    }

    @Test
    fun gapWithTooSmallDisplacementDoesNotBridge() {
        val r = TimelineAnalyzer.analyze(driveThroughTunnel(gapMin = 20, tunnelMeters = 100.0), zone = zone)
        assertEquals(2, r.stays.size)
        assertEquals(2, r.trips.size)
        assertTrue(r.trips.all { it.gaps.isEmpty() })
        assertEquals(1, r.gaps.size)
        assertEquals(0, r.stats.bridgedGapCount)
    }

    @Test
    fun gapWithImplausiblyFastDirectSpeedDoesNotBridge() {
        // 15 分钟缺口、直线 360 km（1440 km/h），超过续接上限 1200 km/h，仍按两段行程处理。
        val r = TimelineAnalyzer.analyze(driveThroughTunnel(gapMin = 15, tunnelMeters = 360_000.0), zone = zone)
        assertEquals(2, r.trips.size)
        assertTrue(r.trips.all { it.gaps.isEmpty() })
        assertEquals(1, r.gaps.size)
        assertEquals(0, r.stats.bridgedGapCount)
    }

    @Test
    fun walkingGapAtHikingSpeedBridgesIntoOneTrip() {
        val a = 30.0 to 117.0
        val entry = east(a.first, a.second, 200.0)
        val exit = east(entry.first, entry.second, 1_200.0)
        val dest = east(exit.first, exit.second, 200.0)
        val leg1 = move(a.first, a.second, entry.first, entry.second, base, base + 3 * min, stepSec = 30)
        val leg2Start = leg1.last().time!! + 20 * min
        val leg2 = move(exit.first, exit.second, dest.first, dest.second, leg2Start, leg2Start + 3 * min, stepSec = 30)
        val r = TimelineAnalyzer.analyze(leg1 + leg2, zone = zone)

        assertEquals(1, r.trips.size)
        val trip = r.trips.single()
        assertEquals(1, trip.gaps.size)
        assertEquals(20 * min, trip.gaps.single().durationMs)
        assertEquals(1, r.stats.bridgedGapCount)
        assertTrue(r.gaps.isEmpty())
    }

    @Test
    fun flightCruiseGapAtHighSpeedBridgesIntoOneTrip() {
        // 30 分钟缺口、直线 450 km，约 900 km/h，覆盖民航巡航场景。
        val r = TimelineAnalyzer.analyze(driveThroughTunnel(gapMin = 30, tunnelMeters = 450_000.0), zone = zone)
        assertEquals(1, r.trips.size)
        val trip = r.trips.single()
        assertEquals(1, trip.gaps.size)
        assertEquals(30 * min, trip.gaps.single().durationMs)
        assertEquals(1, r.stats.bridgedGapCount)
        assertTrue(r.gaps.isEmpty())
    }

    @Test
    fun stationaryBoundaryBeforeGapPreventsBridging() {
        val r = TimelineAnalyzer.analyze(driveThroughTunnel(gapMin = 20, slowBoundaryBeforeGap = true), zone = zone)
        assertEquals(2, r.trips.size)
        assertTrue(r.trips.all { it.gaps.isEmpty() })
        assertEquals(1, r.gaps.size)
        assertEquals(0, r.stats.bridgedGapCount)
    }

    @Test
    fun singlePointFragmentAtTunnelMouthIsAttachedToBridgedTrip() {
        val a = 30.0 to 117.0
        val exit = east(a.first, a.second, 10_000.0)
        val dest = east(exit.first, exit.second, 2_000.0)
        val stub = p(a.first, a.second, base)
        val leg2 = move(exit.first, exit.second, dest.first, dest.second, base + 20 * min, base + 20 * min + 90_000L)
        val r = TimelineAnalyzer.analyze(listOf(stub) + leg2, zone = zone)

        assertEquals(1, r.trips.size)
        val trip = r.trips.single()
        assertEquals(base, trip.startTime)
        assertEquals(1, trip.gaps.size)
        assertEquals(1, r.stats.bridgedGapCount)
        assertEquals(0, r.stats.droppedShortMovementCount)
        assertTrue(r.gaps.isEmpty())
    }

    @Test
    fun unbridgeableSinglePointFragmentIsStillDropped() {
        val a = 30.0 to 117.0
        val exit = east(a.first, a.second, 100.0)
        val dest = east(exit.first, exit.second, 2_000.0)
        val stub = p(a.first, a.second, base)
        val leg2 = move(exit.first, exit.second, dest.first, dest.second, base + 20 * min, base + 20 * min + 90_000L)
        val r = TimelineAnalyzer.analyze(listOf(stub) + leg2, zone = zone)

        assertEquals(1, r.trips.size)
        assertTrue(r.trips.single().gaps.isEmpty())
        assertEquals(1, r.gaps.size)
        assertEquals(1, r.stats.droppedShortMovementCount)
    }

    @Test
    fun multipleTunnelGapsChainIntoOneTripWithTwoGapSegments() {
        val home = stationary(30.0, 117.0, base, 20)
        val a = home.last().let { it.lat to it.lng }
        val entry1 = east(a.first, a.second, 2_000.0)
        val exit1 = east(entry1.first, entry1.second, 10_000.0)
        val entry2 = east(exit1.first, exit1.second, 2_000.0)
        val exit2 = east(entry2.first, entry2.second, 10_000.0)
        val dest = east(exit2.first, exit2.second, 2_000.0)

        val leg1Start = base + 20 * min + 30_000L
        val leg1 = move(a.first, a.second, entry1.first, entry1.second, leg1Start, leg1Start + 90_000L)
        val gap1Start = leg1.last().time!!
        val leg2Start = gap1Start + 20 * min
        val leg2 = move(exit1.first, exit1.second, entry2.first, entry2.second, leg2Start, leg2Start + 90_000L)
        val gap2Start = leg2.last().time!!
        val leg3Start = gap2Start + 20 * min
        val leg3 = move(exit2.first, exit2.second, dest.first, dest.second, leg3Start, leg3Start + 90_000L)
        val office = stationary(dest.first, dest.second, leg3Start + 90_000L + 30_000L, 20)

        val r = TimelineAnalyzer.analyze(home + leg1 + leg2 + leg3 + office, zone = zone)
        assertEquals(2, r.stays.size)
        assertEquals(1, r.trips.size)
        val trip = r.trips.single()
        assertEquals(2, trip.gaps.size)
        assertEquals(listOf(20 * min, 20 * min), trip.gaps.map { it.durationMs })
        // 两个 10 km 缺口应分别汇总为 20 km 估算值，正式里程不包含两段缺口弦长。
        assertEquals("两个缺口估算距离应分别累加", 20_000.0, trip.estimatedGapDistanceMeters, 200.0)
        assertTrue("正式里程不应包含两个缺口弦长，实际 ${trip.distanceMeters}", trip.distanceMeters in 4_000.0..5_500.0)
        assertTrue("记录路段均速应只按记录时段计算，实际 ${trip.avgSpeedKmh}", trip.avgSpeedKmh in 70.0..90.0)
        assertEquals(TimelineStatus.CONFIRMED, trip.status)
        assertEquals(2, r.stats.bridgedGapCount)
        assertTrue(r.gaps.isEmpty())
    }

    @Test
    fun stopAndStartNewSessionDoesNotBridge() {
        // 用户明确停止记录后重新开始：前后轨迹属于不同 session/segment，即使缺口速度合理也不续接。
        val pts = driveThroughTunnel(gapMin = 20)
        val gapEndTime = base + 32 * min // 缺口前最后一点（隧道口）
        val before = pts.filter { it.time != null && it.time!! <= gapEndTime }.map { it.copy(segment = "session-a") }
        val after = pts.filter { it.time != null && it.time!! > gapEndTime }.map { it.copy(segment = "session-b") }
        val r = TimelineAnalyzer.analyze(before + after, zone = zone)

        assertEquals(2, r.trips.size)
        assertTrue(r.trips.all { it.gaps.isEmpty() })
        assertEquals(1, r.gaps.size)
        assertEquals(0, r.stats.bridgedGapCount)
        assertEquals(0.0, r.trips.sumOf { it.estimatedGapDistanceMeters }, 0.0)
    }

    @Test
    fun differentGpxSegmentsAreNotBridgedAcrossGap() {
        val a = 30.0 to 117.0
        val exit = east(a.first, a.second, 10_000.0)
        val dest = east(exit.first, exit.second, 2_000.0)
        val stub = p(a.first, a.second, base).copy(segment = "gpx-a")
        val leg2 = move(exit.first, exit.second, dest.first, dest.second, base + 20 * min, base + 20 * min + 90_000L)
            .map { it.copy(segment = "gpx-b") }
        val r = TimelineAnalyzer.analyze(listOf(stub) + leg2, zone = zone)

        assertEquals(1, r.trips.size)
        assertTrue(r.trips.single().gaps.isEmpty())
        assertEquals(1, r.gaps.size)
        assertEquals(1, r.stats.droppedShortMovementCount)
        assertEquals(0, r.stats.bridgedGapCount)
    }

    @Test
    fun customBridgeLimitCanDisableContinuation() {
        val pts = driveThroughTunnel(gapMin = 45)
        val strict = TimelineParams.DEFAULT.copy(maxBridgeGapMs = 30 * min)
        val r = TimelineAnalyzer.analyze(pts, strict, zone)
        assertEquals(2, r.trips.size)
        assertEquals(0, r.stats.bridgedGapCount)
        assertEquals(1, r.gaps.size)
    }

    // ---------------- 弱信号低速簇不误判停留 ----------------

    /** 行驶 3 km 到隧道口 → 20 分钟低速蠕行（精度可指定）→ 继续行驶 3 km。 */
    private fun driveWithSlowCreep(creepAccuracy: Double?, creepVelocity: Double? = null): List<TrackPoint> {
        val a = 30.0 to 117.0
        val entry = east(a.first, a.second, 3_000.0)
        val dest = east(entry.first, entry.second, 3_000.0)
        val leg1 = move(a.first, a.second, entry.first, entry.second, base, base + 3 * min, stepSec = 30)
        val creepStart = base + 4 * min
        val creep = stationary(
            entry.first, entry.second, creepStart, 20,
            intervalSec = 60, jitterMeters = 15.0, accuracy = creepAccuracy, velocity = creepVelocity
        )
        val leg2Start = creep.last().time!! + 60_000L
        val leg2 = move(entry.first, entry.second, dest.first, dest.second, leg2Start, leg2Start + 3 * min, stepSec = 30)
        return leg1 + creep + leg2
    }

    @Test
    fun poorAccuracySlowCreepMidDriveIsNotStay() {
        val r = TimelineAnalyzer.analyze(driveWithSlowCreep(creepAccuracy = 70.0), zone = zone)
        assertEquals("弱定位慢速簇不应生成停留地点", 0, r.stays.size)
        assertEquals(1, r.trips.size)
        assertEquals(1, r.stats.demotedWeakSignalStayCount)
        assertTrue("整段行驶仍应保留为一段行程", r.trips.single().distanceMeters > 5_000.0)
    }

    @Test
    fun poorAccuracyHikingRestSurroundedBySlowWalkingStaysStay() {
        val a = 30.0 to 117.0
        val entry = east(a.first, a.second, 200.0)
        val dest = east(entry.first, entry.second, 200.0)
        val leg1 = move(a.first, a.second, entry.first, entry.second, base, base + 3 * min, stepSec = 30)
        val rest = stationary(entry.first, entry.second, base + 4 * min, 20, jitterMeters = 15.0, accuracy = 70.0)
        val leg2Start = rest.last().time!! + 60_000L
        val leg2 = move(entry.first, entry.second, dest.first, dest.second, leg2Start, leg2Start + 3 * min, stepSec = 30)
        val r = TimelineAnalyzer.analyze(leg1 + rest + leg2, zone = zone)

        assertEquals("缓慢步行包围的山林休息应保留为停留", 1, r.stays.size)
        assertEquals(0, r.stats.demotedWeakSignalStayCount)
    }

    @Test
    fun poorAccuracyStayWithStationaryDopplerEvidenceIsKept() {
        val r = TimelineAnalyzer.analyze(driveWithSlowCreep(creepAccuracy = 70.0, creepVelocity = 0.0), zone = zone)
        assertEquals("Doppler 表明静止时不应降级为行程", 1, r.stays.size)
        assertEquals(0, r.stats.demotedWeakSignalStayCount)
    }

    @Test
    fun highAccuracySlowCreepMidDriveStillCountsAsStay() {
        val r = TimelineAnalyzer.analyze(driveWithSlowCreep(creepAccuracy = 10.0), zone = zone)
        assertEquals(1, r.stays.size)
        assertEquals(2, r.trips.size)
        assertEquals(0, r.stats.demotedWeakSignalStayCount)
    }

    @Test
    fun poorAccuracyStationaryWithoutMovingContextStillCountsAsStay() {
        val r = TimelineAnalyzer.analyze(stationary(30.0, 117.0, base, 20, jitterMeters = 15.0, accuracy = 70.0), zone = zone)
        assertEquals(1, r.stays.size)
        assertEquals(0, r.stats.demotedWeakSignalStayCount)
    }

    @Test
    fun unknownAccuracyStayKeepsLegacyBehavior() {
        val r = TimelineAnalyzer.analyze(stationary(30.0, 117.0, base, 20, jitterMeters = 15.0, accuracy = null), zone = zone)
        assertEquals(1, r.stays.size)
        assertEquals(0, r.stats.demotedWeakSignalStayCount)
    }

    @Test
    fun isolatedPoorAccuracyStayFlankedByLongStopsIsNotDemoted() {
        val home = stationary(30.0, 117.0, base, 30)
        val a = home.last().let { it.lat to it.lng }
        val officePoint = east(a.first, a.second, 2_000.0)
        val drive = move(a.first, a.second, officePoint.first, officePoint.second, base + 31 * min, base + 34 * min)
        // 到达后在室内地下停车场停留 30 分钟，精度差，但之后没有继续移动行程，应保持停留。
        val garage = stationary(officePoint.first, officePoint.second, base + 35 * min, 30, jitterMeters = 10.0, accuracy = 70.0)
        val r = TimelineAnalyzer.analyze(home + drive + garage, zone = zone)
        assertEquals(2, r.stays.size)
        assertTrue(r.stays.any { stay -> stay.points.count { it.accuracy == 70.0 } > 10 })
        assertEquals(0, r.stats.demotedWeakSignalStayCount)
    }

    // ---------------- 围栏暂停兼容 ----------------

    @Test
    fun geofencePauseSyntheticStayRemainsStayAndIsNeverBridged() {
        val segment = "geofence-pause:z1:${base + 60 * min}"
        val synthetic = listOf(
            TrackPoint(lat = 30.0, lng = 117.0, time = base + 60 * min, accuracy = 10.0, kind = KIND_GEOFENCE_PAUSE, segment = segment),
            TrackPoint(lat = 30.0, lng = 117.0, time = base + 150 * min, accuracy = 10.0, kind = KIND_GEOFENCE_PAUSE, segment = segment)
        )
        assertEquals(2, synthetic.size)
        assertTrue(synthetic.all { it.kind == KIND_GEOFENCE_PAUSE })
        val r = TimelineAnalyzer.analyze(synthetic, zone = zone)
        assertEquals(1, r.stays.size)
        assertEquals(90 * min, r.stays.single().durationMs)
        assertEquals(0, r.trips.size)
        assertTrue(r.gaps.isEmpty())
        assertEquals(0, r.stats.bridgedGapCount)
    }
}
