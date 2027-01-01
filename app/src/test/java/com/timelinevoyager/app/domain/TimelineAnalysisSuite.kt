package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.KIND_PHOTO
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.KIND_WAYPOINT
import com.timelinevoyager.app.data.TrackPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import kotlin.math.cos
import kotlin.math.sin

/**
 * 时间轴分析层自动化测试：全部使用可控合成 GPS 数据，验证已知正确结果。
 * 覆盖停留识别、行程切分、时间轴排序与参数/幂等性。
 */
class TimelineAnalysisSuite {
    private val zone = ZoneOffset.UTC
    private val base = 1_767_225_600_000L // 2026-01-01T00:00:00Z
    private val min = 60_000L

    private fun p(
        lat: Double,
        lng: Double,
        t: Long,
        acc: Double? = 10.0,
        kind: String = KIND_TRACK
    ) = TrackPoint(lat = lat, lng = lng, time = t, accuracy = acc, kind = kind)

    /** 在固定点生成静止点列（可带轻微确定性 GPS 抖动）。 */
    private fun stationary(
        lat: Double,
        lng: Double,
        startMs: Long,
        durationMin: Int,
        intervalSec: Int = 60,
        jitterMeters: Double = 0.0,
        accuracy: Double? = 10.0
    ): List<TrackPoint> {
        val out = ArrayList<TrackPoint>()
        val total = durationMin * 60
        var s = 0
        while (s <= total) {
            val angle = s * 1.7
            val dLat = if (jitterMeters == 0.0) 0.0 else jitterMeters * sin(angle) / 111_195.0
            val dLng = if (jitterMeters == 0.0) 0.0 else jitterMeters * cos(angle) / (111_195.0 * cos(Math.toRadians(lat)))
            out.add(p(lat + dLat, lng + dLng, startMs + s * 1000L, accuracy))
            s += intervalSec
        }
        return out
    }

    /** 从 A 到 B 的直线移动点列（含首尾，时间跨度 [startMs, endMs]）。 */
    private fun move(
        lat0: Double,
        lng0: Double,
        lat1: Double,
        lng1: Double,
        startMs: Long,
        endMs: Long,
        stepSec: Int = 30,
        accuracy: Double? = 10.0,
        skip: ((Long) -> Boolean)? = null
    ): List<TrackPoint> {
        val out = ArrayList<TrackPoint>()
        val total = endMs - startMs
        val n = kotlin.math.max(1, (total / (stepSec * 1000L)).toInt())
        for (i in 0..n) {
            val t = startMs + total * i / n
            if (skip != null && skip(t)) continue
            val f = i.toDouble() / n
            out.add(p(lat0 + (lat1 - lat0) * f, lng0 + (lng1 - lng0) * f, t, accuracy))
        }
        return out
    }

    private fun east(lat: Double, lng: Double, meters: Double): Pair<Double, Double> =
        lat to (lng + meters / (111_195.0 * cos(Math.toRadians(lat))))

    // ---------------- 停留识别 ----------------

    @Test
    fun homeStationaryEightHoursIsOneLongStay() {
        val pts = stationary(30.0, 117.0, base, 480)
        val r = TimelineAnalyzer.analyze(pts, zone = zone)
        assertEquals(1, r.stays.size)
        assertEquals(0, r.trips.size)
        val stay = r.stays.single()
        assertEquals(480 * min, stay.durationMs)
        assertEquals(30.0, stay.lat, 1e-6)
        assertEquals(117.0, stay.lng, 1e-6)
        assertEquals(TimelineStatus.CONFIRMED, stay.status)
        assertEquals(481, stay.points.size)
    }

    @Test
    fun restaurantStayOneHour() {
        val r = TimelineAnalyzer.analyze(stationary(31.0, 118.0, base, 60), zone = zone)
        assertEquals(1, r.stays.size)
        assertEquals(60 * min, r.stays.single().durationMs)
    }

    @Test
    fun trafficLightStopOneMinuteIsNotStayAndDoesNotSplitTrip() {
        val home = stationary(30.0, 117.0, base, 30)
        val a = home.last().let { it.lat to it.lng }
        val stopPt = east(a.first, a.second, 2000.0)
        val destPt = east(a.first, a.second, 6000.0)
        val leg1 = move(a.first, a.second, stopPt.first, stopPt.second, base + 31 * min, base + 40 * min)
        val light = stationary(stopPt.first, stopPt.second, base + 40 * min + 30_000, 1, intervalSec = 15)
        val leg2 = move(stopPt.first, stopPt.second, destPt.first, destPt.second, base + 42 * min, base + 52 * min)
        val office = stationary(destPt.first, destPt.second, base + 52 * min + 30_000, 30)
        val r = TimelineAnalyzer.analyze(home + leg1 + light + leg2 + office, zone = zone)
        assertEquals(2, r.stays.size)
        assertEquals(1, r.trips.size)
        assertEquals(TimelineStatus.CONFIRMED, r.trips.single().status)
        assertTrue(r.trips.single().distanceMeters > 5500)
    }

