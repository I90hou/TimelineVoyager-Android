// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.KIND_PHOTO
import com.timelinevoyager.app.data.KIND_WAYPOINT
import com.timelinevoyager.app.data.TrackPoint
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.max
import kotlin.math.min

data class RegionBar(val region: String, val subregion: String, val count: Int, val percent: Double)
data class PlaceCluster(val lat: Double, val lng: Double, val count: Int, val name: String?)
data class SpeedStats(val avgKmh: Double, val maxKmh: Double, val samples: Int)
data class DayDistance(val date: String, val distanceKm: Double, val points: Int)
data class YearSummary(
    val year: Int,
    val points: Int,
    val distanceKm: Double,
    val activeDays: Int,
    val regionCount: Int
)

data class StatsSummary(
    val totalPoints: Int = 0,
    val timedPoints: Int = 0,
    val untimedPoints: Int = 0,
    val photoPoints: Int = 0,
    val waypointPoints: Int = 0,
    val totalDistanceKm: Double = 0.0,
    val activeDays: Int = 0,
    val regionCount: Int = 0,
    val regions: List<RegionBar> = emptyList(),
    val frequentPlaces: List<PlaceCluster> = emptyList(),
    val activeDaysList: List<DayDistance> = emptyList(),
    val mostActiveDay: DayDistance? = null,
    val speed: SpeedStats = SpeedStats(0.0, 0.0, 0),
    val years: List<YearSummary> = emptyList(),
    val startTime: Long? = null,
    val endTime: Long? = null
)

object StatsEngine {

    private const val SPEED_MAX_KMH = 950.0       // 民航常见巡航速度上限
    private const val SPEED_MAX_GAP_MIN = 480.0   // 超过 8 小时视为断点
    private const val DRIFT_SPEED_KMH = 300.0     // 高于此速度但位移不足视为漂移
    private const val DRIFT_MIN_KM = 5.0

    private val dateFmt = DateTimeFormatter.ISO_LOCAL_DATE

    fun isPlausibleSpeed(distKm: Double, dtMin: Double, speedKmh: Double): Boolean {
        if (distKm <= 0 || dtMin <= 0) return false
        if (dtMin > SPEED_MAX_GAP_MIN) return false
        if (speedKmh > SPEED_MAX_KMH) return false
        if (speedKmh > DRIFT_SPEED_KMH && distKm < DRIFT_MIN_KM) return false
        return true
    }

    data class RawRegion(val region: String, val subregion: String)

    fun estimateRegion(lat: Double, lng: Double): RawRegion {
        if (lat >= 70) return RawRegion("Polar North", "Arctic")
        if (lat <= -60) return RawRegion("Polar South", "Antarctic")
        if (lng >= -168 && lng <= -52 && lat >= 24 && lat <= 72) {
            return if (lat >= 50) RawRegion("North America", "Canada/Alaska")
            else RawRegion("North America", "United States/Mexico")
        }
        if (lng >= -82 && lng <= -34 && lat >= -56 && lat <= 12) return RawRegion("South America", "South America")
        if (lng >= -10 && lng <= 40 && lat >= 36 && lat <= 71) return RawRegion("Europe", "Europe")
        if (lng >= -18 && lng <= 52 && lat >= -35 && lat <= 37) return RawRegion("Africa", "Africa")
        if (lng >= 40 && lng <= 180 && lat >= 5 && lat <= 70) {
            if (lng >= 100 && lat >= 18 && lat <= 54) return RawRegion("Asia", "China/East Asia")
            if (lng >= 80 && lng <= 100 && lat >= 8 && lat <= 37) return RawRegion("Asia", "South Asia")
            if (lng >= 100 && lat <= 18) return RawRegion("Asia", "Southeast Asia")
            return RawRegion("Asia", "West/Central Asia")
        }
        if (lng >= 112 && lng <= 180 && lat >= -45 && lat <= -10) return RawRegion("Oceania", "Oceania")
        return RawRegion("Unknown", "Ocean/Other")
    }

    fun regionZh(region: String): String = when (region) {
        "Asia" -> "亚洲"
        "Europe" -> "欧洲"
        "North America" -> "北美洲"
        "South America" -> "南美洲"
        "Africa" -> "非洲"
        "Oceania" -> "大洋洲"
        "Polar North" -> "北极"
        "Polar South" -> "南极"
        else -> "其他"
    }

    fun subregionZh(sub: String): String = when (sub) {
        "China/East Asia" -> "中国及东亚"
        "South Asia" -> "南亚"
        "Southeast Asia" -> "东南亚"
        "West/Central Asia" -> "西亚及中亚"
        "Europe" -> "欧洲"
        "North America" -> "北美洲"
        "South America" -> "南美洲"
        "Africa" -> "非洲"
        "Oceania" -> "大洋洲"
        "Arctic" -> "北极"
        "Antarctic" -> "南极"
        else -> "海洋或其他"
    }

