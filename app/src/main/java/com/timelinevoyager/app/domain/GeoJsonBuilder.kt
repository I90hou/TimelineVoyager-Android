// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.TrackPoint

/** 构造 MapLibre GeoJSON 字符串（纯函数，后台线程调用）。 */
object GeoJsonBuilder {
    const val EMPTY = "{\"type\":\"FeatureCollection\",\"features\":[]}"

    fun pointsJson(points: List<TrackPoint>): String {
        if (points.isEmpty()) return EMPTY
        val sb = StringBuilder(points.size * 46 + 64)
        sb.append("{\"type\":\"FeatureCollection\",\"features\":[")
        for ((i, p) in points.withIndex()) {
            if (i > 0) sb.append(',')
            sb.append("{\"type\":\"Feature\",\"geometry\":{\"type\":\"Point\",\"coordinates\":[")
            sb.append(p.lng).append(',').append(p.lat)
            sb.append("]},\"properties\":{}}")
        }
        sb.append("]}")
        return sb.toString()
    }

    fun pointJson(p: TrackPoint?): String {
        if (p == null) return EMPTY
        return "{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\",\"geometry\":{\"type\":\"Point\",\"coordinates\":[" +
            p.lng + "," + p.lat + "]},\"properties\":{}}]}"
    }

    /** 时间轴选中的停留高亮：单个点（半透明、颜色由属性传入）。 */
    fun timelineStayJson(lat: Double, lng: Double, color: String = TripPalette.placeHexFor(1)): String =
        "{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\",\"geometry\":{\"type\":\"Point\",\"coordinates\":[" +
            lng + "," + lat + "]},\"properties\":{\"color\":\"" + color + "\",\"kind\":\"stay\"}}]}"

    /** 跨缺口续接段在地图上的灰色，与灰色缺失段语义一致。 */
    const val TRIP_GAP_COLOR = "#8E949E"

    /**
     * 时间轴选中的行程高亮：路线 LineString + 起终点两个小圆点，颜色与对应行程分类色一致。
     * 圆点用 kind=point 标记，地图圆点图层只渲染这些点，不会把路线顶点画成大圆点。
     * 跨缺口续接的行程在缺口处拆成两段分类色线，中间用灰色 kind=gap 直线连接。
     */
    fun timelineTripJson(
        route: List<TrackPoint>,
        color: String = TripPalette.hexFor(1),
        gaps: List<TripGap> = emptyList()
    ): String {
        if (route.size < 2) return EMPTY
        val sb = StringBuilder(route.size * 24 + 256)
        sb.append("{\"type\":\"FeatureCollection\",\"features\":[")
        appendTripSegments(sb, first = true, route = route, gaps = gaps, color = color, lineKind = "line", tripNumber = null)
        val start = route.first()
        val end = route.last()
        appendTimelinePoint(sb, start, color)
        appendTimelinePoint(sb, end, color)
        sb.append("]}")
        return sb.toString()
    }

    private fun appendTimelinePoint(sb: StringBuilder, p: TrackPoint, color: String) {
        sb.append(",{\"type\":\"Feature\",\"geometry\":{\"type\":\"Point\",\"coordinates\":[")
        sb.append(p.lng).append(',').append(p.lat)
        sb.append("]},\"properties\":{\"color\":\"").append(color).append("\",\"kind\":\"point\"}}")
    }

    /** 日时间轴所有行程路线：每条行程按分类色着色，供地图在日视图区分不同行程；缺口段输出灰色。 */
    fun timelineTripsJson(trips: List<TripEvent>): String {
        if (trips.isEmpty()) return EMPTY
        val sb = StringBuilder(trips.size * 512 + 64)
        sb.append("{\"type\":\"FeatureCollection\",\"features\":[")
        var first = true
        for (trip in trips) {
            val route = trip.route
            if (route.size < 2) continue
            first = appendTripSegments(
                sb = sb,
                first = first,
                route = route,
                gaps = trip.gaps,
                color = TripPalette.hexFor(trip.tripNumber),
                lineKind = "trip",
                tripNumber = trip.tripNumber
            )
        }
        if (first) return EMPTY
        sb.append("]}")
        return sb.toString()
    }

