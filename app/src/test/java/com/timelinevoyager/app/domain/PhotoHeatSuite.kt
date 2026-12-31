package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.KIND_PHOTO
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.TrackPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.util.Collections
import java.util.Random

class PhotoHeatSuite {

    private val zone = ZoneId.of("Asia/Shanghai")
    private val t2024 = Instant.parse("2024-05-01T12:00:00Z").toEpochMilli()
    private val t2025 = Instant.parse("2025-06-01T12:00:00Z").toEpochMilli()
    private val baseLat = 30.5728
    private val baseLng = 104.0668

    private fun photo(
        lat: Double = baseLat,
        lng: Double = baseLng,
        time: Long? = t2024,
        name: String? = null
    ) = TrackPoint(lat, lng, time, name = name, kind = KIND_PHOTO)

    private fun north(lat: Double, meters: Double): Double =
        lat + Math.toDegrees(meters / (EARTH_RADIUS_KM * 1000.0))

    private fun fullBounds() = null as GeoBounds?

    @Test
    fun singlePhotoKeepsRawCountAndNormalizedWeight() {
        val scene = PhotoHeatScene.build(listOf(photo()), null, zone, HeatProfile.DEFAULT)
        assertEquals(1, scene.rawCount)
        assertEquals(12.0, scene.wRef, 1e-9)
        for (band in HeatBand.entries) {
            assertEquals("band $band cluster count", 1, scene.clusterCount(band))
            val c = scene.clustersSnapshot(band).single()
            assertEquals(baseLat, c.lat, 1e-7)
            assertEquals(baseLng, c.lng, 1e-7)
            assertEquals(1.0, c.weight, 1e-9)
            assertEquals((1.0 / 12.0) * HeatProfile.DEFAULT.photoGain(band), c.normalizedWeight, 1e-9)
            assertEquals(1, c.rawCount)
        }
        val stats = scene.viewportStats(fullBounds())
        assertEquals(1, stats.rawCount)
        assertEquals(t2024, stats.earliestMs)
        assertEquals(t2024, stats.latestMs)
        val rendered = scene.renderForViewport(HeatBand.STREET, null, "k")
        assertEquals(1, rendered.featureCount)
        assertEquals(1, rendered.clusterTotal)
        assertEquals(1, rendered.stats.rawCount)
        assertTrue(rendered.json.contains("\"w\":0.083333"))
        assertTrue(rendered.json.contains("\"coordinates\":[104.0668000,30.5728000]"))
    }

    @Test
    fun sameLocation10_100_1000SeparatesRawCountFromSoftCappedWeight() {
        val expected = mapOf(
            10 to 10.0 / 12.0,
            100 to 1.0,
            1000 to 1.0
        )
        for ((n, norm) in expected) {
            val points = List(n) { photo() }
            val scene = PhotoHeatScene.build(points, null, zone, HeatProfile.DEFAULT)
            assertEquals("raw count $n", n, scene.rawCount)
            assertEquals("stats raw count $n", n, scene.viewportStats(fullBounds()).rawCount)
            for (band in HeatBand.entries) {
                assertEquals("$n photos should form one cluster in $band", 1, scene.clusterCount(band))
                val c = scene.clustersSnapshot(band).single()
                assertEquals(baseLat, c.lat, 1e-7)
                assertEquals(baseLng, c.lng, 1e-7)
                assertEquals("raw cluster count $n", n, c.rawCount)
                assertEquals("soft cap weight $n", minOf(n, 12).toDouble(), c.weight, 1e-9)
                assertEquals("normalized weight $n", norm * HeatProfile.DEFAULT.photoGain(band), c.normalizedWeight, 1e-6)
            }
            val rendered = scene.renderForViewport(HeatBand.STREET, null, "k$n")
            assertEquals(1, rendered.featureCount)
            assertEquals(n, rendered.stats.rawCount)
        }
        // 10 张 < 12 的真实数量写入 JSON 权重应为 0.833333；100 与 1000 受软上限约束同为 1.000000，
        // 但原始统计仍分别是 100 与 1000。
        val j10 = PhotoHeatScene.build(List(10) { photo() }, null, zone).renderForViewport(HeatBand.STREET, null).json
        val j100 = PhotoHeatScene.build(List(100) { photo() }, null, zone).renderForViewport(HeatBand.STREET, null).json
        assertTrue(j10.contains("\"w\":0.833333"))
        assertTrue(j100.contains("\"w\":1.000000"))
    }

