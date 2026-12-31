// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.KIND_PHOTO
import com.timelinevoyager.app.data.TrackPoint
import java.time.Instant
import java.time.ZoneId

/** 照片热力簇快照（测试/诊断用；生产渲染不构造该列表）。 */
data class PhotoHeatCluster(
    val lat: Double,
    val lng: Double,
    val weight: Double,
    val normalizedWeight: Double,
    val rawCount: Int
)

data class PhotoHeatViewportResult(
    val cacheKey: String,
    val json: String,
    val featureCount: Int,
    val stats: HeatViewportStats,
    val band: HeatBand,
    val effectiveAggM: Double,
    val clusterTotal: Int,
    val sceneRawCount: Int
)

/**
 * 照片热力场景。
 *
 * - 仅保存有效照片的紧凑数组（lat/lng/time），不复制 TrackPoint 对象，不修改原始点集。
 * - 原始有效照片数量与热力聚合权重完全分离：viewportStats 始终基于原始索引统计。
 * - 聚类按 4 个缩放档位惰性计算并缓存；输入顺序不影响结果；聚合不截断，超 20,000 特征时按 D*2 再聚合且权重守恒。
 * - 全局参考权重在一次场景构建中确定，不随视口/缩放档位/主题变化；档位显示增益为固定常量，
 *   用于避免国家级/省级低缩放多簇重叠导致整片红色饱和，只影响显示权重、不改簇权重与原始数量。
 */
