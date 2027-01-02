package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.TrackPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.cos

/** 日时间轴前后缓冲分析与按自然日裁剪回归。 */
class CrossMidnightTimelineSuite {
    private val zone = ZoneOffset.UTC
    private val min = 60_000L
    private val day1Start = LocalDate.of(2027, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli()
    private val day2Start = day1Start + 24 * 60 * min
    private val day3Start = day2Start + 24 * 60 * min

    private fun p(lat: Double, lng: Double, t: Long, acc: Double? = 10.0) =
        TrackPoint(lat = lat, lng = lng, time = t, accuracy = acc)

    private fun east(lat: Double, lng: Double, meters: Double): Pair<Double, Double> =
        lat to (lng + meters / (111_195.0 * cos(Math.toRadians(lat))))

    private fun stationary(lat: Double, lng: Double, startMs: Long, durationMin: Int): List<TrackPoint> {
        val out = ArrayList<TrackPoint>()
        var s = 0
        while (s <= durationMin * 60) {
            out.add(p(lat, lng, startMs + s * 1000L))
            s += 60
        }
        return out
    }

    private fun move(
        fromLat: Double,
        fromLng: Double,
        toLat: Double,
        toLng: Double,
        startMs: Long,
        endMs: Long,
        stepSec: Int = 30
    ): List<TrackPoint> {
        val out = ArrayList<TrackPoint>()
        val total = endMs - startMs
        val n = maxOf(1, (total / (stepSec * 1000L)).toInt())
        for (i in 0..n) {
            val f = i.toDouble() / n
            out.add(p(fromLat + (toLat - fromLat) * f, fromLng + (toLng - fromLng) * f, startMs + total * i / n))
        }
        return out
    }

    @Test
    fun shortStayAcrossMidnightAppearsOnBothDays() {
        val start = day2Start - 10 * min // 23:50
        val pts = stationary(30.0, 117.0, start, 30)
        val d1 = TimelineAnalyzer.analyzeDay(pts, day1Start, day2Start, zone = zone)
        val d2 = TimelineAnalyzer.analyzeDay(pts, day2Start, day3Start, zone = zone)

        assertEquals(1, d1.stays.size)
        assertEquals(day2Start - 10 * min, d1.stays.single().startTime)
        assertEquals(day2Start, d1.stays.single().endTime)
        assertEquals(10 * min, d1.stays.single().durationMs)
        assertEquals(1, d1.stays.single().placeNumber)

        assertEquals(1, d2.stays.size)
        assertEquals(day2Start, d2.stays.single().startTime)
        assertEquals(day2Start + 20 * min, d2.stays.single().endTime)
        assertEquals(20 * min, d2.stays.single().durationMs)
        assertEquals(1, d2.stays.single().placeNumber)
    }

    @Test
    fun tripAcrossMidnightSplitsDistanceDurationAndSpeedByDay() {
        val start = day2Start - 10 * min // 23:50
        val end = day2Start + 20 * min // 00:20
        val a = 30.0 to 117.0
        val b = east(a.first, a.second, 10_000.0)
        val pts = move(a.first, a.second, b.first, b.second, start, end)
        val d1 = TimelineAnalyzer.analyzeDay(pts, day1Start, day2Start, zone = zone)
        val d2 = TimelineAnalyzer.analyzeDay(pts, day2Start, day3Start, zone = zone)

        assertEquals(1, d1.trips.size)
        assertEquals(1, d2.trips.size)
        val t1 = d1.trips.single()
        val t2 = d2.trips.single()
        assertEquals(10 * min, t1.durationMs)
        assertEquals(20 * min, t2.durationMs)
        assertEquals(3_333.0, t1.distanceMeters, 120.0)
        assertEquals(6_667.0, t2.distanceMeters, 120.0)
        assertEquals(20.0, t1.avgSpeedKmh, 1.2)
        assertEquals(20.0, t2.avgSpeedKmh, 1.2)
        assertTrue("首日路线应在午夜边界结束", t1.route.last().time == day2Start)
        assertTrue("次日路线应从午夜边界开始", t2.route.first().time == day2Start)
    }

    @Test
    fun tripWithBridgedGapAcrossMidnightDoesNotInventGapPoint() {
        val a = 30.0 to 117.0
        val leg1EndPoint = east(a.first, a.second, 5_000.0)
        val leg2StartPoint = east(leg1EndPoint.first, leg1EndPoint.second, 15_000.0)
        val dest = east(leg2StartPoint.first, leg2StartPoint.second, 5_000.0)
        val leg1Start = day2Start - 15 * min // 23:45
        val leg1End = day2Start - 10 * min // 23:50
        val leg2Start = day2Start + 5 * min // 00:05
        val leg2End = day2Start + 10 * min // 00:10
        val pts = move(a.first, a.second, leg1EndPoint.first, leg1EndPoint.second, leg1Start, leg1End) +
            move(leg2StartPoint.first, leg2StartPoint.second, dest.first, dest.second, leg2Start, leg2End)

        val full = TimelineAnalyzer.analyze(pts, zone = zone)
        assertEquals(1, full.trips.size)
        assertEquals(1, full.trips.single().gaps.size)

        val d2 = TimelineAnalyzer.analyzeDay(pts, day2Start, day3Start, zone = zone)
        assertEquals(1, d2.trips.size)
        val trip = d2.trips.single()
        assertEquals(leg2Start, trip.route.first().time)
        assertTrue("跨午夜缺口没有伪造插值点", trip.route.none { it.time == day2Start })
        assertTrue("缺口被日边界截断后不再保留半截灰色缺口", trip.gaps.isEmpty())
    }

    @Test
    fun longStaysAcrossMidnightClipBothDaysCorrectlyForEightTwelveAndFourteenHours() {
        for (hours in listOf(8, 12, 14)) {
            val start = day2Start - 6 * 60 * min // 前一天 18:00
            val pts = stationary(30.0, 117.0, start, hours * 60)
            val d1 = TimelineAnalyzer.analyzeDay(pts, day1Start, day2Start, zone = zone)
            val d2 = TimelineAnalyzer.analyzeDay(pts, day2Start, day3Start, zone = zone)

            assertEquals("${hours}h 停留前一天应有 1 个停留", 1, d1.stays.size)
            assertEquals(start, d1.stays.single().startTime)
            assertEquals(day2Start, d1.stays.single().endTime)
            assertEquals(6 * 60 * min, d1.stays.single().durationMs)
            assertEquals(1, d1.stays.single().placeNumber)

            assertEquals("${hours}h 停留次日应有 1 个停留", 1, d2.stays.size)
            assertEquals(day2Start, d2.stays.single().startTime)
            assertEquals(start + hours * 60 * min, d2.stays.single().endTime)
            assertEquals((hours - 6) * 60 * min, d2.stays.single().durationMs)
            assertEquals(1, d2.stays.single().placeNumber)
        }
    }

    @Test
    fun gapAcrossMidnightDoesNotDuplicateDistanceOrGapEstimateInDayClips() {
        val a = 30.0 to 117.0
        val entry = east(a.first, a.second, 10_000.0)
        val exit = east(entry.first, entry.second, 10_000.0)
        val dest = east(exit.first, exit.second, 10_000.0)
        val leg1Start = day2Start - 15 * min // 23:45
        val leg1End = day2Start - 10 * min // 23:50
        val leg2Start = day2Start + 20 * min // 次日 00:20
        val leg2End = day2Start + 30 * min // 次日 00:30
        val pts = move(a.first, a.second, entry.first, entry.second, leg1Start, leg1End) +
            move(exit.first, exit.second, dest.first, dest.second, leg2Start, leg2End)

        val full = TimelineAnalyzer.analyze(pts, zone = zone)
        assertEquals(1, full.trips.size)
        val fullTrip = full.trips.single()
        assertEquals(1, fullTrip.gaps.size)
        assertEquals("完整行程正式里程", 20_000.0, fullTrip.distanceMeters, 200.0)
        assertEquals("完整行程缺口估算距离", 10_000.0, fullTrip.estimatedGapDistanceMeters, 100.0)
        assertEquals("完整行程记录路段均速", 80.0, fullTrip.avgSpeedKmh, 2.0)

        val d1 = TimelineAnalyzer.analyzeDay(pts, day1Start, day2Start, zone = zone)
        val d2 = TimelineAnalyzer.analyzeDay(pts, day2Start, day3Start, zone = zone)
        assertEquals(1, d1.trips.size)
        assertEquals(1, d2.trips.size)
        val t1 = d1.trips.single()
        val t2 = d2.trips.single()
        assertTrue("跨午夜缺口不应出现在前一天裁剪行程中", t1.gaps.isEmpty())
        assertTrue("跨午夜缺口不应出现在次日裁剪行程中", t2.gaps.isEmpty())
        assertEquals(0.0, t1.estimatedGapDistanceMeters, 0.0)
        assertEquals(0.0, t2.estimatedGapDistanceMeters, 0.0)
        assertEquals("前一天正式里程", 10_000.0, t1.distanceMeters, 200.0)
        assertEquals("次日正式里程", 10_000.0, t2.distanceMeters, 200.0)
        assertEquals("两天正式里程之和不应重复计算缺口", fullTrip.distanceMeters, t1.distanceMeters + t2.distanceMeters, 300.0)
        assertEquals(120.0, t1.avgSpeedKmh, 2.0)
        assertEquals(60.0, t2.avgSpeedKmh, 2.0)
    }

    @Test
    fun gapFullyInsideDayCountsEstimateOnceAndKeepsConsistentMetrics() {
        val a = 30.0 to 117.0
        val entry = east(a.first, a.second, 10_000.0)
        val exit = east(entry.first, entry.second, 10_000.0)
        val dest = east(exit.first, exit.second, 10_000.0)
        val leg1Start = day2Start + 10 * 60 * min // 10:00
        val leg1End = leg1Start + 5 * min // 10:05
        val leg2Start = leg1End + 20 * min // 10:25
        val leg2End = leg2Start + 10 * min // 10:35
        val pts = move(a.first, a.second, entry.first, entry.second, leg1Start, leg1End) +
            move(exit.first, exit.second, dest.first, dest.second, leg2Start, leg2End)

        val full = TimelineAnalyzer.analyze(pts, zone = zone)
        val day = TimelineAnalyzer.analyzeDay(pts, day2Start, day3Start, zone = zone)
        assertEquals(1, full.trips.size)
        assertEquals(1, day.trips.size)
        val ft = full.trips.single()
        val dt = day.trips.single()
        assertEquals(1, dt.gaps.size)
        assertEquals("日内完整缺口只应统计一次", ft.estimatedGapDistanceMeters, dt.estimatedGapDistanceMeters, 1.0)
        assertEquals(10_000.0, dt.estimatedGapDistanceMeters, 100.0)
        assertEquals(ft.distanceMeters, dt.distanceMeters, 200.0)
        assertEquals(20_000.0, dt.distanceMeters, 200.0)
        assertEquals(ft.avgSpeedKmh, dt.avgSpeedKmh, 1.0)
        assertEquals(80.0, dt.avgSpeedKmh, 2.0)
    }

    @Test
    fun previousEveningEventsDoNotShiftSelectedDayPlaceNumbering() {
        val prevEvening = stationary(30.0, 117.0, day1Start - 2 * 60 * min, 30) // 前一天 22:00-22:30
        val noonStay = stationary(30.0, 117.0, day1Start + 12 * 60 * min, 30)
        val pts = prevEvening + noonStay
        val d1 = TimelineAnalyzer.analyzeDay(pts, day1Start, day2Start, zone = zone)

        assertEquals(1, d1.stays.size)
        assertEquals("跨午夜裁剪后地点编号应从 1 开始", 1, d1.stays.single().placeNumber)
        assertEquals(day1Start + 12 * 60 * min, d1.stays.single().startTime)
    }
}