    @Test
    fun slowTrafficJamIsNotStay() {
        val home = stationary(30.0, 117.0, base, 30)
        val start = home.last().let { it.lat to it.lng }
        val end = east(start.first, start.second, 120.0)
        // 20 分钟只前进 120 米（0.36 km/h），持续单向蠕行
        val jam = move(start.first, start.second, end.first, end.second, base + 31 * min, base + 51 * min, stepSec = 30)
        val r = TimelineAnalyzer.analyze(home + jam, zone = zone)
        assertEquals(1, r.stays.size) // 只有家这个停留；堵车段不是停留
        assertEquals(1, r.stays.single().placeNumber)
        assertTrue(r.stays.single().durationMs in 30 * min..42 * min)
    }

    @Test
    fun parkWalkThirtyMinutesIsTripNotStay() {
        val pts = ArrayList<TrackPoint>()
        // 在 300 米见方的公园环形散步 30 分钟（约 4 km/h）
        val centerLat = 30.0
        val centerLng = 117.0
        for (i in 0..60) {
            val ang = i * 0.18
            val lat = centerLat + 180.0 * sin(ang) / 111_195.0
            val lng = centerLng + 180.0 * cos(ang) / (111_195.0 * cos(Math.toRadians(centerLat)))
            pts.add(p(lat, lng, base + i * 30_000L))
        }
        val r = TimelineAnalyzer.analyze(pts, zone = zone)
        assertEquals(0, r.stays.size)
        assertEquals(1, r.trips.size)
        assertEquals(TimelineStatus.UNCERTAIN, r.trips.single().status)
    }

    @Test
    fun slowMallWalkIsNotStay() {
        // 商场内缓慢走动：25 分钟绕行，平均速度约 3 km/h，空间反复重叠但不应判停留
        val pts = ArrayList<TrackPoint>()
        val centerLat = 30.0
        val centerLng = 117.0
        val loopMinutes = 25
        for (i in 0..100) {
            val ang = i * 0.25
            val lat = centerLat + 40.0 * sin(ang) / 111_195.0
            val lng = centerLng + 40.0 * cos(ang) / (111_195.0 * cos(Math.toRadians(centerLat)))
            pts.add(p(lat, lng, base + i * loopMinutes * 60_000L / 100))
        }
        val r = TimelineAnalyzer.analyze(pts, zone = zone)
        assertEquals(0, r.stays.size)
    }

    @Test
    fun gpsDriftWhileStationaryStillDetectedAsStay() {
        val pts = stationary(30.0, 117.0, base, 120, jitterMeters = 15.0)
        val r = TimelineAnalyzer.analyze(pts, zone = zone)
        assertEquals(1, r.stays.size)
        assertEquals(120 * min, r.stays.single().durationMs)
    }

    @Test
    fun poorAccuracyPointsAreExcludedFromAnalysis() {
        val good = stationary(30.0, 117.0, base, 60, accuracy = 15.0)
        val bad = stationary(30.0, 117.0, base + 20 * min, 20, accuracy = 180.0)
        val r = TimelineAnalyzer.analyze(good + bad, zone = zone)
        assertEquals(1, r.stays.size)
        assertTrue(r.stats.excludedAccuracyCount > 0)
        assertEquals(0, r.stays.single().quality.goodAccuracyPoints.let { it } - good.size)
    }

    @Test
    fun allPoorAccuracyPointsYieldNoFabricatedEvents() {
        val bad = stationary(30.0, 117.0, base, 60, accuracy = 250.0)
        val r = TimelineAnalyzer.analyze(bad, zone = zone)
        assertTrue(r.events.isEmpty())
        assertEquals(bad.size, r.stats.excludedAccuracyCount)
    }

    @Test
    fun suddenSinglePointJumpIsRejectedAndStaySurvives() {
        val pts = stationary(30.0, 117.0, base, 60).toMutableList()
        pts.add(30, p(31.0, 118.0, base + 30 * min + 30_000)) // 单点瞬移约 140km
        val r = TimelineAnalyzer.analyze(pts, zone = zone)
        assertEquals(1, r.stays.size)
        assertEquals(0, r.trips.size)
        assertEquals(1, r.stats.outlierCount)
    }

    @Test
    fun thirtyMinuteLocationGapIsUncertainNotStay() {
        val home = stationary(30.0, 117.0, base, 60)
        val office = stationary(31.0, 118.0, base + 90 * min, 60)
        val r = TimelineAnalyzer.analyze(home + office, zone = zone)
        assertEquals(2, r.stays.size)
        assertEquals(0, r.trips.size)
        assertEquals(1, r.gaps.size)
        val gap = r.gaps.single()
        assertEquals(base + 60 * min, gap.startTime)
        assertEquals(base + 90 * min, gap.endTime)
        assertEquals(TimelineStatus.UNCERTAIN, gap.status)
        assertTrue(r.stays.none { it.startTime < gap.endTime && it.endTime > gap.startTime })
    }

