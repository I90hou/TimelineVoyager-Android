// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.KIND_PHOTO
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.KIND_UNKNOWN
import com.timelinevoyager.app.data.TrackPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.random.Random

class GpsActivityHeatSuite {
    private val t0 = Instant.parse("2025-06-01T00:00:00Z").toEpochMilli()
    private val utc: ZoneId = ZoneOffset.UTC

    private fun p(
        lat: Double = 30.0,
        lng: Double = 104.0,
        offsetSec: Long = 0,
        acc: Double? = 10.0,
        segment: String? = "s",
        time: Long? = t0 + offsetSec * 1000L,
        kind: String = KIND_TRACK,
        name: String? = null
    ) = TrackPoint(
        lat = lat, lng = lng, time = time, name = name, accuracy = acc, kind = kind, segment = segment
    )

    private fun build(points: List<TrackPoint>, year: Int? = null, zone: ZoneId = utc): GpsActivityHeatScene =
        GpsActivityHeatScene.build(points, year, zone, HeatProfile.DEFAULT)

    private fun weightSum(scene: GpsActivityHeatScene, band: HeatBand): Double =
        scene.clustersSnapshot(band).sumOf { it.rawWeight }

    private fun normalizedSum(scene: GpsActivityHeatScene, band: HeatBand): Double =
        scene.clustersSnapshot(band).sumOf { it.normalizedWeight }

    private fun centroid(scene: GpsActivityHeatScene, band: HeatBand): Pair<Double, Double> {
        val list = scene.clustersSnapshot(band)
        val total = list.sumOf { it.rawWeight }
        return Pair(
            list.sumOf { it.lat * it.rawWeight } / total,
            list.sumOf { it.lng * it.rawWeight } / total
        )
    }

    @Test
    fun unknownAccuracyZeroAndNullArePreservedAsUnknownNotHighPrecision() {
        val pts = listOf(
            p(30.0, 104.0, 0, acc = 0.0),
            p(30.1, 104.1, 3600, acc = null),
            p(29.0, 103.0, 7200, acc = 10.0),
            p(28.0, 102.0, 10800, acc = 80.0),
            p(27.0, 101.0, 14400, acc = 200.0)
        )
        val scene = build(pts)
        val d = scene.diagnostics
        assertEquals(5, d.inputTrackCount)
        assertEquals(1, d.unknownAccuracyZeroCount)
        assertEquals(1, d.unknownAccuracyNullCount)
        assertEquals(2, d.unknownAccuracyCount)
        assertEquals(2, d.knownAccuracyCount)
        assertEquals(1, d.accuracyExcludedCount)
        assertEquals(4, d.validRecordCount)
        assertEquals(4, scene.validRecordCount)
        assertEquals(4, d.isolatedPointCount)
        assertEquals(0, d.stayCount)
        // accuracy=0 与 null 均保留，且质量系数为未知精度保守中性 0.5，不当作高精度 10m(1.0)。
        val w = weightSum(scene, HeatBand.STREET)
        val expected = 0.25 * 0.5 + 0.25 * 0.5 + 0.25 * 1.0 + 0.25 * 0.35
        assertEquals(expected, w, 1e-9)
        assertEquals(0.5, HeatProfile.DEFAULT.gpsQuality(0.0), 0.0)
        assertEquals(0.5, HeatProfile.DEFAULT.gpsQuality(null), 0.0)
        assertEquals(1.0, HeatProfile.DEFAULT.gpsQuality(10.0), 0.0)
        assertTrue(HeatProfile.DEFAULT.gpsQuality(null) < HeatProfile.DEFAULT.gpsQuality(10.0))
    }

    @Test
    fun accuracyThresholdAndQualityBandsBoundary() {
        val prof = HeatProfile.DEFAULT
        assertEquals(0.5, prof.gpsQuality(0.0), 1e-12)
        assertEquals(0.5, prof.gpsQuality(-3.0), 1e-12)
        assertEquals(0.5, prof.gpsQuality(null), 1e-12)
        assertEquals(0.5, prof.gpsQuality(Double.NaN), 1e-12)
        assertEquals(1.0, prof.gpsQuality(10.0), 1e-12)
        assertEquals(1.0, prof.gpsQuality(15.0), 1e-12)
        assertEquals(0.75, prof.gpsQuality(20.0), 1e-12)
        assertEquals(0.5, prof.gpsQuality(30.0), 1e-12)
        assertEquals(0.35, prof.gpsQuality(50.0), 1e-12)
        assertEquals(0.35, prof.gpsQuality(150.0), 1e-12)
        assertFalse(prof.isAccuracyExcluded(150.0))
        assertTrue(prof.isAccuracyExcluded(150.001))
        val pts = listOf(
            p(30.0, 104.0, 0, acc = 150.0),
            p(30.1, 104.1, 3600, acc = 150.001),
            p(30.2, 104.2, 7200, acc = 0.0),
            p(30.3, 104.3, 10800, acc = null),
            p(30.4, 104.4, 14400, acc = Double.NaN)
        )
        val d = build(pts).diagnostics
        assertEquals(5, d.inputTrackCount)
        assertEquals(1, d.knownAccuracyCount)
        assertEquals(1, d.accuracyExcludedCount)
        assertEquals(1, d.unknownAccuracyZeroCount)
        assertEquals(2, d.unknownAccuracyNullCount)
        assertEquals(4, d.validRecordCount)
    }

