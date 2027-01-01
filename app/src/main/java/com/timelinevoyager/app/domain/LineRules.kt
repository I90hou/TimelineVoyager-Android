// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.TrackPoint
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.max

data class Band(
    val minKm: Double,
    val maxKm: Double,
    val minSpeed: Double,
    val maxSpeed: Double,
    val maxGapMin: Double
)

data class LineRule(
    val enabled: Boolean = true,
    val maxGapMin: Double = 5.0,
    val maxDistKm: Double = 80.0,
    val maxSpeedKmh: Double = 300.0,
    val noTimeIsolated: Boolean = true,
    val allowRail: Boolean = true,
    // 5 秒一采的高铁单步位移远小于 30 km，不设最小距离门槛；连续性由后处理漂移过滤把关。
    val rail: Band = Band(0.0, 600.0, 120.0, 360.0, 240.0),
    val allowFlight: Boolean = true,
    val flight: Band = Band(400.0, 4000.0, 250.0, TrackMotionPolicy.MAX_SPEED_KMH, 480.0),
    val allowCar: Boolean = true,
    val car: Band = Band(30.0, 600.0, 25.0, 130.0, 240.0)
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("maxGapMin", maxGapMin)
        put("maxDistKm", maxDistKm)
        put("maxSpeedKmh", maxSpeedKmh)
        put("noTimeIsolated", noTimeIsolated)
        put("allowRail", allowRail)
        put("rail", bandJson(rail))
        put("allowFlight", allowFlight)
        put("flight", bandJson(flight))
        put("allowCar", allowCar)
        put("car", bandJson(car))
    }

    fun toJsonString(): String = toJson().toString()

    fun describe(): String {
        if (!enabled) return "全部连线"
        val parts = mutableListOf<String>()
        if (maxGapMin > 0) parts.add("间隔≤${fmt(maxGapMin)}分")
        if (maxDistKm > 0) parts.add("距离≤${fmt(maxDistKm)}km")
        if (maxSpeedKmh > 0) parts.add("速度≤${fmt(maxSpeedKmh)}km/h")
        val base = parts.joinToString(" · ")
        val extras = buildList {
            if (noTimeIsolated) add("无时间不连")
            if (allowRail) add("保留高铁")
            if (allowFlight) add("保留飞机")
            if (allowCar) add("保留汽车长段")
        }
        return if (extras.isEmpty()) base else "$base；${extras.joinToString("、")}"
    }

    companion object {
        private fun fmt(v: Double): String = if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString()

        private fun bandJson(b: Band) = JSONObject().apply {
            put("minKm", b.minKm); put("maxKm", b.maxKm)
            put("minSpeed", b.minSpeed); put("maxSpeed", b.maxSpeed)
            put("maxGapMin", b.maxGapMin)
        }

        private fun nonNeg(o: JSONObject, key: String, fallback: Double): Double {
            if (!o.has(key) || o.isNull(key)) return fallback
            val v = o.optDouble(key, fallback)
            return if (v.isFinite() && v >= 0) v else fallback
        }

        private fun bool(o: JSONObject, key: String, fallback: Boolean): Boolean =
            if (o.has(key) && !o.isNull(key)) o.optBoolean(key, fallback) else fallback

        private fun band(o: JSONObject?, def: Band): Band {
            if (o == null) return def
            return Band(
                nonNeg(o, "minKm", def.minKm),
                nonNeg(o, "maxKm", def.maxKm),
                nonNeg(o, "minSpeed", def.minSpeed),
                nonNeg(o, "maxSpeed", def.maxSpeed),
                nonNeg(o, "maxGapMin", def.maxGapMin)
            )
        }

        fun fromJson(raw: String?): LineRule {
            if (raw.isNullOrBlank()) return LineRule()
            return try {
                val r = JSONObject(raw)
                val d = LineRule()
                LineRule(
                    enabled = bool(r, "enabled", d.enabled),
                    maxGapMin = nonNeg(r, "maxGapMin", d.maxGapMin),
                    maxDistKm = nonNeg(r, "maxDistKm", d.maxDistKm),
                    maxSpeedKmh = nonNeg(r, "maxSpeedKmh", d.maxSpeedKmh),
                    noTimeIsolated = bool(r, "noTimeIsolated", d.noTimeIsolated),
                    allowRail = bool(r, "allowRail", d.allowRail),
                    rail = band(r.optJSONObject("rail"), d.rail),
                    allowFlight = bool(r, "allowFlight", d.allowFlight),
                    flight = band(r.optJSONObject("flight"), d.flight),
                    allowCar = bool(r, "allowCar", d.allowCar),
                    car = band(r.optJSONObject("car"), d.car)
                )
            } catch (_: Throwable) {
                LineRule()
            }
        }
    }
}

object LineRules {
    val DEFAULTS = LineRule()

    val STRICT = LineRule(
        enabled = true, maxGapMin = 30.0, maxDistKm = 20.0, maxSpeedKmh = 120.0,
        noTimeIsolated = true, allowRail = false, allowFlight = false, allowCar = false
    )

    val LOOSE = LineRule(
        enabled = true, maxGapMin = 240.0, maxDistKm = 300.0, maxSpeedKmh = 350.0,
        noTimeIsolated = true, allowRail = true, allowFlight = true, allowCar = true
    )

    val ALL = LineRule(enabled = false, noTimeIsolated = false)

    data class Preset(val id: String, val name: String, val description: String, val rule: LineRule)