    @Test
    fun stayCrossingMidnightStaysOneEvent() {
        val start = 1_767_250_800_000L // 2026-01-01T23:00:00Z
        val pts = stationary(30.0, 117.0, start, 120)
        val r = TimelineAnalyzer.analyze(pts, zone = zone)
        assertEquals(1, r.stays.size)
        assertEquals(120 * min, r.stays.single().durationMs)
    }

    @Test
    fun adjacentDifferentStaysKeepSeparatePlaceNumbers() {
        val home = stationary(30.0, 117.0, base, 60)
        val start = home.last().let { it.lat to it.lng }
        val shop = east(start.first, start.second, 500.0)
        val walk = move(start.first, start.second, shop.first, shop.second, base + 61 * min, base + 71 * min)
        val stay2 = stationary(shop.first, shop.second, base + 72 * min, 60)
        val r = TimelineAnalyzer.analyze(home + walk + stay2, zone = zone)
        assertEquals(2, r.stays.size)
        assertNotEqualsNumber(r.stays[0].placeNumber, r.stays[1].placeNumber)
        assertEquals(1, r.trips.size)
    }

    @Test
    fun identicalPlaceWithinHundredMetersReusesPlaceNumber() {
        val home1 = stationary(30.0, 117.0, base, 30)
        val start = home1.last().let { it.lat to it.lng }
        val other = east(start.first, start.second, 300.0)
        val walk = move(start.first, start.second, other.first, other.second, base + 31 * min, base + 36 * min)
        val stay2 = stationary(other.first, other.second, base + 37 * min, 30)
        val back = move(other.first, other.second, start.first, start.second, base + 68 * min, base + 73 * min)
        // 回到原点 100m 内，地点编号应复用 1
        val home2 = stationary(start.first + 20.0 / 111_195.0, start.second, base + 74 * min, 30)
        val r = TimelineAnalyzer.analyze(home1 + walk + stay2 + back + home2, zone = zone)
        assertEquals(3, r.stays.size)
        assertEquals(1, r.stays[0].placeNumber)
        assertEquals(2, r.stays[1].placeNumber)
        assertEquals(1, r.stays[2].placeNumber)
    }

    @Test
    fun exactlyFifteenMinutesIsStay() {
        val pts = stationary(30.0, 117.0, base, 15)
        val r = TimelineAnalyzer.analyze(pts, zone = zone)
        assertEquals(1, r.stays.size)
        assertEquals(15 * min, r.stays.single().durationMs)
    }

    @Test
    fun fourteenMinutesFiftyNineSecondsIsNotStay() {
        val pts = listOf(
            p(30.0, 117.0, base),
            p(30.0, 117.0, base + 14 * min + 59_000L)
        )
        val r = TimelineAnalyzer.analyze(pts, zone = zone)
        assertEquals(0, r.stays.size)
    }

    @Test
    fun lowFrequencyIrregularSamplingStillDetected() {
        val times = listOf(0, 8, 17, 25, 36, 44, 53, 61, 72, 80, 90)
        val pts = times.map { m -> p(30.0, 117.0, base + m * min) }
        val r = TimelineAnalyzer.analyze(pts, zone = zone)
        assertEquals(1, r.stays.size)
        assertEquals(90 * min, r.stays.single().durationMs)
    }

    // ---------------- 行程切分 ----------------

    @Test
    fun normalCommuteHomeToOffice() {
        val home = stationary(30.0, 117.0, base, 60)
        val a = home.last().let { it.lat to it.lng }
        val b = east(a.first, a.second, 15_000.0)
        val commute = move(a.first, a.second, b.first, b.second, base + 60 * min + 30_000, base + 90 * min, stepSec = 30)
        val office = stationary(b.first, b.second, base + 90 * min + 30_000, 60)
        val r = TimelineAnalyzer.analyze(home + commute + office, zone = zone)
        assertEquals(2, r.stays.size)
        val trip = r.trips.single()
        assertEquals(TimelineStatus.CONFIRMED, trip.status)
        assertEquals(15_000.0, trip.distanceMeters, 800.0)
        assertTrue(trip.avgSpeedKmh in 25.0..35.0)
        assertEquals(a.first, trip.startLat, 1e-3)
        assertTrue(trip.route.size > 30)
    }

    @Test
    fun shortTripBetweenStops() {
        val home = stationary(30.0, 117.0, base, 30)
        val a = home.last().let { it.lat to it.lng }
        val b = east(a.first, a.second, 800.0)
        val ride = move(a.first, a.second, b.first, b.second, base + 31 * min, base + 35 * min, stepSec = 15)
        val shop = stationary(b.first, b.second, base + 35 * min + 30_000, 30)
        val r = TimelineAnalyzer.analyze(home + ride + shop, zone = zone)
        assertEquals(1, r.trips.size)
        assertEquals(800.0, r.trips.single().distanceMeters, 100.0)
        assertEquals(TimelineStatus.CONFIRMED, r.trips.single().status)
    }