    /**
     * 按 trip.gaps 把路线拆成普通轨迹段和灰色缺口段，返回下一个 feature 是否仍为第一个。
     * 无缺口时保持与旧版完全一致的单条 LineString 输出。
     */
    private fun appendTripSegments(
        sb: StringBuilder,
        first: Boolean,
        route: List<TrackPoint>,
        gaps: List<TripGap>,
        color: String,
        lineKind: String,
        tripNumber: Int?
    ): Boolean {
        var firstOut = first
        if (gaps.isEmpty()) {
            return appendTripLineFeature(sb, firstOut, route, 0, route.lastIndex, color, lineKind, tripNumber)
        }
        val sortedGaps = gaps.sortedBy { it.fromTime }
        var gapIndex = 0
        var runStart = 0
        for (i in 0 until route.lastIndex) {
            val from = route[i]
            val to = route[i + 1]
            val gap = sortedGaps.getOrNull(gapIndex) ?: break
            if (from.time == gap.fromTime && to.time == gap.toTime &&
                from.lat == gap.fromLat && from.lng == gap.fromLng &&
                to.lat == gap.toLat && to.lng == gap.toLng
            ) {
                firstOut = appendTripLineFeature(sb, firstOut, route, runStart, i, color, lineKind, tripNumber)
                firstOut = appendTripGapFeature(sb, firstOut, gap, tripNumber)
                gapIndex++
                runStart = i + 1
            }
        }
        return appendTripLineFeature(sb, firstOut, route, runStart, route.lastIndex, color, lineKind, tripNumber)
    }

    private fun appendTripLineFeature(
        sb: StringBuilder,
        first: Boolean,
        route: List<TrackPoint>,
        fromIndex: Int,
        toIndex: Int,
        color: String,
        kind: String,
        tripNumber: Int?
    ): Boolean {
        if (toIndex <= fromIndex) return first
        if (!first) sb.append(',')
        sb.append("{\"type\":\"Feature\",\"geometry\":{\"type\":\"LineString\",\"coordinates\":[")
        for (i in fromIndex..toIndex) {
            if (i > fromIndex) sb.append(',')
            val p = route[i]
            sb.append('[').append(p.lng).append(',').append(p.lat).append(']')
        }
        sb.append("]},\"properties\":{\"color\":\"").append(color)
            .append("\",\"kind\":\"").append(kind).append('"')
        if (tripNumber != null) sb.append(",\"trip\":").append(tripNumber)
        sb.append("}}")
        return false
    }

    private fun appendTripGapFeature(
        sb: StringBuilder,
        first: Boolean,
        gap: TripGap,
        tripNumber: Int?
    ): Boolean {
        if (!first) sb.append(',')
        sb.append("{\"type\":\"Feature\",\"geometry\":{\"type\":\"LineString\",\"coordinates\":[[")
            .append(gap.fromLng).append(',').append(gap.fromLat).append("],[")
            .append(gap.toLng).append(',').append(gap.toLat)
            .append("]]},\"properties\":{\"color\":\"").append(TRIP_GAP_COLOR)
            .append("\",\"kind\":\"gap\"")
        if (tripNumber != null) sb.append(",\"trip\":").append(tripNumber)
        sb.append("}}")
        return false
    }