class PhotoHeatScene private constructor(
    private val rawLat: DoubleArray,
    private val rawLng: DoubleArray,
    private val rawTime: LongArray,
    val rawCount: Int,
    val wRef: Double,
    val profile: HeatProfile
) {
    private data class BandResult(
        val arrays: ClusterArrays,
        val normalized: DoubleArray,
        val effectiveAggM: Double
    )

    private val bandLock = Any()
    private val bandCache = HashMap<HeatBand, BandResult>(4)
    private val ones: IntArray = IntArray(rawCount) { 1 }

    private fun bandResult(band: HeatBand): BandResult {
        synchronized(bandLock) {
            bandCache[band]?.let { return it }
            val d0 = profile.photoAggM(band)
            var eff = d0
            var arrays = HeatClusterer.cluster(
                latIn = rawLat,
                lngIn = rawLng,
                centerWeightIn = ones,
                rawCountIn = ones,
                heatWeightIn = DoubleArray(0),
                aggMeters = d0,
                softCap = profile.photoSoftCap,
                capHeat = true
            )
            var guard = 0
            while (arrays.size > profile.maxFeatures && guard < 40) {
                eff *= 2.0
                arrays = HeatClusterer.mergeDeterministic(arrays, eff)
                guard++
            }
            val gain = profile.photoGain(band)
            val norm = DoubleArray(arrays.size) { i ->
                val raw = if (wRef > 0.0) arrays.weight[i] / wRef else 1.0
                (raw * gain).coerceIn(0.0, 1.0)
            }
            val result = BandResult(arrays, norm, eff)
            bandCache[band] = result
            return result
        }
    }

    /** 档位聚合后的簇数量（未按视口裁剪）。 */
    fun clusterCount(band: HeatBand): Int = bandResult(band).arrays.size

    /** 档位实际使用的聚合距离（超过特征预算时逐次 ×2）。 */
    fun effectiveAggM(band: HeatBand): Double = bandResult(band).effectiveAggM

    /** 档位聚合后的总权重；未触发预算再聚合时等于 Σ min(簇原始数量, softCap)。 */
    fun totalWeight(band: HeatBand): Double {
        val a = bandResult(band).arrays
        var s = 0.0
        for (i in 0 until a.size) s += a.weight[i]
        return s
    }

    fun clustersSnapshot(band: HeatBand): List<PhotoHeatCluster> {
        val res = bandResult(band)
        val a = res.arrays
        return List(a.size) { i ->
            PhotoHeatCluster(a.lat[i], a.lng[i], a.weight[i], res.normalized[i], a.rawCount[i])
        }
    }

    /** 当前视野原始有效照片统计；聚合与软权重上限不影响该结果。 */
    fun viewportStats(bounds: GeoBounds?): HeatViewportStats {
        if (rawCount == 0) return HeatViewportStats()
        var count = 0
        var minT = Long.MAX_VALUE
        var maxT = Long.MIN_VALUE
        var hasTimed = false

        fun visit(i: Int) {
            val t = rawTime[i]
            if (t != NO_TIME) {
                hasTimed = true
                if (t < minT) minT = t
                if (t > maxT) maxT = t
            }
            count++
        }

        if (bounds == null) {
            for (i in 0 until rawCount) visit(i)
        } else {
            if (bounds.maxLat >= rawLat[0] && bounds.minLat <= rawLat[rawCount - 1]) {
                val start = lowerBoundLat(bounds.minLat)
                val end = upperBoundLat(bounds.maxLat)
                for (i in start until end) {
                    if (!lngInRange(rawLng[i], bounds.minLng, bounds.maxLng)) continue
                    visit(i)
                }
            }
        }
        return HeatViewportStats(
            rawCount = count,
            earliestMs = if (hasTimed) minT else null,
            latestMs = if (hasTimed) maxT else null
        )
    }

    /**
     * 为指定档位和视口生成带权 GeoJSON。
     * 视口先按档位量化外扩 25% 作为裁剪/缓存范围；统计仍使用精确视口 bounds。
     */
    fun renderForViewport(band: HeatBand, viewport: GeoBounds?, cacheKey: String = ""): PhotoHeatViewportResult {
        val bucket = HeatViewport.quantize(viewport, band, profile.viewportPadRatio)
        val res = bandResult(band)
        val a = res.arrays
        val (json, emitted) = HeatJson.buildWeightedGeoJson(a.lat, a.lng, res.normalized, a.size) { i ->
            HeatViewport.contains(a.lat[i], a.lng[i], bucket)
        }
        return PhotoHeatViewportResult(
            cacheKey = cacheKey,
            json = json,
            featureCount = emitted,
            stats = viewportStats(viewport),
            band = band,
            effectiveAggM = res.effectiveAggM,
            clusterTotal = a.size,
            sceneRawCount = rawCount
        )
    }

    private fun lowerBoundLat(lat: Double): Int {
        var lo = 0
        var hi = rawCount
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (rawLat[mid] < lat) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun upperBoundLat(lat: Double): Int {
        var lo = 0
        var hi = rawCount
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (rawLat[mid] <= lat) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private class RawPhoto(
        val lat: Double,
        val lng: Double,
        val time: Long,
        val name: String?,
        val sortKey: String
    )

    companion object {
        internal const val NO_TIME = Long.MIN_VALUE

        fun build(
            points: List<TrackPoint>,
            year: Int?,
            zone: ZoneId = ZoneId.systemDefault(),
            profile: HeatProfile = HeatProfile.DEFAULT,
            window: TimeWindow? = null
        ): PhotoHeatScene {
            val cand = ArrayList<RawPhoto>()
            for (p in points) {
                if (p.kind != KIND_PHOTO) continue
                val lat = p.lat
                val lng = p.lng
                if (!lat.isFinite() || !lng.isFinite()) continue
                if (lat < -90.0 || lat > 90.0 || lng < -180.0 || lng > 180.0) continue
                if (lat == 0.0 && lng == 0.0) continue
                val t = p.time
                if (year != null) {
                    if (t == null) continue
                    val y = Instant.ofEpochMilli(t).atZone(zone).year
                    if (y != year) continue
                }
                if (window != null && (t == null || !window.contains(t))) continue
                cand.add(RawPhoto(lat, lng, t ?: NO_TIME, p.name, p.key))
            }
            cand.sortWith(
                compareBy<RawPhoto> { it.lat }
                    .thenBy { it.lng }
                    .thenBy { it.time }
                    .thenBy { it.name ?: "" }
                    .thenBy { it.sortKey }
            )
            val n = cand.size
            val lat = DoubleArray(n) { cand[it].lat }
            val lng = DoubleArray(n) { cand[it].lng }
            val time = LongArray(n) { cand[it].time }
            val wRef = maxOf(1.0, profile.wRefMinPhoto)
            return PhotoHeatScene(lat, lng, time, n, wRef, profile)
        }
    }
}