    val PRESETS = listOf(
        Preset("default", "默认推荐", "按日常出行断线；保留高铁、飞机与汽车长段；无时间点不连线", DEFAULTS),
        Preset("strict", "严格断线", "更短的间隔/距离/速度阈值，关闭全部长途例外", STRICT),
        Preset("loose", "宽松连城际", "放大基础阈值并保留长途例外，更适合城际出行", LOOSE),
        Preset("all", "全部连线", "不做断线判断，相邻轨迹点依次相连；照片/到访点与不同 GPX 分段仍不连", ALL)
    )

    /** 5 秒一采的巡航飞机单步位移只有 1–2 km，达不到 flight.minKm 的长航段门槛，但速度处于巡航区间。 */
    private fun matchesCruiseFlightShortStep(distKm: Double, dtMin: Double, speedKmh: Double, band: Band): Boolean {
        if (distKm <= 0 || dtMin <= 0 || band.maxKm <= 0) return false
        if (band.maxGapMin <= 0 || dtMin > band.maxGapMin) return false
        if (band.maxSpeed <= 0 || band.maxSpeed < band.minSpeed) return false
        if (distKm > band.maxKm) return false
        val minCruiseSpeed = max(band.minSpeed, 700.0)
        return speedKmh >= minCruiseSpeed && speedKmh <= band.maxSpeed
    }

    private fun matchesBand(distKm: Double, dtMin: Double, speedKmh: Double, band: Band): Boolean {
        if (band.minKm < 0 || band.maxKm <= 0 || band.maxKm < band.minKm) return false
        if (band.minSpeed < 0 || band.maxSpeed <= 0 || band.maxSpeed < band.minSpeed) return false
        if (band.maxGapMin <= 0) return false
        if (distKm < band.minKm || distKm > band.maxKm) return false
        if (dtMin <= 0 || dtMin > band.maxGapMin) return false
        if (speedKmh < band.minSpeed || speedKmh > band.maxSpeed) return false
        return true
    }

    fun shouldConnect(a: TrackPoint, b: TrackPoint, rule: LineRule = DEFAULTS): Boolean {
        // 硬规则：照片 EXIF 定位点、手动到访点永不连线（即使速度像飞机）；不同 GPX 分段/轨迹之间不跨段连线
        if (a.isDiscrete || b.isDiscrete) return false
        if (a.segment != b.segment) return false
        if (!rule.enabled) return true
        val dist = haversineKm(a.lat, a.lng, b.lat, b.lng)
        val t1 = a.time
        val t2 = b.time

        // 无时间戳的离散点默认不与任何点连线，只单独显示；关闭后只按最大单段距离判断
        if (t1 == null || t2 == null) {
            if (rule.noTimeIsolated) return false
            if (rule.maxDistKm > 0 && dist > rule.maxDistKm) return false
            return true
        }

        val dtMin = max(0.0, (t2 - t1) / 60000.0)
        val speed = if (dtMin > 0) dist / (dtMin / 60.0) else null

        var baseBreak = false
        if (rule.maxGapMin > 0 && dtMin > rule.maxGapMin) baseBreak = true
        if (rule.maxDistKm > 0 && dist > rule.maxDistKm) baseBreak = true
        if (rule.maxSpeedKmh > 0 && speed != null && speed > rule.maxSpeedKmh) baseBreak = true
        if (!baseBreak) return true

        if (dtMin <= 0 || speed == null) return false
        if (rule.allowRail && matchesBand(dist, dtMin, speed, rule.rail)) return true
        if (rule.allowFlight && (matchesBand(dist, dtMin, speed, rule.flight) ||
                matchesCruiseFlightShortStep(dist, dtMin, speed, rule.flight))) return true
        if (rule.allowCar && matchesBand(dist, dtMin, speed, rule.car)) return true
        return false
    }

    /**
     * 把按时间排序的点切成若干条折线（每段至少 2 个点）；超过 maxPoints 时按全局步长抽样并保留首尾。
     * 照片/到访点等离散点不参与连线，也不打断相邻轨迹段（先过滤掉再按规则连接）。
     */
    fun buildRuns(points: List<TrackPoint>, rule: LineRule = DEFAULTS, maxPoints: Int = 30000): List<List<TrackPoint>> {
        val connectable = points.filter { !it.isDiscrete }
            .let { if (rule.enabled) TrackMotionPolicy.filterDrift(it) else it }
        val total = connectable.size
        if (total < 2) return emptyList()
        val runs = ArrayList<IntArray>()
        var cur = ArrayList<Int>()
        cur.add(0)
        for (i in 1 until total) {
            if (shouldConnect(connectable[i - 1], connectable[i], rule)) {
                cur.add(i)
            } else {
                if (cur.size >= 2) runs.add(cur.toIntArray())
                cur = ArrayList()
                cur.add(i)
            }
        }
        if (cur.size >= 2) runs.add(cur.toIntArray())

        val limit = max(2, maxPoints)
        val step = max(1, ceil(total.toDouble() / limit).toInt())
        val out = ArrayList<List<TrackPoint>>(runs.size)
        for (idxs in runs) {
            if (idxs.size < 2) continue
            val arr = ArrayList<TrackPoint>(idxs.size / step + 2)
            var j = 0
            while (j < idxs.size) { arr.add(connectable[idxs[j]]); j += step }
            val last = connectable[idxs[idxs.size - 1]]
            if (arr.lastOrNull() !== last && arr.lastOrNull() != last) arr.add(last)
            if (arr.size >= 2) out.add(arr)
        }
        return out
    }
}