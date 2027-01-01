package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.TrackPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/** 时间轴分析性能回归：大规模合成轨迹（整天混合停留+移动）耗时上限。 */
class TimelinePerformanceSuite {

    private fun buildDayPoints(days: Int): List<TrackPoint> {
        val out = ArrayList<TrackPoint>()
        val base = 1_767_225_600_000L
        val perDay = 3000
        var t = base
        val lat0 = 30.0
        val lng0 = 117.0
        for (d in 0 until days) {
            for (i in 0 until perDay) {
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
        }
        return out
    }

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
}