    private fun dateKey(ms: Long, zone: ZoneId): String =
        Instant.ofEpochMilli(ms).atZone(zone).toLocalDate().format(dateFmt)

    private fun distanceThresholdKm(minGapKm: Double = 0.01) = minGapKm

    private fun trackTimed(points: List<TrackPoint>): List<TrackPoint> =
        points.filter { it.time != null && !it.isDiscrete }.sortedBy { it.time }

    /** 总里程：只累加符合连线规则的连续轨迹段；照片/到访点与跨段跳跃不计入。 */
    fun totalDistance(
        points: List<TrackPoint>,
        minGapKm: Double = 0.01,
        rule: LineRule = LineRules.DEFAULTS
    ): Double {
        val track = trackTimed(points)
        var total = 0.0
        for (i in 1 until track.size) {
            val a = track[i - 1]
            val b = track[i]
            if (!LineRules.shouldConnect(a, b, rule)) continue
            val d = haversineKm(a.lat, a.lng, b.lat, b.lng)
            if (d >= minGapKm) total += d
        }
        return total
    }

    fun speedStats(timed: List<TrackPoint>, rule: LineRule = LineRules.DEFAULTS): SpeedStats {
        val track = trackTimed(timed)
        if (track.size < 2) return SpeedStats(0.0, 0.0, 0)
        var sum = 0.0
        var maxSpeed = 0.0
        var samples = 0
        for (i in 1 until track.size) {
            val a = track[i - 1]
            val b = track[i]
            if (!LineRules.shouldConnect(a, b, rule)) continue
            val t0 = a.time ?: continue
            val t1 = b.time ?: continue
            val dtMin = (t1 - t0) / 60000.0
            if (dtMin <= 0) continue
            val d = haversineKm(a.lat, a.lng, b.lat, b.lng)
            val speed = d / (dtMin / 60.0)
            if (isPlausibleSpeed(d, dtMin, speed)) {
                sum += speed
                if (speed > maxSpeed) maxSpeed = speed
                samples++
            }
        }
        if (samples == 0) return SpeedStats(0.0, 0.0, 0)
        return SpeedStats(sum / samples, maxSpeed, samples)
    }

    /**
     * 简单网格聚类寻找常去地点（500 米半径，至少 10 次），比 O(n²) 更适合 5 万+点。
     */
    fun findFrequentPlaces(points: List<TrackPoint>, radiusKm: Double = 0.5, minVisits: Int = 10, limit: Int = 10): List<PlaceCluster> {
        if (points.size < minVisits) return emptyList()
        class Cluster(var lat: Double, var lng: Double, var count: Int, var name: String?)
        val cell = max(radiusKm / 111.0, 0.001)
        val cellLng = cell
        val grid = HashMap<Long, MutableList<Cluster>>()
        fun cellKey(lat: Double, lng: Double): Long =
            (java.lang.Double.doubleToLongBits(Math.floor(lat / cell)) * 31L) xor
                java.lang.Double.doubleToLongBits(Math.floor(lng / cellLng))
        val clusters = ArrayList<Cluster>()
        for (p in points) {
            val cy = Math.floor(p.lat / cell).toInt()
            val cx = Math.floor(p.lng / cellLng).toInt()
            var best: Cluster? = null
            var bestDist = Double.MAX_VALUE
            for (dy in -1..1) for (dx in -1..1) {
                val bucket = grid[cellKey((cy + dy) * cell, (cx + dx) * cellLng)] ?: continue
                for (c in bucket) {
                    val d = haversineKm(p.lat, p.lng, c.lat, c.lng)
                    if (d <= radiusKm && d < bestDist) { best = c; bestDist = d }
                }
            }
            if (best != null) {
                val n = best.count
                best.lat = (best.lat * n + p.lat) / (n + 1)
                best.lng = (best.lng * n + p.lng) / (n + 1)
                best.count = n + 1
                if (best.name == null && !p.name.isNullOrBlank()) best.name = p.name
            } else {
                val c = Cluster(p.lat, p.lng, 1, p.name?.takeIf { it.isNotBlank() })
                clusters.add(c)
                grid.getOrPut(cellKey(Math.floor(p.lat / cell) * cell, Math.floor(p.lng / cellLng) * cellLng)) { ArrayList() }.add(c)
            }
        }
        return clusters.asSequence()
            .filter { it.count >= minVisits }
            .sortedByDescending { it.count }
            .take(limit)
            .map { PlaceCluster(it.lat, it.lng, it.count, it.name) }
            .toList()
    }

