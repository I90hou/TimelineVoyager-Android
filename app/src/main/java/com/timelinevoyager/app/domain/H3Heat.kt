// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.TrackPoint
import com.uber.h3core.H3Core
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** 某一 H3 分辨率下的热力聚合结果，JSON 中每个网格只有一条 Polygon 聚合记录。 */
data class H3HeatLevel(
    val resolution: Int,
    val json: String,
    val visitedCells: Int,
    val maxPasses: Int,
    val maxDwellMs: Long
)

/**
 * GPS 轨迹 H3 热力聚合：
 * - 把连续轨迹段映射到 H3 网格，同一条轨迹在一个网格内只计 1 次经过；
 * - 停留时间按同一网格内相邻时间戳差值累计，长断点/异常跳跃不累计；
 * - 足迹覆盖 = 去重后的网格集合；
 * - 支持 Resolution 2–11；高分辨率（9–11）按当前地图视口按需计算，并分别缓存；
 * - 经过次数与停留时间在所有分辨率下始终独立统计，不因视口裁剪丢失。
 */
class H3HeatScene private constructor(
    private val runs: List<List<TrackPoint>>
) {
    private data class CacheKey(
        val resolution: Int,
        val minLngQ: Int,
        val minLatQ: Int,
        val maxLngQ: Int,
        val maxLatQ: Int
    )

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<CacheKey, H3HeatLevel>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, H3HeatLevel>?): Boolean = size > MAX_CACHE_ENTRIES
    }
    private val h3: H3Core? by lazy {
        runCatching { H3Core.newSystemInstance() }.getOrNull()
    }

    /** 全量计算（用于测试或明确需要全量结果的调用）；应用地图热力图请传入 viewport。 */
    fun levelForResolution(resolution: Int): H3HeatLevel = levelForResolution(resolution, null)

    /**
     * 按分辨率计算热力层；传入 viewport 时只处理视口及其缓冲范围内的轨迹/网格，
     * 视口内各网格的经过次数、停留分钟与全量计算保持一致。
     */
    fun levelForResolution(resolution: Int, viewport: GeoBounds?): H3HeatLevel {
        val res = resolution.coerceIn(MIN_RES, MAX_RES)
        val key = cacheKey(res, viewport)
        synchronized(cacheLock) {
            cache[key]?.let { return it }
        }
        val padded = viewport?.let { padToCacheBucket(padViewport(it), key, res) }
        val level = computeLevel(res, padded)
        synchronized(cacheLock) {
            cache[key] = level
        }
        return level
    }

    private fun computeLevel(res: Int, viewport: GeoBounds?): H3HeatLevel {
        val core = h3 ?: return emptyLevel(res)
        if (runs.isEmpty()) return emptyLevel(res)
        val passCounts = HashMap<Long, Int>(4096)
        val dwellMs = HashMap<Long, Long>(1024)
        val cellsInRun = HashSet<Long>(512)
        val edgeKm = EDGE_KM[res]
        val warp = viewport?.let { warpViewport(it) }
        // 由于格网可能比视口更大（全国视图 res3–5），需要把搜索范围外扩一个格网半径，
        // 这样落在视口外但属于同一可见格网的点位也会纳入该格网的经过次数与停留时间。
        val search = warp?.let { b ->
            val margin = max(0.02, 2.5 * edgeKm / 111.0)
            GeoBounds(
                minLat = (b.minLat - margin).coerceIn(-90.0, 90.0),
                maxLat = (b.maxLat + margin).coerceIn(-90.0, 90.0),
                minLng = (b.minLng - margin).coerceIn(-180.0, 180.0),
                maxLng = (b.maxLng + margin).coerceIn(-180.0, 180.0)
            )
        }
        val inView = HashMap<Long, Boolean>(2048)
        fun keepCell(cell: Long): Boolean {
            if (search == null) return true
            return inView.getOrPut(cell) {
                val c = core.cellToLatLng(cell)
                inBounds(c.lat, c.lng, search)
            }
        }
        for (run in runs) {
            if (run.isEmpty()) continue
            if (search != null && !runTouchesViewport(run, search)) continue
            cellsInRun.clear()
            var prev = run[0]
            var prevCell = core.latLngToCell(prev.lat, prev.lng, res)
            cellsInRun.add(prevCell)
            for (i in 1 until run.size) {
                val cur = run[i]
                val curCell = core.latLngToCell(cur.lat, cur.lng, res)
                cellsInRun.add(curCell)
                if (curCell != prevCell) {
                    addSegmentCells(core, prev.lat, prev.lng, cur.lat, cur.lng, res, edgeKm, cellsInRun)
                }
                val dt = (cur.time ?: 0L) - (prev.time ?: 0L)
                if (dt in 1..MAX_DWELL_GAP_MS && prevCell == curCell && keepCell(curCell)) {
                    dwellMs[curCell] = (dwellMs[curCell] ?: 0L) + dt
                }
                prev = cur
                prevCell = curCell
            }
            // 同一连续轨迹在同一网格只计 1 次经过；不同轨迹/日期分段各自累加
            // 视口模式先按完整轨迹计算再只保留视口内网格，保证边界穿越处经过次数与停留时间不丢失
            for (cell in cellsInRun) {
                if (keepCell(cell)) passCounts[cell] = (passCounts[cell] ?: 0) + 1
            }
        }
        if (passCounts.isEmpty()) return emptyLevel(res)

        var maxPasses = 0
        for (v in passCounts.values) if (v > maxPasses) maxPasses = v
        var maxDwellMs = 0L
        for ((cell, v) in dwellMs) {
            if (passCounts.containsKey(cell) && v > maxDwellMs) maxDwellMs = v
        }
        val passRef = max(8.0, min(80.0, maxPasses.toDouble()))
        val dwellRef = max(30.0, min(600.0, maxDwellMs / 60000.0))

        val cells = passCounts.keys.sorted()
        val sb = StringBuilder(cells.size * 280 + 80)
        sb.append("{\"type\":\"FeatureCollection\",\"features\":[")
        var firstFeature = true
        for (cell in cells) {
            val passes = passCounts[cell] ?: continue
            val dwell = dwellMs[cell] ?: 0L
            val dwellMin = dwell / 60000.0
            val passPart = ln(1.0 + passes) / ln(1.0 + passRef)
            val dwellPart = if (dwellMin > 0.0) ln(1.0 + dwellMin) / ln(1.0 + dwellRef) else 0.0
            val weight = (0.58 * passPart + 0.42 * dwellPart).coerceIn(0.0, 1.0)
            val boundary = runCatching { core.cellToBoundary(cell) }.getOrNull()
            if (boundary == null || boundary.size < 3) continue
            if (!firstFeature) sb.append(',')
            firstFeature = false
            sb.append("{\"type\":\"Feature\",\"geometry\":{\"type\":\"Polygon\",\"coordinates\":[[")
            for ((i, p) in boundary.withIndex()) {
                if (i > 0) sb.append(',')
                sb.append('[')
                appendRounded(sb, p.lng, 100000.0)
                sb.append(',')
                appendRounded(sb, p.lat, 100000.0)
                sb.append(']')
            }
            val p0 = boundary[0]
            sb.append(",[")
            appendRounded(sb, p0.lng, 100000.0)
            sb.append(',')
            appendRounded(sb, p0.lat, 100000.0)
            sb.append(']')
            sb.append("]]},\"properties\":{\"p\":").append(passes)
            sb.append(",\"d\":")
            appendRounded(sb, dwellMin, 10.0)
            sb.append(",\"v\":1,\"w\":")
            appendRounded(sb, weight, 10000.0)
            sb.append("}}")
        }
        sb.append("]}")
        return H3HeatLevel(
            resolution = res,
            json = if (firstFeature) EMPTY else sb.toString(),
            visitedCells = cells.size,
            maxPasses = maxPasses,
            maxDwellMs = maxDwellMs
        )
    }

    private fun addSegmentCells(
        core: H3Core,
        lat1: Double,
        lng1: Double,
        lat2: Double,
        lng2: Double,
        res: Int,
        edgeKm: Double,
        out: MutableSet<Long>
    ) {
        val startCell = core.latLngToCell(lat1, lng1, res)
        val endCell = core.latLngToCell(lat2, lng2, res)
        out.add(startCell)
        out.add(endCell)
        if (startCell == endCell) return
        val distKm = haversineKm(lat1, lng1, lat2, lng2)
        val approxSteps = ceil(distKm / (edgeKm * 0.55)).toInt().coerceAtLeast(1)
        // 较短线段直接用 H3 网格路径，按轨迹段与网格的空间关系补全中间网格
        if (approxSteps <= 80) {
            val path = runCatching { core.gridPathCells(startCell, endCell) }.getOrNull()
            if (path != null) {
                for (cell in path) out.add(cell)
                return
            }
        }
        var dLng = lng2 - lng1
        if (dLng > 180.0) dLng -= 360.0
        if (dLng < -180.0) dLng += 360.0
        val steps = approxSteps.coerceAtMost(MAX_INTERPOLATION_STEPS)
        for (k in 1 until steps) {
            val t = k.toDouble() / steps
            val lat = lat1 + (lat2 - lat1) * t
            var lng = lng1 + dLng * t
            if (lng > 180.0) lng -= 360.0
            if (lng < -180.0) lng += 360.0
            out.add(core.latLngToCell(lat, lng, res))
        }
    }

    private fun appendRounded(sb: StringBuilder, value: Double, scale: Double) {
        val rounded = Math.round(value * scale) / scale
        sb.append(rounded)
    }

    private fun emptyLevel(res: Int) = H3HeatLevel(res, EMPTY, 0, 0, 0L)

    private fun padViewport(v: GeoBounds): GeoBounds {
        val latPad = max(0.01, v.latSpan * VIEWPORT_PAD_RATIO)
        val lngPad = max(0.01, v.lngSpan * VIEWPORT_PAD_RATIO)
        return GeoBounds(
            minLat = (v.minLat - latPad).coerceIn(-90.0, 90.0),
            maxLat = (v.maxLat + latPad).coerceIn(-90.0, 90.0),
            minLng = (v.minLng - lngPad).coerceIn(-180.0, 180.0),
            maxLng = (v.maxLng + lngPad).coerceIn(-180.0, 180.0)
        )
    }

    /** 处理地图跨越日期变更线或返回极小/反向边界的情况。 */
    private fun warpViewport(v: GeoBounds): GeoBounds {
        if (v.maxLng < v.minLng) return GeoBounds(v.minLat, v.maxLat, -180.0, 180.0)
        if (v.maxLng - v.minLng >= 359.5) return GeoBounds(v.minLat, v.maxLat, -180.0, 180.0)
        return v
    }

    private fun cacheKey(res: Int, viewport: GeoBounds?): CacheKey {
        if (viewport == null) return CacheKey(res, Int.MIN_VALUE, Int.MIN_VALUE, Int.MIN_VALUE, Int.MIN_VALUE)
        val snap = when {
            res <= 8 -> 0.05
            res == 9 -> 0.01
            res == 10 -> 0.002
            else -> 0.0005
        }
        fun qMin(v: Double): Int = floor(v / snap).toInt()
        fun qMax(v: Double): Int = ceil(v / snap).toInt()
        return CacheKey(
            resolution = res,
            minLngQ = qMin(viewport.minLng),
            minLatQ = qMin(viewport.minLat),
            maxLngQ = qMax(viewport.maxLng),
            maxLatQ = qMax(viewport.maxLat)
        )
    }

    /** 将计算范围对齐到缓存 key 的量化桶，确保同一缓存 key 内的任意视口都被该结果覆盖。 */
    private fun padToCacheBucket(v: GeoBounds, key: CacheKey, res: Int): GeoBounds {
        if (key.minLatQ == Int.MIN_VALUE) return v
        val snap = when {
            res <= 8 -> 0.05
            res == 9 -> 0.01
            res == 10 -> 0.002
            else -> 0.0005
        }
        return GeoBounds(
            minLat = (key.minLatQ * snap).coerceIn(-90.0, 90.0),
            maxLat = (key.maxLatQ * snap).coerceIn(-90.0, 90.0),
            minLng = (key.minLngQ * snap).coerceIn(-180.0, 180.0),
            maxLng = (key.maxLngQ * snap).coerceIn(-180.0, 180.0)
        )
    }

    private fun runTouchesViewport(run: List<TrackPoint>, b: GeoBounds): Boolean {
        for (p in run) if (inBounds(p.lat, p.lng, b)) return true
        for (i in 1 until run.size) {
            val a = run[i - 1]
            val c = run[i]
            if (segmentIntersects(a.lat, a.lng, c.lat, c.lng, b)) return true
        }
        return false
    }

    private fun inBounds(lat: Double, lng: Double, b: GeoBounds): Boolean =
        lat >= b.minLat && lat <= b.maxLat && lng >= b.minLng && lng <= b.maxLng

    private fun segmentIntersects(lat1: Double, lng1: Double, lat2: Double, lng2: Double, b: GeoBounds): Boolean {
        val segMinLat = min(lat1, lat2)
        val segMaxLat = max(lat1, lat2)
        val segMinLng = min(lng1, lng2)
        val segMaxLng = max(lng1, lng2)
        val bboxIntersects = segMaxLat >= b.minLat && segMinLat <= b.maxLat &&
            segMaxLng >= b.minLng && segMinLng <= b.maxLng
        if (!bboxIntersects) return false
        if (inBounds(lat1, lng1, b) || inBounds(lat2, lng2, b)) return true
        // 两端均在视口外时，粗判线段与视口矩形是否相交（Liang-Barsky 裁剪）
        return clipSegment(lat1, lng1, lat2, lng2, b) != null
    }

    /** Liang-Barsky：返回裁剪后 (lat1,lng1,lat2,lng2)，不相交返回 null。 */
    private fun clipSegment(
        lat1: Double, lng1: Double, lat2: Double, lng2: Double, b: GeoBounds
    ): Quad<Double>? {
        var t0 = 0.0
        var t1 = 1.0
        val dLat = lat2 - lat1
        val dLng = lng2 - lng1
        fun clip(p: Double, q: Double): Boolean {
            if (p == 0.0) return q >= 0.0
            val r = q / p
            if (p < 0.0) {
                if (r > t1) return false
                if (r > t0) t0 = r
            } else {
                if (r < t0) return false
                if (r < t1) t1 = r
            }
            return true
        }
        if (!clip(-dLng, lng1 - b.minLng)) return null
        if (!clip(dLng, b.maxLng - lng1)) return null
        if (!clip(-dLat, lat1 - b.minLat)) return null
        if (!clip(dLat, b.maxLat - lat1)) return null
        val sLat = lat1 + t0 * dLat
        val sLng = lng1 + t0 * dLng
        val eLat = lat1 + t1 * dLat
        val eLng = lng1 + t1 * dLng
        return Quad(sLat, sLng, eLat, eLng)
    }

    private data class Quad<T>(val first: T, val second: T, val third: T, val fourth: T)

    companion object {
        const val MIN_RES = 2
        const val MAX_RES = 11
        private const val EMPTY = "{\"type\":\"FeatureCollection\",\"features\":[]}"
        private const val MAX_LINK_GAP_MS = 30 * 60_000L
        private const val MAX_DWELL_GAP_MS = 30 * 60_000L
        private const val MAX_SPEED_KMH = 950.0
        private const val DRIFT_SPEED_KMH = 300.0
        private const val DRIFT_MIN_KM = 5.0
        private const val MAX_INTERPOLATION_STEPS = 8000
        private const val VIEWPORT_PAD_RATIO = 0.16
        private const val MAX_CACHE_ENTRIES = 24
        // H3 平均边长（约值，km），索引对应 Resolution 0..11
        private val EDGE_KM = doubleArrayOf(
            1281.0, 483.1, 182.5, 69.0, 26.0, 9.85, 3.70, 1.40, 0.53, 0.201, 0.0761, 0.0288
        )

        fun fromPoints(points: List<TrackPoint>): H3HeatScene = H3HeatScene(buildRuns(points))

        /** 根据地图缩放级别选择 H3 Resolution：全国 3–5，省市 6–8，城区 9，街道/步行 10–11。 */
        fun resolutionForZoom(zoom: Double): Int = when {
            zoom < 1.6 -> 2
            zoom < 4.0 -> 3
            zoom < 5.2 -> 4
            zoom < 6.2 -> 5
            zoom < 7.4 -> 6
            zoom < 9.2 -> 7
            zoom < 11.2 -> 8
            zoom < 12.6 -> 9
            zoom < 13.5 -> 10
            else -> 11
        }

        private fun buildRuns(points: List<TrackPoint>): List<List<TrackPoint>> {
            val timed = points.filter { it.time != null }.sortedBy { it.time }
            if (timed.isEmpty()) return emptyList()
            val out = ArrayList<ArrayList<TrackPoint>>(256)
            var cur = ArrayList<TrackPoint>(256)
            cur.add(timed[0])
            for (i in 1 until timed.size) {
                val a = timed[i - 1]
                val b = timed[i]
                val dt = (b.time ?: 0L) - (a.time ?: 0L)
                if (dt < 0L) continue
                val dist = haversineKm(a.lat, a.lng, b.lat, b.lng)
                val speed = if (dt > 0L) dist / (dt / 3_600_000.0) else 0.0
                val gapTooBig = dt > MAX_LINK_GAP_MS
                val abnormal = dt > 0L && (speed > MAX_SPEED_KMH || (speed > DRIFT_SPEED_KMH && dist < DRIFT_MIN_KM))
                // 照片/到访点作为独立单点贡献热力，不与前后轨迹插值相连；不同 trkseg 也不跨段插值
                val hardBreak = a.isDiscrete || b.isDiscrete || a.segment != b.segment
                if (hardBreak || gapTooBig || abnormal) {
                    out.add(cur)
                    cur = ArrayList(256)
                }
                cur.add(b)
            }
            out.add(cur)
            return out
        }
    }
}