    @Test
    fun diagnosticsCoverInvalidTimeYearDuplicateAndJumpWithInvariant() {
        val pts = ArrayList<TrackPoint>()
        // 基础连续段 3 点
        pts += p(30.0, 104.0, 0, acc = 10.0, segment = "a")
        pts += p(30.0001, 104.0, 60, acc = 10.0, segment = "a")
        pts += p(30.0002, 104.0, 120, acc = 10.0, segment = "a")
        // 精确重复 + 同时间不同坐标
        pts += p(30.0001, 104.0, 60, acc = 10.0, segment = "a")
        pts += p(30.0003, 104.0, 120, acc = 10.0, segment = "a")
        // 无效坐标 4 种
        pts += p(Double.NaN, 104.0, 180, acc = 10.0)
        pts += p(91.0, 104.0, 240, acc = 10.0)
        pts += p(30.0, 181.0, 300, acc = 10.0)
        pts += p(0.0, 0.0, 360, acc = 10.0)
        // 无时间
        pts += p(30.0, 104.0, acc = 10.0, time = null)
        // 年份不符（2024）
        pts += p(30.1, 104.1, 0, acc = 10.0, time = Instant.parse("2024-06-01T00:00:00Z").toEpochMilli())
        // 跳点：60s 内瞬移 111km
        pts += p(31.0, 104.0, 180, acc = 10.0, segment = "a")
        // 非轨迹类型不计入诊断
        pts += p(30.0, 104.0, 900, acc = 10.0, kind = KIND_PHOTO)
        val scene = build(pts, year = 2025)
        val d = scene.diagnostics
        assertEquals(12, d.inputTrackCount) // 不含 KIND_PHOTO
        assertEquals(1, d.duplicateExactCount)
        assertEquals(1, d.duplicateTimeCount)
        assertEquals(4, d.invalidCoordinateCount)
        assertEquals(1, d.untimedCount)
        assertEquals(1, d.yearExcludedCount)
        assertEquals(1, d.jumpExcludedCount)
        assertEquals(3, d.validRecordCount)
        // 诊断不变量：输入总数 = 精度桶之和；精度有效记录 = 各过滤阶段 + 有效记录
        assertEquals(
            d.inputTrackCount,
            d.knownAccuracyCount + d.unknownAccuracyZeroCount + d.unknownAccuracyNullCount + d.accuracyExcludedCount
        )
        assertEquals(
            d.knownAccuracyCount + d.unknownAccuracyZeroCount + d.unknownAccuracyNullCount,
            d.invalidCoordinateCount + d.untimedCount + d.yearExcludedCount + d.duplicateExactCount +
                d.duplicateTimeCount + d.jumpExcludedCount + d.validRecordCount
        )
    }

    @Test
    fun movementInterpolationSumsLinkWeightAndCapsSamplesAndTime() {
        // 30 分钟、距离约 11 km：链接权重按 10 分钟封顶 = 10，STREET 子样本封顶 64。
        val pts = listOf(
            p(30.0, 104.0, 0, acc = 10.0),
            p(30.1, 104.0, 1800, acc = 10.0)
        )
        val scene = build(pts)
        val d = scene.diagnostics
        assertEquals(0, d.stayCount)
        assertEquals(1, d.movementLinkCount)
        assertEquals(2, d.validRecordCount)
        assertEquals(64, scene.contributionCount(HeatBand.STREET))
        assertEquals(64, scene.contributionCountBeforeBudget(HeatBand.STREET))
        assertEquals(10.0, weightSum(scene, HeatBand.STREET), 1e-9)
        assertEquals(10.0, scene.totalWeight(HeatBand.STREET), 1e-9)
        assertEquals(10.0, scene.totalWeight(HeatBand.CITY), 1e-9)
        assertEquals(10.0, scene.totalWeight(HeatBand.WORLD), 1e-9)
        val samples = scene.clustersSnapshot(HeatBand.STREET)
        assertTrue(samples.all { abs(it.rawWeight - 10.0 / 64.0) < 1e-12 })
        // 采样在线段内部（不含端点）
        assertTrue(samples.all { it.lat > 30.0 && it.lat < 30.1 })
    }

