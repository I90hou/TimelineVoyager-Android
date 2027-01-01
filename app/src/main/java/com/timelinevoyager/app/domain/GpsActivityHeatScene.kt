// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.KIND_UNKNOWN
import com.timelinevoyager.app.data.TrackPoint
import java.time.Instant
import java.time.ZoneId
import java.util.Collections
import java.util.PriorityQueue
import kotlin.math.cos
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** GPS 活动热力诊断统计：精度未知与已知严格分开，未知不再按 accuracy<=0 整体剔除。 */
data class GpsHeatDiagnostics(
    val inputTrackCount: Int = 0,
    val knownAccuracyCount: Int = 0,
    val unknownAccuracyZeroCount: Int = 0,
    val unknownAccuracyNullCount: Int = 0,
    val accuracyExcludedCount: Int = 0,
    val invalidCoordinateCount: Int = 0,
    val untimedCount: Int = 0,
    val yearExcludedCount: Int = 0,
    val duplicateExactCount: Int = 0,
    val duplicateTimeCount: Int = 0,
    val jumpExcludedCount: Int = 0,
    val validRecordCount: Int = 0,
    val segmentCount: Int = 0,
    val stayCount: Int = 0,
    val stayClusterCount: Int = 0,
    val isolatedPointCount: Int = 0,
    val movementLinkCount: Int = 0,
    val stayTotalDurationMs: Long = 0L,
    val stayMaxDurationMs: Long = 0L
) {
    val unknownAccuracyCount: Int get() = unknownAccuracyZeroCount + unknownAccuracyNullCount
}

/** 一次停留（饱和前真实时长与饱和后权重分别保留；真实时长只用于内部诊断/测试）。 */
data class GpsHeatStay(
    val lat: Double,
    val lng: Double,
    val startTime: Long,
    val durationMs: Long,
    val weight: Double,
    val quality: Double
)

/** GPS 档位聚合后的贡献点快照（测试/诊断用；生产渲染不构造该列表）。 */
data class GpsHeatContribution(
    val lat: Double,
    val lng: Double,
    val rawWeight: Double,
    val normalizedWeight: Double
)

data class GpsHeatViewportResult(
    val cacheKey: String,
    val json: String,
    val featureCount: Int,
    val stats: HeatViewportStats,
    val band: HeatBand,
    val effectiveAggM: Double,
    val contributionCountBeforeBudget: Int,
    val contributionTotal: Int,
    val sceneValidCount: Int,
    val diagnostics: GpsHeatDiagnostics
)

/** GPS 移动步长：按 GPS 专用核半径公式 clamp(kernel_ground_m(band)/2.5, 8 m, 2000 m)。 */
internal fun gpsStepMeters(band: HeatBand, lat: Double, profile: HeatProfile = HeatProfile.DEFAULT): Double {
    val repZoom = profile.gpsRepZoom(band)
    val radiusDp = profile.gpsSampleRadiusDp
    val groundM = radiusDp * 156543.03392 * cos(Math.toRadians(lat)) / Math.pow(2.0, repZoom)
    return (groundM / 2.5).coerceIn(8.0, 2000.0)
}

private fun interpolateRadiusDp(zoom: Double, stops: List<Pair<Double, Float>>): Double {
    if (stops.isEmpty()) return 16.0
    if (zoom <= stops.first().first) return stops.first().second.toDouble()
    for (i in 1 until stops.size) {
        val (z1, r1) = stops[i - 1]
        val (z2, r2) = stops[i]
        if (zoom <= z2) {
            val t = (zoom - z1) / (z2 - z1)
            return r1 + (r2 - r1) * t
        }
    }
    return stops.last().second.toDouble()
}

private fun wrapDeltaLng(delta: Double): Double = ((delta + 540.0) % 360.0 + 360.0) % 360.0 - 180.0

private fun percentile95(values: DoubleArray): Double {
    if (values.isEmpty()) return 0.0
    val sorted = values.copyOf()
    sorted.sort()
    val idx = (ceil(sorted.size * 0.95).toInt() - 1).coerceIn(0, sorted.size - 1)
    return sorted[idx]
}

private class MedianTracker {
    private val lower = PriorityQueue<Double>(Collections.reverseOrder())
    private val upper = PriorityQueue<Double>()

    fun add(value: Double) {
        val lo = lower.peek()
        if (lo == null || value <= lo) lower.add(value) else upper.add(value)
        rebalance()
    }

    private fun rebalance() {
        while (lower.size > upper.size + 1) upper.add(lower.poll())
        while (upper.size > lower.size) lower.add(upper.poll())
    }

    fun median(): Double {
        val lo = lower.peek() ?: return 0.0
        val hi = upper.peek()
        return if (lower.size == upper.size && hi != null) (lo + hi) / 2.0 else lo
    }
}

