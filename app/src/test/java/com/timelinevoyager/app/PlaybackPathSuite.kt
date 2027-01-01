// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import com.timelinevoyager.app.data.KIND_PHOTO
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.KIND_WAYPOINT
import com.timelinevoyager.app.data.TrackPoint
import com.timelinevoyager.app.domain.PlaybackPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 阶段三补测（A-11）：回放路径规划规则、边界、压缩与抽样。 */
class PlaybackPathSuite {
    private val base = 1_700_000_000_000L

    private fun pt(
        i: Int,
        time: Long = base + i * 10_000L,
        lat: Double = 29.5 + i * 0.0005,
        lng: Double = 106.5,
        segment: String? = "s1",
        kind: String = KIND_TRACK
    ) = TrackPoint(lat, lng, time, null, null, null, null, kind, segment, null)

    private fun run(from: Int, count: Int, segment: String? = "s1"): List<TrackPoint> =
        (from until from + count).map { pt(it, time = base + it * 10_000L, segment = segment) }

    @Test fun tooFewPointsOrEmptyReturnsNoRuns() {
        assertTrue(PlaybackPath.build(emptyList()).isEmpty())
        assertTrue(PlaybackPath.build(listOf(pt(0))).isEmpty())
        assertTrue(PlaybackPath.build(run(0, 4)).isEmpty()) // MIN_RUN_POINTS = 5
        val runs = PlaybackPath.build(run(0, 5))
        assertEquals(1, runs.size)
        assertEquals(5, runs[0].points.size)
    }

    @Test fun discreteAndUntimedPointsAreExcludedAndInputIsSortedByTime() {
        val pts = ArrayList<TrackPoint>()
        pts.addAll(run(0, 6))
        pts.add(pt(10, kind = KIND_PHOTO, lat = 30.0))
        pts.add(pt(11, kind = KIND_WAYPOINT, lat = 30.1))
        pts.add(TrackPoint(30.2, 106.5, null, kind = KIND_TRACK, segment = "s1"))
        pts.shuffle(java.util.Random(42))
        val runs = PlaybackPath.build(pts)
        assertEquals(1, runs.size)
        assertEquals(6, runs[0].points.size)
        assertFalse(runs[0].points.any { it.isDiscrete || it.time == null })
        assertTrue(runs[0].points.zipWithNext().all { (a, b) -> (a.time!!) <= (b.time!!) })
    }

    @Test fun breaksOnSegmentGapSpeedDriftSameTimeFarAndKeepsSameTimeClose() {
        // 分段不同 → 2 段
        assertEquals(2, PlaybackPath.build(run(0, 5, "a") + run(5, 5, "b")).size)
        // 时间间隔 > 30 分钟 → 断
        val gapRun = run(0, 5) + run(5, 5).map { it.copy(time = it.time!! + 31 * 60_000L) }
        assertEquals(2, PlaybackPath.build(gapRun).size)
        // 恰好 30 分钟 → 仍连续
        val edgeRun = run(0, 5) + run(5, 5).map { it.copy(time = it.time!! + 30 * 60_000L - 10_000L) }
        assertEquals(1, PlaybackPath.build(edgeRun).size)
        val second = run(10, 5).map { it.copy(time = it.time!! + 300_000L) } // base+400s 起，与 extra 可连续
        // 孤立超高速跳点（>1200km/h）应被剔除，不把前后连续轨迹打断
        val speedRun = run(0, 5) + pt(99, time = base + 41_000L, lat = 29.5 + 0.01, segment = "s1") + second
        val speedRuns = PlaybackPath.build(speedRun)
        assertEquals(1, speedRuns.size)
        assertEquals(10, speedRuns[0].points.size)
        // 漂移：高速短步后无法延续、回到原轨迹 → 剔除中间跳点，保留前后连续段
        val driftRun = run(0, 5) + pt(99, time = base + 45_000L, lat = 29.5 + 0.01, segment = "s1") + second
        val driftRuns = PlaybackPath.build(driftRun)
        assertEquals(1, driftRuns.size)
        assertEquals(10, driftRuns[0].points.size)
        // 同时间戳且距离 > 0.05 km → 断；距离近 → 连续
        val farSame = run(0, 5) + pt(99, time = base + 40_000L, lat = 29.6) + second
        assertEquals(2, PlaybackPath.build(farSame).size)
        // pt(4) lat = 29.5020；同时间戳距离 0.0001°≈11m ≤ 0.05km → 连续
        val nearSame = run(0, 5) + pt(99, time = base + 40_000L, lat = 29.5 + 4 * 0.0005 + 0.0001) + second
        assertEquals(1, PlaybackPath.build(nearSame).size)
    }

