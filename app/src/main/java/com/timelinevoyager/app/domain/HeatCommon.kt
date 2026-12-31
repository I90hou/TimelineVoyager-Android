// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.domain

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

private const val EARTH_RADIUS_M = EARTH_RADIUS_KM * 1000.0

internal fun haversineMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double =
    haversineKm(lat1, lng1, lat2, lng2) * 1000.0

/** 归一化经度到 [-180, 180)。 */
internal fun wrapLng(lng: Double): Double {
    var r = ((lng + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
    if (r == -180.0 && lng > 0.0) r = 180.0
    return r
}

/** 经度是否在视口范围内；支持跨日期变更线（minLng > maxLng）以及 MapLibre 展开后的经度。 */
internal fun lngInRange(lng: Double, minLng: Double, maxLng: Double): Boolean {
    var min = minLng
    var max = maxLng
    if (max < min) max += 360.0
    val span = max - min
    if (span >= 360.0 - 1e-9) return true
    if (span < 0.0) return false
    val d = ((lng - min) % 360.0 + 360.0) % 360.0
    return d <= span + 1e-9
}

object HeatViewport {

    private fun stepFor(band: HeatBand): Double = when (band) {
        HeatBand.WORLD -> 10.0
        HeatBand.REGION -> 2.0
        HeatBand.CITY -> 0.25
        HeatBand.STREET -> 0.02
    }

    /**
     * 视口裁剪缓冲：先按 padRatio 外扩，再按档位向外对齐到量化网格。
     * 返回 null 表示全球（缩放很小、经度跨度覆盖全球或调用方没有视口）。
     */
    fun quantize(viewport: GeoBounds?, band: HeatBand, padRatio: Double): GeoBounds? {
        if (viewport == null) return null
        if (!viewport.minLat.isFinite() || !viewport.maxLat.isFinite() ||
            !viewport.minLng.isFinite() || !viewport.maxLng.isFinite()
        ) return null
        val latSpan = max(0.0, viewport.maxLat - viewport.minLat)
        val lngSpanRaw = viewport.maxLng - viewport.minLng
        val lngSpan = if (lngSpanRaw < 0.0) lngSpanRaw + 360.0 else lngSpanRaw
        if (lngSpan >= 359.5) return null

        val latPad = latSpan * padRatio
        val lngPad = lngSpan * padRatio
        val minLat = (viewport.minLat - latPad).coerceIn(-90.0, 90.0)
        val maxLat = (viewport.maxLat + latPad).coerceIn(-90.0, 90.0)
        var minLng = viewport.minLng
        var maxLng = viewport.maxLng
        if (maxLng < minLng) maxLng += 360.0
        minLng -= lngPad
        maxLng += lngPad
        if (maxLng - minLng >= 360.0) return null

        val step = stepFor(band)
        val minLatQ = max(-90.0, floor(minLat / step) * step)
        val maxLatQ = min(90.0, ceil(maxLat / step) * step)
        val minLngQ = floor(minLng / step) * step
        val maxLngQ = ceil(maxLng / step) * step
        return GeoBounds(minLatQ, maxLatQ, minLngQ, maxLngQ)
    }

    fun key(bounds: GeoBounds?): String {
        if (bounds == null) return "world"
        return String.format(
            java.util.Locale.US, "%.4f,%.4f,%.4f,%.4f",
            bounds.minLat, bounds.maxLat, bounds.minLng, bounds.maxLng
        )
    }

    fun contains(lat: Double, lng: Double, bounds: GeoBounds?): Boolean {
        if (bounds == null) return true
        if (lat < bounds.minLat || lat > bounds.maxLat) return false
        return lngInRange(lng, bounds.minLng, bounds.maxLng)
    }
}

internal data class ClusterArrays(
    val lat: DoubleArray,
    val lng: DoubleArray,
    val weight: DoubleArray,
    val rawCount: IntArray,
    val size: Int
) {
    companion object {
        val EMPTY = ClusterArrays(DoubleArray(0), DoubleArray(0), DoubleArray(0), IntArray(0), 0)
    }
}

/**
 * 确定性贪心质心聚类：
 * - 输入顺序必须已经由调用方确定（照片按 lat/lng/time/name/key 排序，预算再聚合按 lat/lng/weight/rawCount 排序）。
 * - 用单位球面 3D 向量求质心，距离用 haversine，天然覆盖高纬度和跨日期变更线。
 * - 用球面弦长网格加速邻域查询：弦长 ≤ 弧长 ≤ D，因此 27 个相邻格足以覆盖所有候选。
 * - 与已有簇质心距离 ≤ D 时并入最近簇（距离相同取较小簇 id），否则新建簇；不会无限链式合并。
 * - raw 聚类权重 = min(成员数, softCap)；预算再聚合 capHeat=false 时权重求和守恒。
 */
internal object HeatClusterer {

    private const val CELL_OFFSET = 1_100_000L

    private fun cellKey(i: Int, j: Int, k: Int): Long {
        val a = (i.toLong() + CELL_OFFSET).coerceIn(0L, (1L shl 21) - 1)
        val b = (j.toLong() + CELL_OFFSET).coerceIn(0L, (1L shl 21) - 1)
        val c = (k.toLong() + CELL_OFFSET).coerceIn(0L, (1L shl 21) - 1)
        return (a shl 42) or (b shl 21) or c
    }

    private fun cellIndex(coord: Double, cell: Double): Int = floor(coord / cell).toInt()

    private fun centroid(sumX: Double, sumY: Double, sumZ: Double): Pair<Double, Double> {
        val n = sqrt(sumX * sumX + sumY * sumY + sumZ * sumZ)
        if (!n.isFinite() || n < 1e-12) return 0.0 to 0.0
        val x = sumX / n
        val y = sumY / n
        val z = sumZ / n
        val lat = Math.toDegrees(asin(z.coerceIn(-1.0, 1.0)))
        val lng = wrapLng(Math.toDegrees(atan2(y, x)))
        return lat to lng
    }


    /**
     * 高缩放 GPS 局部网格聚合：按固定球面面积格直接合并，不链式吞并相邻格。
     * 保持总权重守恒，避免贪心质心聚类在道路上生成间距远大于 agg 的孤立锚点。
     */
    fun clusterGrid(
        latIn: DoubleArray,
        lngIn: DoubleArray,
        heatWeightIn: DoubleArray,
        aggMeters: Double
    ): ClusterArrays {
        val n = latIn.size
        if (n == 0) return ClusterArrays.EMPTY
        val d = max(0.5, aggMeters)
        val cell = max(1e-12, d / EARTH_RADIUS_M)
        val sumX = DoubleArray(n)
        val sumY = DoubleArray(n)
        val sumZ = DoubleArray(n)
        val cHeat = DoubleArray(n)
        val cRaw = IntArray(n)
        val cKey = LongArray(n)
        val slot = HashMap<Long, Int>(max(16, n / 2))
        var count = 0
        for (idx in 0 until n) {
            val radLat = Math.toRadians(latIn[idx])
            val radLng = Math.toRadians(lngIn[idx])
            val cosLat = cos(radLat)
            val ux = cosLat * cos(radLng)
            val uy = cosLat * sin(radLng)
            val uz = sin(radLat)
            val key = cellKey(cellIndex(ux, cell), cellIndex(uy, cell), cellIndex(uz, cell))
            val cid = slot.getOrPut(key) {
                val id = count++
                cKey[id] = key
                id
            }
            val w = heatWeightIn[idx]
            sumX[cid] += ux * w
            sumY[cid] += uy * w
            sumZ[cid] += uz * w
            cHeat[cid] += w
            cRaw[cid] += 1
        }
        val lat = DoubleArray(count)
        val lng = DoubleArray(count)
        for (cid in 0 until count) {
            val (clat, clng) = centroid(sumX[cid], sumY[cid], sumZ[cid])
            lat[cid] = clat
            lng[cid] = clng
        }
        return ClusterArrays(lat, lng, cHeat.copyOf(count), cRaw.copyOf(count), count)
    }

    fun cluster(
        latIn: DoubleArray,
        lngIn: DoubleArray,
        centerWeightIn: IntArray,
        rawCountIn: IntArray,
        heatWeightIn: DoubleArray,
        aggMeters: Double,
        softCap: Int,
        capHeat: Boolean
    ): ClusterArrays {
        val n = latIn.size
        if (n == 0) return ClusterArrays.EMPTY
        val d = max(0.5, aggMeters)
        val cell = max(1e-12, d / EARTH_RADIUS_M)

        val maxC = n
        val sumX = DoubleArray(maxC)
        val sumY = DoubleArray(maxC)
        val sumZ = DoubleArray(maxC)
        val cLat = DoubleArray(maxC)
        val cLng = DoubleArray(maxC)
        val cRaw = IntArray(maxC)
        val cHeat = DoubleArray(maxC)
        val cCell = LongArray(maxC)
        val grid = HashMap<Long, MutableList<Int>>(max(16, n / 4))

        var count = 0
        for (idx in 0 until n) {
            val lat = latIn[idx]
            val lng = lngIn[idx]
            val radLat = Math.toRadians(lat)
            val radLng = Math.toRadians(lng)
            val cosLat = cos(radLat)
            val ux = cosLat * cos(radLng)
            val uy = cosLat * sin(radLng)
            val uz = sin(radLat)

            val ci = cellIndex(ux, cell)
            val cj = cellIndex(uy, cell)
            val ck = cellIndex(uz, cell)

            var bestCid = -1
            var bestDist = Double.MAX_VALUE
            for (di in -1..1) for (dj in -1..1) for (dk in -1..1) {
                val list = grid[cellKey(ci + di, cj + dj, ck + dk)] ?: continue
                for (cid in list) {
                    val dist = haversineMeters(cLat[cid], cLng[cid], lat, lng)
                    if (dist <= d + 1e-9) {
                        if (dist < bestDist || (dist == bestDist && (bestCid < 0 || cid < bestCid))) {
                            bestDist = dist
                            bestCid = cid
                        }
                    }
                }
            }

            val cw = centerWeightIn[idx].toDouble()
            if (bestCid < 0) {
                val cid = count++
                sumX[cid] = ux * cw
                sumY[cid] = uy * cw
                sumZ[cid] = uz * cw
                cRaw[cid] = rawCountIn[idx]
                cHeat[cid] = if (capHeat) min(cRaw[cid], softCap).toDouble() else heatWeightIn[idx]
                val (clat, clng) = centroid(sumX[cid], sumY[cid], sumZ[cid])
                cLat[cid] = clat
                cLng[cid] = clng
                val key = cellKey(ci, cj, ck)
                cCell[cid] = key
                grid.getOrPut(key) { ArrayList(2) }.add(cid)
            } else {
                val oldKey = cCell[bestCid]
                grid[oldKey]?.let { list ->
                    list.remove(bestCid)
                    if (list.isEmpty()) grid.remove(oldKey)
                }
                sumX[bestCid] += ux * cw
                sumY[bestCid] += uy * cw
                sumZ[bestCid] += uz * cw
                cRaw[bestCid] += rawCountIn[idx]
                cHeat[bestCid] = if (capHeat) min(cRaw[bestCid], softCap).toDouble() else cHeat[bestCid] + heatWeightIn[idx]
                val (clat, clng) = centroid(sumX[bestCid], sumY[bestCid], sumZ[bestCid])
                cLat[bestCid] = clat
                cLng[bestCid] = clng
                val rLat = Math.toRadians(clat)
                val rLng = Math.toRadians(clng)
                val nx = cos(rLat) * cos(rLng)
                val ny = cos(rLat) * sin(rLng)
                val nz = sin(rLat)
                val newKey = cellKey(cellIndex(nx, cell), cellIndex(ny, cell), cellIndex(nz, cell))
                cCell[bestCid] = newKey
                grid.getOrPut(newKey) { ArrayList(2) }.add(bestCid)
            }
        }
        return ClusterArrays(
            lat = cLat.copyOf(count),
            lng = cLng.copyOf(count),
            weight = cHeat.copyOf(count),
            rawCount = cRaw.copyOf(count),
            size = count
        )
    }

    /** 对已有超簇按 (lat,lng,weight,rawCount) 确定性排序后再次聚合，权重求和守恒。 */
    fun mergeDeterministic(source: ClusterArrays, aggMeters: Double): ClusterArrays {
        if (source.size == 0) return ClusterArrays.EMPTY
        val order = (0 until source.size).sortedWith(
            compareBy<Int> { source.lat[it] }
                .thenBy { source.lng[it] }
                .thenBy { source.weight[it] }
                .thenBy { source.rawCount[it] }
        )
        val latIn = DoubleArray(source.size) { source.lat[order[it]] }
        val lngIn = DoubleArray(source.size) { source.lng[order[it]] }
        val rawIn = IntArray(source.size) { source.rawCount[order[it]] }
        val heatIn = DoubleArray(source.size) { source.weight[order[it]] }
        return cluster(
            latIn = latIn,
            lngIn = lngIn,
            centerWeightIn = rawIn,
            rawCountIn = rawIn,
            heatWeightIn = heatIn,
            aggMeters = aggMeters,
            softCap = 1,
            capHeat = false
        )
    }
}

internal object HeatJson {

    private fun appendFixed(sb: StringBuilder, value: Double, decimals: Int) {
        if (!value.isFinite()) {
            sb.append('0')
            return
        }
        var scale = 1L
        repeat(decimals) { scale *= 10L }
        val scaled = Math.round(value * scale)
        val negative = scaled < 0
        var absVal = if (negative) -scaled else scaled
        if (negative && absVal != 0L) sb.append('-')
        sb.append(absVal / scale)
        sb.append('.')
        var frac = absVal % scale
        var div = scale / 10L
        while (div > 0L) {
            sb.append(('0' + (frac / div).toInt()))
            frac %= div
            div /= 10L
        }
    }

    /** 构造照片热力带权 GeoJSON：每个簇 1 个 Feature，属性 w 为全局归一化后的权重。 */
    fun buildWeightedGeoJson(
        lat: DoubleArray,
        lng: DoubleArray,
        normalizedWeight: DoubleArray,
        size: Int,
        filter: (Int) -> Boolean
    ): Pair<String, Int> {
        val sb = StringBuilder(max(64, size * 96))
        sb.append("{\"type\":\"FeatureCollection\",\"features\":[")
        var emitted = 0
        for (i in 0 until size) {
            if (!filter(i)) continue
            if (emitted > 0) sb.append(',')
            emitted++
            sb.append("{\"type\":\"Feature\",\"geometry\":{\"type\":\"Point\",\"coordinates\":[")
            appendFixed(sb, lng[i], 7)
            sb.append(',')
            appendFixed(sb, lat[i], 7)
            sb.append("]},\"properties\":{\"w\":")
            appendFixed(sb, normalizedWeight[i], 6)
            sb.append("}}")
        }
        sb.append("]}")
        return sb.toString() to emitted
    }
}
/**
 * 照片视口结果缓存键：包含数据源（PHOTO 固定）、时间筛选（年份）、缩放档位、数据集版本与量化后的视口范围；
 * 主题不参与键，因此深/浅主题切换复用同一缓存 GeoJSON，不重新执行密度计算。
 */
internal object HeatCacheKey {
    fun photo(year: Int?, dataVersion: Long, band: HeatBand, bucket: GeoBounds?): String =
        photoKey("year=${year ?: "ALL"}", dataVersion, band, bucket)

    fun photo(selectionToken: String, dataVersion: Long, band: HeatBand, bucket: GeoBounds?): String =
        photoKey(selectionToken, dataVersion, band, bucket)

    private fun photoKey(timeToken: String, dataVersion: Long, band: HeatBand, bucket: GeoBounds?): String =
        "PHOTO|$timeToken|band=${band.key}|v=$dataVersion|vp=${HeatViewport.key(bucket)}"

    fun gps(year: Int?, dataVersion: Long, band: HeatBand, bucket: GeoBounds?, zoomKey: String): String =
        gpsKey("year=${year ?: "ALL"}", dataVersion, band, bucket, zoomKey)

    fun gps(selectionToken: String, dataVersion: Long, band: HeatBand, bucket: GeoBounds?, zoomKey: String): String =
        gpsKey(selectionToken, dataVersion, band, bucket, zoomKey)

    private fun gpsKey(timeToken: String, dataVersion: Long, band: HeatBand, bucket: GeoBounds?, zoomKey: String): String =
        "GPS|$timeToken|band=${band.key}|z=$zoomKey|v=$dataVersion|vp=${HeatViewport.key(bucket)}"
}