    @Test
    fun oneHzVsThirtySecondRouteKeepsTotalMovementWeightCentroidAndBinnedPeak() {
        val durationSec = 600L
        val startLat = 30.0
        val startLng = 104.0
        val endLat = 30.01
        val endLng = 104.01
        fun route(stepSec: Long): List<TrackPoint> {
            val out = ArrayList<TrackPoint>()
            var s = 0L
            while (s <= durationSec) {
                val f = s.toDouble() / durationSec
                out += p(startLat + (endLat - startLat) * f, startLng + (endLng - startLng) * f, s, acc = 10.0)
                s += stepSec
            }
            return out
        }
        val fine = build(route(1))
        val coarse = build(route(30))
        assertEquals(0, fine.diagnostics.stayCount)
        assertEquals(0, coarse.diagnostics.stayCount)
        val wf = fine.totalWeight(HeatBand.STREET)
        val wc = coarse.totalWeight(HeatBand.STREET)
        assertEquals(10.0, wf, 1e-6)
        assertEquals(10.0, wc, 1e-6)
        assertTrue(abs(wf - wc) / max(wf, wc) <= 0.05)
        val (latF, lngF) = centroid(fine, HeatBand.STREET)
        val (latC, lngC) = centroid(coarse, HeatBand.STREET)
        assertEquals(30.005, latF, 0.0005)
        assertEquals(30.005, latC, 0.0005)
        assertEquals(104.005, lngF, 0.0005)
        assertEquals(104.005, lngC, 0.0005)

        // 近似 MapLibre 核密度的空间平滑峰值：沿路径按约 100 m 高斯核累加显示权重。
        // 单个 50 m 聚合簇的离散权重会随采样间隔落格不同而波动，但核平滑后的空间密度应基本一致，
        // 不能因 1 Hz 采样得到明显偏暗或 30 s 采样得到明显偏亮的结果。
        fun kernelPeak(scene: GpsActivityHeatScene): Double {
            val clusters = scene.clustersSnapshot(HeatBand.STREET)
            val sigmaLat = 0.001
            val sigmaLng = 0.001 / max(0.2, cos(Math.toRadians(startLat)))
            var best = 0.0
            for (s in 0..40) {
                val f = s / 40.0
                val lat = startLat + (endLat - startLat) * f
                val lng = startLng + (endLng - startLng) * f
                var d = 0.0
                for (c in clusters) {
                    val dy = (c.lat - lat) / sigmaLat
                    val dx = (c.lng - lng) / sigmaLng
                    d += c.normalizedWeight * exp(-0.5 * (dx * dx + dy * dy))
                }
                if (d > best) best = d
            }
            return best
        }
        val pf = kernelPeak(fine)
        val pc = kernelPeak(coarse)
        assertTrue(pf > 0.0 && pc > 0.0)
        assertTrue("pf=$pf pc=$pc fine=${fine.clustersSnapshot(HeatBand.STREET).size} coarse=${coarse.clustersSnapshot(HeatBand.STREET).size}", abs(pf - pc) / max(pf, pc) < 0.35)
    }

    @Test
    fun stayDurationBoundaryNineMinutesFiftyNineSecondsVsTenMinutes() {
        fun stationary(seconds: Int) = (0..seconds).map { p(30.0, 104.0, it.toLong(), acc = 10.0) }
        val almost = build(stationary(599))
        assertEquals(0, almost.diagnostics.stayCount)
        assertEquals(599, almost.diagnostics.movementLinkCount)
        assertEquals(599.0 / 60.0, almost.totalWeight(HeatBand.STREET), 1e-6)

        val exact = build(stationary(600))
        assertEquals(1, exact.diagnostics.stayCount)
        assertEquals(0, exact.diagnostics.movementLinkCount)
        assertEquals(600_000L, exact.diagnostics.stayMaxDurationMs)
        val expected = 120.0 * (1.0 - exp(-10.0 / 60.0))
        assertEquals(expected, exact.staysSnapshot().single().weight, 1e-9)
        assertEquals(expected, exact.totalWeight(HeatBand.STREET), 1e-9)
    }

    @Test
    fun stayTwoHoursWithThirtyMeterJitterIsOneStayAndNoRingPoints() {
        val out = ArrayList<TrackPoint>(7201)
        for (i in 0..7200) {
            val angle = i * 0.0174533
            val eastM = 30.0 * cos(angle)
            val northM = 30.0 * kotlin.math.sin(angle)
            val lat = 30.0 + northM / 111_320.0
            val lng = 104.0 + eastM / (111_320.0 * cos(Math.toRadians(30.0)))
            out += p(lat, lng, i.toLong(), acc = 10.0)
        }
        val scene = build(out)
        val d = scene.diagnostics
        assertEquals(1, d.stayCount)
        assertEquals(1, d.stayClusterCount)
        assertEquals(0, d.movementLinkCount)
        assertEquals(1, scene.contributionCount(HeatBand.STREET))
        assertEquals(7_200_000L, d.stayMaxDurationMs)
        val stay = scene.staysSnapshot().single()
        assertEquals(120.0 * (1.0 - exp(-120.0 / 60.0)), stay.weight, 1e-9)
        assertEquals(stay.weight, scene.totalWeight(HeatBand.STREET), 1e-9)
    }