    fun compute(allPoints: List<TrackPoint>, rule: LineRule = LineRules.DEFAULTS): StatsSummary {
        if (allPoints.isEmpty()) return StatsSummary()
        val timed = allPoints.filter { it.time != null }.sortedBy { it.time }
        val untimed = allPoints.size - timed.size
        val photoPoints = allPoints.count { it.kind == KIND_PHOTO }
        val waypointPoints = allPoints.count { it.kind == KIND_WAYPOINT }
        if (timed.isEmpty()) {
            return StatsSummary(
                totalPoints = allPoints.size, timedPoints = 0, untimedPoints = untimed,
                photoPoints = photoPoints, waypointPoints = waypointPoints
            )
        }
        val zone = ZoneId.systemDefault()

        // 总距离：只统计连续且符合连线规则的真实轨迹段（照片/到访点、跨段跳跃不计）
        val track = trackTimed(timed)
        var totalDist = 0.0
        for (i in 1 until track.size) {
            val a = track[i - 1]
            val b = track[i]
            if (!LineRules.shouldConnect(a, b, rule)) continue
            val d = haversineKm(a.lat, a.lng, b.lat, b.lng)
            if (d >= 0.01) totalDist += d
        }

        // 按本地日期统计活跃天与每日距离；活跃天包含有照片/到访点的日期，距离只算连续轨迹
        val dayDist = LinkedHashMap<String, Double>()
        val dayCount = HashMap<String, Int>()
        for (p in timed) {
            val key = dateKey(p.time!!, zone)
            dayDist.putIfAbsent(key, 0.0)
            dayCount[key] = (dayCount[key] ?: 0) + 1
        }
        var prev: TrackPoint? = null
        var prevKey: String? = null
        for (p in track) {
            val key = dateKey(p.time!!, zone)
            if (prev != null && key == prevKey && LineRules.shouldConnect(prev, p, rule)) {
                val d = haversineKm(prev.lat, prev.lng, p.lat, p.lng)
                if (d >= 0.05) dayDist[key] = (dayDist[key] ?: 0.0) + d
            }
            prev = p; prevKey = key
        }
        val daysList = dayDist.map { (d, dist) -> DayDistance(d, dist, dayCount[d] ?: 0) }.sortedBy { it.date }
        val mostActive = daysList.maxByOrNull { it.distanceKm }?.takeIf { it.distanceKm > 0 }

        // 区域分布
        val regionCounts = LinkedHashMap<String, Int>()
        val subCounts = LinkedHashMap<Pair<String, String>, Int>()
        for (p in timed) {
            val r = estimateRegion(p.lat, p.lng)
            regionCounts[r.region] = (regionCounts[r.region] ?: 0) + 1
            val k = r.region to r.subregion
            subCounts[k] = (subCounts[k] ?: 0) + 1
        }
        val regionCount = regionCounts.keys.count { it != "Unknown" }
        val totalRegionPts = subCounts.values.sum().coerceAtLeast(1)
        val regionBars = subCounts.entries
            .sortedByDescending { it.value }
            .map { (k, c) -> RegionBar(regionZh(k.first), subregionZh(k.second), c, c * 100.0 / totalRegionPts) }

        val speeds = speedStats(timed, rule)
        val years = timed.groupBy { Instant.ofEpochMilli(it.time!!).atZone(zone).year }
            .toSortedMap()
            .map { (year, pts) ->
                val ys = pts.sortedBy { it.time }
                val yTrack = trackTimed(ys)
                var yd = 0.0
                for (i in 1 until yTrack.size) {
                    val a = yTrack[i - 1]
                    val b = yTrack[i]
                    if (!LineRules.shouldConnect(a, b, rule)) continue
                    val d = haversineKm(a.lat, a.lng, b.lat, b.lng)
                    if (d >= 0.01) yd += d
                }
                val yDays = HashSet<String>()
                val yRegions = HashSet<String>()
                for (p in ys) {
                    yDays.add(dateKey(p.time!!, zone))
                    val r = estimateRegion(p.lat, p.lng).region
                    if (r != "Unknown") yRegions.add(r)
                }
                YearSummary(year, ys.size, yd, yDays.size, yRegions.size)
            }

        return StatsSummary(
            totalPoints = allPoints.size,
            timedPoints = timed.size,
            untimedPoints = untimed,
            photoPoints = photoPoints,
            waypointPoints = waypointPoints,
            totalDistanceKm = totalDist,
            activeDays = dayDist.size,
            regionCount = regionCount,
            regions = regionBars,
            frequentPlaces = findFrequentPlaces(timed, 0.5, 10, 10),
            activeDaysList = daysList,
            mostActiveDay = mostActive,
            speed = speeds,
            years = years,
            startTime = timed.first().time,
            endTime = timed.last().time
        )
    }
}