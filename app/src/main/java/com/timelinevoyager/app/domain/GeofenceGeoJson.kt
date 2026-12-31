// SPDX-License-Identifier: GPL-3.0-only
package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.GeofenceZone
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.cos
import kotlin.math.PI
import kotlin.math.sin

/** Map-only geometry for local geofences; radius remains metres in the stored model. */
object GeofenceGeoJson {
    fun build(zones: List<GeofenceZone>): String = JSONObject().apply {
        put("type", "FeatureCollection")
        put("features", JSONArray().apply { zones.filter { it.enabled }.forEach { zone ->
            put(JSONObject().apply {
                put("type", "Feature")
                put("properties", JSONObject().put("id", zone.id).put("name", zone.name))
                put("geometry", JSONObject().put("type", "Polygon").put("coordinates", JSONArray().put(ring(zone))))
            })
        } })
    }.toString()

    private fun ring(zone: GeofenceZone): JSONArray {
        val latRad = zone.lat * PI / 180.0
        val latScale = 111_320.0
        val lngScale = (latScale * cos(latRad)).coerceAtLeast(1.0)
        return JSONArray().apply {
            for (i in 0..64) {
                val angle = 2.0 * PI * i / 64.0
                val lng = zone.lng + zone.radiusMeters * cos(angle) / lngScale
                val lat = zone.lat + zone.radiusMeters * sin(angle) / latScale
                put(JSONArray().put(lng).put(lat))
            }
        }
    }
}