    @Test
    fun bandDisplayGainOnlyScalesNormalizedWeightNotRawOrClusterWeight() {
        val scene = PhotoHeatScene.build(List(1000) { photo() }, null, zone, HeatProfile.DEFAULT)
        assertEquals(1000, scene.rawCount)
        val expected = mapOf(
            HeatBand.WORLD to 0.25,
            HeatBand.REGION to 0.7,
            HeatBand.CITY to 0.8,
            HeatBand.STREET to 1.0
        )
        for ((band, gain) in expected) {
            assertEquals(gain, HeatProfile.DEFAULT.photoGain(band), 1e-9)
            val c = scene.clustersSnapshot(band).single()
            assertEquals("cluster weight must stay soft-capped 12 in $band", 12.0, c.weight, 1e-9)
            assertEquals("raw count must stay 1000 in $band", 1000, c.rawCount)
            assertEquals("normalized weight must apply gain in $band", gain, c.normalizedWeight, 1e-9)
            assertEquals("total cluster weight must stay 12 in $band", 12.0, scene.totalWeight(band), 1e-9)
            val rendered = scene.renderForViewport(band, null, "gain-$band")
            assertEquals("viewport stats raw must stay 1000 in $band", 1000, rendered.stats.rawCount)
            assertEquals("features must stay 1 in $band", 1, rendered.featureCount)
            assertTrue("json weight must apply gain in $band", rendered.json.contains("\"w\":${"%.6f".format(java.util.Locale.US, gain)}"))
            // 同一档位重复渲染/不同视口内容不受增益影响：归一化权重只由数据+档位决定
            val vp = GeoBounds(baseLat - 0.01, baseLat + 0.01, baseLng - 0.01, baseLng + 0.01)
            val inVp = scene.clustersSnapshot(band).single()
            assertEquals(c.normalizedWeight, inVp.normalizedWeight, 1e-12)
            assertEquals(1, scene.renderForViewport(band, vp, "gain-vp-$band").featureCount)
        }
    }

    @Test
    fun aggregationBoundariesMatchBandDistances() {
        // 8m STREET
        assertPairMerges(HeatBand.STREET, 8.0, true)
        assertPairMerges(HeatBand.STREET, 8.0, false)
        // 20m CITY
        assertPairMerges(HeatBand.CITY, 20.0, true)
        assertPairMerges(HeatBand.CITY, 20.0, false)
        // 150m REGION
        assertPairMerges(HeatBand.REGION, 150.0, true)
        assertPairMerges(HeatBand.REGION, 150.0, false)
        // 800m WORLD
        assertPairMerges(HeatBand.WORLD, 800.0, true)
        assertPairMerges(HeatBand.WORLD, 800.0, false)

        // 15m 间距：STREET 不合并，CITY/REGION/WORLD 合并
        val p1 = photo(baseLat, baseLng)
        val p2 = photo(north(baseLat, 15.0), baseLng)
        val d = haversineMeters(p1.lat, p1.lng, p2.lat, p2.lng)
        assertEquals(15.0, d, 0.02)
        val scene = PhotoHeatScene.build(listOf(p1, p2), null, zone)
        assertEquals(2, scene.clusterCount(HeatBand.STREET))
        assertEquals(1, scene.clusterCount(HeatBand.CITY))
        assertEquals(1, scene.clusterCount(HeatBand.REGION))
        assertEquals(1, scene.clusterCount(HeatBand.WORLD))
    }

    private fun assertPairMerges(band: HeatBand, d: Double, inside: Boolean) {
        val delta = if (inside) d * 0.95 else d * 1.05
        val p1 = photo(baseLat, baseLng)
        val p2 = photo(north(baseLat, delta), baseLng)
        val actual = haversineMeters(p1.lat, p1.lng, p2.lat, p2.lng)
        assertEquals(delta, actual, 0.02)
        val scene = PhotoHeatScene.build(listOf(p1, p2), null, zone)
        val expected = if (inside) 1 else 2
        assertEquals("band=$band d=$delta inside=$inside", expected, scene.clusterCount(band))
        if (inside) {
            val c = scene.clustersSnapshot(band).single()
            assertEquals(2, c.rawCount)
            assertEquals(2.0, c.weight, 1e-9)
            val centroidMeters = haversineMeters(p1.lat, p1.lng, c.lat, c.lng)
            assertEquals(delta / 2.0, centroidMeters, 0.05)
        }
    }

