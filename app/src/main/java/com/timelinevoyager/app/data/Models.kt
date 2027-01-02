// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.data

import java.util.Locale

/** 新导入数据的来源标识；历史数据保留原有 source_id，不做破坏性重写。 */
const val SOURCE_MANUAL = "manual_import"
const val SOURCE_FOLDER = "folder_import"
const val SOURCE_LEGACY = "legacy_unassigned"

/** 点位类型：照片 EXIF 定位点、手动到访点等离散点永不连线；track/unknown 按轨迹规则处理。 */
const val KIND_TRACK = "track"
const val KIND_PHOTO = "photo"
const val KIND_WAYPOINT = "waypoint"
const val KIND_UNKNOWN = "unknown"
/** 仅用于时间轴分析的围栏暂停合成点，不写入数据库。 */
const val KIND_GEOFENCE_PAUSE = "geofence_pause"

/** 一条位置记录。time 为毫秒时间戳；没有时间戳的记录作为离散点保留。 */
data class TrackPoint(
    val lat: Double,
    val lng: Double,
    val time: Long? = null,
    val name: String? = null,
    val accuracy: Double? = null,
    val altitude: Double? = null,
    val velocity: Double? = null,
    val kind: String = KIND_TRACK,
    val segment: String? = null,
    val meta: String? = null
) {
    val hasTime: Boolean get() = time != null
    val isDiscrete: Boolean get() = kind == KIND_PHOTO || kind == KIND_WAYPOINT
    val key: String get() = pointKey(lat, lng, time)
}

/** 用户在地图上创建的本地暂停围栏。 */
data class GeofenceZone(
    val id: String,
    val name: String,
    val lat: Double,
    val lng: Double,
    val radiusMeters: Int = 150,
    val enabled: Boolean = true,
    val pauseRecording: Boolean = true,
    val createdAt: Long = System.currentTimeMillis()
)

/** 增量合并：只新增不重复的点，重复项跳过。 */
data class MergeResult(
    val total: Int,
    val added: Int,
    val skipped: Int
) {
    val isEmpty: Boolean get() = total == 0
}

data class DataSummary(
    val pointCount: Int = 0,
    val label: String? = null,
    val fileCount: Int = 0,
    val updatedAt: Long? = null,
    val untimedCount: Int = 0,
    val discreteCount: Int = 0,
    val timeStart: Long? = null,
    val timeEnd: Long? = null
)

fun pointKey(lat: Double, lng: Double, time: Long?): String {
    val lat7 = String.format(Locale.US, "%.7f", lat)
    val lng7 = String.format(Locale.US, "%.7f", lng)
    return if (time != null) "t:$time:$lat7:$lng7" else "n:$lat7:$lng7"
}

/** 统一识别点位类型：照片标记兼容 photo-location-connection / photo / photo-exif；无法识别的返回 null。 */
fun parsePointKind(raw: String?): String? {
    val s = raw?.trim()?.lowercase(Locale.US) ?: return null
    if (s.isEmpty()) return null
    return when {
        s == KIND_PHOTO || s == "photo-location-connection" || s == "photo-exif" ||
            s == "photogps" || s.startsWith("photo-") -> KIND_PHOTO
        s == KIND_WAYPOINT || s == "wpt" || s == "手动到访点" || s.contains("到访点") -> KIND_WAYPOINT
        s == KIND_TRACK || s == "trk" || s == "trackpoint" || s == "route" || s == "rte" -> KIND_TRACK
        s == KIND_UNKNOWN -> KIND_UNKNOWN
        else -> null
    }
}

fun normalizePoint(
    lat: Double?,
    lng: Double?,
    time: Long? = null,
    name: String? = null,
    accuracy: Double? = null,
    altitude: Double? = null,
    velocity: Double? = null,
    kind: String = KIND_TRACK,
    segment: String? = null,
    meta: String? = null
): TrackPoint? {
    if (lat == null || lng == null) return null
    if (!lat.isFinite() || !lng.isFinite()) return null
    if (lat < -90.0 || lat > 90.0 || lng < -180.0 || lng > 180.0) return null
    return TrackPoint(
        lat = lat,
        lng = lng,
        time = time,
        name = name?.trim()?.takeIf { it.isNotEmpty() },
        accuracy = accuracy?.takeIf { it.isFinite() },
        altitude = altitude?.takeIf { it.isFinite() },
        velocity = velocity?.takeIf { it.isFinite() },
        kind = when (kind) { KIND_PHOTO, KIND_WAYPOINT, KIND_UNKNOWN -> kind else -> KIND_TRACK },
        segment = segment?.trim()?.takeIf { it.isNotEmpty() },
        meta = meta?.takeIf { it.isNotBlank() && it != "{}" }
    )
}