    @Test
    fun longDistanceDrive() {
        val home = stationary(30.0, 117.0, base, 25)
        val a = home.last().let { it.lat to it.lng }
        val b = 31.0 to 118.0 // 约 140 km
        val drive = move(a.first, a.second, b.first, b.second, base + 26 * min, base + 146 * min, stepSec = 60)
        val stay = stationary(b.first, b.second, base + 147 * min, 30)
        val r = TimelineAnalyzer.analyze(home + drive + stay, zone = zone)
        assertEquals(1, r.trips.size)
        assertTrue(r.trips.single().distanceMeters > 100_000)
        assertEquals(TimelineStatus.CONFIRMED, r.trips.single().status)
    }

    @Test
    fun walkingAndCyclingTripsProduceSensibleSpeed() {
        val home = stationary(30.0, 117.0, base, 20)
        val a = home.last().let { it.lat to it.lng }
        val walkDest = east(a.first, a.second, 1500.0)
        val walk = move(a.first, a.second, walkDest.first, walkDest.second, base + 21 * min, base + 41 * min, stepSec = 30)
        val rest = stationary(walkDest.first, walkDest.second, base + 42 * min, 20)
        val rWalk = TimelineAnalyzer.analyze(home + walk + rest, zone = zone)
        val walkTrip = rWalk.trips.single()
        assertTrue(walkTrip.avgSpeedKmh in 3.5..5.5)

        val cycleDest = east(walkDest.first, walkDest.second, 10_000.0)
        val cycle = move(walkDest.first, walkDest.second, cycleDest.first, cycleDest.second, base + 63 * min, base + 93 * min, stepSec = 30)
        val rest2 = stationary(cycleDest.first, cycleDest.second, base + 94 * min, 20)
        val rCycle = TimelineAnalyzer.analyze(rest + cycle + rest2, zone = zone)
        val cycleTrip = rCycle.trips.single()
        assertTrue(cycleTrip.avgSpeedKmh in 15.0..25.0)
    }

    @Test
    fun briefStopMidwayRemainsOneTrip() {
        val home = stationary(30.0, 117.0, base, 30)
        val a = home.last().let { it.lat to it.lng }
        val mid = east(a.first, a.second, 3000.0)
        val b = east(a.first, a.second, 6000.0)
        val leg1 = move(a.first, a.second, mid.first, mid.second, base + 31 * min, base + 36 * min)
        val stop = stationary(mid.first, mid.second, base + 36 * min + 30_000, 5) // 5 分钟短暂停车
        val leg2 = move(mid.first, mid.second, b.first, b.second, base + 42 * min, base + 47 * min)
        val office = stationary(b.first, b.second, base + 47 * min + 30_000, 30)
        val r = TimelineAnalyzer.analyze(home + leg1 + stop + leg2 + office, zone = zone)
        assertEquals(2, r.stays.size)
        assertEquals(1, r.trips.size)
    }

    @Test
    fun locationGapMidTripProducesGapAndIncompleteTrips() {
        val home = stationary(30.0, 117.0, base, 30)
        val a = home.last().let { it.lat to it.lng }
        val mid = east(a.first, a.second, 4000.0)
        val b = east(a.first, a.second, 8000.0)
        val leg1 = move(a.first, a.second, mid.first, mid.second, base + 31 * min, base + 36 * min)
        // 36~56 分钟无点（20 分钟断流）
        val leg2 = move(mid.first, mid.second, b.first, b.second, base + 56 * min, base + 61 * min, skip = { it == base + 56 * min })
        val office = stationary(b.first, b.second, base + 61 * min + 30_000, 30)
        val r = TimelineAnalyzer.analyze(home + leg1 + leg2 + office, zone = zone)
        assertEquals(2, r.stays.size)
        assertEquals(1, r.gaps.size)
        assertTrue(r.trips.size == 2)
        assertTrue(r.trips.all { it.status == TimelineStatus.INCOMPLETE })
        val gap = r.gaps.single()
        assertTrue(kotlin.math.abs(gap.startTime - (base + 36 * min)) <= 60_000)
        assertTrue(kotlin.math.abs(gap.endTime - (base + 56 * min)) <= 60_000)
    }

    @Test
    fun continuousMovementWithoutAnyStayYieldsUncertainTrip() {
        val a = 30.0 to 117.0
        val b = 30.05 to 117.05
        val pts = move(a.first, a.second, b.first, b.second, base, base + 40 * min, stepSec = 30)
        val r = TimelineAnalyzer.analyze(pts, zone = zone)
        assertEquals(0, r.stays.size)
        assertEquals(1, r.trips.size)
        assertEquals(TimelineStatus.UNCERTAIN, r.trips.single().status)
    }

