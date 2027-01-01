// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.app.Application
import com.timelinevoyager.app.data.KIND_PHOTO
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.KIND_WAYPOINT
import com.timelinevoyager.app.data.TrackPoint
import com.timelinevoyager.app.domain.Band
import com.timelinevoyager.app.domain.LineRule
import com.timelinevoyager.app.domain.LineRules
import com.timelinevoyager.app.domain.StatsEngine
import com.timelinevoyager.app.domain.haversineKm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

/** 阶段三补测（A-11）：断线规则、统计口径与地理区域估计的边界与参考数据交叉验证。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StatsAndLineRulesSuite {
    private val base = 1_700_000_000_000L

    private fun pt(
        lat: Double,
        lng: Double,
        time: Long?,
        segment: String? = "s1",
        kind: String = KIND_TRACK,
        name: String? = null
    ) = TrackPoint(lat, lng, time, name, null, null, null, kind, segment, null)

    // ---------------- 距离参考值交叉验证 ----------------

    @Test fun haversineMatchesIndependentReferenceDistances() {
        // 1° 纬度 ≈ 111.19 km；赤道 1° 经度 ≈ 111.19 km；重庆附近 0.01° 纬度 ≈ 1.112 km
        assertEquals(111.19, haversineKm(0.0, 0.0, 1.0, 0.0), 0.05)
        assertEquals(111.19, haversineKm(0.0, 0.0, 0.0, 1.0), 0.05)
        assertEquals(1.112, haversineKm(29.5, 106.5, 29.51, 106.5), 0.005)
        // 经度随纬度余弦缩短：cos(60°)=0.5 → 60°N 处 1° 经度 ≈ 55.6 km
        assertEquals(55.6, haversineKm(60.0, 0.0, 60.0, 1.0), 0.2)
        assertEquals(0.0, haversineKm(29.5, 106.5, 29.5, 106.5), 0.0)
        // 跨 180° 经线（最短弧）仍为约 111 km/° 尺度而非绕地球
        assertTrue(haversineKm(0.0, 179.5, 0.0, -179.5) < 120.0)
    }

    // ---------------- 断线规则 ----------------

    @Test fun lineRuleJsonRoundTripDefaultsFallbackAndDescribe() {
        assertEquals(LineRules.DEFAULTS, LineRule.fromJson(LineRules.DEFAULTS.toJsonString()))
        assertEquals(LineRule(), LineRule.fromJson(null))
        assertEquals(LineRule(), LineRule.fromJson("{corrupt"))
        assertEquals(LineRule(), LineRule.fromJson("[1,2,3]"))
        // 负值/非有限值回退默认
        val neg = """{"enabled":false,"maxGapMin":-1,"maxDistKm":"NaN","maxSpeedKmh":-5,"noTimeIsolated":false,"allowRail":false,"rail":{"minKm":-2,"maxKm":-1,"minSpeed":-1,"maxSpeed":-1,"maxGapMin":-1}}"""
        val r = LineRule.fromJson(neg)
        assertFalse(r.enabled)
        assertEquals(5.0, r.maxGapMin, 0.0)
        assertEquals(80.0, r.maxDistKm, 0.0)
        assertEquals(300.0, r.maxSpeedKmh, 0.0)
        assertFalse(r.noTimeIsolated)
        assertFalse(r.allowRail)
        assertEquals(LineRule().rail, r.rail)
        assertTrue(LineRule.fromJson("{\"maxGapMin\":10}").describe().contains("间隔≤10分"))
        assertTrue(LineRules.ALL.describe() == "全部连线")
        assertTrue(LineRules.STRICT.describe().contains("保留") == false)
    }

    @Test fun shouldConnectHardRulesAndThresholds() {
        val near = pt(29.5, 106.5, base)
        val nearNext = pt(29.501, 106.5, base + 60_000L) // ~111m / 1min ≈ 6.7km/h
        assertTrue(LineRules.shouldConnect(near, nearNext))

        // 照片/到访点永不连线
        assertFalse(LineRules.shouldConnect(near, nearNext.copy(kind = KIND_PHOTO)))
        assertFalse(LineRules.shouldConnect(near.copy(kind = KIND_WAYPOINT), nearNext))
        assertFalse(LineRules.shouldConnect(near.copy(kind = KIND_PHOTO), nearNext.copy(kind = KIND_PHOTO), LineRules.ALL))
        // 不同分段不连线（即使 ALL）
        assertFalse(LineRules.shouldConnect(near, nearNext.copy(segment = "s2"), LineRules.ALL))
        // ALL：同段忽略时间/距离/速度
        assertTrue(LineRules.shouldConnect(near, pt(40.0, 120.0, base + 999_999_999L), LineRules.ALL))
        // 无时间点：默认不连；关闭后按最大单段距离判断
        val untimed = pt(29.5, 106.5, null)
        assertFalse(LineRules.shouldConnect(untimed, nearNext))
        val noTimeAllow = LineRule(enabled = true, noTimeIsolated = false, maxDistKm = 10.0)
        assertTrue(LineRules.shouldConnect(untimed, nearNext, noTimeAllow))
        assertFalse(LineRules.shouldConnect(untimed, pt(30.0, 106.5, base + 60_000L), noTimeAllow))
        // 间隔超限 → 断
        assertFalse(LineRules.shouldConnect(near, nearNext.copy(time = base + 6 * 60_000L)))
        // 距离/时间超限且不满足高铁/飞机/汽车任一例外（约 100km / 5h = 20km/h）→ 断
        assertFalse(LineRules.shouldConnect(near, pt(29.5 + 0.9, 106.5, base + 300 * 60_000L)))
        // 速度超限（base maxSpeed 300）：10km / 1min = 600km/h；
        // rail 超过 360km/h、flight 未达 400km 且未达 700km/h 巡航短步门槛、car 超过 130km/h → false
        assertFalse(LineRules.shouldConnect(near, pt(29.5 + 0.09, 106.5, base + 60_000L)))
    }

    @Test fun defaultRuleConnectsHighSpeedRailAndCruiseFlightShortSteps() {
        val a = pt(29.5, 106.5, base)
        fun latForKm(km: Double): Double = 29.5 + km * 0.01 / haversineKm(29.5, 106.5, 29.51, 106.5)
        // 350 km/h × 5s ≈ 486m（<5km 且 <30km）：应通过高铁例外连接
        val hsrStep = ab(350.0, 5.0)
        assertTrue("350km/h 5秒高铁步应连线", LineRules.shouldConnect(a, pt(latForKm(hsrStep), 106.5, base + 5_000L)))
        // 隧道 17km / 3min ≈ 340km/h：应通过高铁例外连接
        assertTrue(LineRules.shouldConnect(a, pt(latForKm(17.0), 106.5, base + 180_000L)))
        // 缺口超过 5min 且距离不足 30km：17km / 5.1min ≈ 200km/h，由无最小距离门槛的高铁例外兜底
        assertTrue(LineRules.shouldConnect(a, pt(latForKm(17.0), 106.5, base + 306_000L)))
        // 900 km/h × 5s = 1.25km 巡航飞机短步：保留
        assertTrue(LineRules.shouldConnect(a, pt(latForKm(1.25), 106.5, base + 5_000L)))
        // 顺风 1000 km/h × 5s ≈ 1.39km：不再被 950 上限丢掉
        assertTrue(LineRules.shouldConnect(a, pt(latForKm(1000.0 * 5.0 / 3600.0), 106.5, base + 5_000L)))
    }

    private fun ab(speedKmh: Double, seconds: Double): Double = speedKmh * seconds / 3600.0

    @Test fun shouldConnectAllowsConfiguredBandsAndRejectsInvalidBands() {
        val a = pt(29.5, 106.5, base)
        // 高铁：~100km / 30min = 200km/h，落在 rail band (30..600km, 120..360km/h, ≤240min)
        val railB = pt(29.5 + 0.9, 106.5, base + 30 * 60_000L)
        assertTrue(LineRules.shouldConnect(a, railB))
        // 飞机：~1500km / 120min = 750km/h，flight band (400..4000km, 250..950km/h, ≤480min)
        val flightB = pt(29.5 + 13.5, 106.5, base + 120 * 60_000L)
        assertTrue(LineRules.shouldConnect(a, flightB))
        // 汽车长段：~100km / 60min = 100km/h，car band (30..600km, 25..130km/h, ≤240min)
        val carB = pt(29.5 + 0.9, 106.5, base + 60 * 60_000L)
        assertTrue(LineRules.shouldConnect(a, carB))
        // 严格档关闭全部例外
        assertFalse(LineRules.shouldConnect(a, railB, LineRules.STRICT))
        assertFalse(LineRules.shouldConnect(a, flightB, LineRules.STRICT))
        assertFalse(LineRules.shouldConnect(a, carB, LineRules.STRICT))
        // 非法 band（max < min）不生效
        val badBand = Band(minKm = 50.0, maxKm = 10.0, minSpeed = 10.0, maxSpeed = 100.0, maxGapMin = 120.0)
        val custom = LineRule(maxSpeedKmh = 100.0, allowRail = true, rail = badBand, allowFlight = false, allowCar = false)
        assertFalse(LineRules.shouldConnect(a, pt(29.5 + 0.09, 106.5, base + 30 * 60_000L), custom))
        // 关闭规则：保持基础阈值
        val off = LineRule(enabled = false)
        assertTrue(LineRules.shouldConnect(a, pt(29.5 + 0.09, 106.5, base + 60_000L), off))
    }

    @Test fun buildRunsSkipsDiscreteSplitsAndSamplesWithEndpoints() {
        val pts = listOf(
            pt(29.5, 106.5, base),
            pt(29.501, 106.5, base + 60_000L),
            pt(29.502, 106.5, base + 120_000L, kind = KIND_PHOTO), // 离散点不参与也不打断
            pt(29.503, 106.5, base + 180_000L),
            pt(29.504, 106.5, base + 240_000L, kind = KIND_WAYPOINT),
            pt(40.0, 120.0, base + 10 * 3_600_000L) // 断点，孤立点不成段
        )
        val runs = LineRules.buildRuns(pts)
        assertEquals(1, runs.size)
        assertEquals(3, runs[0].size)
        assertTrue(runs[0].none { it.isDiscrete })

        // maxPoints 抽样：均匀步长且保留首尾
        val many = (0 until 10).map { pt(29.5 + it * 0.0005, 106.5, base + it * 10_000L) }
        val sampled = LineRules.buildRuns(many, LineRules.ALL, maxPoints = 4).single()
        assertEquals(many.first(), sampled.first())
        assertEquals(many.last(), sampled.last())
        assertTrue(sampled.size in 2..5)

        assertTrue(LineRules.buildRuns(emptyList()).isEmpty())
        assertTrue(LineRules.buildRuns(listOf(pt(29.5, 106.5, base))).isEmpty())
        assertTrue(LineRules.buildRuns(listOf(pt(29.5, 106.5, null), pt(29.6, 106.5, null))).isEmpty())
    }

    // ---------------- 统计 ----------------

    @Test fun totalDistanceIgnoresDiscreteSegmentsAndTinyMoves() {
        val pts = listOf(
            pt(29.5, 106.5, base),
            pt(29.51, 106.5, base + 60_000L), // ~1.112 km
            pt(29.510001, 106.5, base + 70_000L), // <0.01km 不计
            pt(29.612, 106.5, base + 80_000L, kind = KIND_PHOTO), // 离散点
            pt(29.62, 106.5, base + 120_000L, kind = KIND_WAYPOINT),
            pt(29.62, 106.5, base + 180_000L) // 与上一点同类但离散点不连
        )
        val d = StatsEngine.totalDistance(pts)
        assertEquals(1.112, d, 0.01)
        assertEquals(0.0, StatsEngine.totalDistance(emptyList()), 0.0)
        // 不同分段不累加
        val split = listOf(pt(29.5, 106.5, base, "a"), pt(29.51, 106.5, base + 60_000L, "b"))
        assertEquals(0.0, StatsEngine.totalDistance(split), 0.0)
        // 关闭全部连线（ALL）对同段轨迹点不再按间隔/速度断线，但照片/到访点仍被排除
        val all = LineRules.ALL
        assertTrue(StatsEngine.totalDistance(pts, rule = all) > 10.0)
    }

    @Test fun speedStatsPlausibleRulesAndSamples() {
        val pts = listOf(
            pt(29.5, 106.5, base),
            pt(29.51, 106.5, base + 60_000L) // 1.112km/min = 66.7 km/h
        )
        val s = StatsEngine.speedStats(pts)
        assertEquals(1, s.samples)
        assertEquals(66.7, s.avgKmh, 0.5)
        assertEquals(66.7, s.maxKmh, 0.5)
        // 不足两点/全离散 → 0 样本
        assertEquals(0, StatsEngine.speedStats(listOf(pt(29.5, 106.5, base))).samples)
        assertEquals(0, StatsEngine.speedStats(listOf(pt(29.5, 106.5, base), pt(29.51, 106.5, base + 60_000L, kind = KIND_PHOTO))).samples)
        // 高速短步不再仅凭 300/5 判漂移；只拒绝超物理上限与超长间隔
        assertTrue(StatsEngine.isPlausibleSpeed(0.486, 5.0 / 60.0, 350.0))
        assertTrue(StatsEngine.isPlausibleSpeed(10.0, 1.0, 1000.0))
        assertFalse(StatsEngine.isPlausibleSpeed(10.0, 1.0, 1300.0))
        assertFalse(StatsEngine.isPlausibleSpeed(10.0, 600.0, 1.0))
        assertFalse(StatsEngine.isPlausibleSpeed(0.0, 1.0, 0.0))
        assertTrue(StatsEngine.isPlausibleSpeed(10.0, 10.0, 60.0))
    }

    @Test fun highSpeedContinuityCountsDistanceAndSpeedWhileDriftIsRemoved() {
        fun latStep(km: Double) = km * 0.01 / haversineKm(29.5, 106.5, 29.51, 106.5)
        // 高铁 350km/h × 5s × 4 步：4 × 0.486km ≈ 1.944km
        val hsr = (0 until 5).map { i ->
            pt(29.5 + i * latStep(350.0 * 5.0 / 3600.0), 106.5, base + i * 5_000L)
        }
        val hsrDist = StatsEngine.totalDistance(hsr)
        assertEquals(4 * 350.0 * 5.0 / 3600.0, hsrDist, 0.03)
        val hsrSpeed = StatsEngine.speedStats(hsr)
        assertEquals(4, hsrSpeed.samples)
        assertEquals(350.0, hsrSpeed.avgKmh, 3.0)
        assertEquals(350.0, hsrSpeed.maxKmh, 3.0)
        // 飞机 900km/h × 5s（1.25km/步）
        val plane = (0 until 5).map { i ->
            pt(29.5 + i * latStep(900.0 * 5.0 / 3600.0), 106.5, base + i * 5_000L)
        }
        assertEquals(5.0, StatsEngine.totalDistance(plane), 0.05)
        assertEquals(900.0, StatsEngine.speedStats(plane).avgKmh, 6.0)
        // 真漂移：离开 3km / 30s 后立即回到原位，剔除中间跳点，不计里程与速度
        val drift = listOf(
            pt(29.5, 106.5, base),
            pt(29.5 + latStep(3.0), 106.5, base + 30_000L),
            pt(29.5, 106.5, base + 60_000L)
        )
        assertEquals(0.0, StatsEngine.totalDistance(drift), 1e-6)
        assertEquals(0, StatsEngine.speedStats(drift).samples)
    }

    @Test fun computeSummaryCountsDistanceDaysRegionsAndYears() {
        val day1 = 1_767_323_045_000L // 2026-01-02T03:04:05Z
        val pts = listOf(
            pt(29.5, 106.5, day1, name = "重庆"),
            pt(29.51, 106.5, day1 + 60_000L),
            pt(29.52, 106.5, day1 + 10 * 60_000L), // 10min 间隔超过默认 5min → 里程只算前一段？默认 maxGap 5 → 断
            pt(29.52, 106.5, day1 + 20 * 60_000L, kind = KIND_PHOTO),
            pt(29.52, 106.5, day1 + 30 * 60_000L, kind = KIND_WAYPOINT),
            TrackPoint(29.52, 106.5, null, kind = KIND_TRACK, segment = "s1")
        )
        val s = StatsEngine.compute(pts)
        assertEquals(6, s.totalPoints)
        assertEquals(5, s.timedPoints)
        assertEquals(1, s.untimedPoints)
        assertEquals(1, s.photoPoints)
        assertEquals(1, s.waypointPoints)
        assertEquals(1, s.activeDays)
        assertEquals(1, s.regionCount)
        assertEquals("亚洲", s.regions.first().region)
        assertEquals("中国及东亚", s.regions.first().subregion)
        assertEquals(5, s.regions.first().count)
        assertEquals(day1, s.startTime)
        assertEquals(day1 + 30 * 60_000L, s.endTime)
        // 仅前两点连续（1.112km），第三点 10min 间隔断开且后续离散/跨段不计入
        assertEquals(1.112, s.totalDistanceKm, 0.01)
        assertEquals(1, s.years.size)
        assertEquals(2026, s.years[0].year)
        assertEquals(5, s.years[0].points)
        assertEquals(1.112, s.years[0].distanceKm, 0.01)
        // 空输入
        val empty = StatsEngine.compute(emptyList())
        assertEquals(0, empty.totalPoints)
        assertEquals(0.0, empty.totalDistanceKm, 0.0)
        // 全部无时间
        val untimedOnly = StatsEngine.compute(listOf(TrackPoint(29.5, 106.5, null), TrackPoint(29.6, 106.6, null, kind = KIND_PHOTO)))
        assertEquals(2, untimedOnly.totalPoints)
        assertEquals(0, untimedOnly.timedPoints)
        assertEquals(1, untimedOnly.photoPoints)
        assertEquals(0.0, untimedOnly.totalDistanceKm, 0.0)
    }

    @Test fun regionEstimationAndLocalizedLabels() {
        assertEquals("Asia", StatsEngine.estimateRegion(29.5, 106.5).region)
        assertEquals("China/East Asia", StatsEngine.estimateRegion(29.5, 106.5).subregion)
        assertEquals("Polar North", StatsEngine.estimateRegion(75.0, 10.0).region)
        assertEquals("Polar South", StatsEngine.estimateRegion(-65.0, 10.0).region)
        assertEquals("North America", StatsEngine.estimateRegion(45.0, -100.0).region)
        assertEquals("South America", StatsEngine.estimateRegion(-20.0, -60.0).region)
        assertEquals("Europe", StatsEngine.estimateRegion(50.0, 10.0).region)
        assertEquals("Africa", StatsEngine.estimateRegion(0.0, 20.0).region)
        assertEquals("Oceania", StatsEngine.estimateRegion(-30.0, 140.0).region)
        assertEquals("Unknown", StatsEngine.estimateRegion(0.0, -170.0).region)
        assertEquals("亚洲", StatsEngine.regionZh("Asia"))
        assertEquals("北极", StatsEngine.regionZh("Polar North"))
        assertEquals("其他", StatsEngine.regionZh("Whatever"))
        assertEquals("中国及东亚", StatsEngine.subregionZh("China/East Asia"))
        assertEquals("海洋或其他", StatsEngine.subregionZh("Nope"))
    }

    @Test fun frequentPlacesClustersByRadiusAndMinVisits() {
        val pts = (0 until 12).map { pt(29.5 + (it % 3) * 0.0001, 106.5, base + it * 1000L) } +
            (0 until 2).map { pt(30.5, 107.5, base + it * 1000L) }
        val clusters = StatsEngine.findFrequentPlaces(pts, radiusKm = 0.5, minVisits = 10)
        assertEquals(1, clusters.size)
        assertEquals(12, clusters.single().count)
        assertTrue(abs(clusters.single().lat - 29.5001) < 0.01)
        assertTrue(StatsEngine.findFrequentPlaces(pts, 0.5, minVisits = 13).isEmpty())
    }
}