private class DoubleBuilder(initialCapacity: Int = 16) {
    var data = DoubleArray(max(16, initialCapacity))
        private set
    var size = 0
        private set

    fun add(value: Double) {
        if (size == data.size) data = data.copyOf(data.size * 2)
        data[size++] = value
    }

    fun toArray(): DoubleArray = data.copyOf(size)
}

private class RawGps(
    val lat: Double,
    val lng: Double,
    val time: Long,
    val accuracyForRadiusM: Double,
    val q: Double,
    val segment: String?,
    val name: String?,
    val sortKey: String,
    val accuracySort: Double,
    val meta: String?
)

private class GpsPoint(
    val lat: Double,
    val lng: Double,
    val time: Long,
    val accuracyForRadiusM: Double,
    val q: Double,
    val segment: String?
)

/**
 * GPS 活动热力图场景。
 *
 * - 阶段四遗留规则：accuracy=0 / null / 非正视为未知精度，满足其他有效条件时保留；
 *   accuracy>0 且 <=150m 为已知有效精度；>150m 过滤；未知精度质量系数保守中性 0.5（不当作高精度）。
 * - 移动/停留贡献分离：停留内部连接仅归停留（饱和函数，不硬截断），其余连续连接按时间/空间沿线插值；
 *   时间区间互斥，不跨 segment、断线或异常跳点插值。
 * - 原始有效记录统计（数量/时间跨度）独立于贡献点聚合与归一化，不受预算聚合影响。
 * - 每档基础贡献 >20,000 时按档位距离翻倍空间聚合，权重求和守恒、绝不截断。
 */