    @Test
    fun staySaturationTwelveHoursVsTwentyFourHoursKeepsRealDurationAndSublinearWeight() {
        fun stationaryMinute(hours: Int): List<TrackPoint> {
            val count = hours * 60
            return (0..count).map { p(30.0, 104.0, it * 60L, acc = 10.0) }
        }
        val h12 = build(stationaryMinute(12))
        val h24 = build(stationaryMinute(24))
        val s12 = h12.staysSnapshot().single()
        val s24 = h24.staysSnapshot().single()
        assertEquals(12 * 3_600_000L, s12.durationMs)
        assertEquals(24 * 3_600_000L, s24.durationMs)
        val saturated = 120.0
        assertTrue(s12.weight > 119.9 && s12.weight <= saturated + 1e-9)
        assertTrue(s24.weight > 119.9 && s24.weight <= saturated + 1e-9)
        assertTrue(s24.weight / s12.weight < 1.05) // 24h 权重不是 12h 的两倍
    }

    @Test
    fun stayTimeAttributionEntryExitMovementNotDoubleCounted() {
        val pts = listOf(
            p(30.0, 104.0, 0, acc = 10.0),
            p(30.01, 104.0, 60, acc = 10.0),
            // 10 分钟停留（每 1 分钟一个点）
            p(30.02, 104.0, 120, acc = 10.0),
            p(30.02, 104.0, 180, acc = 10.0),
            p(30.02, 104.0, 240, acc = 10.0),
            p(30.02, 104.0, 300, acc = 10.0),
            p(30.02, 104.0, 360, acc = 10.0),
            p(30.02, 104.0, 420, acc = 10.0),
            p(30.02, 104.0, 480, acc = 10.0),
            p(30.02, 104.0, 540, acc = 10.0),
            p(30.02, 104.0, 600, acc = 10.0),
            p(30.02, 104.0, 660, acc = 10.0),
            p(30.02, 104.0, 720, acc = 10.0),
            p(30.03, 104.0, 780, acc = 10.0)
        )
        val scene = build(pts)
        val d = scene.diagnostics
        assertEquals(1, d.stayCount)
        assertEquals(3, d.movementLinkCount) // 进入、离开以及首段移动
        val stayWeight = scene.staysSnapshot().single().weight
        val total = scene.totalWeight(HeatBand.STREET)
        // 3 条移动链接各 1 分钟权重：0→1、1→2、12→13；不包含停留内部连接
        assertEquals(3.0 + stayWeight, total, 1e-9)
        assertEquals(120.0 * (1.0 - exp(-10.0 / 60.0)), stayWeight, 1e-9)
    }

    @Test
    fun twoStaysAt120mAwayStaySeparateBut70mAwayClusterWithWeightSum() {
        fun twoStays(distanceM: Double): Pair<List<TrackPoint>, Double> {
            val dLat = distanceM / 111_320.0
            val out = ArrayList<TrackPoint>()
            // 第一段 10 分钟停留
            for (m in 0..10) out += p(30.0, 104.0, m * 60L, acc = 10.0)
            // 间隔 11 分钟（> 10 分钟停留最大间隔，<=30 分钟链接最大间隔），第二段 10 分钟停留
            for (m in 0..10) out += p(30.0 + dLat, 104.0, (21 + m) * 60L, acc = 10.0)
            return Pair(out, dLat)
        }
        val far = build(twoStays(120.0).first)
        assertEquals(2, far.diagnostics.stayCount)
        assertEquals(2, far.diagnostics.stayClusterCount)
        val farStay = 120.0 * (1.0 - exp(-10.0 / 60.0))
        assertEquals(2 * farStay + 10.0, far.totalWeight(HeatBand.STREET), 1e-9)

        val near = build(twoStays(70.0).first)
        assertEquals(2, near.diagnostics.stayCount)
        assertEquals(1, near.diagnostics.stayClusterCount)
        val nearClusters = near.stayClustersSnapshot()
        assertEquals(1, nearClusters.size)
        assertEquals(2 * farStay, nearClusters.single().rawWeight, 1e-9)
        assertEquals(2 * farStay + 10.0, near.totalWeight(HeatBand.STREET), 1e-9)
    }