    @Test
    fun centroidLimitedChainingDoesNotCollapseUnrelatedPlaces() {
        // 0m + 6m 合并后质心在 3m；12m 处离质心 9m > 8m → 不合并，避免链式吞并。
        val chain = listOf(
            photo(baseLat, baseLng, name = "a"),
            photo(north(baseLat, 6.0), baseLng, name = "b"),
            photo(north(baseLat, 12.0), baseLng, name = "c")
        )
        val s1 = PhotoHeatScene.build(chain, null, zone)
        assertEquals(2, s1.clusterCount(HeatBand.STREET))
        val c1 = s1.clustersSnapshot(HeatBand.STREET).sortedBy { it.rawCount }.reversed()
        assertEquals(listOf(2, 1), c1.map { it.rawCount })
        val twoCentroid = c1.first()
        assertEquals(2.0, twoCentroid.weight, 1e-9)
        assertEquals(3.0, haversineMeters(baseLat, baseLng, twoCentroid.lat, twoCentroid.lng), 0.05)
        val single = c1.last()
        assertEquals(12.0, haversineMeters(baseLat, baseLng, single.lat, single.lng), 0.05)

        // 0m + 5m 质心 2.5m；10m 离质心 7.5m ≤ 8m → 并入，最终 1 簇 3 张、质心 5m。
        val closeChain = listOf(
            photo(baseLat, baseLng, name = "a"),
            photo(north(baseLat, 5.0), baseLng, name = "b"),
            photo(north(baseLat, 10.0), baseLng, name = "c")
        )
        val s2 = PhotoHeatScene.build(closeChain, null, zone)
        assertEquals(1, s2.clusterCount(HeatBand.STREET))
        val c2 = s2.clustersSnapshot(HeatBand.STREET).single()
        assertEquals(3, c2.rawCount)
        assertEquals(3.0, c2.weight, 1e-9)
        assertEquals(5.0, haversineMeters(baseLat, baseLng, c2.lat, c2.lng), 0.05)
    }

    @Test
    fun inputOrderRandomizationDoesNotChangeClustering() {
        val points = ArrayList<TrackPoint>()
        // 4 个邻近点（3m 内）+ 重复同坐标 + 较远点
        points.add(photo(baseLat, baseLng, t2024, "p1"))
        points.add(photo(north(baseLat, 2.0), baseLng, t2024, "p2"))
        points.add(photo(north(baseLat, 4.0), baseLng, t2024, "p3"))
        points.add(photo(baseLat, baseLng, t2024, "p1-dup"))
        points.add(photo(north(baseLat, 30.0), baseLng, t2025, "far1"))
        points.add(photo(north(baseLat, 150.0), baseLng, null, "far2"))
        points.add(photo(north(baseLat, 151.0), baseLng, null, "far3"))
        repeat(12) { i ->
            points.add(photo(baseLat + i * 0.001, baseLng + i * 0.001, if (i % 2 == 0) t2024 else null, "g$i"))
        }
        val originalCopy = points.toList()
        val base = PhotoHeatScene.build(points, null, zone)
        assertEquals("build must not mutate input", originalCopy, points)
        val baseSnap = HeatBand.entries.associateWith { base.clustersSnapshot(it) }
        val baseJson = HeatBand.entries.associateWith { base.renderForViewport(it, null).json }

        for (seed in listOf(1L, 42L, 2026L)) {
            val shuffled = points.toMutableList()
            Collections.shuffle(shuffled, Random(seed))
            val scene = PhotoHeatScene.build(shuffled, null, zone)
            assertEquals(base.rawCount, scene.rawCount)
            for (band in HeatBand.entries) {
                assertEquals("seed=$seed band=$band snapshots", baseSnap[band], scene.clustersSnapshot(band))
                assertEquals("seed=$seed band=$band json", baseJson[band], scene.renderForViewport(band, null).json)
            }
        }
        // 倒序
        val reversed = PhotoHeatScene.build(points.reversed(), null, zone)
        for (band in HeatBand.entries) {
            assertEquals(baseSnap[band], reversed.clustersSnapshot(band))
            assertEquals(baseJson[band], reversed.renderForViewport(band, null).json)
        }
    }

