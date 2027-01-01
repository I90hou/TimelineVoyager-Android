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

    /** 时间轴选中的停留高亮：单个点。 */
    fun timelineStayJson(lat: Double, lng: Double): String =
        "{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\",\"geometry\":{\"type\":\"Point\",\"coordinates\":[" +
            lng + "," + lat + "]},\"properties\":{}}]}"

    /** 时间轴选中的行程高亮：LineString，使用对应行程的原始轨迹点。 */
    fun timelineTripJson(route: List<TrackPoint>): String {
        if (route.size < 2) return EMPTY
        val sb = StringBuilder(route.size * 24 + 96)
        sb.append("{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\",\"geometry\":{\"type\":\"LineString\",\"coordinates\":[")
        for ((i, p) in route.withIndex()) {
            if (i > 0) sb.append(',')
            sb.append('[').append(p.lng).append(',').append(p.lat).append(']')
        }
        sb.append("]},\"properties\":{}}]}")
        return sb.toString()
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