    @Test
    fun segmentBreakLongGapAndJumpRules() {
        // >30 分钟断段：两个孤立点
        val gap = build(listOf(p(30.0, 104.0, 0), p(30.0, 104.0, 31 * 60)))
        assertEquals(0, gap.diagnostics.movementLinkCount)
        assertEquals(2, gap.diagnostics.isolatedPointCount)
        assertEquals(0.5, gap.totalWeight(HeatBand.STREET), 1e-9)

        // segment 不同：即使 1 分钟也断段
        val seg = build(listOf(p(30.0, 104.0, 0, segment = "a"), p(30.0, 104.0, 60, segment = "b")))
        assertEquals(0, seg.diagnostics.movementLinkCount)
        assertEquals(2, seg.diagnostics.isolatedPointCount)

        // 速度 >950 km/h 跳点：剔除后端点
        val jump = build(listOf(p(30.0, 104.0, 0), p(31.0, 104.0, 60)))
        assertEquals(1, jump.diagnostics.jumpExcludedCount)
        assertEquals(1, jump.diagnostics.validRecordCount)
        assertEquals(0, jump.diagnostics.movementLinkCount)
        assertEquals(1, jump.diagnostics.isolatedPointCount)

        // 离开 3km/30s（360km/h）后立即回到原位：无法延续的高速漂移点被剔除
        val drift = build(listOf(p(30.0, 104.0, 0), p(30.027, 104.0, 30), p(30.0, 104.0, 60)))
        assertEquals(1, drift.diagnostics.jumpExcludedCount)
        assertEquals(2, drift.diagnostics.validRecordCount)
        // 13 km / 60 s = 780 km/h，位移 >=5 km：合法飞行移动
        val flight = build(listOf(p(30.0, 104.0, 0), p(30.117, 104.0, 60)))
        assertEquals(0, flight.diagnostics.jumpExcludedCount)
        assertEquals(1, flight.diagnostics.movementLinkCount)
        assertEquals(1.0, flight.totalWeight(HeatBand.STREET), 1e-9)
    }

    @Test
    fun highSpeedSequencesAreKeptWithoutJumpExclusion() {
        fun latStep(km: Double) = km * 0.01 / haversineKm(30.0, 104.0, 30.01, 104.0)
        val hsr = (0 until 6).map { i ->
            p(30.0 + i * latStep(350.0 * 5.0 / 3600.0), 104.0, i * 5L)
        }
        val hsrScene = build(hsr)
        assertEquals(0, hsrScene.diagnostics.jumpExcludedCount)
        assertEquals(6, hsrScene.diagnostics.validRecordCount)
        assertEquals(1, hsrScene.diagnostics.segmentCount)
        assertEquals(5, hsrScene.diagnostics.movementLinkCount)

        val plane = (0 until 6).map { i ->
            p(30.0 + i * latStep(900.0 * 5.0 / 3600.0), 104.0, i * 5L)
        }
        val planeScene = build(plane)
        assertEquals(0, planeScene.diagnostics.jumpExcludedCount)
        assertEquals(6, planeScene.diagnostics.validRecordCount)
        assertEquals(5, planeScene.diagnostics.movementLinkCount)

        val windy = (0 until 6).map { i ->
            p(30.0 + i * latStep(1000.0 * 5.0 / 3600.0), 104.0, i * 5L)
        }
        val windyScene = build(windy)
        assertEquals(0, windyScene.diagnostics.jumpExcludedCount)
        assertEquals(6, windyScene.diagnostics.validRecordCount)
        assertEquals(5, windyScene.diagnostics.movementLinkCount)
    }

    @Test
    fun duplicateCoordinateAndTimestampDoNotAddRawCountOrWeight() {
        val pts = listOf(
            p(30.0, 104.0, 0),
            p(30.0, 104.0, 0),
            p(30.0, 104.0, 0),
            p(30.5, 104.5, 0),
            p(30.6, 104.6, 0)
        )
        val scene = build(pts)
        val d = scene.diagnostics
        assertEquals(2, d.duplicateExactCount)
        assertEquals(2, d.duplicateTimeCount)
        assertEquals(1, d.validRecordCount)
        assertEquals(1, d.isolatedPointCount)
        assertEquals(0.25, scene.totalWeight(HeatBand.STREET), 1e-9)
        // 同一时间不同坐标确定性地保留 lat/lng 较小者，与输入顺序无关
        val reversed = build(pts.reversed())
        assertEquals(d, reversed.diagnostics)
        assertEquals(30.0, reversed.clustersSnapshot(HeatBand.STREET).single().lat, 1e-9)
    }