    @Test
    fun highLatitudeAndAntimeridianUseGreatCircleDistance() {
        // 80N 跨日期变更线约 3.86m，STREET 8m 内合并；同一经度差在赤道约 22.2m，不应合并。
        val high = listOf(
            photo(80.0, 179.9999, t2024, "east"),
            photo(80.0, -179.9999, t2024, "west")
        )
        val hs = PhotoHeatScene.build(high, null, zone)
        assertEquals(1, hs.clusterCount(HeatBand.STREET))
        val hc = hs.clustersSnapshot(HeatBand.STREET).single()
        assertEquals(2, hc.rawCount)
        assertEquals(2.0, hc.weight, 1e-9)
        assertEquals(80.0, hc.lat, 1e-5)
        assertEquals(180.0, kotlin.math.abs(hc.lng), 1e-4)
        assertTrue(hc.normalizedWeight in 0.16..0.17)

        val crossing = GeoBounds(79.0, 81.0, 179.0, -179.0)
        assertEquals(2, hs.viewportStats(crossing).rawCount)
        assertEquals(0, hs.viewportStats(GeoBounds(79.0, 81.0, -179.0, 179.0)).rawCount)
        // 缓冲跨日期变更线时仍裁剪到正确热斑
        val rendered = hs.renderForViewport(HeatBand.STREET, crossing, "x")
        assertEquals(1, rendered.featureCount)
        assertEquals(2, rendered.stats.rawCount)

        // 赤道同 .0002° 经度差约 22.2m：STREET 8m 不合并，CITY 20m 也不合并，REGION 150m 合并。
        val equator = listOf(
            photo(0.0, 179.9999, t2024, "east"),
            photo(0.0, -179.9999, t2024, "west")
        )
        val es = PhotoHeatScene.build(equator, null, zone)
        assertEquals(2, es.clusterCount(HeatBand.STREET))
        assertEquals(2, es.clusterCount(HeatBand.CITY))
        assertEquals(1, es.clusterCount(HeatBand.REGION))
        val ec = es.clustersSnapshot(HeatBand.REGION).single()
        assertEquals(0.0, ec.lat, 1e-5)
        assertEquals(180.0, kotlin.math.abs(ec.lng), 1e-4)
        assertEquals(2, es.viewportStats(GeoBounds(-1.0, 1.0, 179.0, -179.0)).rawCount)
    }

    @Test
    fun invalidCoordinatesMissingTimeAndTimezoneYearFilter() {
        val local2024Early = Instant.parse("2023-12-31T16:30:00Z").toEpochMilli() // 上海 2024-01-01 00:30
        val points = listOf(
            photo(baseLat, baseLng, local2024Early, "y2024"),
            photo(baseLat + 0.01, baseLng + 0.01, t2025, "y2025"),
            photo(baseLat + 0.02, baseLng + 0.02, null, "untimed"),
            photo(91.0, 104.0, t2024, "badlat"),
            photo(30.0, 181.0, t2024, "badlng"),
            photo(Double.NaN, 104.0, t2024, "nan"),
            photo(0.0, 0.0, t2024, "nullisland"),
            TrackPoint(baseLat, baseLng, t2024, kind = KIND_TRACK) // 非照片不参与
        )
        val all = PhotoHeatScene.build(points, null, zone)
        assertEquals(3, all.rawCount)
        val st = all.viewportStats(null)
        assertEquals(3, st.rawCount)
        assertEquals(local2024Early, st.earliestMs)
        assertEquals(t2025, st.latestMs)

        // 按系统时区本地年份过滤：UTC 年份 2023 不计入 2024，也不计入 2023
        val y2024 = PhotoHeatScene.build(points, 2024, zone)
        assertEquals(1, y2024.rawCount)
        assertEquals(local2024Early, y2024.viewportStats(null).earliestMs)
        assertEquals(0, PhotoHeatScene.build(points, 2023, zone).rawCount)
        assertEquals(1, PhotoHeatScene.build(points, 2025, zone).rawCount)
        assertEquals(0, PhotoHeatScene.build(points, 2026, zone).rawCount)

        // 仅无时间照片：可参与空间与计数，不参与日期范围
        val untimedOnly = PhotoHeatScene.build(listOf(points[2]), null, zone)
        assertEquals(1, untimedOnly.rawCount)
        val ust = untimedOnly.viewportStats(null)
        assertEquals(1, ust.rawCount)
        assertNull(ust.earliestMs)
        assertNull(ust.latestMs)
        assertNotNull(untimedOnly.clustersSnapshot(HeatBand.STREET).single())

        // 视口外照片不进入当前视野统计
        val box = GeoBounds(baseLat - 0.001, baseLat + 0.001, baseLng - 0.001, baseLng + 0.001)
        val inBox = all.viewportStats(box)
        assertEquals(1, inBox.rawCount)
        assertEquals(local2024Early, inBox.earliestMs)
    }