    @Test
    fun invalidPointsBetweenStaysAreIgnoredWhileTripRemains() {
        val home = stationary(30.0, 117.0, base, 30)
        val a = home.last().let { it.lat to it.lng }
        val b = east(a.first, a.second, 2000.0)
        val commute = move(a.first, a.second, b.first, b.second, base + 31 * min, base + 36 * min).toMutableList()
        commute.add(10, p(30.01, 117.02, base + 32 * min + 10_000, acc = 500.0))
        val office = stationary(b.first, b.second, base + 37 * min, 30)
        val r = TimelineAnalyzer.analyze(home + commute + office, zone = zone)
        assertEquals(2, r.stays.size)
        assertEquals(1, r.trips.size)
        assertTrue(r.stats.excludedAccuracyCount == 1)
    }

    @Test
    fun multipleTripsInOneDay() {
        val home = stationary(30.0, 117.0, base, 20)
        val a = home.last().let { it.lat to it.lng }
        val shop = east(a.first, a.second, 1000.0)
        val m1 = move(a.first, a.second, shop.first, shop.second, base + 21 * min, base + 25 * min)
        val stay1 = stationary(shop.first, shop.second, base + 26 * min, 30)
        val s1 = stay1.last().let { it.lat to it.lng }
        val park = east(s1.first, s1.second, 1500.0)
        val m2 = move(s1.first, s1.second, park.first, park.second, base + 57 * min, base + 62 * min)
        val stay2 = stationary(park.first, park.second, base + 63 * min, 30)
        val r = TimelineAnalyzer.analyze(home + m1 + stay1 + m2 + stay2, zone = zone)
        assertEquals(3, r.stays.size)
        assertEquals(2, r.trips.size)
        assertEquals(listOf(1, 2), r.trips.map { it.tripNumber })
    }

    @Test
    fun crossMidnightTripRemainsOneTrip() {
        val start = 1_767_250_200_000L // 2026-01-01T21:30:00Z? 计算无关，只保证跨 00:00
        val t0 = 1_767_258_000_000L // 2026-01-01T23:40:00Z
        val a = 30.0 to 117.0
        val b = 30.05 to 117.05
        val pts = move(a.first, a.second, b.first, b.second, t0, t0 + 40 * min, stepSec = 30)
        val r = TimelineAnalyzer.analyze(pts, zone = zone)
        assertEquals(1, r.trips.size)
        assertTrue(r.trips.single().endTime > t0 + 30 * min)
    }

    @Test
    fun onlyOneReliableStayLeavesIncompleteTrip() {
        val home = stationary(30.0, 117.0, base, 30)
        val a = home.last().let { it.lat to it.lng }
        val b = east(a.first, a.second, 3000.0)
        val out = move(a.first, a.second, b.first, b.second, base + 31 * min, base + 40 * min)
        val r = TimelineAnalyzer.analyze(home + out, zone = zone)
        assertEquals(1, r.stays.size)
        assertEquals(1, r.trips.size)
        assertEquals(TimelineStatus.INCOMPLETE, r.trips.single().status)
    }

    @Test
    fun onlyEndStayStillProducesIncompleteTripBeforeIt() {
        val officeStart = base + 60 * min
        val office = stationary(30.0, 117.0, officeStart, 30)
        val a = east(30.0, 117.0, 3000.0)
        val b = 30.0 to 117.0
        val incoming = move(a.first, a.second, b.first, b.second, base, base + 59 * min)
        val r = TimelineAnalyzer.analyze(incoming + office, zone = zone)
        assertEquals(1, r.stays.size)
        assertEquals(1, r.trips.size)
        assertEquals(TimelineStatus.INCOMPLETE, r.trips.single().status)
    }

    // ---------------- 时间轴与幂等/参数 ----------------

    @Test
    fun timelineIsSortedAndEventsNeverOverlap() {
        val home = stationary(30.0, 117.0, base, 30)
        val a = home.last().let { it.lat to it.lng }
        val b = east(a.first, a.second, 3000.0)
        val trip = move(a.first, a.second, b.first, b.second, base + 31 * min, base + 41 * min)
        val stay = stationary(b.first, b.second, base + 42 * min, 30)
        val c = east(b.first, b.second, 2000.0)
        val trip2 = move(b.first, b.second, c.first, c.second, base + 73 * min, base + 83 * min)
        val r = TimelineAnalyzer.analyze(home + trip + stay + trip2, zone = zone)
        assertTrue(r.events.size >= 4)
        for (i in 0 until r.events.lastIndex) {
            val cur = r.events[i]
            val next = r.events[i + 1]
            assertTrue("${cur.id} overlaps ${next.id}", cur.endTime <= next.startTime)
        }
        assertEquals(r.events.sortedBy { it.startTime }, r.events)
    }