    @Test
    fun inputOrderRandomizationIsDeterministic() {
        val pts = ArrayList<TrackPoint>()
        // 移动段
        for (i in 0..30) pts += p(30.0 + i * 0.0005, 104.0 + i * 0.0005, i.toLong() * 60, acc = if (i % 3 == 0) 0.0 else 10.0)
        // 两次停留（不同位置）
        for (m in 0..10) pts += p(30.5, 104.5, (40 + m).toLong() * 60, acc = null)
        for (m in 0..10) pts += p(30.502, 104.5, (70 + m).toLong() * 60, acc = 25.0)
        // 重复、未知类型
        pts += p(30.0, 104.0, 0, acc = 0.0)
        pts += p(30.1, 104.1, 20 * 60, acc = 10.0, kind = KIND_UNKNOWN)
        pts += p(30.1, 104.1, 20 * 60, acc = 10.0, kind = KIND_PHOTO)
        val base = build(pts)
        val rnd = Random(20261230)
        repeat(4) {
            val shuffled = pts.shuffled(rnd)
            val other = build(shuffled)
            assertEquals(base.diagnostics, other.diagnostics)
            assertEquals(base.staysSnapshot().size, other.staysSnapshot().size)
            assertEquals(base.totalWeight(HeatBand.STREET), other.totalWeight(HeatBand.STREET), 1e-9)
            assertEquals(base.totalWeight(HeatBand.REGION), other.totalWeight(HeatBand.REGION), 1e-9)
            val a = base.clustersSnapshot(HeatBand.STREET)
            val b = other.clustersSnapshot(HeatBand.STREET)
            assertEquals(a.size, b.size)
            for (i in a.indices) {
                assertEquals(a[i].lat, b[i].lat, 1e-12)
                assertEquals(a[i].lng, b[i].lng, 1e-12)
                assertEquals(a[i].rawWeight, b[i].rawWeight, 1e-9)
            }
        }
    }

    @Test
    fun yearFilterUsesProvidedTimeZoneAndFallsBackToNullTimeDiagnostics() {
        val a = Instant.parse("2024-12-31T16:30:00Z").toEpochMilli()
        val b = Instant.parse("2024-12-31T17:00:00Z").toEpochMilli()
        val pts = listOf(
            p(30.0, 104.0, time = a, acc = 10.0),
            p(30.001, 104.0, time = b, acc = 10.0),
            p(30.002, 104.0, time = null, acc = 10.0)
        )
        val utc2025 = GpsActivityHeatScene.build(pts, 2025, utc, HeatProfile.DEFAULT)
        assertEquals(0, utc2025.diagnostics.validRecordCount)
        assertEquals(2, utc2025.diagnostics.yearExcludedCount)
        assertEquals(1, utc2025.diagnostics.untimedCount)
        val shanghai2025 = GpsActivityHeatScene.build(pts, 2025, ZoneId.of("Asia/Shanghai"), HeatProfile.DEFAULT)
        assertEquals(2, shanghai2025.diagnostics.validRecordCount)
        assertEquals(0, shanghai2025.diagnostics.yearExcludedCount)
        assertEquals(1, shanghai2025.diagnostics.untimedCount)
    }

    @Test
    fun highLatitudeAndDatelineInterpolationStaysNearDateLineAndUsesLatitudeScaledStep() {
        val pts = listOf(
            p(75.0, 179.9, 0, acc = 10.0),
            p(75.0, -179.9, 600, acc = 10.0)
        )
        val scene = build(pts)
        assertEquals(0, scene.diagnostics.stayCount)
        assertEquals(1, scene.diagnostics.movementLinkCount)
        val total = scene.totalWeight(HeatBand.STREET)
        assertEquals(10.0, total, 1e-9)
        val samples = scene.clustersSnapshot(HeatBand.STREET)
        assertTrue(samples.all { it.lng > 179.5 || it.lng < -179.5 })
        assertTrue(samples.any { it.lng > 179.9 })
        assertTrue(samples.any { it.lng < -179.9 })
        assertTrue(samples.any { abs(abs(it.lng) - 180.0) < 0.2 })
        assertTrue(gpsStepMeters(HeatBand.STREET, 75.0) < gpsStepMeters(HeatBand.STREET, 0.0))
    }