    @Test
    fun over20kFeaturesAreSpatiallyAggregatedWithWeightConservationNotTruncated() {
        val cols = 200
        val rows = 125
        val n = cols * rows
        assertEquals(25_000, n)
        val latStep = Math.toDegrees(10.0 / (EARTH_RADIUS_KM * 1000.0))
        val lngStep = 10.0 / (EARTH_RADIUS_KM * 1000.0 * Math.PI / 180.0)
        val points = ArrayList<TrackPoint>(n)
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                points.add(photo(baseLat + r * latStep, baseLng + c * lngStep, null))
            }
        }
        val t0 = System.nanoTime()
        val scene = PhotoHeatScene.build(points, null, zone, HeatProfile.DEFAULT)
        assertEquals(n, scene.rawCount)
        val tBuild = (System.nanoTime() - t0) / 1_000_000.0
        val t1 = System.nanoTime()
        val bandCount = scene.clusterCount(HeatBand.STREET)
        val totalWeight = scene.totalWeight(HeatBand.STREET)
        val eff = scene.effectiveAggM(HeatBand.STREET)
        val tCluster = (System.nanoTime() - t1) / 1_000_000.0
        assertTrue("base grid should exceed 20k features", bandCount <= 20_000)
        assertTrue("must still contain features, no truncation", bandCount > 0)
        assertEquals("first budget merge doubles 8m -> 16m", 16.0, eff, 1e-9)
        assertEquals("total weight conserved across budget merge", n.toDouble(), totalWeight, 1e-6)
        val clusters = scene.clustersSnapshot(HeatBand.STREET)
        assertEquals(bandCount, clusters.size)
        assertEquals("raw counts conserved", n, clusters.sumOf { it.rawCount })
        assertTrue("weights conserved per cluster", clusters.all { it.rawCount >= 1 && it.weight >= 1.0 })
        val t2 = System.nanoTime()
        val rendered = scene.renderForViewport(HeatBand.STREET, null, "budget")
        val tRender = (System.nanoTime() - t2) / 1_000_000.0
        assertEquals(bandCount, rendered.featureCount)
        assertEquals(n, rendered.stats.rawCount)
        assertTrue("json must remain bounded", rendered.json.length < 2_500_000)
        println(
            "PHOTO_BUDGET_TEST raw=$n features=$bandCount effectiveAggM=$eff " +
                "buildMs=${"%.1f".format(tBuild)} clusterMs=${"%.1f".format(tCluster)} " +
                "renderMs=${"%.1f".format(tRender)} jsonBytes=${rendered.json.length}"
        )
    }

    @Test
    fun viewportStatsUsesRawIndexNotClusterWeights() {
        // 同地点 100 张在视野内，另外 5 张在视野外：统计应为 100/105，不受软上限 12 和聚合影响。
        val inside = List(100) { photo(baseLat, baseLng, t2024) }
        val outside = List(5) { photo(baseLat + 0.05, baseLng, t2025, "out$it") }
        val scene = PhotoHeatScene.build(inside + outside, null, zone)
        val vp = GeoBounds(baseLat - 0.01, baseLat + 0.01, baseLng - 0.01, baseLng + 0.01)
        val st = scene.viewportStats(vp)
        assertEquals(100, st.rawCount)
        assertEquals(t2024, st.earliestMs)
        assertEquals(t2024, st.latestMs)
        assertEquals(105, scene.viewportStats(null).rawCount)
        val rendered = scene.renderForViewport(HeatBand.STREET, vp, "vp")
        assertEquals(100, rendered.stats.rawCount)
        // 视口内只保留 1 个聚合簇，但统计仍是 100 张原始照片
        assertEquals(1, rendered.featureCount)
        assertEquals(105, rendered.sceneRawCount) // 场景总原始照片数，不是视口内数量
    }

    @Test
    fun bandSwitchPreservesWeightedCentroidAndTotalWeight() {
        val pts = ArrayList<TrackPoint>()
        repeat(5) { i -> pts.add(photo(baseLat, baseLng, t2024 + i * 1000L, "a$i")) }
        repeat(3) { i -> pts.add(photo(north(baseLat, 25.0), baseLng, t2024 + i * 1000L, "b$i")) }
        pts.add(photo(north(baseLat, 200.0), baseLng, t2024, "c"))
        val scene = PhotoHeatScene.build(pts, null, zone)
        fun weightedCentroid(cs: List<PhotoHeatCluster>): Pair<Double, Double> {
            var sw = 0.0; var slat = 0.0; var slng = 0.0
            for (c in cs) {
                val w = c.rawCount.toDouble()
                sw += w; slat += c.lat * w; slng += c.lng * w
            }
            return (slat / sw) to (slng / sw)
        }
        val street = scene.clustersSnapshot(HeatBand.STREET)
        val city = scene.clustersSnapshot(HeatBand.CITY)
        val region = scene.clustersSnapshot(HeatBand.REGION)
        val world = scene.clustersSnapshot(HeatBand.WORLD)
        assertEquals(3, street.size)
        assertEquals(3, city.size) // 25m > CITY 20m，三处仍分开
        assertEquals(2, region.size) // REGION 150m 合并 A+B，C 距新质心约 191m 仍独立
        assertEquals(1, world.size) // WORLD 800m 全部合并
        assertEquals(9, street.sumOf { it.rawCount })
        assertEquals(9, city.sumOf { it.rawCount })
        assertEquals(9, region.sumOf { it.rawCount })
        assertEquals(9, world.sumOf { it.rawCount })
        assertEquals(9.0, street.sumOf { it.weight }, 1e-9)
        assertEquals(9.0, city.sumOf { it.weight }, 1e-9)
        assertEquals(9.0, region.sumOf { it.weight }, 1e-9)
        assertEquals(9.0, world.sumOf { it.weight }, 1e-9)
        val c0 = weightedCentroid(street)
        val c1 = weightedCentroid(city)
        val c2 = weightedCentroid(region)
        val c3 = weightedCentroid(world)
        assertEquals(c0.first, c1.first, 1e-6)
        assertEquals(c0.first, c2.first, 1e-6)
        assertEquals(c0.first, c3.first, 1e-6)
        assertEquals(c0.second, c1.second, 1e-6)
        assertEquals(c0.second, c3.second, 1e-6)
        assertTrue(world.size <= region.size && region.size <= city.size && city.size <= street.size)
        // 质心加权位移不超过对应档位聚合距离的一半（25m 的点在 REGION/WORLD 被合并）
        val centroidShiftM = haversineMeters(c0.first, c0.second, c3.first, c3.second)
        assertTrue("centroid shift should be bounded, was $centroidShiftM", centroidShiftM <= 800.0)
    }

    @Test
    fun cachingAndYearDeletionSemanticsAtSceneLevel() {
        // 同一 Scene 在主题无关的相同视口/档位下结果完全一致；数据版本/年份变化由状态层生成新键（见 HeatCommonSuite）。
        val scene = PhotoHeatScene.build(List(4) { photo() }, 2024, zone)
        val vp = GeoBounds(30.5, 30.6, 104.0, 104.1)
        val a = scene.renderForViewport(HeatBand.STREET, vp, HeatCacheKey.photo(2024, 1, HeatBand.STREET, HeatViewport.quantize(vp, HeatBand.STREET, 0.25)))
        val b = scene.renderForViewport(HeatBand.STREET, vp, HeatCacheKey.photo(2024, 1, HeatBand.STREET, HeatViewport.quantize(vp, HeatBand.STREET, 0.25)))
        assertEquals(a.json, b.json)
        assertEquals(a.cacheKey, b.cacheKey)
        assertEquals(4, a.stats.rawCount)
        // 场景构建后无照片年份得到空统计，不残留旧结果
        val empty = PhotoHeatScene.build(List(4) { photo() }, 2025, zone)
        val emptyResult = empty.renderForViewport(HeatBand.STREET, vp, "empty")
        assertEquals(0, emptyResult.stats.rawCount)
        assertEquals(0, emptyResult.featureCount)
        assertEquals("{\"type\":\"FeatureCollection\",\"features\":[]}", emptyResult.json)
    }
}