    @Test fun sampleInterpolatesEndpointsAndMidpointAndTime() {
        val run = PlaybackPath.build(run(0, 5)).single()
        val first = run.sample(0.0)
        val last = run.sample(1.0)
        // sample() 仅输出插值坐标与时间（不携带 segment/kind/meta）
        fun assertSample(expected: TrackPoint, actual: TrackPoint) {
            assertEquals(expected.lat, actual.lat, 1e-12)
            assertEquals(expected.lng, actual.lng, 1e-12)
            assertEquals(expected.time, actual.time)
        }
        assertSample(run.points.first(), first)
        assertSample(run.points.last(), last)
        // 均匀 10s 间隔、有效跨度 40s：0.5 恰落在第 3 个点（索引 2）
        assertSample(run.points[2], run.sample(0.5))
        // 0.625 * 40s = 25s，落在第 3、4 点（20s、30s）正中
        val mid = run.sample(0.625)
        val a = run.points[2]
        val b = run.points[3]
        assertEquals((a.lat + b.lat) / 2, mid.lat, 1e-12)
        assertEquals(a.lng, mid.lng, 1e-12)
        assertEquals((a.time!! + b.time!!) / 2, mid.time!!)
        // 越界 fraction 被夹取
        assertSample(first, run.sample(-2.0))
        assertSample(last, run.sample(5.0))
    }

    @Test fun longGapsAreCompressedAndDurationStaysWithinBounds() {
        // 每步都超过 MAX_EFFECTIVE_GAP_MS=120s，但小于回放 MAX_GAP_MS=30min → 连续
        val pts = (0 until 5).map { i -> pt(i, time = base + i * 10 * 60_000L) }
        val run = PlaybackPath.build(pts).single()
        assertEquals(4 * 120_000L, run.effectiveSpanMs)
        assertTrue("duration 下限 350ms", run.durationMs >= 350L)
        assertTrue("duration 上限 12000ms", run.durationMs <= 12_000L)
        assertTrue(run.cumulativeMs.last() == run.effectiveSpanMs)
        // 小于 50ms 的步长按 50ms 计
        // 10ms 步长（<50ms）且速度约 200km/h（低于高速候选阈值）→ 连续
        val tiny = (0 until 5).map { i -> pt(i, time = base + i * 10L, lat = 29.5 + i * 0.000005) }
        val tinyRun = PlaybackPath.build(tiny).single()
        assertEquals(4 * 50L, tinyRun.effectiveSpanMs)
    }

    @Test fun highSpeedSequencesArePreservedAndDriftSpikeIsExcluded() {
        fun latStep(km: Double) = km * 0.01 / com.timelinevoyager.app.domain.haversineKm(29.5, 106.5, 29.51, 106.5)
        val hsr = (0 until 8).map { i ->
            pt(i, time = base + i * 5_000L, lat = 29.5 + i * latStep(350.0 * 5.0 / 3600.0))
        }
        val hsrRuns = PlaybackPath.build(hsr)
        assertEquals(1, hsrRuns.size)
        assertEquals(8, hsrRuns[0].points.size)

        val plane = (0 until 8).map { i ->
            pt(i, time = base + i * 5_000L, lat = 29.5 + i * latStep(900.0 * 5.0 / 3600.0))
        }
        val planeRuns = PlaybackPath.build(plane)
        assertEquals(1, planeRuns.size)
        assertEquals(8, planeRuns[0].points.size)

        // 顺风 1000km/h 连续巡航步也应保留
        val windy = (0 until 6).map { i ->
            pt(i, time = base + i * 5_000L, lat = 29.5 + i * latStep(1000.0 * 5.0 / 3600.0))
        }
        val windyRuns = PlaybackPath.build(windy)
        assertEquals(1, windyRuns.size)
        assertEquals(6, windyRuns[0].points.size)

        // 连续轨迹中插入一个 2km/5s 的孤立漂移点 → 剔除后仍为一条完整回放
        val normal = (0 until 10).map { i -> pt(i, time = base + i * 10_000L, lat = 29.5 + i * 0.0005) }
        val withSpike = normal.toMutableList().apply {
            add(4, pt(99, time = base + 35_000L, lat = 29.5 + 0.03))
        }.sortedBy { it.time }
        val runs = PlaybackPath.build(withSpike)
        assertEquals(1, runs.size)
        assertEquals(10, runs[0].points.size)
    }

    @Test fun maxRunsCapAt800() {
        val pts = ArrayList<TrackPoint>()
        var t = base
        repeat(900) { r ->
            for (j in 0 until 5) {
                pts.add(TrackPoint(29.5 + j * 0.0001, 106.5, t, null, null, null, null, KIND_TRACK, "seed$r", null))
                t += 10_000L
            }
            t += 3_600_000L // 每段之间 1 小时间隔 → 断段
        }
        val runs = PlaybackPath.build(pts)
        assertEquals(800, runs.size)
        assertTrue(runs.all { it.points.size == 5 })
    }
}