    @Test
    fun over20kFeaturesAggregatesWithoutTruncationAndConservesTotalWeight() {
        val cols = 205
        val rows = 100 // 20,500 isolated GPS records
        val pts = ArrayList<TrackPoint>(cols * rows)
        var idx = 0
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val lat = 30.0 + r * 0.00005
                val lng = 104.0 + c * 0.00005
                pts += p(lat, lng, idx.toLong(), acc = 10.0, segment = "seg$idx")
                idx++
            }
        }
        val scene = build(pts)
        val d = scene.diagnostics
        assertEquals(20_500, d.inputTrackCount)
        assertEquals(20_500, d.validRecordCount)
        assertEquals(20_500, d.isolatedPointCount)
        val expectedWeight = 20_500 * 0.25
        assertTrue(scene.contributionCountBeforeBudget(HeatBand.STREET) > 20_000)
        assertTrue(scene.contributionCount(HeatBand.STREET) <= 20_000)
        assertTrue(scene.effectiveAggM(HeatBand.STREET) >= 8.0)
        assertEquals(expectedWeight, scene.totalWeight(HeatBand.STREET), 1e-6)
        assertEquals(expectedWeight, scene.totalWeight(HeatBand.WORLD), 1e-6)
        assertEquals(20_500, scene.viewportStats(null).rawCount)
    }

    @Test
    fun viewportStatsUseRawValidRecordsNotNormalizedAggregatedWeights() {
        val pts = ArrayList<TrackPoint>()
        for (i in 0..99) {
            pts += p(30.0 + i * 0.001, 104.0, i * 3600L, acc = 10.0, segment = "s$i")
        }
        val scene = build(pts)
        val subset = GeoBounds(minLat = 30.02, maxLat = 30.05, minLng = 103.9, maxLng = 104.1)
        val stats = scene.viewportStats(subset)
        // lat 30.020..30.050 包含 i=20..50 共 31 条
        assertEquals(31, stats.rawCount)
        assertEquals(t0 + 20 * 3600_000L, stats.earliestMs)
        assertEquals(t0 + 50 * 3600_000L, stats.latestMs)
        assertEquals(100, scene.viewportStats(null).rawCount)
        val rendered = scene.renderForViewport(HeatBand.WORLD, subset, "k")
        assertEquals(31, rendered.stats.rawCount)
        assertEquals(31, rendered.stats.rawCount)
        assertTrue(rendered.featureCount <= rendered.contributionTotal)
        assertEquals(100, rendered.sceneValidCount)
    }

    @Test
    fun normalizationStableAcrossViewportAndBandsAndCacheKeyIncludesGpsFields() {
        val pts = ArrayList<TrackPoint>()
        for (m in 0..120) pts += p(30.0, 104.0, m * 60L, acc = 10.0)
        val scene = build(pts)
        val before = scene.clustersSnapshot(HeatBand.CITY)
        assertTrue(before.isNotEmpty())
        assertTrue(before.all { it.normalizedWeight in 0.0..1.0 })
        // 同点高频停留的相对热度最高，归一化后应接近最高色阶（P95 核密度归一化，权重上限 1.0）
        assertTrue("max=${before.maxOf { it.normalizedWeight }}", before.maxOf { it.normalizedWeight } > 0.5)
        assertTrue(scene.wRef >= 15.0)
        scene.renderForViewport(HeatBand.CITY, GeoBounds(29.0, 31.0, 103.0, 105.0), "a")
        scene.renderForViewport(HeatBand.WORLD, null, "b")
        val after = scene.clustersSnapshot(HeatBand.CITY)
        assertEquals(before.size, after.size)
        for (i in before.indices) {
            assertEquals(before[i].normalizedWeight, after[i].normalizedWeight, 0.0)
        }
        val bounds = GeoBounds(29.0, 31.0, 103.0, 105.0)
        val k1 = HeatCacheKey.gps(2025, 7, HeatBand.CITY, HeatViewport.quantize(bounds, HeatBand.CITY, 0.25), "9.5")
        val k2 = HeatCacheKey.gps(2025, 7, HeatBand.CITY, HeatViewport.quantize(bounds, HeatBand.CITY, 0.25), "9.5")
        val k3 = HeatCacheKey.gps(2024, 7, HeatBand.CITY, HeatViewport.quantize(bounds, HeatBand.CITY, 0.25), "9.5")
        val k4 = HeatCacheKey.gps(2025, 8, HeatBand.CITY, HeatViewport.quantize(bounds, HeatBand.CITY, 0.25), "9.5")
        val k5 = HeatCacheKey.gps(null, 7, HeatBand.CITY, HeatViewport.quantize(bounds, HeatBand.CITY, 0.25), "9.5")
        val k6 = HeatCacheKey.gps(2025, 7, HeatBand.REGION, HeatViewport.quantize(bounds, HeatBand.REGION, 0.25), "6.5")
        val k7 = HeatCacheKey.gps(2025, 7, HeatBand.CITY, HeatViewport.quantize(GeoBounds(28.0, 31.0, 103.0, 105.0), HeatBand.CITY, 0.25), "9.5")
        assertEquals(k1, k2)
        assertTrue(k1.startsWith("GPS|year=2025|band=city|z=9.5|v=7|vp="))
        assertNotEquals(k1, HeatCacheKey.gps(2025, 7, HeatBand.CITY, HeatViewport.quantize(bounds, HeatBand.CITY, 0.25), "9.6"))
        assertNotEquals(k1, k3)
        assertNotEquals(k1, k4)
        assertNotEquals(k1, k5)
        assertNotEquals(k1, k6)
        assertNotEquals(k1, k7)
        assertEquals(HeatMode.GPS, HeatMode.remembered("gps"))
        assertEquals(HeatMode.H3, HeatMode.remembered("invalid"))
    }

    @Test
    fun displayGainAndGammaAreContinuousAcrossZoomAndScaleRendersFinerAtHigherZoom() {
        val profile = HeatProfile.DEFAULT
        // 显示权重指数固定，颜色强度改由屏幕空间核密度的 P95 相对归一化决定，不再有随 zoom 变化的 gain/gamma。
        assertEquals(0.6, profile.gpsWeightGamma, 1e-12)
        assertEquals(1.4, profile.gpsDensityP95Target, 1e-12)

        fun route(): List<TrackPoint> = (0..60).map { i ->
            p(30.0 + i * 0.0002, 104.0 + i * 0.0002, i * 5L, acc = 10.0)
        }
        val scene = build(route())
        val bounds = GeoBounds(29.0, 31.0, 103.0, 105.0)
        val r80 = scene.renderForViewport(HeatBand.CITY, bounds, "z80", zoom = 8.0)
        val r130 = scene.renderForViewport(HeatBand.CITY, bounds, "z130", zoom = 13.0)
        val re = Regex("\"w\":([0-9.eE+-]+)")
        fun weightSum(json: String): Double = re.findAll(json).sumOf { it.groupValues[1].toDouble() }
        val w80 = weightSum(r80.json)
        val w130 = weightSum(r130.json)
        assertTrue(w80 > 0.0 && w130 > 0.0)
        // 连续缩放：更高 zoom 选择更细的聚合尺度，渲染特征更多、聚合距离更小；统计口径不变。
        assertTrue("agg80=${r80.effectiveAggM} agg130=${r130.effectiveAggM}", r130.effectiveAggM < r80.effectiveAggM)
        assertTrue("f80=${r80.featureCount} f130=${r130.featureCount}", r130.featureCount >= r80.featureCount)
        assertEquals(r80.stats, r130.stats)
        // 同一 zoom 重复渲染结果稳定；聚合结果与渲染结果一致
        val r80again = scene.renderForViewport(HeatBand.CITY, bounds, "z80b", zoom = 8.0)
        assertEquals(r80.json, r80again.json)
        assertEquals(r80.featureCount, r80again.featureCount)
        assertEquals(r80.effectiveAggM, r80again.effectiveAggM, 0.0)
        assertEquals(scene.clustersSnapshot(HeatBand.CITY).map { it.lat to it.lng }, scene.clustersSnapshot(HeatBand.CITY).map { it.lat to it.lng })
    }


    @Test
    fun highZoomViewportUsesLocalTargetScaleInsteadOfGlobalBudgetCoarsening() {
        // 25,600 个孤立贡献点铺成约 60 m 间隔网格：全局 STREET 50 m 聚类超过 20k，预算会把聚合尺度翻倍；
        // 小视口子集不足 20k，应该保持 50 m 目标尺度，而不是被全国长尾样本粗化。
        val pts = ArrayList<TrackPoint>(25_600)
        var idx = 0
        for (r in 0 until 160) {
            for (c in 0 until 160) {
                pts += p(29.0 + r * 0.0006, 106.0 + c * 0.0006, idx.toLong(), acc = 10.0, segment = "seg$idx")
                idx++
            }
        }
        val scene = build(pts)
        assertEquals(25_600, scene.diagnostics.validRecordCount)
        assertEquals(25_600 * 0.25, scene.totalWeight(HeatBand.STREET), 1e-6)
        assertTrue(scene.contributionCount(HeatBand.STREET) <= 20_000)
        val globalAgg = scene.effectiveAggM(HeatBand.STREET)
        assertTrue("global budget should coarsen above target: $globalAgg", globalAgg > 50.0)

        val view = GeoBounds(29.0, 29.03, 106.0, 106.03)
        val local = scene.renderForViewport(HeatBand.STREET, view, "local", zoom = 13.0)
        assertEquals(50.0, local.effectiveAggM, 1e-9)
        assertTrue(local.featureCount in 500..20_000)
        assertEquals(25_600, local.sceneValidCount)
        val re = Regex("\"w\":([0-9.eE+-]+)")
        val ws = re.findAll(local.json).map { it.groupValues[1].toDouble() }.toList()
        assertEquals(local.featureCount, ws.size)
        assertTrue(ws.all { it >= 0.0 && it <= 1.0 })
        assertTrue(ws.any { it > 0.05 })

        // 空白视口没有特征；平移回来结果确定稳定（相同视口缓存/重算一致）。
        val empty = scene.renderForViewport(HeatBand.STREET, GeoBounds(31.0, 31.02, 108.0, 108.02), "empty", zoom = 13.0)
        assertEquals(0, empty.featureCount)
        val again = scene.renderForViewport(HeatBand.STREET, view, "local2", zoom = 13.0)
        assertEquals(local.json, again.json)
        assertEquals(local.effectiveAggM, again.effectiveAggM, 0.0)
    }

}
