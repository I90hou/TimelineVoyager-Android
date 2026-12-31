// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * 配置数据导出（与位置数据分开成独立文件）：
 * - 包含界面语言、单位、地图样式、轨迹连线规则、GPS 采样/速度区间配置、地理围栏；
 * - 不包含任何位置点、定时文件夹 URI、WebDAV 地址/账号/密码，避免凭据随配置外流。
 */
object ConfigBackup {
    const val FORMAT = "timetrek-config"
    const val VERSION = 1

    fun build(settings: SettingsStore, geofences: List<GeofenceZone>): JSONObject {
        val app = JSONObject()
            .put("language", settings.appLanguage)
            .put("unitSystem", settings.unitSystem)
            .put("mapStyleKey", settings.mapStyleKey)
            .put("heatLastMode", settings.heatLastMode)
        val tracking = JSONObject()
            .put("profileId", settings.gpsProfileId)
            .put("intervalSeconds", settings.gpsIntervalSeconds)
            .put("minDistanceMeters", settings.gpsMinDistanceMeters)
            .put("maxAccuracyMeters", settings.gpsMaxAccuracyMeters)
            .put("samplingMode", settings.gpsSamplingMode)
            .put("highAccuracyMode", settings.gpsHighAccuracyMode)
            .put("zonesJson", settings.gpsZonesJson)
        val lineRules = JSONObject()
            .put("presetId", settings.linePresetId)
            .put("rulesJson", settings.lineRulesJson)
        val fences = JSONArray()
        for (z in geofences) {
            fences.put(
                JSONObject()
                    .put("id", z.id)
                    .put("name", z.name)
                    .put("lat", z.lat)
                    .put("lng", z.lng)
                    .put("radiusMeters", z.radiusMeters)
                    .put("enabled", z.enabled)
                    .put("pauseRecording", z.pauseRecording)
                    .put("createdAt", z.createdAt)
            )
        }
        return JSONObject()
            .put("format", FORMAT)
            .put("version", VERSION)
            .put("exportedAt", BackupFormat.isoNow())
            .put("app", app)
            .put("tracking", tracking)
            .put("lineRules", lineRules)
            .put("geofences", fences)
    }

    fun verify(json: JSONObject): Boolean {
        if (json.optString("format") != FORMAT) return false
        if (json.optInt("version", 0) != VERSION) return false
        if (json.optJSONObject("app") == null) return false
        if (json.optJSONObject("tracking") == null) return false
        if (json.optJSONObject("lineRules") == null) return false
        if (json.optJSONArray("geofences") == null) return false
        return true
    }

    fun verifyText(text: String): Boolean =
        runCatching { verify(JSONObject(text)) }.getOrDefault(false)

    fun geofenceCount(json: JSONObject): Int = json.optJSONArray("geofences")?.length() ?: 0
}