    @Test
    fun reanalysisIsIdempotentAndStable() {
        val pts = stationary(30.0, 117.0, base, 30) +
            move(30.0, 117.0, 30.02, 117.0, base + 31 * min, base + 41 * min) +
            stationary(30.02, 117.0, base + 42 * min, 30)
        val r1 = TimelineAnalyzer.analyze(pts, zone = zone)
        val r2 = TimelineAnalyzer.analyze(pts, zone = zone)
        assertEquals(r1, r2)
        assertEquals(r1.events.map { it.id }, r2.events.map { it.id })
        assertEquals(r1.stats, r2.stats)
    }

    @Test
    fun parameterChangeRecomputesDifferentTimeline() {
        val pts = stationary(30.0, 117.0, base, 20)
        val strict = TimelineParams.DEFAULT.copy(minStayDurationMs = 30 * min)
        val rStrict = TimelineAnalyzer.analyze(pts, strict, zone)
        val rDefault = TimelineAnalyzer.analyze(pts, TimelineParams.DEFAULT, zone)
        assertEquals(1, rDefault.stays.size)
        assertEquals(0, rStrict.stays.size)
    }

    @Test
    fun photosLinkToStayWithinTimeAndRadius() {
        val pts = stationary(30.0, 117.0, base, 60).toMutableList()
        pts.add(p(30.0, 117.0, base + 10 * min, kind = KIND_PHOTO))
        pts.add(p(30.0, 117.0, base + 10 * min, kind = KIND_WAYPOINT))
        pts.add(TrackPoint(lat = 30.0, lng = 117.0, time = null, kind = KIND_TRACK))
        val r = TimelineAnalyzer.analyze(pts, zone = zone)
        assertEquals(1, r.stays.size)
        assertEquals(1, r.stays.single().linkedPhotos.size)
        assertEquals(2, r.stats.excludedDiscreteCount)
        assertEquals(1, r.stats.excludedUntimedCount)
    }

    // ---------------- 补充边界与异常数据测试 ----------------

    @Test
    fun sameTimestampJumpOutlierIsRemovedAndDoesNotSplitStay() {
        val pts = stationary(30.0, 117.0, base, 60).toMutableList()
        // 与 30 分钟处正常点同一毫秒的远端跳点
        pts.add(p(31.0, 118.0, base + 30 * min))
        val r = TimelineAnalyzer.analyze(pts, zone = zone)
        assertEquals(1, r.stays.size)
        assertEquals(60 * min, r.stays.single().durationMs)
        assertEquals(0, r.trips.size)
        assertEquals(1, r.stats.outlierCount)
    }

    @Test
    fun consecutiveJumpPointsInsideStayAreRemovedAsRun() {
        val pts = stationary(30.0, 117.0, base, 60).toMutableList()
        pts.add(p(31.0, 118.0, base + 30 * min + 10_000))
        pts.add(p(31.001, 118.001, base + 30 * min + 20_000))
        pts.add(p(31.002, 118.002, base + 30 * min + 30_000))
        val r = TimelineAnalyzer.analyze(pts, zone = zone)
        assertEquals(1, r.stays.size)
        assertEquals(60 * min, r.stays.single().durationMs)
        assertEquals(0, r.trips.size)
        assertEquals(3, r.stats.outlierCount)
    }

    @Test
    fun duplicateTimestampsAndCoordinatesDoNotBreakStay() {
        val pts = stationary(30.0, 117.0, base, 60).toMutableList()
        pts.add(p(30.0, 117.0, base + 20 * min)) // 完全重复的时间戳+坐标
        pts.add(p(30.0 + 5.0 / 111_195.0, 117.0, base + 25 * min)) // 同时刻 5 米内重复点
        pts.add(p(30.0, 117.0, base + 25 * min))
        val r = TimelineAnalyzer.analyze(pts, zone = zone)
        assertEquals(1, r.stays.size)
        assertEquals(60 * min, r.stays.single().durationMs)
        assertEquals(0, r.trips.size)
        assertTrue(r.events.none { it is GapEvent })
    }

    @Test
    fun accuracyDegradesThenRecoversWithoutFabricatingEvents() {
        val pts = stationary(30.0, 117.0, base, 60).map { pt ->
            val minute = ((pt.time!! - base) / min).toInt()
            if (minute in 20..24) pt.copy(accuracy = 180.0) else pt.copy(accuracy = if (minute >= 15) 35.0 else 10.0)
        }
        val r = TimelineAnalyzer.analyze(pts, zone = zone)
        assertEquals(5, r.stats.excludedAccuracyCount)
        assertEquals(1, r.stays.size)
        assertEquals(60 * min, r.stays.single().durationMs)
        assertEquals(0, r.trips.size)
        assertTrue(r.events.none { it is GapEvent })
    }