    /**
     * 轨迹折线 GeoJSON。
     *
     * 仅当 [speedColor] 为 true（按天查看）时才按当前速度区间着色：优先使用保存的 GPS 速度（Doppler，m/s），
     * 缺失时用相邻位移/时间兜底。相邻两点速度均值先做 3 段滑动平滑，再归入区间及区间内 3 档渐变；
     * 同色连续段合并成一条 LineString，使 MapLibre 直接用 `["get", "color"]` 渲染，同时用平滑压住速度抖动带来的要素膨胀。
     * 其他时间维度保持统一的基础轨迹色，不按速度拆分要素。
     */
    fun runsJson(
        runs: List<List<TrackPoint>>,
        zones: List<SpeedZone> = emptyList(),
        speedColor: Boolean = false
    ): String {
        if (runs.isEmpty()) return EMPTY
        val safeZones = if (speedColor) {
            zones.takeIf { it.isNotEmpty() && SamplingZones.validate(it).isEmpty() } ?: emptyList()
        } else emptyList()
        val sb = StringBuilder(runs.size * 1024 + 64)
        sb.append("{\"type\":\"FeatureCollection\",\"features\":[")
        var firstFeature = true
        for (run in runs) {
            if (run.size < 2) continue
            if (safeZones.isEmpty()) {
                appendFeature(sb, firstFeature, run, 0, run.lastIndex, SpeedTrackColors.BASE)
                firstFeature = false
                continue
            }
            val segCount = run.size - 1
            val speeds = DoubleArray(segCount)
            for (i in 0 until segCount) {
                speeds[i] = segmentSpeedKmh(run[i], run[i + 1]) ?: Double.NaN
            }
            var start = 0
            var color = smoothedColor(speeds, 0, safeZones)
            for (i in 1 until segCount) {
                val next = smoothedColor(speeds, i, safeZones)
                if (next != color) {
                    appendFeature(sb, firstFeature, run, start, i, color)
                    firstFeature = false
                    start = i
                    color = next
                }
            }
            appendFeature(sb, firstFeature, run, start, run.lastIndex, color)
            firstFeature = false
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun appendFeature(
        sb: StringBuilder,
        firstFeature: Boolean,
        run: List<TrackPoint>,
        start: Int,
        end: Int,
        color: String
    ) {
        if (end - start < 1) return
        if (!firstFeature) sb.append(',')
        sb.append("{\"type\":\"Feature\",\"geometry\":{\"type\":\"LineString\",\"coordinates\":[")
        for (i in start..end) {
            if (i > start) sb.append(',')
            val p = run[i]
            sb.append('[').append(p.lng).append(',').append(p.lat).append(']')
        }
        sb.append("]},\"properties\":{\"color\":\"").append(color).append("\"}}")
    }

    private fun smoothedColor(speeds: DoubleArray, index: Int, zones: List<SpeedZone>): String {
        if (zones.isEmpty()) return SpeedTrackColors.BASE
        val from = maxOf(0, index - 1)
        val to = minOf(speeds.lastIndex, index + 1)
        var sum = 0.0
        var count = 0
        for (j in from..to) {
            val v = speeds[j]
            if (v.isFinite()) {
                sum += v
                count++
            }
        }
        if (count == 0) return SpeedTrackColors.BASE
        return SpeedTrackColors.colorForSpeed(zones, sum / count)
    }

    /** 优先使用保存的 GPS 速度（Doppler，m/s）；缺失时仅用相邻位移/时间作为着色兜底。 */
    private fun segmentSpeedKmh(a: TrackPoint, b: TrackPoint): Double? {
        val va = a.velocity?.takeIf { it.isFinite() && it >= 0.0 }
        val vb = b.velocity?.takeIf { it.isFinite() && it >= 0.0 }
        val mps = when {
            va != null && vb != null -> (va + vb) / 2.0
            va != null -> va
            vb != null -> vb
            else -> null
        }
        if (mps != null) return mps * 3.6
        val ta = a.time ?: return null
        val tb = b.time ?: return null
        val dtMs = tb - ta
        if (dtMs <= 0L) return null
        val km = haversineKm(a.lat, a.lng, b.lat, b.lng)
        if (!km.isFinite() || km < 0.0) return null
        return km / (dtMs / 3_600_000.0)
    }

}