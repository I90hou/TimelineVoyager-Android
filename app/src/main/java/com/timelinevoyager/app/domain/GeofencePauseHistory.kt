// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.GeofenceZone
import com.timelinevoyager.app.data.KIND_GEOFENCE_PAUSE
import com.timelinevoyager.app.data.TrackPoint
import org.json.JSONArray
import org.json.JSONObject

/**
 * 围栏暂停记录：记录每次进入/离开暂停围栏的起止时间与围栏中心。
 * 时间轴分析时把它当作一个普通停留地点，而不是“定位中断”。
 */
data class GeofenceStayedPeriod(
    val zoneId: String,
    val name: String,
    val lat: Double,
    val lng: Double,
    val startTime: Long,
    val endTime: Long? = null
)

object GeofencePauseHistory {
    private const val MAX_PERIODS = 300

    fun decode(raw: String?): List<GeofenceStayedPeriod> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<GeofenceStayedPeriod>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val zoneId = o.optString("zoneId", "")
                val lat = o.optDouble("lat", Double.NaN)
                val lng = o.optDouble("lng", Double.NaN)
                val start = o.optLong("startTime", 0L)
                if (zoneId.isBlank() || !lat.isFinite() || !lng.isFinite() || start <= 0L) continue
                val end = if (o.has("endTime") && !o.isNull("endTime")) o.optLong("endTime", 0L).takeIf { it > 0L } else null
                out.add(
                    GeofenceStayedPeriod(
                        zoneId = zoneId,
                        name = o.optString("name", ""),
                        lat = lat,
                        lng = lng,
                        startTime = start,
                        endTime = end
                    )
                )
            }
            out.sortedBy { it.startTime }
        }.getOrDefault(emptyList())
    }

    fun encode(periods: List<GeofenceStayedPeriod>): String {
        val arr = JSONArray()
        for (p in periods.takeLast(MAX_PERIODS)) {
            val o = JSONObject()
                .put("zoneId", p.zoneId)
                .put("name", p.name)
                .put("lat", p.lat)
                .put("lng", p.lng)
                .put("startTime", p.startTime)
            if (p.endTime != null) o.put("endTime", p.endTime) else o.put("endTime", JSONObject.NULL)
            arr.put(o)
        }
        return arr.toString()
    }

    /** 进入暂停围栏：若已有未结束记录，同围栏则保持不变，换围栏则先结束旧记录。 */
    fun open(raw: String?, zone: GeofenceZone, atMs: Long): String {
        val list = decode(raw).toMutableList()
        val openIdx = list.indexOfLast { it.endTime == null }
        if (openIdx >= 0) {
            val open = list[openIdx]
            if (open.zoneId == zone.id) return encode(list)
            list[openIdx] = open.copy(endTime = maxOf(atMs, open.startTime + 1L))
        }
        list.add(
            GeofenceStayedPeriod(
                zoneId = zone.id,
                name = zone.name,
                lat = zone.lat,
                lng = zone.lng,
                startTime = atMs,
                endTime = null
            )
        )
        return encode(list)
    }

    /** 离开暂停围栏（或围栏被删除/禁用/停止记录）：结束所有未结束记录。 */
    fun close(raw: String?, atMs: Long): String {
        val list = decode(raw)
        if (list.none { it.endTime == null }) return raw ?: encode(emptyList())
        return encode(
            list.map { p ->
                if (p.endTime == null) p.copy(endTime = maxOf(atMs, p.startTime + 1L)) else p
            }
        )
    }

    /**
     * 把与 [rangeStart, rangeEnd) 有交集的暂停记录转成时间轴分析用的合成点。
     * 点位于围栏中心，仅供 TimelineAnalyzer 当作普通停留簇识别，不写入数据库、不参与地图轨迹/热力/统计。
     */
    fun syntheticPoints(
        periods: List<GeofenceStayedPeriod>,
        rangeStart: Long,
        rangeEnd: Long,
        nowMs: Long = System.currentTimeMillis()
    ): List<TrackPoint> {
        if (rangeEnd <= rangeStart) return emptyList()
        val out = ArrayList<TrackPoint>()
        for (p in periods) {
            val rawEnd = p.endTime ?: nowMs
            val start = maxOf(p.startTime, rangeStart)
            val end = minOf(rawEnd, rangeEnd)
            if (end <= start) continue
            val segment = "geofence-pause:${p.zoneId}:${p.startTime}"
            out.add(
                TrackPoint(
                    lat = p.lat,
                    lng = p.lng,
                    time = start,
                    accuracy = 10.0,
                    kind = KIND_GEOFENCE_PAUSE,
                    segment = segment,
                    name = p.name.takeIf { it.isNotBlank() }
                )
            )
            out.add(
                TrackPoint(
                    lat = p.lat,
                    lng = p.lng,
                    time = end,
                    accuracy = 10.0,
                    kind = KIND_GEOFENCE_PAUSE,
                    segment = segment,
                    name = p.name.takeIf { it.isNotBlank() }
                )
            )
        }
        return out
    }
}