    @Test
    fun reversedInputOrderIsSortedAndProducesSameEvents() {
        val home = stationary(30.0, 117.0, base, 30)
        val a = home.last().let { it.lat to it.lng }
        val dest = east(a.first, a.second, 3000.0)
        val trip = move(a.first, a.second, dest.first, dest.second, base + 31 * min, base + 41 * min)
        val stay = stationary(dest.first, dest.second, base + 42 * min, 30)
        val ordered = home + trip + stay
        val r1 = TimelineAnalyzer.analyze(ordered, zone = zone)
        val r2 = TimelineAnalyzer.analyze(ordered.reversed(), zone = zone)
        assertEquals(r1.stays.size, r2.stays.size)
        assertEquals(r1.trips.size, r2.trips.size)
        assertEquals(r1.events.map { it.id to it.startTime to it.endTime }, r2.events.map { it.id to it.startTime to it.endTime })
        assertTrue(r2.events.zipWithNext().all { (a, b) -> a.endTime <= b.startTime })
    }

    @Test
    fun invalidCoordinatesAndUntimedTrackAreExcluded() {
        val pts = listOf(
            TrackPoint(lat = Double.NaN, lng = 117.0, time = base, accuracy = 10.0),
            TrackPoint(lat = 95.0, lng = 117.0, time = base + 1000, accuracy = 10.0),
            TrackPoint(lat = 30.0, lng = 200.0, time = base + 2000, accuracy = 10.0),
            TrackPoint(lat = 30.0, lng = 117.0, time = null, accuracy = 10.0)
        )
        val r = TimelineAnalyzer.analyze(pts, zone = zone)
        assertTrue(r.events.isEmpty())
        assertEquals(3, r.stats.excludedInvalidCount)
        assertEquals(1, r.stats.excludedUntimedCount)
        assertEquals(0, r.stats.acceptedPointCount)
    }

    @Test
    fun emptySinglePointAndPhotoOnlyInputsProduceNoFabricatedEvents() {
        val empty = TimelineAnalyzer.analyze(emptyList(), zone = zone)
        assertTrue(empty.events.isEmpty())
        assertEquals(0, empty.stats.inputPointCount)

        val single = TimelineAnalyzer.analyze(listOf(p(30.0, 117.0, base)), zone = zone)
        assertTrue(single.events.isEmpty())
        assertEquals(1, single.stats.acceptedPointCount)

        val photosOnly = listOf(
            p(30.0, 117.0, base, kind = KIND_PHOTO),
            TrackPoint(lat = 30.0, lng = 117.0, time = null, kind = KIND_PHOTO),
            p(30.0, 117.0, base + min, kind = KIND_WAYPOINT)
        )
        val photoResult = TimelineAnalyzer.analyze(photosOnly, zone = zone)
        assertTrue(photoResult.events.isEmpty())
        assertEquals(3, photoResult.stats.excludedDiscreteCount)
        assertEquals(0, photoResult.stats.acceptedPointCount)
    }

    @Test
    fun shortGapsBelowFifteenMinutesDoNotCreateGapEvent() {
        val full = stationary(30.0, 117.0, base, 60)
        listOf(5, 14).forEach { gapMin ->
            val cutStart = base + 20 * min
            val cutEnd = cutStart + gapMin * min
            // 保留 cutStart 与 cutEnd 两点，移除其间采样点，使两个保留点的时间差恰好为 gapMin 分钟
            val pts = full.filterNot { it.time != null && it.time!! > cutStart && it.time!! < cutEnd }
            val r = TimelineAnalyzer.analyze(pts, zone = zone)
            assertEquals("${gapMin}分钟断流不应单独成停留", 1, r.stays.size)
            assertEquals("${gapMin}分钟断流不应生成GapEvent", 0, r.gaps.size)
            assertEquals(60 * min, r.stays.single().durationMs)
        }
    }

    @Test
    fun exactlyFifteenMinuteGapSplitsStayAndCreatesPreciseGap() {
        val home = stationary(30.0, 117.0, base, 30)
        val back = stationary(30.0, 117.0, base + 45 * min, 30)
        val r = TimelineAnalyzer.analyze(home + back, zone = zone)
        assertEquals(2, r.stays.size)
        val gap = r.gaps.single()
        assertEquals(base + 30 * min, gap.startTime)
        assertEquals(base + 45 * min, gap.endTime)
        assertEquals(15 * min, gap.durationMs)
        assertTrue(r.stays.none { it.startTime < gap.endTime && it.endTime > gap.startTime })
        assertTrue(r.events.zipWithNext().all { (a, b) -> a.endTime <= b.startTime })
    }

    @Test
    fun twoHourGapDoesNotMergeSameLocationStaysOrCreateStay() {
        val home = stationary(30.0, 117.0, base, 30)
        val office = stationary(31.0, 118.0, base + 150 * min, 30)
        val r = TimelineAnalyzer.analyze(home + office, zone = zone)
        assertEquals(2, r.stays.size)
        val gap = r.gaps.single()
        assertEquals(120 * min, gap.durationMs)
        assertTrue(r.stays.none { it.startTime < gap.endTime && it.endTime > gap.startTime })
    }

