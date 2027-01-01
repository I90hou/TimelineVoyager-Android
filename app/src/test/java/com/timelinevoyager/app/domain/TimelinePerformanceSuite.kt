package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.TrackPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/** 时间轴分析性能回归：大规模合成轨迹（整天混合停留+移动）耗时上限。 */
class TimelinePerformanceSuite {

    private fun buildSeries(count: Int): List<TrackPoint> {
        val out = ArrayList<TrackPoint>(count)
        val base = 1_767_225_600_000L
        var t = base
        val lat0 = 30.0
        val lng0 = 117.0
        for (i in 0 until count) {
            val phase = (i / 500) % 4
            val lat: Double
            val lng: Double
            if (phase == 0 || phase == 2) { // 停留
                val ang = i * 0.7
                lat = lat0 + 8.0 * sin(ang) / 111_195.0
                lng = lng0 + 8.0 * cos(ang) / (111_195.0 * cos(Math.toRadians(lat0)))
            } else { // 移动
                val km = ((i % 500) / 500.0) * 5.0
                lat = lat0 + 0.01 + km * 0.002 / 111.0
                lng = lng0 + km * 0.01 / (111.0 * cos(Math.toRadians(lat0)))
            }
            out.add(TrackPoint(lat = lat, lng = lng, time = t, accuracy = 10.0))
            t += 5_000L
        }
        return out
    }

    private fun buildDayPoints(days: Int): List<TrackPoint> = buildSeries(days * 3000)

    @Test
    fun twentyThousandPointsAnalyzeWithinBudget() {
        val pts = buildDayPoints(7) // 21000 点，覆盖 7 天连续数据
        // 预热一次
        TimelineAnalyzer.analyze(pts)
        val t0 = System.nanoTime()
        val r = TimelineAnalyzer.analyze(pts)
        val ms = (System.nanoTime() - t0) / 1_000_000L
        println("PERF points=${pts.size} events=${r.events.size} stays=${r.stays.size} trips=${r.trips.size} gaps=${r.gaps.size} ms=$ms")
        assertEquals(pts.size, r.stats.inputPointCount)
        assertTrue("21000 点分析耗时过高：${ms}ms", ms < 5000)
        assertTrue(r.stays.isNotEmpty())
    }

    @Test
    fun repeatedAnalysisIsStableAndBounded() {
        val pts = buildDayPoints(2)
        val t0 = System.nanoTime()
        val first = TimelineAnalyzer.analyze(pts)
        val t1 = System.nanoTime()
        val second = TimelineAnalyzer.analyze(pts)
        val ms = (t1 - t0) / 1_000_000L
        println("PERF repeat points=${pts.size} events=${first.events.size} ms=$ms")
        assertEquals(first.events.map { it.id to it.startTime to it.endTime }, second.events.map { it.id to it.startTime to it.endTime })
    }

    @Test
    fun pointCountScalingOneThousandTenThousandSixtyThousand() {
        val budgetsMs = mapOf(1_000 to 2_000L, 10_000 to 5_000L, 60_000 to 15_000L)
        for ((count, budgetMs) in budgetsMs) {
            val pts = buildSeries(count)
            val rt = Runtime.getRuntime()
            val heapBefore = rt.totalMemory() - rt.freeMemory()
            val t0 = System.nanoTime()
            val r = TimelineAnalyzer.analyze(pts)
            val ms = (System.nanoTime() - t0) / 1_000_000L
            val heapAfter = rt.totalMemory() - rt.freeMemory()
            println(
                "PERF points=$count events=${r.events.size} stays=${r.stays.size} trips=${r.trips.size} " +
                    "gaps=${r.gaps.size} ms=$ms jvmHeapDeltaKB=${(heapAfter - heapBefore) / 1024}"
            )
            assertEquals(count, r.stats.inputPointCount)
            assertTrue("${count} 点分析异常耗时：${ms}ms", ms < budgetMs)
            if (count == 60_000) {
                assertTrue("60000 点未产生任何事件", r.events.isNotEmpty())
                val again = TimelineAnalyzer.analyze(pts)
                assertEquals(
                    r.events.map { it.id to it.startTime to it.endTime },
                    again.events.map { it.id to it.startTime to it.endTime }
                )
            }
        }
    }

    @Test
    fun emptyAndAbnormalInputsAreHandledSafely() {
        val empty = TimelineAnalyzer.analyze(emptyList())
        assertTrue(empty.events.isEmpty())
        assertEquals(0, empty.stats.inputPointCount)

        val base = 1_767_225_600_000L
        val abnormal = ArrayList<TrackPoint>()
        for (i in 0 until 300) {
            val t = base + i * 60_000L
            when (i % 5) {
                0 -> abnormal.add(TrackPoint(lat = Double.NaN, lng = 117.0, time = t, accuracy = 10.0))
                1 -> abnormal.add(TrackPoint(lat = 30.0, lng = 117.0, time = t, accuracy = 500.0))
                2 -> abnormal.add(TrackPoint(lat = 30.0, lng = 117.0, time = null, accuracy = 10.0))
                3 -> abnormal.add(TrackPoint(lat = 30.0, lng = 117.0, time = t, accuracy = 10.0))
                else -> abnormal.add(TrackPoint(lat = 30.0, lng = 117.0, time = t, accuracy = 10.0))
            }
        }
        val r = TimelineAnalyzer.analyze(abnormal)
        assertEquals(300, r.stats.inputPointCount)
        assertTrue(r.stats.excludedInvalidCount > 0)
        assertTrue(r.stats.excludedAccuracyCount > 0)
        assertTrue(r.stats.excludedUntimedCount > 0)
        assertTrue(r.events.zipWithNext().all { (a, b) -> a.endTime <= b.startTime })
    }
}