class GpsActivityHeatScene private constructor(
    private val recordLat: DoubleArray,
    private val recordLng: DoubleArray,
    private val recordTime: LongArray,
    private val moveLat1: DoubleArray,
    private val moveLng1: DoubleArray,
    private val moveLat2: DoubleArray,
    private val moveLng2: DoubleArray,
    private val moveDtMs: LongArray,
    private val moveWeight: DoubleArray,
    private val stayClustLat: DoubleArray,
    private val stayClustLng: DoubleArray,
    private val stayClustWeight: DoubleArray,
    private val isoLat: DoubleArray,
    private val isoLng: DoubleArray,
    private val isoWeight: DoubleArray,
    private val rawStays: List<GpsHeatStay>,
    val diagnostics: GpsHeatDiagnostics,
    val profile: HeatProfile
) {
    private data class RawPool(
        val lat: DoubleArray,
        val lng: DoubleArray,
        val weight: DoubleArray
    ) {
        val size: Int get() = weight.size
    }

    private data class ScaleResult(
        val arrays: ClusterArrays,
        val referenceWeight: Double,
        val targetReferenceWeight: Double,
        val effectiveAggM: Double,
        val targetAggM: Double,
        val contributionBeforeBudget: Int
    ) {
        val budgetConstrained: Boolean get() = targetAggM > 0.0 && effectiveAggM > targetAggM * 1.001
    }

    private data class LocalScaleKey(val level: Int, val bounds: GeoBounds)

    private val scaleLock = Any()
    private val scaleCache = object : LinkedHashMap<Int, ScaleResult>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ScaleResult>?): Boolean = size > 4
    }
    private val localScaleLock = Any()
    private val localScaleCache = object : LinkedHashMap<LocalScaleKey, ScaleResult>(6, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<LocalScaleKey, ScaleResult>?): Boolean = size > 6
    }
    private val rawPool: RawPool = buildRawPool()
    private val referenceLatRad: Double = if (rawPool.size == 0) Math.toRadians(30.0) else {
        var sum = 0.0
        for (i in 0 until rawPool.size) sum += rawPool.lat[i]
        Math.toRadians(sum / rawPool.size)
    }
    val wRef: Double
    val validRecordCount: Int = recordTime.size

    init {
        wRef = max(profile.wRefMinGps, percentile95(rawPool.weight))
    }

    /** 所有缩放尺度共享同一份原始贡献池：把移动链接、停留簇、孤立点展开为带权采样点一次。 */
    private fun buildRawPool(): RawPool {
        val cap = moveWeight.size + stayClustWeight.size + isoWeight.size
        val lat = DoubleBuilder(max(16, cap))
        val lng = DoubleBuilder(max(16, cap))
        val w = DoubleBuilder(max(16, cap))
        for (i in moveWeight.indices) {
            val lat1 = moveLat1[i]
            val lng1 = moveLng1[i]
            val lat2 = moveLat2[i]
            val lng2 = moveLng2[i]
            val dtMs = moveDtMs[i]
            val linkWeight = moveWeight[i]
            val dist = haversineMeters(lat1, lng1, lat2, lng2)
            val midLat = (lat1 + lat2) / 2.0
            val step = gpsStepMeters(HeatBand.STREET, midLat, profile)
            val nS = if (dist <= 0.0) 0 else ceil(dist / step).toInt()
            val nT = ceil(dtMs.toDouble() / (profile.tStepSec * 1000.0)).toInt()
            val n = max(1, max(nS, nT)).coerceAtMost(profile.sampleMaxPerLink)
            val dLng = wrapDeltaLng(lng2 - lng1)
            val dLat = lat2 - lat1
            val part = linkWeight / n
            for (k in 0 until n) {
                val t = (k + 0.5) / n
                lat.add(lat1 + dLat * t)
                lng.add(wrapLng(lng1 + dLng * t))
                w.add(part)
            }
        }
        for (i in stayClustWeight.indices) {
            lat.add(stayClustLat[i])
            lng.add(stayClustLng[i])
            w.add(stayClustWeight[i])
        }
        for (i in isoWeight.indices) {
            lat.add(isoLat[i])
            lng.add(isoLng[i])
            w.add(isoWeight[i])
        }
        val size = w.size
        if (size == 0) return RawPool(DoubleArray(0), DoubleArray(0), DoubleArray(0))
        // 固定排序后所有聚合尺度都从同一有序池出发，输入顺序变化不改变聚类结果。
        val order = (0 until size).sortedWith(
            compareBy<Int> { lat.data[it] }
                .thenBy { lng.data[it] }
                .thenBy { w.data[it] }
        )
        val sLat = DoubleArray(size) { lat.data[order[it]] }
        val sLng = DoubleArray(size) { lng.data[order[it]] }
        val sW = DoubleArray(size) { w.data[order[it]] }
        return RawPool(sLat, sLng, sW)
    }

    /** 按 zoom 选择 GPS 空间聚合尺度；每尺度独立聚类并只保留有限 LRU 份结果。 */
    private fun scaleResult(level: Int): ScaleResult {
        synchronized(scaleLock) {
            scaleCache[level]?.let { return it }
        }
        val target = profile.gpsAggStops.getOrNull(level)?.second ?: profile.gpsAggM(HeatBand.CITY)
        val raw = rawPool
        if (raw.size == 0) {
            val empty = ScaleResult(
                ClusterArrays.EMPTY, max(profile.wRefMinGps, 1.0), max(profile.wRefMinGps, 1.0),
                target, target, 0
            )
            synchronized(scaleLock) { scaleCache[level] = empty }
            return empty
        }
        val ones = IntArray(raw.size) { 1 }
        var agg = target
        var arrays = if (target <= 50.0) {
            HeatClusterer.clusterGrid(raw.lat, raw.lng, raw.weight, agg)
        } else {
            HeatClusterer.cluster(
                latIn = raw.lat,
                lngIn = raw.lng,
                centerWeightIn = ones,
                rawCountIn = ones,
                heatWeightIn = raw.weight,
                aggMeters = agg,
                softCap = 1,
                capHeat = false
            )
        }
        val targetReference = max(1e-6, percentile95(arrays.weight))
        var guard = 0
        while (arrays.size > profile.maxFeatures && guard < 40) {
            agg *= 2.0
            arrays = HeatClusterer.mergeDeterministic(arrays, agg)
            guard++
        }
        // 高缩放（<=50m）参考权重只取目标尺度 P95，和视口局部聚合路径保持一致，避免数据量稍小于 20k 时
        // 突然回落到 wRef=15 导致亮度断崖；低缩放仍取 max(wRef, 当前尺度 P95) 防止粗网格整体封顶。
        val reference = if (target <= 50.0) targetReference else max(wRef, percentile95(arrays.weight))
        val result = ScaleResult(arrays, reference, targetReference, agg, target, raw.size)
        synchronized(scaleLock) { scaleCache[level] = result }
        return result
    }

    /**
     * 高缩放目标尺度在全量池上会超过 20k 预算时，只对视口缓冲内的原始贡献子集按目标尺度聚合：
     * 画布特征仍严格 ≤ maxFeatures，但不会因为全国范围的长尾样本而被全局粗化到 80~100 m。
     * 权重只合并、不丢弃（缓冲内总原始权重守恒）；归一化仍用全局目标尺度的 P95，平移/缩放不漂移。
     */
    private fun localScaleResult(level: Int, bucket: GeoBounds, reference: Double, target: Double): ScaleResult {
        val key = LocalScaleKey(level, bucket)
        synchronized(localScaleLock) { localScaleCache[key]?.let { return it } }
        val raw = rawPool
        if (raw.size == 0) {
            val empty = ScaleResult(
                ClusterArrays.EMPTY, max(profile.wRefMinGps, 1.0), reference, target, target, 0
            )
            synchronized(localScaleLock) { localScaleCache[key] = empty }
            return empty
        }
        var start = 0
        var hi = raw.size
        while (start < hi) {
            val mid = (start + hi) ushr 1
            if (raw.lat[mid] < bucket.minLat) start = mid + 1 else hi = mid
        }
        var end = start
        hi = raw.size
        while (end < hi) {
            val mid = (end + hi) ushr 1
            if (raw.lat[mid] <= bucket.maxLat) end = mid + 1 else hi = mid
        }
        val lat = DoubleBuilder(max(16, end - start))
        val lng = DoubleBuilder(max(16, end - start))
        val w = DoubleBuilder(max(16, end - start))
        for (i in start until end) {
            if (HeatViewport.contains(raw.lat[i], raw.lng[i], bucket)) {
                lat.add(raw.lat[i]); lng.add(raw.lng[i]); w.add(raw.weight[i])
            }
        }
        val subsetSize = w.size
        if (subsetSize == 0) {
            val empty = ScaleResult(
                ClusterArrays.EMPTY, reference, reference, target, target, raw.size
            )
            synchronized(localScaleLock) { localScaleCache[key] = empty }
            return empty
        }
        val ones = IntArray(subsetSize) { 1 }
        var agg = target
        val subsetLat = lat.toArray()
        val subsetLng = lng.toArray()
        val subsetW = w.toArray()
        var arrays = if (target <= 50.0) {
            HeatClusterer.clusterGrid(subsetLat, subsetLng, subsetW, agg)
        } else {
            HeatClusterer.cluster(
                latIn = subsetLat,
                lngIn = subsetLng,
                centerWeightIn = ones,
                rawCountIn = ones,
                heatWeightIn = subsetW,
                aggMeters = agg,
                softCap = 1,
                capHeat = false
            )
        }
        var guard = 0
        while (arrays.size > profile.maxFeatures && guard < 40) {
            agg *= 2.0
            arrays = HeatClusterer.mergeDeterministic(arrays, agg)
            guard++
        }
        val result = ScaleResult(arrays, reference, reference, agg, target, raw.size)
        synchronized(localScaleLock) { localScaleCache[key] = result }
        return result
    }

    /**
     * 计算一组聚合点的最终显示权重：
     * 1. 每个簇先按当前尺度 P95 参考权重归一化并做固定 gamma 压缩；
     * 2. 按当前 zoom 下的热力核地面半径估算屏幕空间局部核密度（邻域内各簇权重 × 核衰减）；
     * 3. 以局部核密度的 P95 作为“最热 5%”基准，将所有密度相对归一化到 [gpsDensityP95Target]，
     *    使颜色只表达相对热度，不因尺度切换或核重叠导致整片饱和红色或整体变淡。
     */
    private fun displayWeights(
        arrays: ClusterArrays,
        reference: Double,
        zoom: Double
    ): DoubleArray {
        val n = arrays.size
        if (n == 0) return DoubleArray(0)
        val gamma = profile.gpsWeightGamma
        val base = DoubleArray(n) { i ->
            val ratio = if (reference > 0.0) (arrays.weight[i] / reference).coerceIn(0.0, 1.0) else 1.0
            if (ratio <= 0.0) 0.0 else ratio.pow(gamma)
        }
        val effectiveZoom = if (zoom.isFinite() && zoom > 0.0) zoom else 3.2
        val metersPerDp = 156_543.03392 * kotlin.math.cos(referenceLatRad) / 2.0.pow(effectiveZoom)
        val radiusMeters = (profile.gpsRadiusAtZoom(effectiveZoom) * metersPerDp).coerceAtLeast(1.0)
        val density = localKernelDensity(arrays.lat, arrays.lng, base, n, radiusMeters)
        val p95 = percentile95(density)
        val scale = if (p95 > 1e-9) profile.gpsDensityP95Target / p95 else 1.0
        return DoubleArray(n) { i -> (base[i] * scale).coerceIn(0.0, 1.0) }
    }

    /** 屏幕空间核邻域加权密度：以当前核地面半径为桶宽做 3×3 空间哈希，避免 O(n²)。 */
    private fun localKernelDensity(
        lat: DoubleArray,
        lng: DoubleArray,
        base: DoubleArray,
        n: Int,
        radiusMeters: Double
    ): DoubleArray {
        val cosLat = kotlin.math.cos(referenceLatRad)
        val metersPerDegLat = 111_320.0
        val metersPerDegLng = (111_320.0 * cosLat).coerceAtLeast(1.0)
        val cell = radiusMeters
        val bins = HashMap<Long, MutableList<Int>>(max(16, n / 4))
        fun key(ix: Long, iy: Long): Long = (ix and 0xFFFFFFFFL) shl 32 or (iy and 0xFFFFFFFFL)
        val ix = LongArray(n)
        val iy = LongArray(n)
        for (i in 0 until n) {
            val x = kotlin.math.floor(lng[i] * metersPerDegLng / cell).toLong()
            val y = kotlin.math.floor(lat[i] * metersPerDegLat / cell).toLong()
            ix[i] = x
            iy[i] = y
            bins.getOrPut(key(x, y)) { ArrayList(4) }.add(i)
        }
        val out = DoubleArray(n)
        val r2 = radiusMeters * radiusMeters
        val invR = 1.0 / radiusMeters
        for (i in 0 until n) {
            val latI = lat[i]
            val lngI = lng[i]
            val x0 = ix[i]
            val y0 = iy[i]
            var sum = 0.0
            for (dxCell in -1L..1L) {
                for (dyCell in -1L..1L) {
                    val list = bins[key(x0 + dxCell, y0 + dyCell)] ?: continue
                    for (j in list) {
                        val dy = (lat[j] - latI) * metersPerDegLat
                        val dx = wrapDeltaLng(lng[j] - lngI) * metersPerDegLng
                        val d2 = dx * dx + dy * dy
                        if (d2 <= r2) {
                            val t = (1.0 - kotlin.math.sqrt(d2) * invR).coerceAtLeast(0.0)
                            sum += base[j] * t * t
                        }
                    }
                }
            }
            out[i] = sum
        }
        return out
    }

    private fun bandResult(band: HeatBand): ScaleResult {
        val zoom = profile.gpsRepZoom(band)
        return scaleResult(profile.gpsAggIndexForZoom(zoom))
    }

    fun contributionCount(band: HeatBand): Int = bandResult(band).arrays.size

    fun contributionCountBeforeBudget(band: HeatBand): Int = rawPool.size

    fun effectiveAggM(band: HeatBand): Double = bandResult(band).effectiveAggM

    fun totalWeight(band: HeatBand): Double {
        val a = bandResult(band).arrays
        var s = 0.0
        for (i in 0 until a.size) s += a.weight[i]
        return s
    }

    fun clustersSnapshot(band: HeatBand): List<GpsHeatContribution> {
        val zoom = profile.gpsRepZoom(band)
        val res = bandResult(band)
        val a = res.arrays
        val weights = displayWeights(a, res.referenceWeight, zoom)
        return List(a.size) { i ->
            GpsHeatContribution(
                a.lat[i],
                a.lng[i],
                a.weight[i],
                weights[i]
            )
        }
    }

    fun staysSnapshot(): List<GpsHeatStay> = rawStays

    fun stayClustersSnapshot(): List<GpsHeatContribution> {
        val list = ArrayList<GpsHeatContribution>(stayClustWeight.size)
        for (i in stayClustWeight.indices) {
            val ratio = if (wRef > 0.0) stayClustWeight[i] / wRef else 1.0
            list.add(GpsHeatContribution(stayClustLat[i], stayClustLng[i], stayClustWeight[i], ratio.coerceIn(0.0, 1.0)))
        }
        return list
    }

    /** 当前视野内有效 GPS 记录数与时间跨度；基于原始有效记录索引，不受聚合/归一化影响。 */
    fun viewportStats(bounds: GeoBounds?): HeatViewportStats {
        if (validRecordCount == 0) return HeatViewportStats()
        var count = 0
        var minT = Long.MAX_VALUE
        var maxT = Long.MIN_VALUE
        fun visit(i: Int) {
            val t = recordTime[i]
            if (t < minT) minT = t
            if (t > maxT) maxT = t
            count++
        }
        if (bounds == null) {
            for (i in 0 until validRecordCount) visit(i)
        } else if (bounds.maxLat >= recordLat[0] && bounds.minLat <= recordLat[validRecordCount - 1]) {
            val start = lowerBoundLat(bounds.minLat)
            val end = upperBoundLat(bounds.maxLat)
            for (i in start until end) {
                if (!lngInRange(recordLng[i], bounds.minLng, bounds.maxLng)) continue
                visit(i)
            }
        }
        return HeatViewportStats(
            rawCount = count,
            earliestMs = if (count > 0) minT else null,
            latestMs = if (count > 0) maxT else null
        )
    }

    fun renderForViewport(
        band: HeatBand,
        viewport: GeoBounds?,
        cacheKey: String = "",
        zoom: Double = profile.gpsRepZoom(band)
    ): GpsHeatViewportResult {
        val effectiveZoom = if (zoom.isFinite() && zoom > 0.0) zoom else profile.gpsRepZoom(band)
        val bucket = HeatViewport.quantize(viewport, band, profile.viewportPadRatio)
        val level = profile.gpsAggIndexForZoom(effectiveZoom)
        val global = scaleResult(level)
        val local = global.budgetConstrained && bucket != null
        val res = if (local) {
            localScaleResult(level, bucket!!, global.referenceWeight, global.targetAggM)
        } else {
            global
        }
        val a = res.arrays
        val refWeight = res.referenceWeight
        val displayWeights = displayWeights(a, refWeight, effectiveZoom)
        val (json, emitted) = HeatJson.buildWeightedGeoJson(a.lat, a.lng, displayWeights, a.size) { i ->
            if (local) true else HeatViewport.contains(a.lat[i], a.lng[i], bucket)
        }
        return GpsHeatViewportResult(
            cacheKey = cacheKey,
            json = json,
            featureCount = emitted,
            stats = viewportStats(viewport),
            band = band,
            effectiveAggM = res.effectiveAggM,
            contributionCountBeforeBudget = res.contributionBeforeBudget,
            contributionTotal = a.size,
            sceneValidCount = validRecordCount,
            diagnostics = diagnostics
        )
    }

    private fun lowerBoundLat(lat: Double): Int {
        var lo = 0
        var hi = validRecordCount
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (recordLat[mid] < lat) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun upperBoundLat(lat: Double): Int {
        var lo = 0
        var hi = validRecordCount
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (recordLat[mid] <= lat) lo = mid + 1 else hi = mid
        }
        return lo
    }

    companion object {

        fun build(
            points: List<TrackPoint>,
            year: Int?,
            zone: ZoneId = ZoneId.systemDefault(),
            profile: HeatProfile = HeatProfile.DEFAULT,
            window: TimeWindow? = null
        ): GpsActivityHeatScene {
            var total = 0
            var known = 0
            var unknownZero = 0
            var unknownNull = 0
            var accExcluded = 0
            var invalidCoord = 0
            var untimed = 0
            var yearExcluded = 0
            var dupExact = 0
            var dupTime = 0
            var jumpExcluded = 0

            val raw = ArrayList<RawGps>()
            for (p in points) {
                if (p.kind != KIND_TRACK && p.kind != KIND_UNKNOWN) continue
                total++
                val acc = p.accuracy
                when {
                    acc == null || !acc.isFinite() -> unknownNull++
                    acc <= 0.0 -> unknownZero++
                    acc > profile.accuracyMaxM -> accExcluded++
                    else -> known++
                }
                if (profile.isAccuracyExcluded(acc)) continue
                val lat = p.lat
                val lng = p.lng
                if (!lat.isFinite() || !lng.isFinite() ||
                    lat < -90.0 || lat > 90.0 || lng < -180.0 || lng > 180.0 ||
                    (lat == 0.0 && lng == 0.0)
                ) {
                    invalidCoord++
                    continue
                }
                val t = p.time
                if (t == null) {
                    untimed++
                    continue
                }
                if (year != null) {
                    val y = Instant.ofEpochMilli(t).atZone(zone).year
                    if (y != year) {
                        yearExcluded++
                        continue
                    }
                }
                if (window != null && !window.contains(t)) continue
                val radiusAcc = if (profile.isUnknownAccuracy(acc)) profile.accuracyUnknownFallbackM else acc!!
                raw.add(
                    RawGps(
                        lat = lat,
                        lng = lng,
                        time = t,
                        accuracyForRadiusM = radiusAcc,
                        q = profile.gpsQuality(acc),
                        segment = p.segment,
                        name = p.name,
                        sortKey = p.key,
                        accuracySort = if (acc == null || !acc.isFinite()) Double.POSITIVE_INFINITY else acc,
                        meta = p.meta
                    )
                )
            }

            raw.sortWith(
                compareBy<RawGps> { it.time }
                    .thenBy { it.lat }
                    .thenBy { it.lng }
                    .thenBy { it.accuracySort }
                    .thenBy { it.segment ?: "" }
                    .thenBy { it.name ?: "" }
                    .thenBy { it.sortKey }
                    .thenBy { it.meta ?: "" }
            )

            val dedup = ArrayList<RawGps>(raw.size)
            var lastDupTime = 0L
            var lastDupLat = 0.0
            var lastDupLng = 0.0
            var hasDup = false
            for (r in raw) {
                if (hasDup && r.time == lastDupTime && r.lat == lastDupLat && r.lng == lastDupLng) {
                    dupExact++
                    continue
                }
                dedup.add(r)
                lastDupTime = r.time
                lastDupLat = r.lat
                lastDupLng = r.lng
                hasDup = true
            }

            val uniqueTime = ArrayList<GpsPoint>(dedup.size)
            var lastTime: Long? = null
            for (r in dedup) {
                if (lastTime != null && r.time == lastTime) {
                    dupTime++
                    continue
                }
                lastTime = r.time
                uniqueTime.add(
                    GpsPoint(r.lat, r.lng, r.time, r.accuracyForRadiusM, r.q, r.segment)
                )
            }

            // 先按分段和最大间隔切开，再在每个连续段内剔除无法延续的高速漂移点。
            val rawSegments = ArrayList<ArrayList<GpsPoint>>()
            var current = ArrayList<GpsPoint>()
            var prev: GpsPoint? = null
            for (p in uniqueTime) {
                if (prev == null) {
                    current.add(p)
                    prev = p
                    continue
                }
                val dt = p.time - prev.time
                val segmentBreak = prev.segment != p.segment
                if (segmentBreak || dt > profile.linkMaxGapMin * 60_000.0) {
                    if (current.isNotEmpty()) rawSegments.add(current)
                    current = ArrayList()
                    current.add(p)
                    prev = p
                    continue
                }
                current.add(p)
                prev = p
            }
            if (current.isNotEmpty()) rawSegments.add(current)

            val segments = ArrayList<ArrayList<GpsPoint>>(rawSegments.size)
            for (rawSeg in rawSegments) {
                val seg = ArrayList<GpsPoint>(rawSeg.size)
                for (p in rawSeg) {
                    if (seg.isNotEmpty()) {
                        val last = seg.last()
                        val step = TrackMotionPolicy.step(last.lat, last.lng, last.time, p.lat, p.lng, p.time)
                        if (step != null && step.speedKmh > TrackMotionPolicy.MAX_SPEED_KMH) {
                            jumpExcluded++
                            continue
                        }
                    }
                    seg.add(p)
                    while (seg.size >= 3) {
                        val n = seg.size
                        val a = seg[n - 3]
                        val b = seg[n - 2]
                        val c = seg[n - 1]
                        if (TrackMotionPolicy.isDriftMiddle(
                                a.lat, a.lng, a.time,
                                b.lat, b.lng, b.time,
                                c.lat, c.lng, c.time
                            )
                        ) {
                            seg.removeAt(n - 2)
                            jumpExcluded++
                        } else break
                    }
                }
                if (seg.isNotEmpty()) segments.add(seg)
            }

            val acceptedAll = ArrayList<GpsPoint>()
            for (seg in segments) acceptedAll.addAll(seg)

            val rawStays = ArrayList<GpsHeatStay>()
            val moveLat1 = DoubleBuilder()
            val moveLng1 = DoubleBuilder()
            val moveLat2 = DoubleBuilder()
            val moveLng2 = DoubleBuilder()
            val moveDtMs = ArrayList<Long>()
            val moveWeight = DoubleBuilder()
            val isoLat = DoubleBuilder()
            val isoLng = DoubleBuilder()
            val isoWeight = DoubleBuilder()

            for (seg in segments) {
                if (seg.size == 1) {
                    val p = seg[0]
                    isoLat.add(p.lat)
                    isoLng.add(p.lng)
                    isoWeight.add(profile.isolatedWeightMin * p.q)
                    continue
                }
                val stayLinks = detectStays(seg, rawStays, profile)
                for (k in 0 until seg.size - 1) {
                    if (stayLinks[k]) continue
                    val a = seg[k]
                    val b = seg[k + 1]
                    val dtMs = b.time - a.time
                    val dtMin = dtMs / 60_000.0
                    val wLink = min(dtMin, profile.moveLinkCapMin) * min(a.q, b.q)
                    moveLat1.add(a.lat)
                    moveLng1.add(a.lng)
                    moveLat2.add(b.lat)
                    moveLng2.add(b.lng)
                    moveDtMs.add(dtMs)
                    moveWeight.add(wLink)
                }
            }

            val staySorted = rawStays.sortedWith(
                compareBy<GpsHeatStay> { it.lat }
                    .thenBy { it.lng }
                    .thenBy { it.startTime }
                    .thenBy { it.durationMs }
                    .thenBy { it.weight }
            )
            var stayClustLat = DoubleArray(0)
            var stayClustLng = DoubleArray(0)
            var stayClustWeight = DoubleArray(0)
            if (staySorted.isNotEmpty()) {
                val n = staySorted.size
                val clustered = HeatClusterer.cluster(
                    latIn = DoubleArray(n) { staySorted[it].lat },
                    lngIn = DoubleArray(n) { staySorted[it].lng },
                    centerWeightIn = IntArray(n) { 1 },
                    rawCountIn = IntArray(n) { 1 },
                    heatWeightIn = DoubleArray(n) { staySorted[it].weight },
                    aggMeters = profile.stayClusterRadiusM,
                    softCap = 1,
                    capHeat = false
                )
                stayClustLat = clustered.lat
                stayClustLng = clustered.lng
                stayClustWeight = clustered.weight
            }

            acceptedAll.sortWith(
                compareBy<GpsPoint> { it.lat }.thenBy { it.lng }.thenBy { it.time }
            )
            val nValid = acceptedAll.size
            val recordLat = DoubleArray(nValid) { acceptedAll[it].lat }
            val recordLng = DoubleArray(nValid) { acceptedAll[it].lng }
            val recordTime = LongArray(nValid) { acceptedAll[it].time }

            var stayTotal = 0L
            var stayMax = 0L
            for (s in rawStays) {
                stayTotal += s.durationMs
                if (s.durationMs > stayMax) stayMax = s.durationMs
            }
            val diagnostics = GpsHeatDiagnostics(
                inputTrackCount = total,
                knownAccuracyCount = known,
                unknownAccuracyZeroCount = unknownZero,
                unknownAccuracyNullCount = unknownNull,
                accuracyExcludedCount = accExcluded,
                invalidCoordinateCount = invalidCoord,
                untimedCount = untimed,
                yearExcludedCount = yearExcluded,
                duplicateExactCount = dupExact,
                duplicateTimeCount = dupTime,
                jumpExcludedCount = jumpExcluded,
                validRecordCount = nValid,
                segmentCount = segments.size,
                stayCount = rawStays.size,
                stayClusterCount = stayClustWeight.size,
                isolatedPointCount = isoWeight.size,
                movementLinkCount = moveWeight.size,
                stayTotalDurationMs = stayTotal,
                stayMaxDurationMs = stayMax
            )
            return GpsActivityHeatScene(
                recordLat = recordLat,
                recordLng = recordLng,
                recordTime = recordTime,
                moveLat1 = moveLat1.toArray(),
                moveLng1 = moveLng1.toArray(),
                moveLat2 = moveLat2.toArray(),
                moveLng2 = moveLng2.toArray(),
                moveDtMs = moveDtMs.toLongArray(),
                moveWeight = moveWeight.toArray(),
                stayClustLat = stayClustLat,
                stayClustLng = stayClustLng,
                stayClustWeight = stayClustWeight,
                isoLat = isoLat.toArray(),
                isoLng = isoLng.toArray(),
                isoWeight = isoWeight.toArray(),
                rawStays = rawStays.toList(),
                diagnostics = diagnostics,
                profile = profile
            )
        }

        private class SequenceTrackers(
            private val profile: HeatProfile,
            anchorLng: Double
        ) {
            val lat = MedianTracker()
            val lng = MedianTracker()
            val acc = MedianTracker()
            val q = MedianTracker()
            private val anchor = anchorLng

            fun add(p: GpsPoint) {
                lat.add(p.lat)
                lng.add(anchor + wrapDeltaLng(p.lng - anchor))
                acc.add(p.accuracyForRadiusM)
                q.add(p.q)
            }

            fun medianLat(): Double = lat.median()
            fun medianLng(): Double = wrapLng(lng.median())
            fun stayRadius(): Double = (1.5 * acc.median()).coerceIn(profile.stayRadiusM, profile.stayRadiusMaxM)
            fun medianQuality(): Double = q.median().coerceIn(profile.accuracyQMin, 1.0)
        }

        private fun detectStays(
            seg: List<GpsPoint>,
            out: MutableList<GpsHeatStay>,
            profile: HeatProfile
        ): BooleanArray {
            val m = seg.size
            val stayLink = BooleanArray(max(0, m - 1))
            val minDurMs = (profile.stayMinDurationMin * 60_000.0).toLong()
            val maxGapMs = (profile.stayMaxGapMin * 60_000.0).toLong()
            var i = 0
            while (i < m) {
                val trackers = SequenceTrackers(profile, seg[i].lng).apply { add(seg[i]) }
                var j = i + 1
                while (j < m) {
                    val dt = seg[j].time - seg[j - 1].time
                    if (dt > maxGapMs) break
                    val medLat = trackers.medianLat()
                    val medLng = trackers.medianLng()
                    val d = haversineMeters(medLat, medLng, seg[j].lat, seg[j].lng)
                    if (d <= trackers.stayRadius() + 1e-9) {
                        trackers.add(seg[j])
                        j++
                    } else {
                        break
                    }
                }
                val durationMs = seg[j - 1].time - seg[i].time
                if (j - i >= 2 && durationMs >= minDurMs) {
                    for (k in i until j - 1) stayLink[k] = true
                    val durMin = durationMs / 60_000.0
                    val saturated = profile.staySMaxMin * (1.0 - exp(-durMin / profile.stayTauMin))
                    val q = trackers.medianQuality()
                    out.add(
                        GpsHeatStay(
                            lat = trackers.medianLat(),
                            lng = trackers.medianLng(),
                            startTime = seg[i].time,
                            durationMs = durationMs,
                            weight = saturated * q,
                            quality = q
                        )
                    )
                    i = j
                } else {
                    i++
                }
            }
            return stayLink
        }
    }
}