    @Test
    fun multipleGapsInOneDayAreOrderedAndNonOverlapping() {
        val home = stationary(30.0, 117.0, base, 20)
        val office = stationary(31.0, 118.0, base + 40 * min, 20)
        val shop = stationary(32.0, 119.0, base + 80 * min, 20)
        val r = TimelineAnalyzer.analyze(home + office + shop, zone = zone)
        assertEquals(3, r.stays.size)
        assertEquals(2, r.gaps.size)
        assertEquals(listOf(20 * min, 20 * min), r.gaps.map { it.durationMs })
        assertTrue(r.gaps.zipWithNext().all { (a, b) -> a.endTime <= b.startTime })
        assertTrue(r.events.zipWithNext().all { (a, b) -> a.endTime <= b.startTime })
    }

    @Test
    fun twoNearbyPlacesOneHundredFiftyMetersApartStaySeparate() {
        val home = stationary(30.0, 117.0, base, 30)
        val a = home.last().let { it.lat to it.lng }
        val shop = east(a.first, a.second, 150.0)
        val walk = move(a.first, a.second, shop.first, shop.second, base + 31 * min, base + 34 * min)
        val stay2 = stationary(shop.first, shop.second, base + 35 * min, 30)
        val r = TimelineAnalyzer.analyze(home + walk + stay2, zone = zone)
        assertEquals(2, r.stays.size)
        assertEquals(1, r.trips.size)
        assertNotEqualsNumber(r.stays[0].placeNumber, r.stays[1].placeNumber)
    }

    @Test
    fun briefMovementInsideStayRadiusRemainsOneStay() {
        val home = stationary(30.0, 117.0, base, 30)
        val a = home.last().let { it.lat to it.lng }
        val moved = east(a.first, a.second, 40.0)
        val excursion = move(a.first, a.second, moved.first, moved.second, base + 31 * min, base + 32 * min, stepSec = 10) +
            move(moved.first, moved.second, a.first, a.second, base + 32 * min, base + 33 * min, stepSec = 10)
        val back = stationary(a.first, a.second, base + 34 * min, 30)
        val r = TimelineAnalyzer.analyze(home + excursion + back, zone = zone)
        assertEquals(1, r.stays.size)
        assertEquals(0, r.trips.size)
        assertTrue(r.stays.single().durationMs >= 60 * min)
    }

    @Test
    fun multipleBriefStopsMidwayRemainOneTrip() {
        val home = stationary(30.0, 117.0, base, 30)
        val a = home.last().let { it.lat to it.lng }
        val p1 = east(a.first, a.second, 3000.0)
        val p2 = east(a.first, a.second, 6000.0)
        val dest = east(a.first, a.second, 9000.0)
        val leg1 = move(a.first, a.second, p1.first, p1.second, base + 31 * min, base + 36 * min)
        val stop1 = stationary(p1.first, p1.second, base + 36 * min + 30_000, 3)
        val leg2 = move(p1.first, p1.second, p2.first, p2.second, base + 40 * min, base + 45 * min)
        val stop2 = stationary(p2.first, p2.second, base + 45 * min + 30_000, 4)
        val leg3 = move(p2.first, p2.second, dest.first, dest.second, base + 50 * min, base + 55 * min)
        val office = stationary(dest.first, dest.second, base + 56 * min, 30)
        val r = TimelineAnalyzer.analyze(home + leg1 + stop1 + leg2 + stop2 + leg3 + office, zone = zone)
        assertEquals(2, r.stays.size)
        assertEquals(1, r.trips.size)
        assertTrue(r.trips.single().distanceMeters > 8000)
        assertTrue(r.events.zipWithNext().all { (x, y) -> x.endTime <= y.startTime })
    }

    @Test
    fun tripMetricsAreInternallyConsistent() {
        val home = stationary(30.0, 117.0, base, 30)
        val a = home.last().let { it.lat to it.lng }
        val b = east(a.first, a.second, 5000.0)
        val commute = move(a.first, a.second, b.first, b.second, base + 31 * min, base + 41 * min)
        val office = stationary(b.first, b.second, base + 42 * min, 30)
        val r = TimelineAnalyzer.analyze(home + commute + office, zone = zone)
        val trip = r.trips.single()
        assertEquals(trip.endTime - trip.startTime, trip.durationMs)
        val expectedSpeed = trip.distanceMeters / 1000.0 / (trip.durationMs / 3_600_000.0)
        assertEquals(expectedSpeed, trip.avgSpeedKmh, 1e-6)
        assertEquals(5000.0, trip.distanceMeters, 600.0)
        assertTrue(trip.route.size > 10)
    }

    private fun assertNotEqualsNumber(a: Int, b: Int) {
        assertFalse("expected different place numbers but both were $a", a == b)
    }
}
